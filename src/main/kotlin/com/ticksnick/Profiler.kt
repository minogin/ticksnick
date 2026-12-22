package com.ticksnick

import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min

/** Slot value meaning "this thread is not inside any instrumented operation right now". */
internal const val NO_OP = -1

/** The class of kotlinx-coroutines' pool threads, `Dispatchers.Default`'s and `Dispatchers.IO`'s. */
internal const val COROUTINE_WORKER = "kotlinx.coroutines.scheduling.CoroutineScheduler\$Worker"

/** Room a thread's list of contexts set down off it starts with; see [OpSlot.park]. */
internal const val PARKED_ROOM = 64

/** Lines a thread's log of contexts that left it or came onto it starts with, a power of two; see [OpSlot.note]. */
internal const val LOG_ROOM = 1024

/** A late list's room at first, in closes, and the most it grows to: past it, a close is dropped and counted. */
internal const val LATE_ROOM = 64
internal const val LATE_CAP = 1 shl 16

/**
 * Processors from which the sampler spins by default. Below this a spinning sampler holds a large
 * share of the machine - half of it on two - so it parks instead and samples less punctually.
 */
internal const val SPIN_MIN_PROCESSORS = 4

/**
 * Ceiling on how many distinct operations may be registered.
 *
 * Fixed rather than growable on purpose. The hot path indexes a counter array by operation id, and
 * a growable array would need either an indirection through a volatile reference or a copy that
 * races with the writers. A fixed ceiling costs 2 KB of counters per thread and nothing on the hot
 * path, and 256 hand-placed labels is far past what anyone will write.
 */
internal const val MAX_OPERATIONS = 256

/** Where the sampler counts slots that held no operation. */
internal const val NO_OP_INDEX = MAX_OPERATIONS

/**
 * How many threads the sampler can watch at once.
 *
 * A ceiling on the sampler's parallel arrays — 16 KB for the lot — and indexes are recycled when
 * threads die, so this limits *simultaneous* registered threads and not how many a process may
 * create. A pool of 32 that churns for a week never approaches it.
 *
 * **A thread past the ceiling is not sampled at all**, and the report says how many there were.
 * That keeps the walk bounded: without a bound, a workload that made threads in bulk could stall
 * the sampler outright. A bounded walk with a stated blind spot beats an unbounded one that
 * corrupts every number in the report.
 */
internal const val MAX_SLOTS = 1024

/** How deeply hand-placed `enter` labels may nest on one thread before the stack gives up. */
internal const val MAX_SPAN_DEPTH = 64

/**
 * The classes of this package a session needs that the JVM would otherwise load at their first use, in the
 * middle of a session: `start()` loads them first. See [loadAhead]. A name gone is skipped; a class missing
 * from the list fails `LoadAheadTest`, which names it.
 */
private val LOAD_AHEAD = listOf(
    "Execution", "OffMark", "FineScope", "PathIds", "CoarseKt", "PrimitivesKt", "MountKt", "SamplerKt", "DutyKt",
    "DutyCycle\$FirstSight", "StrandScope", "Strand\$CloseWhenDone",
)

/**
 * Loads what a session needs before its first tick. A JVM can take tens of milliseconds to load one class
 * while the program's threads are busy (seen: 32 to 74 ms, the first time the sampler counted a parent with a
 * child waiting on no thread), and a sampler stuck that long in its walk reads what opened since its tick
 * began as open for the whole tick. The JDK's thread states are loaded too, through this package's loader: the
 * sampler compares against one, and the JVM asks the loader of the code that names a class.
 */
private fun loadAhead() {
    val loader = Profiler::class.java.classLoader
    val pkg = Profiler::class.java.packageName
    for (name in LOAD_AHEAD) {
        try {
            Class.forName("$pkg.$name", true, loader)
        } catch (_: ClassNotFoundException) {
            // Renamed or gone: LoadAheadTest finds the class it became.
        }
    }
    Class.forName(Thread.State::class.java.name, true, loader)
}

/**
 * One thread's slot: the id of the operation that thread is currently inside.
 *
 * The padding is not decoration. A slot is a 12-byte header plus a 4-byte field, so four of them
 * would share a 64-byte cache line, and every worker's write would invalidate its neighbours'
 * copies on other cores — tens of nanoseconds against operations that last twenty. Since all
 * slots have identical layout, the distance between two slots' `current` fields is exactly the
 * object size whatever order HotSpot chooses internally, so making the object large enough is
 * sufficient. 15 longs takes it past 128 bytes, which also defeats adjacent-line prefetching.
 * The cost is under 2 KB for the whole registry.
 */
@Suppress("unused")
@PublishedApi
internal class OpSlot(
    /**
     * This slot's position in the sampler's own parallel arrays, or -1 if the registry was full
     * when the thread arrived, in which case the thread is not sampled.
     *
     * The sampler needs somewhere to remember what it saw here last tick, and that somewhere must
     * not be this object: a write from the sampling thread would invalidate the owner's cache line
     * on every tick, which is exactly the false sharing all the padding below exists to prevent.
     * So the slot carries an index and the sampler keeps its own arrays.
     *
     * Assigned at construction and never changed. Released when the thread dies, and handed to the
     * next thread that arrives — the sampler notices, because the new thread's call counter will
     * not match what the old one left behind.
     */
    @JvmField val index: Int,
) {
    /**
     * Accessed opaquely, not volatile. A volatile store on x86 is not a store — it needs a
     * StoreLoad barrier, a lock-prefixed instruction costing tens of cycles, and the hook does two
     * of them per operation call. That comes to about 20 ns per call, against a hook meant to cost
     * single-digit nanoseconds.
     *
     * Opaque is the right strength. It forbids the JIT from eliminating or reordering the access —
     * a plain field would let dead-store elimination drop the entry write entirely once the body
     * inlines, silently blinding the profiler — while emitting no fence at all, so it compiles to
     * an ordinary MOV. That is the identical instruction a relaxed store in C or Rust produces.
     *
     * The ordering given up here is already given up on the read side: the sampler may see a value
     * a few nanoseconds stale. There is no reason for the write side to be stronger than the read
     * side.
     */
    @JvmField
    var current: Int = NO_OP

    /**
     * The owning thread, as an id rather than a reference — a reference would keep a dead thread
     * and everything it held reachable for as long as the slot lived.
     *
     * Written once at construction, which happens on the owning thread inside the ThreadLocal
     * supplier, so this costs nothing on the hot path and needs no publication guarantee beyond
     * the one final-field-like initialisation already gives the sampler.
     */
    @JvmField
    val threadId: Long = Thread.currentThread().threadId()

    /**
     * The owning thread, weakly, so the sampler can ask what state it is in.
     *
     * Weak and not strong, for the reason [threadId] is an id: a strong reference would keep a dead
     * thread and everything it held reachable for as long as the slot lived. `release()` is called
     * by hand, so a thread that dies without releasing would pin itself forever. A weak reference
     * costs the sampler one indirection per slot per tick and cannot leak at all. The sampler has a
     * core; the process does not have spare heap.
     *
     * Written once at construction on the owning thread, so nothing here reaches the hot path.
     */
    @JvmField
    val thread: java.lang.ref.WeakReference<Thread> =
        java.lang.ref.WeakReference(Thread.currentThread())

    /**
     * Whether the thread is one of kotlinx-coroutines' pool threads: a coarse label opened at the top of
     * one with only the thread's own context on it ran in a coroutine TickSnick does not follow, which the
     * report warns about. Known once, as the slot is made.
     */
    @JvmField
    val onCoroutinePool: Boolean = Thread.currentThread().javaClass.name == COROUTINE_WORKER

    @JvmField var p1: Long = 0
    @JvmField var p2: Long = 0
    @JvmField var p3: Long = 0
    @JvmField var p4: Long = 0
    @JvmField var p5: Long = 0
    @JvmField var p6: Long = 0
    @JvmField var p7: Long = 0
    @JvmField var p8: Long = 0
    @JvmField var p9: Long = 0
    @JvmField var p10: Long = 0
    @JvmField var p11: Long = 0
    @JvmField var p12: Long = 0
    @JvmField var p13: Long = 0
    @JvmField var p14: Long = 0
    @JvmField var p15: Long = 0

    /**
     * Calls per operation on this thread. Plain longs with a single writer — the owning thread —
     * so no fence and no contention.
     *
     * Counting is nearly free here because the expensive part of the hook is finding the
     * per-thread data, and by this point the hook already holds it. And the count is not a luxury: a
     * share on its own cannot tell "200M calls at 8 ns" from "1000 calls at 1.6 ms", and those
     * two want opposite fixes.
     *
     * Padded at both ends. The array is a separate object, so without padding two threads'
     * arrays could straddle a cache line at their boundary, and these are written on every single
     * operation call — exactly the traffic false sharing punishes hardest.
     */
    @JvmField
    val counts = LongArray(MAX_OPERATIONS + 2 * COUNT_PAD)

    /** [counts] as they stood at this thread's last coarse boundary. See [flushCounts]. */
    @JvmField
    val countsAtBoundary = LongArray(MAX_OPERATIONS)

    /**
     * Moves the fine calls made since this thread's last coarse boundary onto the node of [ctx], the
     * coarse execution they ran directly under. Dropped when [ctx] is null: no coarse parent. Made on a strand
     * that is not [ctx]'s own (see [Execution.ownsWorkOn]), a fork that opened no coarse op of its own, they are
     * counted apart, as `CoarsePath.forkCalls`: the fork runs beside [ctx], not in it. Its bytes go to [ctx]: a
     * fork's allocation counts for its origin.
     *
     * Called at every change of the innermost coarse execution, so each call lands on exactly one
     * path and the fine hook itself does nothing more. The cost is a pass over the registered fine
     * labels at each boundary, which is why the coarse floor rises with their number.
     *
     * Calls made before a session starts, inside an execution still open when it does, are counted
     * with it: the same bargain the span makes. See `Profiler.resetCoarse`.
     */
    @PublishedApi
    internal fun flushCounts(ctx: Execution?) {
        val n = Profiler.registeredCount()
        val counts = counts
        val last = countsAtBoundary
        // Read before the node, which may be made here: its bytes are not the operation's.
        val session = Profiler.allocationSession
        val allocated = if (session != 0) AllocationClock.currentBytes() else 0L
        val node = if (ctx == null) null else nodeOf(ctx)
        if (session != 0) flushAllocated(node, session, allocated)
        if (node == null) {
            System.arraycopy(counts, COUNT_PAD, last, 0, n)
            return
        }
        val calls = if (ctx!!.ownsWorkOn(context)) node.calls ?: LongArray(MAX_OPERATIONS).also { node.calls = it }
        else {
            // A strand is mounted and let go far more often than it runs a fine op under no coarse op of its own:
            // nothing is made for one that ran none.
            var changed = 0L
            for (id in 0 until n) changed = changed or (counts[id + COUNT_PAD] xor last[id])
            if (changed == 0L) return
            node.forkCalls ?: LongArray(MAX_OPERATIONS).also { node.forkCalls = it }
        }
        // No branch in the loop, so the JIT can vectorize it.
        for (id in 0 until n) {
            val c = counts[id + COUNT_PAD]
            calls[id] += c - last[id]
            last[id] = c
        }
    }

    /** The thread's allocated bytes at its last coarse boundary. */
    private var allocatedAtBoundary = 0L

    /** The session [allocatedAtBoundary] was read in, so a new one starts from there and not from the thread's birth. */
    private var allocatedSession = 0

    /** Moves the bytes this thread allocated since its last coarse boundary onto [node]. See [flushCounts]. */
    private fun flushAllocated(node: CoarsePath?, session: Int, now: Long) {
        if (allocatedSession == session) {
            // -1, on a virtual thread: no count, and the path says so rather than reading 0.
            if (node != null) {
                if (now < 0 || allocatedAtBoundary < 0) node.allocatedUnknown = true
                else node.allocated += now - allocatedAtBoundary
            }
        } else {
            allocatedSession = session
        }
        allocatedAtBoundary = now
    }

    fun count(id: Int) {
        counts[id + COUNT_PAD]++
    }

    /** For a label placed around [n] units of work rather than one. See `op(id, times)`. */
    fun count(id: Int, n: Int) {
        counts[id + COUNT_PAD] += n
        batchExcess[id] += n - 1
    }

    /**
     * Per operation, the calls counted beyond one by batch labels: `n - 1` for each `op(id, times = n)`.
     * Calls less this is how many times the hook ran, which is what TickSnick's cost is counted from.
     * Written on the batch path only, so the ordinary hook does nothing more.
     */
    @JvmField
    val batchExcess = LongArray(MAX_OPERATIONS)

    /**
     * The fine ops this thread has entered by `enterFine` and not left, [depth] of them, innermost last.
     *
     * Only `enterFine`/`exitFine` touch it: `op(id) { }` and Java's `fine(id)` keep their predecessor in a
     * local and restore it at the close, which nothing can leak past in a block. So depth here is exactly
     * the number of fine ops placed by hand and not yet closed, which is what makes it a balance check
     * rather than a general call-depth counter.
     *
     * One long a level: the op entered in the low half ([enteredAt]), what the thread was inside before it in
     * the high half ([prevAt]) - under a lexical `op` inside, not the op left open: one array, and one store
     * a level. A plain array with a single writer. It grows when full, so a balanced recursion of any depth
     * unwinds exactly: the copy is on the 65th level and never again on the common path.
     */
    @JvmField
    var fineStack = LongArray(MAX_SPAN_DEPTH)

    @JvmField
    var depth: Int = 0

    /** The fine op `enterFine` opened at level [i] of [fineStack]. */
    fun enteredAt(i: Int): Int = fineStack[i].toInt()

    /** What the thread was inside before the `enterFine` at level [i] of [fineStack]. */
    fun prevAt(i: Int): Int = (fineStack[i] ushr 32).toInt()

    /** Pushes the fine op [id] opened by `enterFine`, with [prev], what the thread was inside before it. */
    fun pushEntered(id: Int, prev: Int) {
        val d = depth
        var st = fineStack
        if (d == st.size) st = st.copyOf(d * 2).also { fineStack = it }
        st[d] = (prev.toLong() shl 32) or (id.toLong() and 0xffffffffL)
        depth = d + 1
    }

    /**
     * This thread's own context: what its own work has open, outside any strand. Made with the slot, so a
     * thread pays for it once. Not a strand to the user: never handed out, never mounted elsewhere.
     */
    @JvmField
    val own = Strand(OWN, null, this)

    /**
     * What this thread runs now: [own], or a strand mounted on it by `mount`. The
     * executions it opens belong to it, and only it closes them; its innermost is what the thread is
     * inside (see [executionOpaque]). Written by the owner, after raising [executionChanges]; read by
     * the sampler.
     */
    @JvmField
    var context: Strand = own

    /**
     * The contexts put on this thread over [own], innermost last, [frameCount] of them, each with what
     * its mount saved; [context] is the last. Kept on the thread, not on the context: a strand can be
     * taken over by a second thread before the first has taken it off, and each thread puts back
     * its own. Written by the owner; the sampler reads them.
     */
    @JvmField
    var frames = arrayOfNulls<Frame>(MOUNT_FRAMES)

    /** How many of [frames] are in use. Written with a release store, read by a taking thread with an acquire. */
    @JvmField
    var frameCount: Int = 0

    /**
     * The contexts this thread took off with an execution still open in them, [parkedCount] of them: a
     * request waiting for its reply, on no thread. Where the sampler finds what waits: all of it when a
     * session starts, a few each tick after that to check its tables (see [log] for what keeps them).
     * Written by this thread only, read by the sampler: nothing is shared between threads that run work.
     * See [park].
     */
    @JvmField
    var parked = arrayOfNulls<Strand>(PARKED_ROOM)

    /** How many of [parked] are in use. Written with a release store, read by the sampler with an acquire. */
    @JvmField
    var parkedCount: Int = 0

    /**
     * Lists [c], about to leave this thread with an execution open in it, for the sampler: on this
     * thread's list, or on [Profiler.stray]'s for a thread the sampler does not read.
     */
    internal fun park(c: Strand) {
        if (index >= 0) list(c) else synchronized(Profiler.stray) { Profiler.stray.list(c) }
    }

    /**
     * Lists [c] here: once, while it is listed here - its `parkedOn` says where it is listed. A full list
     * is copied without the contexts that are done here: those waiting with nothing open, or listed by
     * another thread since. One on a thread stays: until it is taken off, the sampler may still count it
     * from before, and the thread that has it writes its line only while it is listed. Copied and not
     * compacted in place, so the sampler reading the old one reads it whole.
     */
    internal fun list(c: Strand) {
        if (Strand.PARKED_ON.getOpaque(c) === this) return
        var a = parked
        var n = parkedCount
        if (n == a.size) {
            val b = arrayOfNulls<Strand>(a.size)
            var m = 0
            for (e in a) {
                if (e == null) continue
                if (stays(e)) b[m++] = e
                else Strand.PARKED_ON.compareAndSet(e, this, null)
            }
            a = if (m > a.size / 2) b.copyOf(a.size * 2) else b
            n = m
            PARKED.setRelease(this, a)
        }
        a[n] = c
        Strand.PARKED_ON.setOpaque(c, this)
        PARKED_COUNT.setRelease(this, n + 1)
    }

    /** Whether [e], on this list, stays on it: listed here still, and on a thread or waiting with something open. */
    private fun stays(e: Strand): Boolean =
        Strand.PARKED_ON.getOpaque(e) === this && (Strand.ON.getOpaque(e) != null || e.hasOpen())

    /**
     * Moves what stays on this list to [to]'s, as this thread ends, and lets the rest go: the sampler
     * reads no list of a thread gone, and a context waiting on it would be counted by none.
     */
    internal fun handOver(to: OpSlot) {
        val a = PARKED.getAcquire(this) as Array<Strand?>
        val n = minOf(PARKED_COUNT.getAcquire(this) as Int, a.size)
        for (k in 0 until n) {
            val e = a[k] ?: continue
            if (stays(e)) to.list(e) else Strand.PARKED_ON.compareAndSet(e, this, null)
        }
    }

    /**
     * The contexts that left this thread with something open, or came onto it after waiting, in order:
     * line `q` at `q % log.size`, [logWritten] lines so far, the sampler past [logRead] of them. A line
     * says only that a context changed; the sampler reads the context itself to see how, so a line read
     * twice or late does no harm. Written by this thread, read by the sampler; [logRead] the other way.
     */
    @JvmField
    var log = arrayOfNulls<Strand>(LOG_ROOM)

    /** Lines written to [log]. Written with a release store, read by the sampler with an acquire. */
    @JvmField
    var logWritten: Long = 0

    /** Lines of [log] the sampler has read. Written by the sampler with a release store, read here with an acquire. */
    @JvmField
    var logRead: Long = 0

    /** [logRead] as this thread last read it: the log is full only if it is full against this. */
    @JvmField
    var logReadSeen: Long = 0

    /**
     * Writes a line for [c], which left this thread with something open in it or came onto it after
     * waiting, while a session runs: to this thread's log, or to [Profiler.stray]'s for a thread the
     * sampler does not read.
     */
    internal fun note(c: Strand) {
        if (!Profiler.logging) return
        if (index >= 0) write(c) else synchronized(Profiler.stray) { Profiler.stray.write(c) }
    }

    /**
     * Writes a line to [log] for [c]. A log the sampler is behind on is copied into one twice the size,
     * the unread lines to their places: nothing is dropped, and the old one, never written again, still
     * holds every line the sampler may be reading from it.
     */
    private fun write(c: Strand) {
        var a = log
        val w = logWritten
        if (w - logReadSeen >= a.size) {
            logReadSeen = LOG_READ.getAcquire(this) as Long
            if (w - logReadSeen >= a.size) {
                val b = arrayOfNulls<Strand>(a.size * 2)
                val am = (a.size - 1).toLong()
                val bm = (b.size - 1).toLong()
                var q = logReadSeen
                while (q < w) {
                    b[(q and bm).toInt()] = a[(q and am).toInt()]
                    q++
                }
                a = b
                LOG.setRelease(this, b)
            }
        }
        a[(w and (a.size - 1).toLong()).toInt()] = c
        LOG_WRITTEN.setRelease(this, w + 1)
    }

    /**
     * The executions this thread closed while the sampler was behind, past the moment its next tick was due, in
     * order: entry `q` at `q % late.size`, its end and how it closed at `2q` and `2q + 1` in [lateInfo]. Written by
     * this thread, read by the sampler, as [log] is. See [closedLate].
     */
    @JvmField
    var late = arrayOfNulls<Execution>(LATE_ROOM)

    @JvmField
    var lateInfo = LongArray(LATE_ROOM * 2)

    @JvmField
    var lateWritten: Long = 0

    @JvmField
    var lateRead: Long = 0

    @JvmField
    var lateReadSeen: Long = 0

    /** Closes dropped from a full late list: not credited the moments they were open at. */
    @JvmField
    var lateDropped: Long = 0

    /**
     * Notes [e], closed at [end] while the sampler was behind: a late tick stands for the moments that were due in
     * its gap, and [e] was open at those before [end], though the chain the sampler reads then no longer shows it.
     * [onThread] for an execution this thread had on top, noted with this slot's count of changes after it let
     * [e] go; false for one in a strand closed from here, on no thread. A few stores, only while the sampler is
     * behind.
     */
    @PublishedApi
    internal fun closedLate(e: Execution, end: Long, onThread: Boolean) {
        if (!Profiler.logging) return
        val how = (executionChanges.toLong() shl 1) or (if (onThread) 1L else 0L)
        if (index >= 0) writeLate(e, end, how) else synchronized(Profiler.stray) { Profiler.stray.writeLate(e, end, how) }
    }

    /** Writes a close to the late list, grown as [write] grows the log, up to [LATE_CAP]. */
    private fun writeLate(e: Execution, end: Long, how: Long) {
        var a = late
        var b = lateInfo
        val w = lateWritten
        if (w - lateReadSeen >= a.size) {
            lateReadSeen = LATE_READ.getAcquire(this) as Long
            if (w - lateReadSeen >= a.size) {
                if (a.size >= LATE_CAP) {
                    lateDropped++
                    return
                }
                val a2 = arrayOfNulls<Execution>(a.size * 2)
                val b2 = LongArray(a2.size * 2)
                val am = (a.size - 1).toLong()
                val bm = (a2.size - 1).toLong()
                var q = lateReadSeen
                while (q < w) {
                    val i = (q and am).toInt()
                    val j = (q and bm).toInt()
                    a2[j] = a[i]
                    b2[2 * j] = b[2 * i]
                    b2[2 * j + 1] = b[2 * i + 1]
                    q++
                }
                a = a2
                b = b2
                LATE_INFO.setRelease(this, b2)
                LATE.setRelease(this, a2)
            }
        }
        val i = (w and (a.size - 1).toLong()).toInt()
        a[i] = e
        b[2 * i] = end
        b[2 * i + 1] = how
        LATE_WRITTEN.setRelease(this, w + 1)
    }

    /**
     * How many times the execution the thread is inside has changed - its context's innermost, or its
     * context - so the sampler can take [current] and that execution as one instant.
     *
     * The sampler reads the two one after the other, and the thread does not wait for it: caught in a
     * fine label inside a coarse child, it can close the label and the child before the second read,
     * and the sample would land as that label in the parent's own time, where it never ran. So the
     * owner raises this before it publishes a new execution, and the sampler reads it before and after
     * the pair: equal, and no execution changed while it read. See [setExecutionOpaque] and
     * `Sampler.readPair`.
     *
     * Written by the owner only, so the increment needs no atomic. The fine hook does not touch it.
     */
    @JvmField
    var executionChanges: Int = 0

    /**
     * This thread's calling-context tree of coarse executions, or null if it has entered none.
     *
     * Lazily allocated so that a program using only the fine tier pays nothing for this — not the
     * root, not the histograms. The span fields are written by the owning thread alone, read when
     * the report is taken. See [CoarsePath].
     */
    @JvmField
    internal var coarseRoot: CoarsePath? = null

    /**
     * The coarse types the sampler saw this thread do own work of in this session, a bit each: see
     * [Profiler.seenInCoarse]. Written under the lock there; the sampler, which adds to it, reads it without.
     */
    @Volatile
    @JvmField
    internal var coarseSeen = 0L

    /** Whether this thread is counted in the retired totals, under the lock of [Profiler.seenInCoarse]. */
    @JvmField
    internal var coarseRetired = false

    /**
     * The node a new execution of [type] under [parent], opened in [context], records into: one array read when the
     * parent is this thread's own, which is the common case; under [parent]'s forks when it is a fork of it.
     *
     * Not inline, deliberately: it is called from [op], which is, and an inline function that
     * drags a tree walk into every call site would bloat exactly the code the JIT needs to keep
     * small.
     */
    @PublishedApi
    internal fun pathFor(parent: Execution?, type: Int, context: Strand?): CoarsePath? {
        if (type < 0 || type >= MAX_COARSE_TYPES) return null
        val root = coarseRoot ?: CoarsePath(CoarsePath.ROOT, null, this).also { coarseRoot = it }
        val under = if (parent == null) root else {
            val p = parent.path
            if (p != null && p.owner === this) p else resolve(root, parent)
        }
        // Past the depth bound everything goes to one overflow node under the root, so recursion
        // cannot grow the tree without limit - and stays there: an execution opened under the
        // overflow node is still past the bound, not the start of a new tree beneath it. The
        // sampler's inclusive walk stops at the same depth.
        return if (under.depth >= MAX_COARSE_DEPTH || under.past) root.deeper(type) else under.child(type, forks(parent, context))
    }

    /**
     * [resolve]'s scratch, one per thread: made on every call, it would be billed to the execution's
     * `Allocated` as if the user's code had allocated it.
     */
    private val resolveTypes = IntArray(MAX_COARSE_DEPTH)

    /**
     * The node for [ctx]'s path in this thread's own tree, when the execution was opened on another
     * thread: one borrowed from a pool's caller, or closed by a thread that did not open it.
     * Walks the chain and creates the path, bounded by [MAX_COARSE_DEPTH]: on every execution directly
     * under a borrowed one, about 2 ns, allocating nothing.
     */
    private fun resolve(root: CoarsePath, ctx: Execution): CoarsePath {
        val types = resolveTypes
        var n = 0
        var c: Execution? = ctx
        // Each type with whether it forks from the one above, in its lowest bit: the path [pathFor] made.
        while (c != null && n < MAX_COARSE_DEPTH) {
            types[n++] = c.type * 2 + if (forks(c.parent, c.context)) 1 else 0
            c = c.parent
        }
        if (c != null) return root.deeper(ctx.type)
        var node = root
        while (n > 0) {
            val t = types[--n]
            node = node.child(t / 2, t % 2 == 1)
        }
        return node
    }

    /**
     * Records one completed coarse execution [ctx] lasting [nanos] into its node, and returns the
     * node, for the keyed form to keep the slowest in; null for an execution made outside the hook.
     *
     * Not inline, for the reason [pathFor] is not. A handful of plain writes with a single writer.
     */
    @PublishedApi
    internal fun recordSpan(ctx: Execution, nanos: Long): CoarsePath? {
        val node = nodeOf(ctx) ?: return null
        node.record(nanos)
        // TickSnick's own object, this execution, made at its start, is not the user's bytes: taken out when
        // it was made inside the session, as its bytes were then counted. 0 without `Allocated`.
        if (ctx.startNanos >= Profiler.startedAt) node.allocated -= Profiler.executionBytes
        return node
    }

    /** This thread's node for [ctx]'s path; null for an execution made outside the hook. */
    private fun nodeOf(ctx: Execution): CoarsePath? {
        val p = ctx.path ?: return null
        return if (p.owner === this) p else {
            val root = coarseRoot ?: CoarsePath(CoarsePath.ROOT, null, this).also { coarseRoot = it }
            resolve(root, ctx)
        }
    }

    fun countOf(id: Int): Long = counts[id + COUNT_PAD]

    internal fun resetCounts() = counts.fill(0L)

    companion object {
        /** 16 longs — 128 bytes — of padding at each end of the counter array. */
        const val COUNT_PAD = 16

        /**
         * Static final so the JIT can constant-fold it and intrinsify the accessor down to a bare
         * memory instruction. A non-final handle would leave a real method call in the hot path.
         */
        @JvmStatic
        val CURRENT: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "current", Int::class.javaPrimitiveType)

        /**
         * For the sampler's read of somebody else's call counter. The owner keeps writing a plain
         * `counts[id]++` — the hot path is not touched — while the reader goes through this, so
         * the JIT cannot hoist the read out of the sampling loop and hand back a value from a
         * minute ago. Coherence does the rest; a few nanoseconds stale is the same bargain the
         * slot itself already makes.
         */
        @JvmStatic
        val COUNTS: VarHandle = MethodHandles.arrayElementVarHandle(LongArray::class.java)

        /** [context], read by the sampler. Static final for the same constant-folding reason as [CURRENT]. */
        @JvmStatic
        val CONTEXT: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "context", Strand::class.java)

        /** [frameCount], read by a thread taking a context over. */
        @JvmStatic
        val FRAME_COUNT: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "frameCount", Int::class.javaPrimitiveType)

        /** [parked] and [parkedCount], for the sampler's read. */
        @JvmStatic
        val PARKED: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "parked", Array<Strand?>::class.java)

        @JvmStatic
        val PARKED_COUNT: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "parkedCount", Int::class.javaPrimitiveType)

        /** [log], [logWritten] and [logRead]: the thread writes the first two, the sampler the third. */
        @JvmStatic
        val LOG: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "log", Array<Strand?>::class.java)

        @JvmStatic
        val LOG_WRITTEN: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "logWritten", Long::class.javaPrimitiveType)

        @JvmStatic
        val LOG_READ: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "logRead", Long::class.javaPrimitiveType)

        /** [late], [lateInfo], [lateWritten] and [lateRead]: the thread writes the first three, the sampler the last. */
        @JvmStatic
        val LATE: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "late", Array<Execution?>::class.java)

        @JvmStatic
        val LATE_INFO: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "lateInfo", LongArray::class.java)

        @JvmStatic
        val LATE_WRITTEN: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "lateWritten", Long::class.javaPrimitiveType)

        @JvmStatic
        val LATE_READ: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "lateRead", Long::class.javaPrimitiveType)

        /** The count of execution changes. Static final for the same constant-folding reason as [CURRENT]. */
        @JvmStatic
        val CHANGES: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "executionChanges", Int::class.javaPrimitiveType)
    }
}

/** Marks this thread as inside operation [id]. No fence — see [OpSlot.current]. */
@PublishedApi
internal fun OpSlot.setOpaque(id: Int) = OpSlot.CURRENT.setOpaque(this, id)

/** Reads the slot as the sampler does: no fence, possibly a few nanoseconds stale. */
@PublishedApi
internal fun OpSlot.getOpaque(): Int = OpSlot.CURRENT.getOpaque(this) as Int

/** How many times this thread has entered [id], read from another thread. See [OpSlot.COUNTS]. */
internal fun OpSlot.countOpaque(id: Int): Long = OpSlot.COUNTS.getOpaque(counts, id + OpSlot.COUNT_PAD) as Long

/**
 * The coarse execution this thread is inside, or null: the innermost of the context on it.
 *
 * Where the two tiers meet. The sampler reads this and [OpSlot.current] in the same visit, so every
 * sample carries the pair *(which physical operation, under which logical one)* — which is the
 * cross-tabulation, and neither tier can produce it alone.
 *
 * Kept in the context, not copied onto the thread: a context comes onto a thread and off it by one
 * field, and a strand taken over by a second thread before the first has let it go has one innermost,
 * not two. Opaque reads for the reason [OpSlot.current]'s are: no fence
 * on either side, and the publication safety comes from [Execution]'s final fields.
 */
@PublishedApi
internal fun OpSlot.executionOpaque(): Execution? =
    Strand.INNERMOST.getOpaque(OpSlot.CONTEXT.getOpaque(this) as Strand) as Execution?

/**
 * Publishes [ctx] as this thread's current coarse execution, its context's innermost, counting the
 * change first. See [executionOpaque] and [OpSlot.executionChanges].
 *
 * The count is raised with a release store, so a sampler that sees it raised also sees every fine
 * label closed before it, and the fence keeps the execution from being seen before the count. On x86
 * both compile to an ordinary store and no fence instruction.
 */
@PublishedApi
internal fun OpSlot.setExecutionOpaque(ctx: Execution?) {
    OpSlot.CHANGES.setRelease(this, executionChanges + 1)
    VarHandle.storeStoreFence()
    Strand.INNERMOST.setOpaque(context, ctx)
}

/** Puts [c] on this thread, counting the change first, as [setExecutionOpaque] does: its innermost is now the thread's. */
internal fun OpSlot.setContextOpaque(c: Strand) {
    OpSlot.CHANGES.setRelease(this, executionChanges + 1)
    VarHandle.storeStoreFence()
    OpSlot.CONTEXT.setOpaque(this, c)
}

/** The count of execution changes, read by the sampler before the pair. See [OpSlot.executionChanges]. */
internal fun OpSlot.changesAcquire(): Int = OpSlot.CHANGES.getAcquire(this) as Int

/** The count of execution changes, read by the sampler after the pair. See [OpSlot.executionChanges]. */
internal fun OpSlot.changesOpaque(): Int = OpSlot.CHANGES.getOpaque(this) as Int

/**
 * TickSnick's session, and Java's single entry: registering ops ([registerFine], [registerCoarse]), [start],
 * [tag], [stop], [expectBalanced], [release], and Java's form of every top-level op call, each marked as a
 * primitive or derivable; a strand's own calls are members of [Strand]. In Kotlin they are top-level functions: the primitives in Primitives.kt, the derivable forms in
 * Derivable.kt.
 */
object Profiler {
    /**
     * The walk list, as a fixed array indexed by slot index rather than a growable list.
     *
     * Not a `CopyOnWriteArrayList`: that copies the whole array on every add and every remove, so
     * a process that creates threads in bulk pays O(n) per thread and O(n²) over the run, and the
     * sampler walks a list as long as the number of live threads, every millisecond, with no
     * ceiling. Virtual threads make both unbounded: a million short-lived ones is a million array
     * copies and a tick that cannot finish.
     *
     * An `AtomicReferenceArray` gives the same safe publication — each element is a volatile read
     * and write — while registration and release are a single store. The walk is bounded by
     * [MAX_SLOTS] rather than by how many threads the process has made, and in practice by
     * [ceiling], which is how far the indexes have ever reached.
     *
     * **What it costs:** a thread that arrives past the ceiling has no index and is not in the walk
     * at all, and the report says how many such threads there were — see [Run.untrackedSlots].
     * A bounded, stated blind spot in place of an unbounded walk, which would corrupt every number
     * rather than one.
     */
    private val slotByIndex = java.util.concurrent.atomic.AtomicReferenceArray<OpSlot?>(MAX_SLOTS)

    /**
     * One past the highest slot index ever handed out, so the walk skips the tail it has never
     * used. Only ever rises, and it is bounded by [MAX_SLOTS]: with eight worker threads the
     * sampler reads about nine entries per tick, not 1024.
     */
    private val ceiling = AtomicInteger(0)

    /** How far the walk has to go. See [ceiling]. */
    internal fun slotCeiling(): Int = ceiling.get()

    /** The slot at [i], or null if that index is free right now. See [slotByIndex]. */
    internal fun slotAt(i: Int): OpSlot? = slotByIndex.get(i)

    /** Runs [action] over every live slot. Allocation-free, so the sampler may call it per tick. */
    internal inline fun forEachSlot(action: (OpSlot) -> Unit) {
        for (i in 0 until slotCeiling()) action(slotAt(i) ?: continue)
    }

    /**
     * Slot indexes in use, and the ones given back by threads that have died.
     *
     * Recycled rather than ever-growing, because a pool that creates and destroys threads for the
     * life of a process would otherwise walk off the end of the sampler's arrays. Exhausting the
     * ceiling is not fatal: the thread's labels still work, the thread is not sampled, and the
     * report says how many such threads there were.
     */
    private val freeIndexes = java.util.concurrent.ConcurrentLinkedQueue<Int>()
    private val nextIndex = AtomicInteger(0)

    private fun takeIndex(): Int =
        freeIndexes.poll() ?: nextIndex.getAndIncrement().let { if (it < MAX_SLOTS) it else -1 }

    private val local: ThreadLocal<OpSlot> = ThreadLocal.withInitial {
        val idx = takeIndex()
        val s = OpSlot(idx)
        if (idx >= 0) {
            slotByIndex.set(idx, s)
            // Raised after the slot is published, never before, so the sampler cannot read a null
            // inside the range it has been told to walk. A loop and not getAndUpdate: a lambda's class
            // is made at its first call, which may come in the middle of a session (see loadAhead).
            while (true) {
                val c = ceiling.get()
                if (idx < c || ceiling.compareAndSet(c, idx + 1)) break
            }
        }
        s
    }

    private val names = arrayOfNulls<String>(MAX_OPERATIONS)
    private val ids = ConcurrentHashMap<String, Int>()
    private val nextId = AtomicInteger(0)

    /** Calls from threads that have already exited, folded in so a report does not lose them. */
    private val retiredCounts = LongArray(MAX_OPERATIONS)

    /** [OpSlot.batchExcess] of the threads that have exited, guarded by [retiredCounts]. */
    private val retiredBatchExcess = LongArray(MAX_OPERATIONS)

    /**
     * How many threads that have already exited had called each operation at least once.
     *
     * Counted at the moment a slot is folded away, because that is the last point at which the
     * thread's own per-operation counters still exist: [retiredCounts] sums them and the identity
     * of who contributed is gone one instruction later. One increment per exiting thread per
     * operation it touched, on the thread's way out and never on the hot path.
     */
    private val retiredThreads = IntArray(MAX_OPERATIONS)

    @Volatile
    private var sampler: Sampler? = null

    /** The session's sampler, for tests that look at its tables once it has stopped. */
    internal fun runningSampler(): Sampler? = sampler

    /**
     * Whether a session runs, so threads log the contexts that leave them waiting ([OpSlot.note]): with no
     * sampler to read the logs they would only grow. Read at every take-off and mount of a context that waits.
     */
    @Volatile
    @JvmField @field:JvmSynthetic
    internal var logging = false

    /**
     * The moment the sampler's next tick is due, as it last published it, or [Long.MAX_VALUE] with no session.
     * An execution that closes past it closes while the sampler is behind, and is noted for that tick
     * ([OpSlot.closedLate]). Read opaque at every coarse close: one load and one compare.
     */
    @JvmField @field:JvmSynthetic
    internal var due: Long = Long.MAX_VALUE

    @PublishedApi
    @JvmField
    internal val DUE: VarHandle = MethodHandles.lookup().findStaticVarHandle(Profiler::class.java, "due", Long::class.javaPrimitiveType)

    @PublishedApi
    internal inline fun dueOpaque(): Long = DUE.getOpaque() as Long

    /**
     * Slots retired while a session runs, for the sampler to read the last lines of their logs: a thread
     * that ends right after letting a context go must not take that line with it.
     */
    internal val retiredLogs = java.util.concurrent.ConcurrentLinkedQueue<OpSlot>()

    /**
     * The list and log of the threads the sampler does not read: a thread past [MAX_SLOTS] writes its lines
     * and lists its contexts here, and a thread that ends leaves here what still waits on its list. The
     * sampler reads it as one more slot. Written under its lock, by any thread; no thread runs on it.
     */
    internal val stray = OpSlot(-1)

    /** This session's number if it counts allocated bytes, else 0. Read at every coarse boundary. */
    @Volatile
    @JvmField @field:JvmSynthetic
    internal var allocationSession = 0

    /** What this session read about the JVM at [start]. */
    private var setup = Setup.NONE

    /** What the user said about this session, in the order they said it. */
    private val sessionTags = LinkedHashMap<String, String>()

    private var sessions = 0

    /** One coarse execution's bytes on this JVM, measured at [start], 0 without `Allocated`. See [OpSlot.recordSpan]. */
    @JvmField @field:JvmSynthetic
    internal var executionBytes = 0L

    private var allocationsMissing = false

    /** Whether this JVM can report allocated bytes. A field, so that a test can be a JVM that cannot. */
    @JvmField @field:JvmSynthetic
    internal var allocationsAvailable = AllocationClock.available

    /** When the session started: an execution opened before it was made outside `Allocated`. */
    @JvmField @field:JvmSynthetic
    internal var startedAt: Long = 0

    /** The CPU clock over the session. See [ClockTrace]. */
    private var clock: ClockProbe? = null

    /** The body over the session. See [BodyProbe]. */
    private var bodyProbe: BodyProbe? = null

    /** The JVM's collection-pause count when the current session began, or -1. See [GcPauseClock]. */
    private var gcAtStart: Long = -1

    /**
     * The fine op named [name], registered on the first call and the same handle on every call after.
     * Idempotent, so it is safe to call from a static initialiser, a lazy holder, or once per call site.
     *
     * Do this at startup, not on the hot path - it takes a map lookup, which is many times the cost
     * of the hook it feeds. Up to 256 fine ops, families' members included; past that it throws
     * [IllegalStateException].
     */
    @JvmStatic
    @JvmName("registerFine")
    fun registerFine(name: String): FineOp = FineOp(registerFineId(name))

    /**
     * A family of [arity] fine operations under one name, indexed on the hot path: `level[depth]`.
     *
     * The ids are consecutive, reserved here in one step, and the rows in the report are
     * `name[0]` to `name[arity - 1]`. The index is a small number known at registration - a depth,
     * a type, a size bucket - and not a value: the family comes out of the same 256 fine ops as
     * everything else. Idempotent for the same name and arity; the same name with a
     * different arity is an error, since the ids were already handed out.
     */
    @JvmStatic
    fun registerFine(name: String, arity: Int): FineOps =
        FineOps(reserve(name, arity, ids, arities, nextId, names, MAX_OPERATIONS, "operations"), arity)

    /**
     * A family of fine operations indexed by an enum: `byKind[kind]`, rows `name[COMPILE]` and so
     * on. As the integer family, with the enum's constants as the index and their names in the
     * report; the hot path is `base + ordinal`, and an index of the wrong type does not compile.
     */
    @JvmSynthetic
    inline fun <reified E : Enum<E>> registerFine(name: String): FineEnumOps<E> =
        FineEnumOps(registerFineFamily(name, enumValues<E>().map { it.name }))

    /** The enum family for Java, which has no reified type parameters: `registerFine("byKind", Kind.class)`. */
    @JvmStatic
    fun <E : Enum<E>> registerFine(name: String, type: Class<E>): FineEnumOps<E> =
        FineEnumOps(registerFineFamily(name, type.enumConstants.map { it.name }))

    @PublishedApi
    internal fun registerFineFamily(name: String, labels: List<String>): Int =
        reserve(name, labels.size, ids, arities, nextId, names, MAX_OPERATIONS, "operations", labels)

    /** The raw id, for the internals that index arrays by it. See [registerFine]. */
    internal fun registerFineId(name: String): Int = reserve(name, 1, ids, arities, nextId, names, MAX_OPERATIONS, "operations")

    /** Arity per registered name, so a second registration can be checked against the first. */
    private val arities = ConcurrentHashMap<String, Int>()
    private val coarseArities = ConcurrentHashMap<String, Int>()

    /**
     * [arity] consecutive ids for [name], once. A single operation is a family of one, and keeps
     * its bare name; a family's members are named `name[i]`, or `name[label]` given [labels].
     */
    private fun reserve(
        name: String, arity: Int, ids: ConcurrentHashMap<String, Int>, arities: ConcurrentHashMap<String, Int>,
        next: AtomicInteger, names: Array<String?>, max: Int, what: String, labels: List<String>? = null,
    ): Int {
        Logo.once()
        require(arity > 0) { "a family needs at least one member, not $arity" }
        val base = ids.computeIfAbsent(name) {
            val b = next.getAndAdd(arity)
            check(b + arity <= max) { "more than $max distinct $what registered" }
            if (arity == 1 && labels == null) names[b] = name
            else for (i in 0 until arity) names[b + i] = "$name[${labels?.get(i) ?: i}]"
            arities[name] = arity
            b
        }
        val registered = arities[name]
        check(registered == arity) {
            "$name was registered with arity $registered and is asked for again with arity $arity"
        }
        return base
    }

    internal fun nameOf(id: Int): String = if (id in 0 until MAX_OPERATIONS) names[id] ?: "op#$id" else "op#$id"

    /** What [op] was registered as. */
    internal fun nameOf(op: FineOp): String = nameOf(op.id)

    /** What [op] was registered as. */
    internal fun nameOf(op: CoarseOp): String = coarseNameOf(op.id)

    /**
     * How many operations have been registered, never more than there is room for.
     *
     * Clamped because [registerFine] increments before it checks, so the 257th registration leaves
     * the counter at 257 on its way out through an exception. That exception is an
     * `IllegalStateException` with a clear message, so catching it is a reasonable thing for a
     * caller to do — and without the clamp the *next* `stop()` would walk `0 until 257` across
     * arrays of 256 and die with an index error a long way from the cause.
     */
    internal fun registeredCount(): Int = min(nextId.get(), MAX_OPERATIONS)

    private val coarseNames = arrayOfNulls<String>(MAX_COARSE_TYPES)
    private val coarseIds = ConcurrentHashMap<String, Int>()
    private val nextCoarseId = AtomicInteger(0)

    /**
     * The coarse op named [name], in an id space of its own: registered on the first call, the same handle
     * after. Up to 64 coarse ops, families' members included; past that it throws [IllegalStateException].
     *
     * Separate from [registerFine] rather than sharing one space, because the same name can legitimately
     * carry both labels: the fine one measures the operation's own time, the coarse one its
     * duration and everything nested under it, and comparing the two is a cross-check worth having.
     */
    @JvmStatic
    @JvmName("registerCoarse")
    fun registerCoarse(name: String): CoarseOp = CoarseOp(registerCoarseId(name))

    /** A family of coarse operations, indexed on the hot path. The coarse twin of [registerFine] with an arity. */
    @JvmStatic
    fun registerCoarse(name: String, arity: Int): CoarseOps = CoarseOps(
        reserve(name, arity, coarseIds, coarseArities, nextCoarseId, coarseNames, MAX_COARSE_TYPES, "coarse operations"),
        arity,
    )

    /** A family of coarse operations indexed by an enum. The coarse twin of the enum [registerFine]. */
    @JvmSynthetic
    inline fun <reified E : Enum<E>> registerCoarse(name: String): CoarseEnumOps<E> =
        CoarseEnumOps(registerCoarseFamily(name, enumValues<E>().map { it.name }))

    /** The enum family for Java. The coarse twin of the `Class` [registerFine]. */
    @JvmStatic
    fun <E : Enum<E>> registerCoarse(name: String, type: Class<E>): CoarseEnumOps<E> =
        CoarseEnumOps(registerCoarseFamily(name, type.enumConstants.map { it.name }))

    @PublishedApi
    internal fun registerCoarseFamily(name: String, labels: List<String>): Int =
        reserve(name, labels.size, coarseIds, coarseArities, nextCoarseId, coarseNames, MAX_COARSE_TYPES, "coarse operations", labels)

    /** The raw id, for the internals that index arrays by it. See [registerCoarse]. */
    internal fun registerCoarseId(name: String): Int =
        reserve(name, 1, coarseIds, coarseArities, nextCoarseId, coarseNames, MAX_COARSE_TYPES, "coarse operations")

    internal fun coarseNameOf(type: Int): String =
        if (type in 0 until MAX_COARSE_TYPES) coarseNames[type] ?: "coarse#$type" else "coarse#$type"

    /** How many coarse types have been registered. Clamped for the reason [registeredCount] is. */
    internal fun coarseCount(): Int = min(nextCoarseId.get(), MAX_COARSE_TYPES)

    /**
     * Span statistics from threads that have already exited, so a pool that recycles does not lose
     * the executions its retired threads measured.
     */
    private var retiredCoarse = CoarsePath(CoarsePath.ROOT, null, null)

    /**
     * Threads that ran an execution of each coarse type and have since exited: see [coarseThreadsOf].
     *
     * The coarse half of [threadsOf], and session-scoped for free: [resetCoarse] clears it at the
     * start of every session, where the fine side has to snapshot and subtract because its counters
     * are cumulative.
     */
    private val retiredCoarseThreads = IntArray(MAX_COARSE_TYPES)

    /**
     * Folds a departing thread's slot into the retired totals: its calls, the threads that made them,
     * its batch excess and its coarse tree. The one way a slot is retired, by [release] and
     * [reclaimDeadSlots] alike; both take the slot out of the walk before and hand its index back after.
     */
    private fun retireSlot(s: OpSlot) {
        synchronized(retiredCounts) {
            for (id in 0 until MAX_OPERATIONS) {
                val n = s.countOf(id)
                if (n > 0) {
                    retiredCounts[id] += n
                    retiredThreads[id]++
                }
                retiredBatchExcess[id] += s.batchExcess[id]
            }
        }
        retire(s)
        synchronized(stray) { s.handOver(stray) }
        if (logging) retiredLogs.add(s)
    }

    /** Folds one departing thread's tree into [retiredCoarse], and the thread into [retiredCoarseThreads]. */
    private fun retire(s: OpSlot) {
        synchronized(retiredLock) {
            val ran = typesRan(s)
            for (t in 0 until MAX_COARSE_TYPES) if (ran and (1L shl t) != 0L) retiredCoarseThreads[t]++
            s.coarseSeen = ran
            s.coarseRetired = true
            s.coarseRoot?.let { retiredCoarse.mergeFrom(it) }
        }
    }

    /**
     * The sampler saw the thread of [s] do own work of coarse type [t]: the thread ran it, whichever thread
     * closes the execution. Takes the lock at the first sight of a type on a thread only. A thread that retired
     * since the sampler reached it is counted here, once.
     */
    internal fun seenInCoarse(s: OpSlot, t: Int) {
        val bit = 1L shl t
        if (s.coarseSeen and bit != 0L) return
        synchronized(retiredLock) {
            if (s.coarseSeen and bit != 0L) return
            s.coarseSeen = s.coarseSeen or bit
            if (s.coarseRetired) retiredCoarseThreads[t]++
        }
    }

    private val retiredLock = Any()

    /** The coarse types the thread of [s] ran, a bit each: it closed an execution, or was seen in one. */
    private fun typesRan(s: OpSlot): Long = s.coarseSeen or (s.coarseRoot?.let { typesClosed(it) } ?: 0L)

    /** Every type with a completed execution anywhere under [node], a bit each. */
    private fun typesClosed(node: CoarsePath): Long {
        var types = if (node.type >= 0 && node.count > 0) 1L shl node.type else 0L
        for (c in node.below()) types = types or typesClosed(c)
        return types
    }

    /**
     * Every thread's tree and the retired one, merged by path. Taken once, when the report is.
     * Allocates and walks every slot, which is why it is not something the sampler does per tick.
     */
    internal fun coarseTree(): CoarsePath {
        val out = CoarsePath(CoarsePath.ROOT, null, null)
        synchronized(retiredLock) { out.mergeFrom(retiredCoarse) }
        forEachSlot { s -> s.coarseRoot?.let { out.mergeFrom(it) } }
        return out
    }

    /**
     * Every completed coarse execution this session knows about, live threads and retired ones.
     *
     * Taken once, when the report is. Allocates and walks every slot, which is why it is not
     * something the sampler does per tick.
     */
    internal fun coarseTotals(): Array<CoarseAgg?> = coarseTotals(coarseTree())

    /** The per-type totals of a merged tree: every node of a type, summed. */
    internal fun coarseTotals(tree: CoarsePath): Array<CoarseAgg?> {
        val out = arrayOfNulls<CoarseAgg>(MAX_COARSE_TYPES)
        fun walk(node: CoarsePath) {
            if (node.type >= 0 && node.count > 0) {
                val into = out[node.type] ?: CoarseAgg(node.type).also { out[node.type] = it }
                into.mergeFrom(node)
            }
            for (c in node.below()) walk(c)
        }
        walk(tree)
        return out
    }

    /**
     * Clears every thread's span statistics, so a report describes one session.
     *
     * The fine counters solve this by snapshotting at the start and subtracting — see
     * `Sampler.callsAtStart` — which a minimum and a histogram cannot be made to do. Resetting is
     * the honest alternative, and it costs the same thing everywhere else here costs: an execution
     * that began before [start] and ends inside the session is counted in full. Two instructions
     * wide, in the direction of reporting a span that is real but started slightly early.
     *
     * **Spans recorded with no session running are discarded when the next session starts.** Called
     * from the sampling thread immediately before its first tick, beside the snapshot of the call
     * counters and for the identical reason: *no execution is counted whose samples could not have
     * been taken.* With the reset anywhere else, a warm-up that runs on its own threads before the
     * session would be counted into every coarse figure.
     */
    internal fun resetCoarse() {
        synchronized(retiredLock) {
            retiredCoarse = CoarsePath(CoarsePath.ROOT, null, null)
            for (t in 0 until MAX_COARSE_TYPES) retiredCoarseThreads[t] = 0
        }
        forEachSlot { s ->
            s.coarseRoot?.reset()
            s.coarseSeen = 0L
        }
    }

    /**
     * Distinct threads that ran an execution of coarse type [t]: live ones plus those that exited.
     *
     * The `Pool` column for a coarse row: every thread that closed an execution, and every one the sampler saw
     * do its own work. Exact for an op that stays on its thread. An execution in a strand can move: a thread that
     * had it only between two ticks, and did not close it, is not counted, so there this is a lower bound - never
     * below `Peak threads`, which counts threads the sampler saw.
     */
    internal fun coarseThreadsOf(t: Int): Int =
        synchronized(retiredLock) { retiredCoarseThreads[t] }.let { retired ->
            var live = 0
            forEachSlot { s -> if (typesRan(s) and (1L shl t) != 0L) live++ }
            retired + live
        }

    /**
     * Strands with a coarse execution open right now, which at the end of a session is a leak: each thread inside
     * one, and each strand waiting on no thread with one of its own open - an `exit` missed on a strand moved by
     * hand. Each counted once, by its innermost.
     */
    internal fun openExecutions(): Int {
        var n = 0
        forEachSlot { if (it.executionOpaque() != null) n++ }
        forEachWaiting { n++ }
        return n
    }

    /** [openExecutions] by coarse label, each with how many strands are inside one. */
    internal fun openExecutionsByName(): Map<String, Int> {
        val byName = java.util.TreeMap<String, Int>()
        forEachSlot { s -> s.executionOpaque()?.let { byName.merge(coarseNameOf(it.type), 1, Int::plus) } }
        forEachWaiting { byName.merge(coarseNameOf(it.type), 1, Int::plus) }
        return byName
    }

    /**
     * Runs [action] over the innermost execution of each strand waiting on no thread with an execution of its own
     * open: found on the lists the threads keep of the contexts they took off (see [OpSlot.park]), and
     * [stray]'s, each where it is listed now, so each once.
     */
    private inline fun forEachWaiting(action: (Execution) -> Unit) {
        val ceiling = slotCeiling()
        for (i in 0..ceiling) {
            val s = (if (i == ceiling) stray else slotAt(i)) ?: continue
            @Suppress("UNCHECKED_CAST")
            val a = OpSlot.PARKED.getAcquire(s) as Array<Strand?>
            val n = minOf(OpSlot.PARKED_COUNT.getAcquire(s) as Int, a.size)
            for (k in 0 until n) {
                val c = a[k] ?: continue
                if (Strand.PARKED_ON.getOpaque(c) !== s || Strand.ON.getOpaque(c) != null) continue
                val x = Strand.INNERMOST.getOpaque(c) as Execution? ?: continue
                if (x !== c.bottom && !x.isClosed()) action(x)
            }
        }
    }

    /** The calling thread's slot, registering it on first call. */
    @PublishedApi
    internal fun slot(): OpSlot = local.get()

    // Java's forms of the op API. Java reaches everything through this object; Kotlin calls the top-level
    // functions, the primitives in Primitives.kt and the forms derivable from them in Derivable.kt. Each says
    // which. A default argument is Java's overload.

    /**
     * Primitive, Java's form: `enterFine(op, times)`, a fine op entered on this thread until its [exitFine], for a
     * start and an end in two places of the code, such as a host's callbacks. Not for normal use: where the op
     * is one block, use `try (var f = Profiler.fine(op))`, which costs less.
     */
    @JvmStatic
    @JvmName("enterFine")
    @JvmOverloads
    fun enterFine(op: FineOp, times: Int = 1) = com.ticksnick.enterFine(op, times)

    /** Primitive, Java's form: `exitFine(op)`, leaving the fine op [op] that [enterFine] entered on this thread. */
    @JvmStatic
    @JvmName("exitFine")
    fun exitFine(op: FineOp) = com.ticksnick.exitFine(op)

    /** Primitive, Java's form: the coarse `enter(op)`, a coarse op entered until its [exit]. */
    @JvmStatic
    @JvmName("enterCoarse")
    fun enter(op: CoarseOp) = com.ticksnick.enter(op)

    /** Primitive, Java's form: the coarse `exit(op, key)`, keeping [key] if slow; null keeps none. */
    @JvmStatic
    @JvmName("exitCoarse")
    @JvmOverloads
    fun exit(op: CoarseOp, key: Any? = null) = com.ticksnick.exit(op, key)

    /** Primitive, Java's form: `currentExecution()`, the execution this thread is inside. */
    @JvmStatic
    fun currentExecution(): Execution? = com.ticksnick.currentExecution()

    /** Primitive, Java's form: `currentStrand()`, the strand mounted on this thread, or null. */
    @JvmStatic
    fun currentStrand(): Strand? = com.ticksnick.currentStrand()

    /**
     * Primitive, Java's form: `strand(parent)`, a strand made under [parent], or under nothing; by default under
     * the execution this thread is inside now.
     */
    @JvmStatic
    @JvmOverloads
    fun strand(parent: Execution? = currentExecution()): Strand = com.ticksnick.strand(parent)

    /** One coarse scope per operation, made once, so opening one allocates nothing. */
    private val coarseScopes = Array(MAX_COARSE_TYPES) { CoarseScope(it) }

    /**
     * Derivable, Java's form: `try (var f = Profiler.fine(PARSE)) { parse(line); }` records what `enterFine(PARSE)`,
     * then `exitFine(PARSE)` in a `finally`, record; `Profiler.fine(PARSE, n)` is a block of [times] units of the op.
     * Kotlin's is `op(PARSE) { }`, `op(PARSE, times = n) { }`.
     *
     * Open it in a `try`. Like Kotlin's block, the scope keeps what the thread was inside before, and its `close()`
     * puts that back: no stack, and no second look-up of the thread. A scope is made for each call, and the JIT
     * removes it where the `try` is compiled, so a hot block allocates nothing. `close()` checks the op is the one
     * open and fails the run if not; closed on another thread it is ignored and counted, as `exitFine` there is,
     * and the run fails at `stop()` if the op is still open then. A scope never closed is not found.
     */
    @JvmStatic
    @JvmName("fine")
    @JvmOverloads
    fun fine(op: FineOp, times: Int = 1): FineScope {
        val s = slot()
        val id = op.id
        val prev = s.getOpaque()
        s.setOpaque(id)
        // After the label, as in `op(op) { }`: the increment is billed to the op, not to the caller.
        if (times == 1) s.count(id) else s.count(id, times)
        return FineScope(s, id, prev)
    }

    /**
     * Derivable, Java's form: `try (var c = Profiler.coarse(QUERY)) { query(); }` is `enterCoarse(QUERY)`, then
     * `exitCoarse(QUERY)` in a `finally`. Kotlin's is `op(QUERY) { }`.
     */
    @JvmStatic
    @JvmName("coarse")
    fun coarse(op: CoarseOp): CoarseScope {
        val scope = coarseScopes[op.id]
        enter(op)
        return scope
    }

    /**
     * Fails the run: a label closed wrong, or left open, so time went to the wrong label. Counted with
     * the imbalances. Stopping the session rather than the program: this is somebody else's process.
     */
    private fun fail(message: String) {
        imbalances.incrementAndGet()
        sampler?.fail(message)
    }

    /**
     * Exits that found nothing open in their context, per op, for the life of the process: each
     * harmless alone, an op entered in one thread and exited in another when the op is still open at
     * `stop()`. See [strayFailure].
     */
    internal val strayFine = java.util.concurrent.atomic.AtomicIntegerArray(MAX_OPERATIONS)
    private val strayCoarse = java.util.concurrent.atomic.AtomicIntegerArray(MAX_COARSE_TYPES)

    /** [strayFine] and [strayCoarse] when the session began, so a session sees its own. */
    private val strayFineAtStart = IntArray(MAX_OPERATIONS)
    private val strayCoarseAtStart = IntArray(MAX_COARSE_TYPES)

    internal fun stray(counts: java.util.concurrent.atomic.AtomicIntegerArray, id: Int) {
        if (id in 0 until counts.length()) counts.incrementAndGet(id)
    }

    /** How a failure names the calling thread. */
    private fun thisThread(): String = describeThread(Thread.currentThread())

    /**
     * `exitFine(id)` off its common path: nothing open, which is ignored and counted; [current] not `id`; or
     * `id` open but not by the last `enterFine` - by an `op` block or Java's scope. The last two fail the run,
     * and still unwind what the last `enterFine` opened, so one mistake does not cascade.
     */
    internal fun fineExitRare(s: OpSlot, id: Int, current: Int) {
        if (current < 0) {
            stray(strayFine, id)
            return
        }
        if (current != id) fineClosedWrong(s, id, current)
        else fail(crossedMessage(nameOf(id), nameOf(id), fine = true))
        s.setOpaque(if (s.depth > 0) s.prevAt(--s.depth) else NO_OP)
    }

    /**
     * A fine scope closed on its own thread with [current] open, not its op [id]: a fine op opened after it still
     * open, by `enterFine` with its `exitFine` missed, or by another scope or an `op` block closed out of order.
     * Nothing open is ignored and counted, as by `exitFine`: something closed the op already.
     */
    internal fun fineScopeClosedWrong(s: OpSlot, id: Int, current: Int) {
        if (current < 0) {
            stray(strayFine, id)
            return
        }
        val closed = nameOf(id)
        val inner = nameOf(current)
        fail(
            if (s.depth > 0 && s.enteredAt(s.depth - 1) == current) missedExitMessage(closed, inner, "exitFine")
            else scopeCrossedMessage(closed, inner)
        )
    }

    /**
     * A fine `exitFine(id)` that found [current] open, not `id`: `id` entered below it and an `exitFine` of
     * [current] missed, `id` closed inside [current]'s block, or `id` not open on this thread at all.
     */
    internal fun fineClosedWrong(s: OpSlot, id: Int, current: Int) {
        var i = s.depth - 1
        while (i >= 0 && s.enteredAt(i) != id) i--
        val closed = nameOf(id)
        val inner = nameOf(current)
        fail(
            when {
                i < 0 -> notOpenMessage(closed, thisThread(), inner)
                s.enteredAt(s.depth - 1) == current -> missedExitMessage(closed, inner, "exitFine")
                else -> crossedMessage(closed, inner)
            }
        )
    }

    /**
     * A coarse `exit(id)` that could not close the innermost execution of [c]: this thread's context, or a
     * strand an `s.close` on [s]'s thread closes in. Either nothing of the context's own is open, which is
     * ignored and counted, or it fails the run, by cause: `id` open lower in the context, with an `exit`
     * missed above it or an `op` block around the `exit`; `id` only borrowed by the context; `id` not open in
     * it at all. [byClose] is true for an `s.close` on a thread that does not have [c] mounted: there an op
     * opened above `id` and still open is more likely a step that ran at the same time as `id` than a missed close.
     */
    internal fun exitClosedWrong(s: OpSlot, id: Int, c: Strand = s.context, byClose: Boolean = false) {
        if (id !in 0 until MAX_COARSE_TYPES) return
        val top = Strand.INNERMOST.getOpaque(c) as Execution?
        val closed = coarseNameOf(id)
        if (top == null || top === c.bottom) {
            val borrowed = borrowedOf(c, id)
            if (borrowed != null) fail(borrowedMessage(closed, describeOpener(borrowed), c.describe()))
            else stray(strayCoarse, id)
            return
        }
        val found = openIn(top, c.bottom) { it.type == id }
        if (found == null) {
            val borrowed = borrowedOf(c, id)
            fail(
                if (borrowed != null) borrowedMessage(closed, describeOpener(borrowed), c.describe())
                else notOpenMessage(closed, c.describe(), coarseNameOf(top.type))
            )
            return
        }
        if (found === top) {
            // Opened by an `op` block, which only that block closes.
            fail(crossedMessage(closed, closed))
            return
        }
        val byOp = openIn(top, found) { !it.byEnter }
        if (byOp != null) {
            fail(crossedMessage(closed, coarseNameOf(byOp.type)))
            return
        }
        fail(
            if (byClose) overlapMessage(closed, coarseNameOf(top.type), c.describe())
            else missedExitMessage(closed, coarseNameOf(top.type))
        )
        // Closed with what was left open above it, so the labels after it are not billed to them.
        if (c === s.context) s.unwindTo(found.parent) else s.unwindStrand(c, top, found.parent)
    }

    /**
     * An `op` block's execution [e] that was not the last one open in its context where the block
     * ended, [s]: something opened after it still open on top, or the block ending in another context -
     * on another thread, or under a context a `mount()` inside it left on.
     */
    @PublishedApi
    internal fun opClosedWrong(s: OpSlot, e: Execution, moved: Boolean) {
        val c = s.context
        val closed = coarseNameOf(e.type)
        val top = s.executionOpaque()
        if (e.context === c && top != null && openIn(top, c.bottom) { it === e } != null) {
            val byOp = openIn(top, e) { !it.byEnter }
            fail(
                if (byOp != null) suspendedMessage(closed, coarseNameOf(byOp.type))
                else missedExitMessage(closed, coarseNameOf(top.type))
            )
            s.unwindTo(e.parent)
            return
        }
        val opened = describeOpener(e)
        fail(
            when {
                moved -> movedMessage(closed, opened, c.describe())
                e.context !== c -> mountLeftMessage(closed, opened, c.describe())
                else -> notOpenMessage(closed, c.describe(), if (top == null) "nothing" else coarseNameOf(top.type))
            }
        )
    }

    /** The first execution from [top] down to [bottom], exclusive, that [match] accepts, or null. */
    private inline fun openIn(top: Execution?, bottom: Execution?, match: (Execution) -> Boolean): Execution? {
        var e = top
        var n = 0
        while (e != null && e !== bottom && n++ < MAX_UNWIND) {
            if (match(e)) return e
            e = e.parent
        }
        return null
    }

    /** The execution of type [id] that [c] borrowed, its bottom or below it, or null. */
    private fun borrowedOf(c: Strand, id: Int): Execution? = openIn(c.bottom, null) { it.type == id }

    /** The strand that opened [e], as a failure names it. */
    private fun describeOpener(e: Execution): String = e.context?.describe() ?: "another thread"

    /**
     * The label to name for what is still open from [top] down to [bottom], exclusive, or null if
     * nothing is: the innermost one `enter` opened, else the innermost.
     */
    internal fun leftOpen(top: Execution?, bottom: Execution?): String? {
        if (top == null || top === bottom) return null
        val entered = openIn(top, bottom) { it.byEnter } ?: top
        return coarseNameOf(entered.type)
    }

    /** Fails the run for [label] still open at [place], where its context ended. */
    internal fun failLeftOpen(label: String, place: String, exit: String = "exit") = fail(leftOpenMessage(label, place, exit))

    /**
     * Fails the run for a fine op left open across a switch of strands on its thread: [label] still open
     * when [context] [suspended], or when [context] came onto the thread.
     */
    internal fun failFineSwitch(label: String, context: String) = fail(fineCameOnMessage(label, context))

    /**
     * Fails the run for an op of [type] opened ([opened]) or closed in [c] on [slot]'s thread, which had [c] mounted,
     * while another thread has taken [c] since and still has it: one strand working on two threads at once.
     */
    internal fun failRunsElsewhere(c: Strand, type: Int, slot: OpSlot, opened: Boolean) {
        if (type !in 0 until MAX_COARSE_TYPES) return
        val other = c.on
        fail(runsElsewhereMessage(coarseNameOf(type), opened, c.describe(), slot.own.describe(), other?.own?.describe() ?: "another thread"))
    }

    /** Fails the run for [c] put on [slot]'s thread while it is on a thread already. */
    internal fun failInUse(c: Strand, slot: OpSlot) {
        val other = c.on
        fail(inUseMessage(c.describe(), slot.own.describe(), other?.own?.describe() ?: "another thread"))
    }

    /** Fails the run for a block that put [c] on [slot]'s thread and ended on another. */
    internal fun failMoved(c: Strand, slot: OpSlot) =
        fail(blockMovedMessage(slot.own.describe(), thisThread()))

    /** Fails the run for a block whose context [c] ended with [stillOn] on its thread. */
    internal fun failMountLeftOn(c: Strand, stillOn: Strand) =
        fail(blockMountLeftMessage(stillOn.describe()))


    /** How many hand-placed labels this thread has entered and not left. */
    internal fun depth(): Int = local.get().depth

    /**
     * Checks that this thread has closed every op it opened with `enter` in the strand on it now, and returns
     * whether it had. An `op { }` block around the call is open by design and is not a leak.
     *
     * Call it wherever the thread should be quiescent - between requests, between iterations, at the end of
     * a task - and a leak surfaces there instead of quietly contaminating everything that follows. A leak
     * fails the run, and is never thrown; it is closed here, so one leak is one failure rather than every
     * later check failing too. With no session running a leak fails no run; it is still closed, and the call
     * returns false.
     */
    @JvmStatic
    fun expectBalanced(): Boolean {
        val s = local.get()
        val c = s.context
        val top = s.executionOpaque()
        // Only what `enter` opened in this thread's strand: a lexical `op` around this call, or the
        // execution a strand on it was made under, is open by design and cannot leak. Named by what was
        // entered, innermost first, not by the label the thread is in now.
        val entered = openIn(top, c.bottom) { it.byEnter }
        val base = if (s.frameCount == 0) 0 else s.frames[s.frameCount - 1]!!.savedDepth
        val leaked = when {
            // The coarse half is named first when both leaked, because a coarse execution left open
            // collects a whole request's worth of samples rather than one label's.
            entered != null -> coarseNameOf(entered.type)
            s.depth > base -> nameOf(s.enteredAt(s.depth - 1))
            else -> return true
        }
        val exit = if (entered != null) "exit" else "exitFine"
        // What `enter` opened on top, down to the first an `op` block opened, which its block closes.
        var e = top
        while (e != null && e !== c.bottom && e.byEnter) {
            e.markClosed()
            e = e.parent
        }
        if (e !== top) {
            s.flushCounts(top)
            s.setExecutionOpaque(e)
        }
        if (s.depth > base) {
            s.setOpaque(s.prevAt(base))
            s.depth = base
        }
        // Fatal. Resetting the slot stops the leak spreading, but it cannot give back the samples
        // already billed to the wrong operation - so continuing means reporting a share that was
        // manufactured by a bug.
        failLeftOpen(leaked, "`expectBalanced()` on ${thisThread()}", exit)
        return false
    }

    /**
     * The failure for an op exited where it was not open and still open somewhere at the end of the
     * session: entered in one thread and exited in another, so the first thread's later work went to
     * it. Null when there is none.
     */
    private fun strayFailure(): String? {
        for (id in 0 until registeredCount()) {
            val n = strayFine.get(id) - strayFineAtStart[id]
            if (n <= 0) continue
            val where = fineOpenIn(id) ?: continue
            return strayExitMessage(nameOf(id), n.toLong(), where, fine = true)
        }
        for (t in 0 until coarseCount()) {
            val n = strayCoarse.get(t) - strayCoarseAtStart[t]
            if (n <= 0) continue
            val where = coarseOpenIn(t) ?: continue
            return strayExitMessage(coarseNameOf(t), n.toLong(), where, fine = false)
        }
        return null
    }

    /** A thread with fine op [id] open, as a failure names it, or null. */
    private fun fineOpenIn(id: Int): String? {
        var found: String? = null
        forEachSlot { s ->
            if (found == null && (s.getOpaque() == id || (0 until minOf(s.depth, s.fineStack.size)).any { s.enteredAt(it) == id })) {
                found = s.own.describe()
            }
        }
        return found
    }

    /** A strand with an execution of coarse type [t] open, as a failure names it, or null. */
    private fun coarseOpenIn(t: Int): String? {
        var found: String? = null
        forEachSlot { s ->
            if (found == null) openIn(s.executionOpaque(), null) { it.type == t && !it.isClosed() }?.let { found = describeOpener(it) }
        }
        return found
    }

    /**
     * Labels left open at a point the caller said should be quiescent. See [expectBalanced].
     *
     * For the life of the process, because [expectBalanced] is a check a caller may make with no
     * session running at all. What a [Run] carries is this minus [imbalancesAtStart], for the
     * same reason `Sampler.callsAtStart` exists: every number in a report is about one session.
     */
    private val imbalances = AtomicInteger(0)

    /**
     * [imbalances] as it stood when the current session began.
     *
     * Without it a second session in the same process reports the first one's leaks as well as its
     * own, and prints *"N labels were still open at a point the caller said should be quiescent"*
     * about a session in which nothing leaked — which is exactly the failure the message warns
     * about, arriving through the warning itself. An A/B comparison that starts and stops a session
     * per arm in one JVM hits this on every round after the first.
     */
    private var imbalancesAtStart = 0

    /**
     * Coarse labels opened at the top of a kotlinx pool thread with only the thread's own context on it,
     * for the life of the process: each in a coroutine TickSnick does not follow. See [Run.unfollowedRoots].
     */
    private val unfollowedRoots = java.util.concurrent.atomic.AtomicLong()

    /** [unfollowedRoots] as it stood when the current session began. */
    private var unfollowedAtStart = 0L

    /** The coarse type of the first of them this session, or -1; and whether there were others. */
    @Volatile
    private var unfollowedFirst = -1

    @Volatile
    private var unfollowedOthers = false

    /** Counts a coarse label of [type] opened at the top of a kotlinx pool thread, in a coroutine not followed. */
    @PublishedApi
    internal fun noteUnfollowedRoot(type: Int) {
        unfollowedRoots.incrementAndGet()
        val first = unfollowedFirst
        if (first < 0) unfollowedFirst = type
        else if (first != type) unfollowedOthers = true
    }

    /** [untrackedSlots] as it stood when the current session began. See [Run.untrackedSlots]. */
    private var untrackedAtStart = 0

    /** [reclaimedSlots] as it stood when the current session began. */
    private var reclaimedAtStart = 0

    /** Threads still inside a hand-placed label right now, which at the end of a session is a leak. */
    internal fun openSpans(): Int {
        var n = 0
        forEachSlot { if (it.depth > 0) n++ }
        return n
    }

    /** The labels [openSpans] counts, by name. */
    internal fun openSpanNames(): List<String> {
        val names = java.util.TreeSet<String>()
        forEachSlot { s -> for (i in 0 until minOf(s.depth, s.fineStack.size)) names += nameOf(s.enteredAt(i)) }
        return names.toList()
    }

    /**
     * Takes the calling thread out of the sampler's walk, keeping what it counted. Call it as a thread ends;
     * it is optional: a running session reclaims a thread that has ended within about a second.
     */
    // Its call counts are folded into the retired totals *after* the slot leaves the walk list, not
    // before: [callsOf] sums the retired totals and the live slots, so a reader landing between the two
    // would count this thread's calls twice, inflating calls and deflating the implied duration, which
    // can push a good label under its floor. The other order loses the counts for one read, which only
    // makes an op look longer, and cannot manufacture an accusation.
    @JvmStatic
    fun release() {
        val s = local.get()
        if (s.index >= 0) slotByIndex.set(s.index, null)
        retireSlot(s)
        // Removed from the walk list first, so the sampler cannot be reading this slot at the
        // moment its index is handed to somebody else.
        if (s.index >= 0) freeIndexes.add(s.index)
        local.remove()
    }

    /** Threads that died without calling [release] and had to be reclaimed. See [reclaimDeadSlots]. */
    private val reclaimed = AtomicInteger(0)

    internal fun reclaimedSlots(): Int = reclaimed.get()

    /**
     * Reclaims the slots of threads that exited without calling [release].
     *
     * `release()` is the precise way and the documented one, but it is the kind of thing a user
     * forgets exactly once and then cannot see: without this, the slot would stay in the walk and
     * hold its index forever.
     *
     * A thread that is no longer alive is gone - no handshake, no thread scan, and it cannot come
     * back - and a cleared weak reference is one already collected. Reclaiming is then
     * the same three steps as [release] in the same order: leave the walk first, fold the counts
     * second, hand the index back last, so a concurrent [callsOf] undercounts for two instructions
     * rather than double-counting.
     *
     * Called once a second from the sampler, never per tick — this walks the whole ceiling and
     * touches a weak reference per slot, which is not something to spend on a 1 ms budget.
     *
     * The sampler skips a thread that has exited, so a dead slot is never counted as an idle thread
     * in the second before it is reclaimed, and nothing is reported. The count is kept only for the
     * duty cycle's explanation of a run with no CPU window. `release()` is the prompt way, not the
     * required one.
     */
    internal fun reclaimDeadSlots() {
        for (i in 0 until slotCeiling()) {
            val s = slotByIndex.get(i) ?: continue
            // Exited is enough: a thread that is not alive cannot write to its slot again, and Java
            // makes everything it wrote visible to whoever sees isAlive() return false.
            val owner = s.thread.get()
            if (owner != null && owner.isAlive) continue
            if (!slotByIndex.compareAndSet(i, s, null)) continue
            retireSlot(s)
            freeIndexes.add(i)
            reclaimed.incrementAndGet()
        }
    }

    /** Slots that arrived after the ceiling and are therefore not sampled. */
    internal fun untrackedSlots(): Int = (nextIndex.get() - MAX_SLOTS).coerceAtLeast(0)

    /**
     * The live slots, as a snapshot. Allocates, so it is for callers outside the tick loop — the
     * sampler and the duty walk use [forEachSlot], which does not.
     */
    internal fun slots(): List<OpSlot> = buildList { forEachSlot { add(it) } }

    /**
     * Distinct threads that have called an operation: live ones plus those that have exited.
     *
     * The denominator of the `Concurrency / Threads` column, and the reason it is a count of
     * *callers* rather than of samples: a thread that entered the operation once and was never
     * caught by the sampler still ran it, and an operation that only ever runs on one thread is a
     * fact about the code rather than about the run. Free, because the per-operation call counters
     * it reads are written by the hook anyway - nothing here is on the hot path.
     */
    internal fun threadsOf(id: Int): Int =
        synchronized(retiredCounts) { retiredThreads[id] }.let { retired ->
            var live = 0
            forEachSlot { if (it.countOf(id) > 0) live++ }
            retired + live
        }

    /** Calls of an operation counted beyond one by batch labels, live threads and exited ones. See [OpSlot.batchExcess]. */
    internal fun batchExcessOf(id: Int): Long =
        synchronized(retiredCounts) { retiredBatchExcess[id] }.let { retired ->
            var live = 0L
            forEachSlot { live += it.batchExcess[id] }
            retired + live
        }

    /** Total calls of an operation: live threads plus those that have already exited. */
    internal fun callsOf(id: Int): Long =
        synchronized(retiredCounts) { retiredCounts[id] }.let { retired ->
            var live = 0L
            forEachSlot { live += it.countOf(id) }
            retired + live
        }

    /**
     * Starts a session. One at a time: a second throws [IllegalStateException], and a [tickMillis] not above
     * 0 or a [jitter] outside 0 to under 1 throws [IllegalArgumentException].
     *
     * A label left open or closed out of order fails the run, and so does work billed to closed coarse
     * executions: each bills samples to the wrong op, and a run whose figures are false fails rather than
     * reports. Sampling stops there; call [stop] still, which returns the failed run: its report says why
     * and shows no figures, and a profile leaves it out. There is no switch to profile anyway.
     *
     * [tickMillis] is the time between ticks, a tick being one wake-up of the sampler: 1 ms by default.
     *
     * [wait] is how the sampler waits between ticks: [WaitStrategy.SPIN] from 4 processors and
     * [WaitStrategy.PARK] below, unless given.
     *
     * [jitter] moves each tick at random by up to this share of a tick either way, so sampling does not fall
     * in step with a loop in the program: 0.5 by default, at which a tick can fall anywhere in its step.
     * Each tick moves on its own, and the ticks keep to [tickMillis] apart on average over any stretch.
     * A sample counts for the time its tick actually stood for, so the jitter biases no figure.
     *
     * [sampleState] records with each sample whether its thread was running or blocked, for the report's
     * `Running` and `Blocked`: on by default.
     *
     * [allocations] counts the bytes allocated under each coarse path, for the report's `Allocated`
     * column. Off by default: it adds two reads to every coarse execution. Where the JVM cannot
     * report them the session runs without, and the report says so. A thread counts from its first
     * coarse boundary in the session, so an execution already open at [start] misses what it
     * allocates up to that boundary, and one still open at [stop] misses what came after its last.
     *
     * [tags] say what the run cannot say by itself, `tags = mapOf("warmups" to 2, "batches" to 3)`:
     * they print in the report, and the runs of a folder should agree on them. See [tag].
     */
    @JvmStatic
    @JvmOverloads
    fun start(
        tickMillis: Double = 1.0,
        wait: WaitStrategy = defaultWait(),
        jitter: Double = 0.5,
        sampleState: Boolean = true,
        allocations: Boolean = false,
        tags: Map<String, Any> = emptyMap(),
    ) {
        require(tickMillis > 0 && tickMillis.isFinite()) { "tickMillis must be above 0: $tickMillis" }
        require(jitter >= 0 && jitter < 1) { "jitter must be at least 0 and under 1: $jitter" }
        Logo.once()
        check(sampler == null) { "already sampling" }
        loadAhead()
        setup = Setup.read()
        synchronized(sessionTags) {
            sessionTags.clear()
            tags.forEach { (name, value) -> sessionTags[name] = value.toString() }
        }
        allocationSession = if (allocations && allocationsAvailable) ++sessions else 0
        executionBytes = if (allocationSession != 0) AllocationClock.executionBytes() else 0L
        allocationsMissing = allocations && !allocationsAvailable
        startedAt = System.nanoTime()
        gcAtStart = GcPauseClock.pauseNanos()
        imbalancesAtStart = imbalances.get()
        for (id in 0 until MAX_OPERATIONS) strayFineAtStart[id] = strayFine.get(id)
        for (t in 0 until MAX_COARSE_TYPES) strayCoarseAtStart[t] = strayCoarse.get(t)
        untrackedAtStart = untrackedSlots()
        unfollowedAtStart = unfollowedRoots.get()
        unfollowedFirst = -1
        unfollowedOthers = false
        reclaimedAtStart = reclaimedSlots()
        // Before the sampler's first tick, which takes every log from where it stands then.
        retiredLogs.clear()
        logging = true
        DUE.setOpaque(Long.MAX_VALUE)
        sampler = Sampler((tickMillis * 1_000_000).toLong(), wait, jitter, sampleState = sampleState)
            .also { it.start() }
        clock = ClockProbe().also { it.start() }
        bodyProbe = BodyProbe().also { it.start() }
    }

    /**
     * Adds a tag to this session: for Java, where [start]'s `tags` comes after every other argument,
     * and for a value known only once the session is running. The same name again replaces it. With no
     * session running it throws [IllegalStateException].
     */
    @JvmStatic
    fun tag(name: String, value: Any) {
        check(sampler != null) { "not sampling" }
        synchronized(sessionTags) { sessionTags[name] = value.toString() }
    }

    /**
     * Stops the session and returns its run, to save with [Run.save]. With no session running it throws
     * [IllegalStateException].
     */
    @JvmStatic
    fun stop(): Run {
        Logo.once()
        val s = checkNotNull(sampler) { "not sampling" }
        s.shutdown()
        logging = false
        DUE.setOpaque(Long.MAX_VALUE)
        retiredLogs.clear()
        // Before the run is built: an op exited where it was not open and still open now fails it.
        strayFailure()?.let { imbalances.incrementAndGet(); s.fail(it) }
        sampler = null
        val allocations = allocationSession != 0
        allocationSession = 0
        val clockTrace = clock?.stop() ?: ClockTrace.NOT_RECORDED
        val bodyTrace = bodyProbe?.stop() ?: BodyTrace.NOT_TIMED
        bodyProbe = null
        clock = null
        val duration = System.nanoTime() - startedAt
        // Both ends or neither: a clock that could not be read at one of them has no difference.
        val gcAtStop = GcPauseClock.pauseNanos()
        val gcNanos = if (gcAtStart < 0 || gcAtStop < 0) -1L else gcAtStop - gcAtStart
        val stats = (0 until registeredCount()).map { id ->
            OperationStat(
                id, nameOf(id), s.counters[id], s.sessionCalls(id), s.stuckHits[id], s.stuckInstances[id],
                s.waitingHits[id], s.stuckWaitingHits[id], s.activeTicks[id], s.sessionThreads(id),
                s.peakInside[id],
                entries = s.sessionCalls(id) - s.sessionBatchExcess(id),
                longestStuckTicks = s.longestStuckTicks[id],
                stuckRuns = LongArray(STUCK_BUCKETS) { s.stuckRunHist[id * STUCK_BUCKETS + it] },
            )
        }
        // A label still open when the session ends is a leak by definition: nothing can close it
        // now. Counted here rather than left to the user to notice, because the symptom — one
        // operation quietly accumulating everybody else's samples — looks exactly like a finding.
        // Taken before the open-execution count, so an execution still open at the end is visible in
        // both: its span is missing from the totals precisely because nothing closed it.
        val tree = coarseTree()
        val totals = coarseTotals(tree)
        val pauses = s.pauses(gcNanos)
        val coarse = (0 until coarseCount()).map { t ->
            val a = totals[t]
            CoarseStat(
                t, coarseNameOf(t),
                count = a?.count ?: 0L,
                spanSumNanos = a?.sumNanos ?: 0L,
                spanMinNanos = if (a == null || a.count == 0L) 0L else a.minNanos,
                spanMaxNanos = a?.maxNanos ?: 0L,
                spans = a?.spans ?: Spans(),
                hits = s.coarseHits[t],
                selfHits = s.coarseSelfHits[t],
                selfRunningHits = s.coarseSelfRunningHits[t],
                selfActiveTicks = s.coarseSelfActiveTicks[t],
                selfPeak = s.coarseSelfPeak[t],
                threads = coarseThreadsOf(t),
                runningHits = s.coarseRunningHits[t],
                inclusiveHits = s.coarseInclusiveHits[t],
                runningInclusiveHits = s.coarseRunningInclusiveHits[t],
                instanceTicks = s.coarseInstanceTicks[t],
                activeTicks = s.coarseActiveTicks[t],
                fine = LongArray(MAX_OPERATIONS + 1) { s.pairHits[t * (MAX_OPERATIONS + 1) + it] },
                staleHits = s.coarseStaleHits[t],
            )
        }
        fun nodeOf(n: CoarsePath): CoarseNode = CoarseNode(
            type = n.type,
            name = coarseNameOf(n.type) + (if (n.past) ", deeper than $MAX_COARSE_DEPTH, not followed" else ""),
            count = n.count, spanSumNanos = n.sumNanos,
            spanMinNanos = if (n.count == 0L) 0L else n.minNanos, spanMaxNanos = n.maxNanos,
            spans = n.spans, inclusiveHits = n.inclusiveHits, runningInclusiveHits = n.runningInclusiveHits,
            instanceTicks = n.instanceTicks, coveredTicks = n.coveredTicks,
            offOwnTicks = n.offOwnTicks, workingTicks = n.workingTicks,
            forkWaitTicks = n.forkWaitTicks, forkWaitRemovableTicks = n.forkWaitRemovableTicks,
            // Zeros rather than empty for a path never caught in its own time: empty means a run
            // saved without these, and such a path still has its calls to show.
            ownFine = n.ownFine ?: LongArray(MAX_OPERATIONS + 1), ownFineCovered = n.ownFineCovered ?: LongArray(MAX_OPERATIONS + 1),
            ownFineRunning = n.ownFineRunning ?: LongArray(MAX_OPERATIONS + 1),
            calls = n.calls ?: LongArray(MAX_OPERATIONS),
            forkFine = n.forkFine ?: LongArray(0), forkFineCovered = n.forkFineCovered ?: LongArray(0),
            forkFineRunning = n.forkFineRunning ?: LongArray(if (n.forkFine == null) 0 else MAX_OPERATIONS + 1), forkCalls = n.forkCalls ?: LongArray(0),
            ownPausedNanos = n.ownPausedNanos,
            allocated = n.allocated.coerceAtLeast(0L),
            allocatedUnknown = n.allocatedUnknown,
            fine = n.fine ?: LongArray(MAX_OPERATIONS + 1),
            // What the JVM confirmed of each late tick it was open at, as the header's is: see PauseTracker.pausedAt.
            pausedNanos = n.pausedNanos,
            children = (n.children?.toList().orEmpty() + n.forks?.toList().orEmpty()).filterNotNull().filter { !it.isEmpty() }.map { nodeOf(it) },
            slowest = n.slowest(),
            forked = n.forked,
        )
        val coarseTree = tree.below().filter { !it.isEmpty() }.map { nodeOf(it) }
        return Run(
            stats, s.counters[NO_OP_INDEX], s.ticks, s.span, duration, s.maxSlots, s.duty(), s.failure,
            imbalances = imbalances.get() - imbalancesAtStart, openAtEnd = openSpans(), stateSampled = s.sampleState,
            untrackedSlots = (untrackedSlots() - untrackedAtStart).coerceAtLeast(0),
            unfollowedRoots = unfollowedRoots.get() - unfollowedAtStart,
            unfollowedRootName = unfollowedFirst.takeIf { it >= 0 }?.let { coarseNameOf(it) },
            unfollowedRootOthers = unfollowedOthers,
            reclaimedSlots = (reclaimedSlots() - reclaimedAtStart).coerceAtLeast(0),
            idleWaitingHits = s.idleWaitingHits,
            noOpActiveTicks = s.noOpActiveTicks,
            coarse = coarse,
            openExecutionsAtEnd = openExecutions(),
            labelledOutsideCoarse = s.labelledOutsideCoarse,
            staleExecutionHits = s.staleExecutionHits,
            coarseSampleHits = s.coarseSampleHits,
            pause = pauses,
            coarseTree = coarseTree,
            clock = clockTrace,
            bodyNanos = bodyTrace.nanos,
            nanoTimeBodies = bodyTrace.nanoTimeBodies,
            openAtEndNames = openSpanNames(),
            openExecutionsAtEndByName = openExecutionsByName(),
            wait = s.wait,
            askedStepNanos = s.stepNanos,
            sampledNanos = s.sampledNanos,
            allocations = allocations,
            allocationsMissing = allocationsMissing,
            setup = setup,
            tags = synchronized(sessionTags) { sessionTags.toMap() },
        )
    }
}

/** The sampler's wait when `start()` is not told: spin while a processor can be spared, park below. */
internal fun defaultWait(processors: Int = Runtime.getRuntime().availableProcessors()): WaitStrategy =
    if (processors >= SPIN_MIN_PROCESSORS) WaitStrategy.SPIN else WaitStrategy.PARK
