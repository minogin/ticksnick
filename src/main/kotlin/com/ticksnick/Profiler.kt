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
internal const val LATE_ROOM_LIGHT = 4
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
 * How many platform threads the sampler can watch at once.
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

/** How many virtual threads the sampler can watch at once, in a table of their own that grows by [SLOT_CHUNK]. */
internal const val MAX_VIRTUAL_SLOTS = 1 shl 20

/** Slots a [SlotTable] makes room for at a time, a power of two. */
internal const val SLOT_CHUNK = 1024

/** Virtual threads from which one that arrives with no session running looks for those that have ended. See [Profiler]. */
private const val SWEEP_FROM = 1024

/** How deeply hand-placed `enter` labels may nest on one thread before the stack gives up. */
internal const val MAX_SPAN_DEPTH = 64

/**
 * The classes of this package a session needs that the JVM would otherwise load at their first use, in the
 * middle of a session: `start()` loads them first. See [loadAhead]. A name gone is skipped; a class missing
 * from the list fails `LoadAheadTest`, which names it.
 */
private val LOAD_AHEAD = listOf(
    "Execution", "ForkWork", "OffMark", "FineScope", "PathIds", "CoarseKt", "PrimitivesKt", "MountKt", "SamplerKt", "DutyKt",
    "SlotTable", "CoarseTree", "DutyCycle\$FirstSight", "JitClock", "StrandScope", "Strand\$CloseWhenDone", "Sampler\$WhenMappings", "FinePaths", "FinePathsKt",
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
    // The bean's own classes load at its first reading.
    JitClock.nanos()
    virtualThreadsAsked
}

/**
 * One thread's slot: the fine operations that thread is currently inside, one in another. See [PATH_BITS].
 *
 * The padding is not decoration. A slot is a 12-byte header plus an 8-byte field, so several of them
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
    /** For a virtual thread, the execution its starter was inside: what it opens first is a fork of it. Null for none. */
    startedIn: Execution? = null,
    /** Whether the thread is virtual: one that waits is on no platform thread, and the sampler counts it off thread. */
    @JvmField val virtual: Boolean = isVirtual(Thread.currentThread()),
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
    var current: Long = NO_PATH

    /**
     * The owning thread, as an id rather than a reference — a reference would keep a dead thread
     * and everything it held reachable for as long as the slot lived.
     *
     * Written once at construction, which happens on the owning thread inside the ThreadLocal
     * supplier, so this costs nothing on the hot path and needs no publication guarantee beyond
     * the one final-field-like initialisation already gives the sampler.
     */
    @JvmField
    val threadId: Long = currentThreadId()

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
     * Whether the slot starts with no room for what a thread may never do - fine calls, late closes, strands set down -
     * and makes it when it first does. A virtual thread's, as there can be a hundred thousand of them; and a slot of no
     * thread. A platform thread's room is made with the slot: made later, it would count as bytes the user's op allocated.
     */
    private val light: Boolean = virtual || index < 0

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
    var counts = if (light) NO_COUNTS else LongArray(MAX_OPERATIONS + 2 * COUNT_PAD)

    /**
     * Whether a fine op was called on this thread since its last coarse boundary: when none was, [flushCounts] has nothing
     * to move and does not look at the labels. One field and a store of a constant, never read by the hook: a mark an op,
     * in an array, makes each fine call dearer by half.
     */
    @JvmField
    var fineCalled = false

    /** [counts] as they stood at this thread's last coarse boundary. See [flushCounts]. */
    @JvmField
    var countsAtBoundary = if (light) NO_COUNTS else LongArray(MAX_OPERATIONS)

    /**
     * Moves the fine calls made since this thread's last coarse boundary onto the node of [ctx], the
     * coarse execution they ran directly under. Dropped when [ctx] is null: no coarse parent. Made on a strand
     * that is not [ctx]'s own (see [Execution.ownsWorkOn]), a fork that opened no coarse op of its own, they are
     * counted apart, as `CoarsePath.forkCalls`: the fork runs beside [ctx], not in it. Its bytes go to [ctx]: a
     * fork's allocation counts for its origin.
     *
     * Called at every change of the innermost coarse execution, so each call lands on exactly one
     * path and the fine hook only notes that there was one ([fineCalled]). The cost is a pass over the registered
     * fine labels at each boundary with a fine call since the last, which is why the coarse floor rises with their number.
     *
     * Calls made before a session starts, inside an execution still open when it does, are counted
     * with it: the same bargain the span makes. See `Profiler.resetCoarse`.
     */
    @PublishedApi
    internal fun flushCounts(ctx: Execution?) {
        val session = Profiler.allocationSession
        // Read before the node, which may be made here: its bytes are not the operation's.
        if (session != 0) flushAllocated(ctx, session, if (virtual) -1L else AllocationClock.currentBytes())
        if (!fineCalled) return
        fineCalled = false
        moveCounts(ctx)
    }

    /**
     * What a strand on this thread was in at this thread's last change of it. Another thread that takes the strand over may
     * close that and open others, and the fine calls made here since ran in this one: see [callsIn]. Null with no strand on.
     */
    @JvmField
    var insideStrand: Execution? = null

    /**
     * Whether this is a virtual thread that called fine ops since its last coarse boundary with no op of its own open: a fork
     * of what it was started in. It may end with no boundary after them, unlike a strand, whose `unmount` is one.
     */
    private fun hasLastCalls(): Boolean =
        virtual && fineCalled && context === own && own.bottom != null && own.innermost === own.bottom

    /** Moves the last calls of a thread that has ended onto the node of what it was started in. See [hasLastCalls]. */
    internal fun flushLastCalls() {
        if (!hasLastCalls()) return
        fineCalled = false
        moveCounts(own.bottom)
    }

    /** Adds the last calls of a thread that may still run to [to], for the report, leaving them here. See [hasLastCalls]. */
    internal fun addLastCalls(to: CoarseTree) {
        if (!hasLastCalls()) return
        val node = to.nodeOf(own.bottom!!)
        val counts = counts
        val last = countsAtBoundary
        val calls = node.forkCalls ?: LongArray(MAX_OPERATIONS).also { node.forkCalls = it }
        for (id in 0 until min(last.size, counts.size - COUNT_PAD)) calls[id] += counts[id + COUNT_PAD] - last[id]
    }

    /** Moves the calls onto the node of [ctx], or drops them where there is none. See [flushCounts]. */
    private fun moveCounts(ctx: Execution?) {
        if (ctx?.path == null) {
            val last = countsAtBoundary
            System.arraycopy(counts, COUNT_PAD, last, 0, min(Profiler.registeredCount(), last.size))
        } else if (virtual) claimed(ctx.path) { moveCounts(ctx, it.nodeOf(ctx)) }
        else moveCounts(ctx, tree().nodeOf(ctx))
    }

    private fun moveCounts(ctx: Execution, node: CoarsePath) {
        val counts = counts
        val last = countsAtBoundary
        // A light slot has no room yet for an op registered since its last first call, and no calls of it.
        val n = min(Profiler.registeredCount(), last.size)
        val calls = if (ctx.ownsWorkOn(context)) node.calls ?: LongArray(MAX_OPERATIONS).also { node.calls = it }
        else node.forkCalls ?: LongArray(MAX_OPERATIONS).also { node.forkCalls = it }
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

    /** Moves the bytes this thread allocated since its last coarse boundary onto the node of [ctx]. See [flushCounts]. */
    private fun flushAllocated(ctx: Execution?, session: Int, now: Long) {
        // A virtual thread only marks the path as unknown, which any of its nodes can say, whosever tree it is in.
        val path = ctx?.path
        val node = if (path == null || virtual) path else tree().nodeOf(ctx)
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
        val c = counts
        val i = id + COUNT_PAD
        // The array access checks this bound anyway, so the test costs nothing where there is room.
        if (i < c.size) c[i]++ else countFirst(id, 1)
        fineCalled = true
    }

    /** Counts [n] calls of [id] in a [light] slot with no room for it yet: room for every op registered by now. */
    private fun countFirst(id: Int, n: Int) {
        val room = (maxOf(Profiler.registeredCount(), id + 1) + 7) and 7.inv()
        countsAtBoundary = countsAtBoundary.copyOf(room)
        val c = counts.copyOf(COUNT_PAD + room)
        c[id + COUNT_PAD] += n.toLong()
        counts = c
    }

    /** For a label placed around [n] units of work rather than one. See `op(id, times)`. */
    fun count(id: Int, n: Int) {
        val c = counts
        val i = id + COUNT_PAD
        if (i < c.size) c[i] += n.toLong() else countFirst(id, n)
        fineCalled = true
        if (batchExcess.isEmpty()) batchExcess = LongArray(MAX_OPERATIONS)
        batchExcess[id] += n - 1
    }

    /**
     * Per operation, the calls counted beyond one by batch labels: `n - 1` for each `op(id, times = n)`.
     * Calls less this is how many times the hook ran, which is what TickSnick's cost is counted from.
     * Written on the batch path only, so the ordinary hook does nothing more.
     */
    @JvmField
    var batchExcess = if (light) NO_COUNTS else LongArray(MAX_OPERATIONS)

    /**
     * The fine ops this thread has entered by `enterFine` and not left, [depth] of them, innermost last.
     *
     * Only `enterFine`/`exitFine` touch it: `op(id) { }` and Java's `fine(id)` keep their predecessor in a
     * local and restore it at the close, which nothing can leak past in a block. So depth here is exactly
     * the number of fine ops placed by hand and not yet closed, which is what makes it a balance check
     * rather than a general call-depth counter.
     *
     * Two longs a level: the op entered ([enteredAt]), and the path the thread was inside before it ([prevAt]) -
     * under a lexical `op` inside, not the op left open. A plain array with a single writer. It grows when full, so a balanced recursion of any depth
     * unwinds exactly: the copy is on the 65th level and never again on the common path.
     */
    @JvmField
    var fineStack = if (light) NO_COUNTS else LongArray(2 * MAX_SPAN_DEPTH)

    @JvmField
    var depth: Int = 0

    /** The fine op `enterFine` opened at level [i] of [fineStack]. */
    fun enteredAt(i: Int): Int = fineStack[2 * i].toInt()

    /** What the thread was inside before the `enterFine` at level [i] of [fineStack]. */
    fun prevAt(i: Int): Long = fineStack[2 * i + 1]

    /** Pushes the fine op [id] opened by `enterFine`, with [prev], what the thread was inside before it. */
    fun pushEntered(id: Int, prev: Long) {
        val d = depth
        var st = fineStack
        if (2 * d == st.size) st = st.copyOf(maxOf(4 * d, 8)).also { fineStack = it }
        st[2 * d] = id.toLong()
        st[2 * d + 1] = prev
        depth = d + 1
    }

    /**
     * This thread's own context: what its own work has open, outside any strand. Made with the slot, so a
     * thread pays for it once. Not a strand to the user: never handed out, never mounted elsewhere. A virtual
     * thread's is under the execution the thread was started in, as a strand made there would be.
     */
    @JvmField
    val own = Strand(OWN, startedIn, this)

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
     * A virtual thread keeps none here: it shares one of [Profiler.strays]. See [park].
     */
    @JvmField
    var parked = if (light) NO_STRANDS else arrayOfNulls<Strand>(PARKED_ROOM)

    /** How many of [parked] are in use. Written with a release store, read by the sampler with an acquire. */
    @JvmField
    var parkedCount: Int = 0

    /**
     * Lists [c], about to leave this thread with an execution open in it, for the sampler: on this
     * thread's list, or on the shared one of a thread whose own the sampler does not read.
     */
    internal fun park(c: Strand) {
        if (keepsLists) list(c) else Profiler.strayOf(index).let { synchronized(it) { it.list(c) } }
    }

    /**
     * Whether the sampler reads this thread's own list and log. Not a virtual thread's: reading those of ten thousand
     * at every tick, nearly all of them empty, would take the tick; they share a few. Nor those of a thread past [MAX_SLOTS].
     */
    private val keepsLists: Boolean get() = index >= 0 && !virtual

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
            a = if (m >= a.size / 2) b.copyOf(maxOf(a.size * 2, PARKED_ROOM)) else b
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
    var log = if (light) NO_STRANDS else arrayOfNulls<Strand>(LOG_ROOM)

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
     * waiting, while a session runs: to this thread's log, or to the shared one of a thread whose own the
     * sampler does not read.
     */
    internal fun note(c: Strand) {
        if (!Profiler.logging) return
        if (keepsLists) write(c) else Profiler.strayOf(index).let { synchronized(it) { it.write(c) } }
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
                val b = arrayOfNulls<Strand>(maxOf(a.size * 2, PARKED_ROOM))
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
    var late = if (light) NO_EXECUTIONS else arrayOfNulls<Execution>(LATE_ROOM)

    @JvmField
    var lateInfo = if (light) NO_COUNTS else LongArray(LATE_ROOM * 2)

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
                val a2 = arrayOfNulls<Execution>(maxOf(a.size * 2, LATE_ROOM_LIGHT))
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
     * The type of the coarse op this thread closed last, [NO_OP] for none yet: what its time in no op comes after. Written by the
     * owner before it raises [executionChanges] for that close, so the sampler takes the two as one instant.
     */
    @JvmField
    var lastOp: Int = NO_OP

    /**
     * This thread's calling-context tree of coarse executions, or null if it has entered none.
     *
     * Lazily allocated so that a program using only the fine tier pays nothing for this — not the
     * root, not the histograms. Null for good on a virtual thread, which records into [Profiler.trees]: a tree for each
     * of ten thousand would be the most of what TickSnick holds, and each would go into the report's one by one.
     */
    @JvmField
    internal var ownTree: CoarseTree? = null

    /** [ownTree], made on the first call. */
    private fun tree(): CoarseTree = ownTree ?: CoarseTree(-1).also { ownTree = it }

    /**
     * Runs [action] on a shared tree this thread has claimed: the one [path] is in, where it is free, and otherwise any
     * that is. A tree is held for tens of nanoseconds and there is one for each processor, so one is free, unless the
     * system stopped threads in the middle of it.
     */
    private inline fun <R> claimed(path: CoarsePath?, action: (CoarseTree) -> R): R {
        val trees = Profiler.trees
        val home = path?.owner?.number ?: -1
        val first = if (home >= 0) home else index
        var i = first
        while (true) {
            val t = trees[i and (trees.size - 1)]
            if (t.claim()) {
                try {
                    return action(t)
                } finally {
                    t.free()
                }
            }
            if ((++i - first) and (trees.size - 1) == 0) CoarseTree.pause((i - first) / trees.size)
        }
    }

    /**
     * The node a new execution of [type] under [parent], opened in [context], records into: one array read when the
     * parent is in the same tree, which is the common case; under [parent]'s forks when it is a fork of it.
     *
     * Not inline, deliberately: it is called from [op], which is, and an inline function that
     * drags a tree walk into every call site would bloat exactly the code the JIT needs to keep
     * small.
     */
    @PublishedApi
    internal fun pathFor(parent: Execution?, type: Int, context: Strand?): CoarsePath? {
        if (type < 0 || type >= MAX_COARSE_TYPES) return null
        return if (virtual) sharedPathFor(parent, type, context) else tree().pathFor(parent, type, context)
    }

    /**
     * [pathFor] in a shared tree: its parent's, or for a fork the one this thread's index falls on, so that the forks of
     * one execution do not all go to one tree. Read without claiming it; claimed only to make a node that is not there.
     */
    private fun sharedPathFor(parent: Execution?, type: Int, context: Strand?): CoarsePath {
        val trees = Profiler.trees
        val home = if (forks(parent, context)) -1 else parent?.path?.owner?.number ?: -1
        val tree = trees[(if (home >= 0) home else index) and (trees.size - 1)]
        tree.find(parent, type, forks(parent, context))?.let { return it }
        tree.await()
        try {
            return tree.pathFor(parent, type, context)
        } finally {
            tree.free()
        }
    }

    /**
     * Records one completed coarse execution [ctx] lasting [nanos] into its node, and returns the
     * node, for the keyed form to keep the slowest in; null for an execution made outside the hook.
     *
     * Not inline, for the reason [pathFor] is not. A handful of plain writes with a single writer.
     */
    @PublishedApi
    internal fun recordSpan(ctx: Execution, nanos: Long): CoarsePath? {
        val path = ctx.path ?: return null
        return if (virtual) claimed(path) { record(it.nodeOf(ctx), ctx, nanos) } else record(tree().nodeOf(ctx), ctx, nanos)
    }

    private fun record(node: CoarsePath, ctx: Execution, nanos: Long): CoarsePath {
        node.record(nanos)
        // TickSnick's own object, this execution, made at its start, is not the user's bytes: taken out when
        // it was made inside the session, as its bytes were then counted. 0 without `Allocated`.
        if (ctx.startNanos >= Profiler.startedAt) node.allocated -= Profiler.executionBytes
        if (node.forked) recordFork(node, ctx, nanos)
        val work = Execution.FORK_WORK.getAcquire(ctx) as ForkWork?
        if (work != null) recordForks(node, work)
        return node
    }

    /**
     * The fork [ctx] has closed after [nanos]: its length is the work of this thread for the execution it was forked from,
     * if this thread ran it from start to end and that one is still open. Otherwise it is counted as left out.
     */
    private fun recordFork(node: CoarsePath, ctx: Execution, nanos: Long) {
        val from = ctx.parent!!
        // What a virtual thread did includes its waits on no thread. A strand closed from another thread ran on none here.
        if (virtual || ctx.split || ctx.context !== context || from.isClosed()) node.parent!!.forksLeftOut++
        // TickSnick's own object is not the user's bytes, as in [record].
        else if (from.addForkWork(this, nanos)) node.allocated -= Profiler.forkWorkBytes
    }

    /** The forks of an execution at [node] that has closed: their [work], all of it, and the busiest thread's. */
    private fun recordForks(node: CoarsePath, work: ForkWork) {
        var all = 0L
        var most = 0L
        var w: ForkWork? = work
        while (w != null) {
            all += w.nanos
            if (w.nanos > most) most = w.nanos
            w = w.next
        }
        node.forkWorkNanos += all
        node.busiestNanos += most
    }

    fun countOf(id: Int): Long = counts.let { if (id + COUNT_PAD < it.size) it[id + COUNT_PAD] else 0L }

    /** [batchExcess] of [id], 0 for a slot that has none. */
    fun batchExcessOf(id: Int): Long = batchExcess.let { if (id < it.size) it[id] else 0L }

    /** Whether this slot counted a fine call. A platform thread's is taken to have. */
    fun hasCounts(): Boolean = counts.isNotEmpty()

    internal fun resetCounts() = counts.fill(0L)

    companion object {
        /** What a [light] slot starts with. */
        private val NO_COUNTS = LongArray(0)
        private val NO_STRANDS = arrayOfNulls<Strand>(0)
        private val NO_EXECUTIONS = arrayOfNulls<Execution>(0)

        /** 16 longs — 128 bytes — of padding at each end of the counter array. */
        const val COUNT_PAD = 16

        /**
         * Static final so the JIT can constant-fold it and intrinsify the accessor down to a bare
         * memory instruction. A non-final handle would leave a real method call in the hot path.
         */
        @JvmStatic
        val CURRENT: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "current", Long::class.javaPrimitiveType)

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

        /** [insideStrand], for the thread and for the sampler. */
        @JvmStatic
        val INSIDE: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "insideStrand", Execution::class.java)

        /** The count of execution changes. Static final for the same constant-folding reason as [CURRENT]. */
        @JvmStatic
        val CHANGES: VarHandle =
            MethodHandles.lookup().findVarHandle(OpSlot::class.java, "executionChanges", Int::class.javaPrimitiveType)
    }
}

/**
 * The fine ops a thread is inside, one in another, as one long: [PATH_BITS] an op, the innermost lowest, each its id
 * plus 1, and 0 for none. So the hook tells the sampler the whole path in the one store it makes anyway, and leaving
 * an op puts back the path before it. It holds [PATH_OPS]; deeper than that the outermost ones drop out.
 */
internal const val PATH_BITS = 9
internal const val PATH_OPS = 7
internal const val PATH_MASK = (1L shl PATH_BITS) - 1

/** The path of a thread in no fine op. */
@PublishedApi
internal const val NO_PATH = 0L

/** The path inside op [id], entered in [prev]: see [PATH_BITS]. */
@PublishedApi
internal fun finePath(prev: Long, id: Int): Long = (prev shl PATH_BITS) or (id + 1).toLong()

/** The innermost op of [path], or [NO_OP]. */
internal fun innermostOf(path: Long): Int = (path and PATH_MASK).toInt() - 1

/** Marks this thread as inside [path]. No fence — see [OpSlot.current]. */
@PublishedApi
internal fun OpSlot.setPath(path: Long) = OpSlot.CURRENT.setOpaque(this, path)

/** Reads the path as the sampler does: no fence, possibly a few nanoseconds stale. */
@PublishedApi
internal fun OpSlot.pathOpaque(): Long = OpSlot.CURRENT.getOpaque(this) as Long

/** The innermost fine op the thread is inside, or [NO_OP]. */
@PublishedApi
internal fun OpSlot.getOpaque(): Int = innermostOf(pathOpaque())

/** How many times this thread has entered [id], read from another thread. See [OpSlot.COUNTS]. */
internal fun OpSlot.countOpaque(id: Int): Long {
    val c = counts
    return if (id + OpSlot.COUNT_PAD < c.size) OpSlot.COUNTS.getOpaque(c, id + OpSlot.COUNT_PAD) as Long else 0L
}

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
    val c = context
    Strand.INNERMOST.setOpaque(c, ctx)
    if (c.kind == MADE) OpSlot.INSIDE.setOpaque(this, ctx)
}

/**
 * What the fine calls made on this thread since its last coarse boundary ran in: what it is inside, or, when another thread has
 * taken the strand from it, what it was inside then, since the strand may be anywhere by now.
 */
@PublishedApi
internal fun OpSlot.callsIn(): Execution? {
    val c = context
    return if (c.kind == MADE && Strand.ON.getOpaque(c) !== this) insideStrand else executionOpaque()
}

/** Puts [c] on this thread, counting the change first, as [setExecutionOpaque] does: its innermost is now the thread's. */
internal fun OpSlot.setContextOpaque(c: Strand) {
    OpSlot.CHANGES.setRelease(this, executionChanges + 1)
    VarHandle.storeStoreFence()
    OpSlot.CONTEXT.setOpaque(this, c)
    OpSlot.INSIDE.setOpaque(this, if (c.kind == MADE) Strand.INNERMOST.getOpaque(c) as Execution? else null)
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
     * The slots the sampler walks: a platform thread's under an index below [MAX_SLOTS], a virtual thread's from there
     * on. Apart, since only a platform thread has a CPU clock, and a program has few of those and any number of the others.
     */
    /** What Java's blocks hold with the labels off: one for all, and its close does nothing. */
    private val NO_FINE = FineScope(null, 0, 0)
    private val NO_COARSE = CoarseScope(0)

    private val platformSlots = SlotTable(0, MAX_SLOTS)
    private val virtualSlots = SlotTable(MAX_SLOTS, MAX_VIRTUAL_SLOTS)

    private fun tableOf(index: Int): SlotTable = if (index < MAX_SLOTS) platformSlots else virtualSlots

    /**
     * How far the walk has to go: past the highest index handed out. With virtual threads that takes in every platform
     * index, the free ones an empty read each.
     */
    internal fun slotCeiling(): Int = if (virtualSlots.ceiling() > MAX_SLOTS) virtualSlots.ceiling() else platformSlots.ceiling()

    /** How far the walk over the platform threads has to go. */
    internal fun platformCeiling(): Int = platformSlots.ceiling()

    /** The slot at [i], or null if that index is free right now. */
    internal fun slotAt(i: Int): OpSlot? = tableOf(i).get(i)

    /** Runs [action] over every live slot. Allocation-free, so the sampler may call it per tick. */
    internal inline fun forEachSlot(action: (OpSlot) -> Unit) {
        for (i in 0 until slotCeiling()) action(slotAt(i) ?: continue)
    }

    /** [forEachSlot] over the platform threads alone: the ones with a CPU clock, and with a list, a log and a tree of their own. */
    internal inline fun forEachPlatformSlot(action: (OpSlot) -> Unit) {
        for (i in 0 until platformCeiling()) action(slotAt(i) ?: continue)
    }

    /**
     * The trees virtual threads record their executions into, one for each processor, a power of two: a virtual thread
     * claims one for each record. None on a Java without virtual threads.
     */
    @JvmField
    internal val trees: Array<CoarseTree> = Array(if (hasVirtualThreads) sharedCount() else 0) { CoarseTree(it) }

    private fun sharedCount(): Int = Integer.highestOneBit(maxOf(1, Runtime.getRuntime().availableProcessors() * 2 - 1))

    /**
     * Virtual threads that arrived with no session running since one of them last looked for those that have ended, and
     * the number at which the next one looks. A session's sampler finds the ended ones at its next tick; with no session
     * nobody does, and their slots would only pile up.
     */
    private val arrived = AtomicInteger(0)

    @Volatile
    private var sweepAt = SWEEP_FROM
    private val sweeping = java.util.concurrent.atomic.AtomicBoolean()

    /** Takes back the slots of the virtual threads that have ended; the next look is after as many arrivals as are left live. */
    private fun sweep() {
        if (!sweeping.compareAndSet(false, true)) return
        try {
            var live = 0
            for (i in MAX_SLOTS until virtualSlots.ceiling()) if (!reclaimIfDead(i) && slotAt(i) != null) live++
            sweepAt = maxOf(SWEEP_FROM, live)
            arrived.set(0)
        } finally {
            sweeping.set(false)
        }
    }

    /**
     * What a thread passes on to the threads it starts: its slot, or, for one that has none yet, the execution it was
     * itself started in. Null on a Java without virtual threads, which alone use it: see [StartedIn].
     */
    private val startedIn: StartedIn? = if (hasVirtualThreads) StartedIn() else null

    /**
     * The slot of each platform thread that has one, by the thread's id. Asked only where [local] has none, which is a thread's first op,
     * and from Java 25 on the first of each task on the JDK's common pool: it wipes its threads' thread-locals after every task, and
     * the thread would take another slot for the next, and keep them all for as long as it lives.
     */
    private val slotOfThread = ConcurrentHashMap<Long, OpSlot>()

    /** This thread's slot, if it has one that [local] has lost. An id may be used again, so the thread itself is compared. */
    private fun slotLost(): OpSlot? {
        val thread = Thread.currentThread()
        val s = slotOfThread[currentThreadId()] ?: return null
        if (s.thread.get() !== thread) return null
        startedIn?.set(s)
        return s
    }

    private val local: ThreadLocal<OpSlot> = ThreadLocal.withInitial { slotLost() ?: newSlot() }

    private fun newSlot(): OpSlot {
        val virtual = isVirtual(Thread.currentThread())
        val table = if (virtual) virtualSlots else platformSlots
        val idx = table.take()
        val s = OpSlot(idx, startedIn?.ofThisThread(), virtual)
        startedIn?.set(s)
        if (idx >= 0) table.set(idx, s)
        if (idx >= 0 && !virtual) slotOfThread[s.threadId] = s
        if (virtual && !logging && arrived.incrementAndGet() >= sweepAt) sweep()
        return s
    }

    private val names = arrayOfNulls<String>(MAX_OPERATIONS)
    private val ids = ConcurrentHashMap<String, Int>()
    private val nextId = AtomicInteger(0)

    /** Calls from threads that have already exited, folded in so a report does not lose them. */
    private val retiredCounts = LongArray(MAX_OPERATIONS)

    /** [OpSlot.batchExcess] of the threads that have exited, guarded by [retiredCounts]. */
    private val retiredBatchExcess = LongArray(MAX_OPERATIONS)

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
    internal val stray = OpSlot(-1, virtual = false)

    /** [stray], and more like it for the virtual threads to share, as many as [trees]. */
    internal val strays: Array<OpSlot> = Array(maxOf(1, trees.size)) { if (it == 0) stray else OpSlot(-1, virtual = false) }

    /** The one of [strays] a thread with slot index [index] shares, where it keeps no list and log of its own. */
    internal fun strayOf(index: Int): OpSlot = if (index < 0) stray else strays[index and (strays.size - 1)]

    init {
        startedIn?.loadNow(stray)
    }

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

    /** As [executionBytes], for a [ForkWork]. */
    internal var forkWorkBytes = 0L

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
     * `name[0]` to `name[arity - 1]`; a family of one is just `name`, and an [arity] below 1 throws
     * [IllegalArgumentException]. The index is a small number known at registration - a depth,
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
     * Folds a departing thread's slot into the retired totals: its calls,
     * its batch excess and its coarse tree. The one way a slot is retired, by [release] and
     * [reclaimDeadSlots] alike; both take the slot out of the walk before and hand its index back after.
     */
    private fun retireSlot(s: OpSlot) {
        if (!s.virtual) slotOfThread.remove(s.threadId, s)
        s.flushLastCalls()
        if (s.hasCounts()) synchronized(retiredCounts) {
            for (id in 0 until MAX_OPERATIONS) {
                val n = s.countOf(id)
                if (n > 0) retiredCounts[id] += n
                retiredBatchExcess[id] += s.batchExcessOf(id)
            }
        }
        // A virtual thread has the rest in what it shares.
        if (s.virtual) return
        retire(s)
        synchronized(stray) { s.handOver(stray) }
        if (logging) retiredLogs.add(s)
    }

    /** Folds one departing thread's tree into [retiredCoarse]. */
    private fun retire(s: OpSlot) {
        synchronized(retiredLock) { s.ownTree?.let { retiredCoarse.mergeFrom(it.root) } }
    }

    private val retiredLock = Any()

    /**
     * Every thread's tree and the retired one, merged by path. Taken once, when the report is.
     * Allocates and walks every slot, which is why it is not something the sampler does per tick.
     */
    internal fun coarseTree(): CoarsePath {
        val out = CoarsePath(CoarsePath.ROOT, null, null)
        synchronized(retiredLock) { out.mergeFrom(retiredCoarse) }
        for (t in trees) t.whole { out.mergeFrom(it) }
        forEachPlatformSlot { s -> s.ownTree?.let { out.mergeFrom(it.root) } }
        // After the shared trees: calls a thread moves there meanwhile are then missed, not counted twice.
        val last = CoarseTree(-1)
        forEachSlot { it.addLastCalls(last) }
        out.mergeFrom(last.root)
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
        synchronized(retiredLock) { retiredCoarse = CoarsePath(CoarsePath.ROOT, null, null) }
        for (t in trees) t.whole { it.reset() }
        forEachPlatformSlot { s -> s.ownTree?.root?.reset() }
    }

    /**
     * Strands with a coarse execution open right now, which at the end of a session is a leak: each thread inside
     * one, and each strand waiting on no thread with one of its own open - an `exit` missed on a strand moved by
     * hand. Each counted once, by its innermost.
     */
    internal fun openExecutions(): Int {
        var n = 0
        forEachInside { n++ }
        forEachWaiting { n++ }
        return n
    }

    /** [openExecutions] by coarse label, each with how many strands are inside one. */
    internal fun openExecutionsByName(): Map<String, Int> {
        val byName = java.util.TreeMap<String, Int>()
        forEachInside { byName.merge(coarseNameOf(it.type), 1, Int::plus) }
        forEachWaiting { byName.merge(coarseNameOf(it.type), 1, Int::plus) }
        return byName
    }

    /**
     * Runs [action] over the innermost execution of each thread inside one it opened itself, or its strand did. What a strand
     * or a virtual thread was made under is another's to close, and may be closed by now.
     */
    private inline fun forEachInside(action: (Execution) -> Unit) = forEachSlot { s ->
        val c = OpSlot.CONTEXT.getOpaque(s) as Strand
        val x = Strand.INNERMOST.getOpaque(c) as Execution?
        if (x != null && x !== c.bottom && !x.isClosed()) action(x)
    }

    /**
     * Runs [action] over the innermost execution of each strand waiting on no thread with an execution of its own
     * open: found on the lists the threads keep of the contexts they took off (see [OpSlot.park]), and
     * [strays]', each where it is listed now, so each once.
     */
    private inline fun forEachWaiting(action: (Execution) -> Unit) {
        val ceiling = platformCeiling()
        for (i in 0 until ceiling + strays.size) {
            val s = (if (i >= ceiling) strays[i - ceiling] else slotAt(i)) ?: continue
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

    /** One coarse scope per operation, made once, so opening one without a key allocates nothing. */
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
        if (Labels.OFF) return NO_FINE
        val s = slot()
        val id = op.id
        val prev = s.pathOpaque()
        s.setPath(finePath(prev, id))
        // After the label, as in `op(op) { }`: the increment is billed to the op, not to the caller.
        if (times == 1) s.count(id) else s.count(id, times)
        return FineScope(s, id, prev)
    }

    /**
     * Derivable, Java's form: `try (var c = Profiler.coarse(QUERY)) { query(); }` is `enterCoarse(QUERY)`, then
     * `exitCoarse(QUERY)` in a `finally`. Kotlin's is `op(QUERY) { }`.
     *
     * `Profiler.coarse(QUERY, request.id())` names the execution: [key] is kept under its `toString()` when the execution is
     * among the 5 slowest on its row so far, as `exitCoarse(QUERY, key)` keeps it. Null, the default, keeps none.
     */
    @JvmStatic
    @JvmName("coarse")
    @JvmOverloads
    fun coarse(op: CoarseOp, key: Any? = null): CoarseScope {
        if (Labels.OFF) return NO_COARSE
        val scope = if (key == null) coarseScopes[op.id] else CoarseScope(op.id, key)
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
        s.setPath(if (s.depth > 0) s.prevAt(--s.depth) else NO_PATH)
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

    /** Fails the run for a fine op whose block was open as its strand left the thread: a suspension inside it. */
    internal fun failFineLeft(label: String) = fail(fineLeftMessage(label))

    /** Fails the run for a fine op, [label], still open as another strand, [context], came onto its thread. */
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
     * Checks that this thread has closed every op opened with `enter` or `enterFine`, or with `s.open` in a strand
     * mounted here, and returns whether it had. An `op { }` block around the call is open by design and is not a leak.
     *
     * Call it wherever the thread should be quiescent - between requests, between iterations, at the end of
     * a task - and a leak surfaces there instead of quietly contaminating everything that follows. A leak
     * fails the run, and is never thrown; it is closed here, so one leak is one failure rather than every
     * later check failing too. With no session running a leak fails no run; it is still closed, and the call
     * returns false.
     */
    @JvmStatic
    fun expectBalanced(): Boolean {
        if (Labels.OFF) return true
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
            s.setPath(s.prevAt(base))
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
            if (found == null && (s.getOpaque() == id || (0 until minOf(s.depth, s.fineStack.size / 2)).any { s.enteredAt(it) == id })) {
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
        forEachSlot { s -> for (i in 0 until minOf(s.depth, s.fineStack.size / 2)) names += nameOf(s.enteredAt(i)) }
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
        if (Labels.OFF) return
        val s = local.get()
        val table = if (s.virtual) virtualSlots else platformSlots
        if (s.index >= 0) table.remove(s.index, s)
        retireSlot(s)
        // Removed from the walk list first, so the sampler cannot be reading this slot at the
        // moment its index is handed to somebody else.
        if (s.index >= 0) table.giveBack(s.index)
        local.remove()
        // A virtual thread that opens an op after this is still under the one it was started in.
        startedIn?.set(s.own.bottom)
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
     * touches a weak reference per slot, which is not something to spend on a 1 ms budget. A virtual thread the
     * sampler asks at every tick anyway, and takes back at the tick that finds it ended.
     *
     * The sampler skips a thread that has exited, so a dead slot is never counted as an idle thread
     * in the second before it is reclaimed, and nothing is reported. The count is kept only for the
     * duty cycle's explanation of a run with no CPU window. `release()` is the prompt way, not the
     * required one.
     */
    internal fun reclaimDeadSlots() {
        for (i in 0 until slotCeiling()) reclaimIfDead(i)
    }

    /** [reclaimDeadSlots] for the slot at [i]: true if its thread had ended. */
    internal fun reclaimIfDead(i: Int): Boolean {
        val table = tableOf(i)
        val s = table.get(i) ?: return false
        // Exited is enough: a thread that is not alive cannot write to its slot again, and Java
        // makes everything it wrote visible to whoever sees isAlive() return false.
        val owner = s.thread.get()
        if (owner != null && owner.isAlive) return false
        if (!table.remove(i, s)) return false
        retireSlot(s)
        table.giveBack(i)
        reclaimed.incrementAndGet()
        return true
    }

    /** Slots that arrived after the ceiling and are therefore not sampled. */
    internal fun untrackedSlots(): Int = platformSlots.refused() + virtualSlots.refused()

    /**
     * The live slots, as a snapshot. Allocates, so it is for callers outside the tick loop — the
     * sampler and the duty walk use [forEachSlot], which does not.
     */
    internal fun slots(): List<OpSlot> = buildList { forEachSlot { add(it) } }

    /** Calls of an operation counted beyond one by batch labels, live threads and exited ones. See [OpSlot.batchExcess]. */
    internal fun batchExcessOf(id: Int): Long =
        synchronized(retiredCounts) { retiredBatchExcess[id] }.let { retired ->
            var live = 0L
            forEachSlot { live += it.batchExcessOf(id) }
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
     * An op closed out of order, or found open by [expectBalanced], fails the run: samples went to the wrong op,
     * and a run whose figures are false fails rather than reports. Sampling stops there; call [stop] still,
     * which returns the failed run: its report says why and shows no figures, and a profile leaves it out.
     * There is no switch to profile anyway. An op still open at [stop] is a warning, and so is work that went
     * on in an op after it ended, which is left out.
     *
     * With `-Dticksnick=off` on the command line the labels are off: every call of TickSnick returns at once, this one prints a line that
     * says so, and nothing is measured or saved. So the labels can stay in the code.
     *
     * [tickMillis] is the time between ticks, a tick being one wake-up of the sampler: 1 ms by default.
     *
     * [wait] is how the sampler waits between ticks: [WaitStrategy.SPIN] from 4 processors and
     * [WaitStrategy.PARK] below, unless given. Only SPIN measures pauses: with the others they stay in the times.
     *
     * [jitter] moves each tick at random by up to this share of a tick either way, so sampling does not fall
     * in step with a loop in the program: 0.5 by default, at which a tick can fall anywhere in its step.
     * Each tick moves on its own, and the ticks keep to [tickMillis] apart on average over any stretch.
     * A sample counts for the time its tick actually stood for, so the jitter biases no figure.
     *
     * [sampleState] records with each sample whether its thread was running or blocked, for the report's
     * `Running` and `Blocked`: on by default. Off, a virtual thread that waits is not told from one that works: its
     * `- off thread` time reads as time on a thread.
     *
     * [allocations] counts the bytes allocated under each coarse path, for the report's `Allocated`
     * column. Off by default: it adds two reads to every coarse execution. Where the JVM cannot
     * report them the session runs without, and the report says so; on a virtual thread it cannot, and the ops there read `?`. A thread counts from its first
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
        if (Labels.OFF) {
            println(LABELS_OFF_LINE)
            return
        }
        require(tickMillis > 0 && tickMillis.isFinite()) { "tickMillis must be above 0: $tickMillis" }
        require(jitter >= 0 && jitter < 1) { "jitter must be at least 0 and under 1: $jitter" }
        Logo.once()
        check(sampler == null) { "already sampling" }
        loadAhead()
        // What threads that ended before the session left goes to what is cleared at its start.
        reclaimDeadSlots()
        setup = Setup.read()
        synchronized(sessionTags) {
            sessionTags.clear()
            tags.forEach { (name, value) -> sessionTags[name] = value.toString() }
        }
        allocationSession = if (allocations && allocationsAvailable) ++sessions else 0
        executionBytes = if (allocationSession != 0) AllocationClock.executionBytes() else 0L
        forkWorkBytes = if (allocationSession != 0) AllocationClock.forkWorkBytes() else 0L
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
        if (Labels.OFF) return
        check(sampler != null) { "not sampling" }
        synchronized(sessionTags) { sessionTags[name] = value.toString() }
    }

    /**
     * Stops the session and returns its run, to save with [Run.save]. With no session running it throws
     * [IllegalStateException]. With the labels off, see [start], it returns an empty run, which [Run.save] does not write.
     */
    @JvmStatic
    fun stop(): Run {
        if (Labels.OFF) return emptyRun(LABELS_OFF_LINE)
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
        val finePaths = s.paths.table()
        val stats = (0 until registeredCount()).map { id ->
            OperationStat(
                id, nameOf(id), s.counters[id], s.sessionCalls(id), s.stuckHits[id], s.stuckInstances[id],
                s.waitingHits[id], s.stuckWaitingHits[id], s.activeTicks[id],
                s.peakInside[id],
                entries = s.sessionCalls(id) - s.sessionBatchExcess(id),
                outerHits = s.outerHits[id],
                // Alone, a path that deep is a recursive op's; an op seen inside another has lost that one here.
                cutHits = if (finePaths.inside(id)) s.cutHits[id] else 0L,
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
                runningHits = s.coarseRunningHits[t],
                inclusiveHits = s.coarseInclusiveHits[t],
                runningInclusiveHits = s.coarseRunningInclusiveHits[t],
                instanceTicks = s.coarseInstanceTicks[t],
                activeTicks = s.coarseActiveTicks[t],
                fine = LongArray(MAX_OPERATIONS + 1) { s.pairHits[t * (MAX_OPERATIONS + 1) + it] },
                staleHits = s.coarseStaleHits[t],
            )
        }
        // With no fine op inside another, the figures by innermost op say it all.
        fun nestOf(a: LongArray?): LongArray =
            if (finePaths.size == 0 || a == null) LongArray(0) else a.copyOf(finePaths.size * NEST_FIELDS)
        fun nodeOf(n: CoarsePath): CoarseNode = CoarseNode(
            type = n.type,
            name = coarseNameOf(n.type) + (if (n.past) ", deeper than $MAX_COARSE_DEPTH, not followed" else ""),
            count = n.count, spanSumNanos = n.sumNanos,
            spanMinNanos = if (n.count == 0L) 0L else n.minNanos, spanMaxNanos = n.maxNanos,
            spans = n.spans, inclusiveHits = n.inclusiveHits, runningInclusiveHits = n.runningInclusiveHits,
            instanceTicks = n.instanceTicks, coveredTicks = n.coveredTicks,
            offOwnTicks = n.offOwnTicks, workingTicks = n.workingTicks,
            forkWaitTicks = n.forkWaitTicks, forkWaitRemovableTicks = n.forkWaitRemovableTicks,
            forkWorkNanos = n.forkWorkNanos, busiestNanos = n.busiestNanos, forksLeftOut = n.forksLeftOut,
            // Zeros rather than empty for a path never caught in its own time: empty means a run
            // saved without these, and such a path still has its calls to show.
            ownFine = n.ownFine ?: LongArray(MAX_OPERATIONS + 1), ownFineCovered = n.ownFineCovered ?: LongArray(MAX_OPERATIONS + 1),
            ownFineRunning = n.ownFineRunning ?: LongArray(MAX_OPERATIONS + 1),
            calls = n.calls ?: LongArray(MAX_OPERATIONS),
            forkFine = n.forkFine ?: LongArray(0), forkFineCovered = n.forkFineCovered ?: LongArray(0),
            forkFineRunning = n.forkFineRunning ?: LongArray(if (n.forkFine == null) 0 else MAX_OPERATIONS + 1), forkCalls = n.forkCalls ?: LongArray(0),
            ownPausedNanos = n.ownPausedNanos, fineOff = n.fineOff ?: LongArray(0),
            nested = nestOf(n.nested), forkNested = nestOf(n.forkNested),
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
            virtualRunHits = s.virtualRunHits,
            virtualReadyHits = s.virtualReadyHits,
            coreShortage = if (!s.sampleState) null else CoreShortage(
                s.coresForThreads, s.shortNanos, s.shortThreadNanos,
                s.shortByOp.indices.filter { s.shortByOp[it] > 0 }
                    .associate { (if (it < MAX_OPERATIONS) nameOf(it) else coarseNameOf(it - MAX_OPERATIONS)) to s.shortByOp[it] },
            ),
            unfollowedRoots = unfollowedRoots.get() - unfollowedAtStart,
            unfollowedRootName = unfollowedFirst.takeIf { it >= 0 }?.let { coarseNameOf(it) },
            unfollowedRootOthers = unfollowedOthers,
            reclaimedSlots = (reclaimedSlots() - reclaimedAtStart).coerceAtLeast(0),
            idleWaitingHits = s.idleWaitingHits,
            noOpActiveTicks = s.noOpActiveTicks,
            noOpAfter = s.afterHits.indices.filter { s.afterHits[it] > 0 }.map {
                NoOpAfter(if (it == 0) null else coarseNameOf(it - 1), s.afterHits[it], s.afterRunningHits[it], s.afterActiveTicks[it])
            },
            coarse = coarse,
            openExecutionsAtEnd = openExecutions(),
            labelledOutsideCoarse = s.labelledOutsideCoarse,
            staleExecutionHits = s.staleExecutionHits,
            coarseSampleHits = s.coarseSampleHits,
            pause = pauses,
            coarseTree = coarseTree,
            finePaths = finePaths,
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
