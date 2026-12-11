package com.ticksnick

import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle

/** The furthest [OpSlot.unwindTo] walks: past the depth any program nests, short of a cycle. */
internal const val MAX_UNWIND = 1 shl 16

/** Strands one on another a thread holds room for before its frames grow. */
internal const val MOUNT_FRAMES = 4

/** A thread's own strand, the one it starts with. */
@PublishedApi
internal const val OWN = 0

/** A strand made by `strand()`, put on a thread by `proceed` and moved between threads by hand. */
@PublishedApi
internal const val MADE = 2

/** A coroutine's own strand, put on and taken off a thread at each of its switches. */
@PublishedApi
internal const val COROUTINE = 3

/** How a failure names a coroutine's strand, which its kind cannot say. */
internal fun interface StrandName {
    fun describe(): String
}

/**
 * A strand made under the execution this thread is inside now, [Profiler.currentExecution]:
 * `op(BATCH) { val request = strand() }` puts the request under `BATCH`.
 *
 * Call it on the thread that is inside the parent. Called anywhere else - a callback, say - it reads
 * whatever that thread is inside, often nothing. Java: `Profiler.strand()`.
 */
fun strand(): Strand = Strand(MADE, Profiler.currentExecution())

/**
 * A strand made under [parent], for a parent not open on this thread. A null [parent] places it under
 * nothing: the first op it opens is a top row. Java: `Profiler.strand(parent)`.
 */
fun strand(parent: Execution?): Strand = Strand(MADE, parent)

/**
 * A line of work of its own: an async request that waits for its reply, a task handed to a pool. It
 * holds what it has open - its coarse executions, down to the one it was made under, which it never
 * closes - on a thread or waiting on none.
 *
 * Every thread has a strand of its own, and a bare `op`, `enter` or `exit` acts on the strand on the
 * thread now: the thread's own, or one [proceed] put there. Make a strand with [strand] where the work
 * starts, and mark it from any thread:
 *
 * ```
 * val s = strand()              // under the op this thread is inside
 * s.enter(QUERY)                // the query is out; this thread goes on with its own work
 * s.exit(QUERY)                 // in the callback, on whatever thread runs it
 * s.proceed { toJson(rows) }    // the ops inside go to s
 * s.op(QUERY) { }               // s.enter(QUERY); s.proceed { }; s.exit(QUERY)
 * ```
 *
 * **A strand is on one thread at a time**: work in parallel needs a strand for each part. **An op
 * closes as the last one open in its own strand**; closed anywhere else, the run fails, since its time
 * went to the wrong op. An op left open at `stop()` is named there.
 *
 * **Coroutines:** `op { }` and `proceed { }` run on one thread, so keep suspend calls out of them, and
 * put [enter] and [exit] around a suspend call instead: a coroutine can resume on another thread, and
 * another coroutine can run on this one meanwhile.
 */
class Strand @PublishedApi internal constructor(
    /** [OWN], [MADE] or [COROUTINE]: what made it, and how a failure names it. */
    @JvmField @field:JvmSynthetic internal val kind: Int,
    /**
     * The execution it was made under: the parent of whatever it opens first. Another strand opened it,
     * and only that one closes it. Null for none.
     */
    @JvmField @field:JvmSynthetic @PublishedApi internal val bottom: Execution?,
    /** For a thread's own strand, its thread's slot, to name the thread by. */
    @JvmField @field:JvmSynthetic internal val slot: OpSlot? = null,
) {
    /**
     * Its innermost open execution. Always here, on a thread or off: a thread it is on reads and writes
     * it here (see [OpSlot.executionOpaque]), so nothing is copied when it comes on or goes off.
     */
    @JvmField @field:JvmSynthetic internal var innermost: Execution? = bottom

    /**
     * The slot it is on, or null. [proceed], [enter] and [exit] take it by compare-and-set, so a strand
     * is never on two threads by hand. [mount] marks it with plain stores, a mark for the failure only: a
     * coroutine's strand is for a moment on the thread it resumes on and on the one still letting it go.
     * What a thread saved when the strand came on is in that thread's frames, not here.
     */
    @JvmField @field:JvmSynthetic internal var on: OpSlot? = null

    /** The slot whose list of strands set down holds it, or null; see [OpSlot.park]. */
    @JvmField @field:JvmSynthetic internal var parkedOn: OpSlot? = null

    /**
     * The innermost execution the sampler counts open in this strand on no thread, and the sampler that
     * does ([countedBy]): what it takes out of its tables when the strand comes back or moves on. Written
     * and read only by the sampling thread.
     */
    @JvmField @field:JvmSynthetic internal var countedTop: Execution? = null
    @JvmField @field:JvmSynthetic internal var countedBy: Any? = null

    /** For a [COROUTINE] strand, what names its coroutine in a failure; read only when one is written. */
    @JvmField @field:JvmSynthetic internal var name: StrandName? = null

    /** What [proceed] returns to Java, made on the first. */
    private var scope: StrandScope? = null

    /** What [mount] returns, made on the first. */
    private var mountScope: StrandScope? = null

    /**
     * Runs [body] on this thread with this strand on it: the ops it opens go to this strand, under its
     * innermost open op, and an `exit` inside closes what this strand has open, whichever thread opened
     * it. For a callback that works for the strand and calls code with ops inside it, `toJson(rows)` with
     * its `op(SERIALIZE) { }`: without it, they go to the callback thread's own strand. At the end the
     * strand comes off, keeping what it has open.
     *
     * The block runs on one thread: no suspend call inside it. Java: `try (var p = s.proceed()) { }`.
     */
    @JvmSynthetic
    inline fun <T> proceed(body: () -> T): T {
        val slot = Profiler.slot()
        val mounted = slot.mount(this)
        try {
            return body()
        } finally {
            if (mounted) slot.unmount(this)
        }
    }

    /**
     * Puts this strand on this thread until [StrandScope.close], for Java's try-with-resources:
     * `try (var p = s.proceed()) { toJson(rows); }`. In Kotlin, `s.proceed { }` does the same.
     */
    fun proceed(): StrandScope {
        if (!Profiler.slot().mount(this)) return StrandScope.REFUSED
        return scope ?: StrandScope(this, byMount = false).also { scope = it }
    }

    /**
     * Opens an execution of [op] in this strand, from any thread, and leaves the strand where it was: off
     * every thread, it waits with [op] open until an [exit], whichever thread calls it. The calling thread
     * goes on in its own strand. Coarse only: a fine op stays on one thread.
     */
    @JvmName("enter")
    fun enter(op: CoarseOp) {
        // From Java a handle is an int, and a fine one past the coarse ids would otherwise reach the
        // sampler's arrays and stop it.
        require(op.id in 0 until MAX_COARSE_TYPES) { "not a coarse operation: ${op.id}" }
        val slot = Profiler.slot()
        if (slot.context === this) {
            slot.openCoarse(op.id, byEnter = true)
            return
        }
        if (!ON.compareAndSet(this, null, slot)) {
            Profiler.failInUse(this, slot)
            return
        }
        val parent = innermost
        val e = Execution(op.id, parent, System.nanoTime(), slot.pathFor(parent, op.id, this), this, byEnter = true)
        INNERMOST.setOpaque(this, e)
        slot.setDown(this)
    }

    /**
     * Closes this strand's innermost execution, the one [enter] opened, from any thread, and records its
     * time. Checked against [op], as the bare `exit` is: anything else fails the run.
     */
    @JvmName("exit")
    fun exit(op: CoarseOp) {
        val slot = Profiler.slot()
        if (slot.context === this) {
            Profiler.exit(op)
            return
        }
        if (!ON.compareAndSet(this, null, slot)) {
            Profiler.failInUse(this, slot)
            return
        }
        val e = innermost
        if (e == null || e === bottom || e.type != op.id || !e.byEnter) {
            // Closed wrong: named as on a thread, with the strand on it.
            slot.setDown(this)
            proceed { Profiler.exit(op) }
            return
        }
        // As a thread's close: the innermost first, then the mark, then the span.
        INNERMOST.setOpaque(this, e.parent)
        e.markClosed()
        slot.recordSpan(e, System.nanoTime() - e.startNanos)
        slot.setDown(this)
    }

    /** Runs [body] in this strand inside an execution of [op]: `enter`, [proceed] and `exit` in one block, on one thread. */
    @JvmSynthetic
    inline fun <T> op(op: CoarseOp, body: () -> T): T = proceed { com.ticksnick.op(op, body) }

    /** Runs [body] in this strand inside a fine op [op], on one thread. */
    @JvmSynthetic
    inline fun <T> op(op: FineOp, body: () -> T): T = proceed { com.ticksnick.op(op, body) }

    /**
     * Puts this strand on the calling thread until [StrandScope.close], for an adapter whose two hooks are
     * not one block: a coroutine's resume and suspend.
     *
     * It takes the strand over from another thread that put it on with `mount()` and has not taken it
     * off yet: a coroutine can resume on a second thread before the first has finished suspending. The
     * first thread runs none of the work by then, and its own late [StrandScope.close] puts back only that
     * thread. So a strand must stay one line of work: two at once would pass it back and forth.
     */
    internal fun mount(): StrandScope {
        if (!Profiler.slot().mount(this, byMount = true)) return StrandScope.REFUSED
        return mountScope ?: StrandScope(this, byMount = true).also { mountScope = it }
    }

    internal companion object {
        @JvmStatic
        val ON: VarHandle = MethodHandles.lookup().findVarHandle(Strand::class.java, "on", OpSlot::class.java)

        /** [innermost], for the thread it is on and for the sampler. */
        @JvmStatic
        val INNERMOST: VarHandle = MethodHandles.lookup().findVarHandle(Strand::class.java, "innermost", Execution::class.java)

        /** [parkedOn], for the slots that list it and the sampler. */
        @JvmStatic
        val PARKED_ON: VarHandle = MethodHandles.lookup().findVarHandle(Strand::class.java, "parkedOn", OpSlot::class.java)
    }
}

/** Takes a strand off the thread that closes it, the thread [Strand.proceed] put it on. */
class StrandScope internal constructor(private val strand: Strand?, private val byMount: Boolean) : AutoCloseable {
    override fun close() {
        val c = strand ?: return
        Profiler.slot().takeOff(c, byMount)
    }

    internal companion object {
        /** For a strand that could not be put on: there is nothing to take off. */
        val REFUSED = StrandScope(null, byMount = false)
    }
}

/** Whether an execution of its own is open in this strand: one it opened, above the one it was made under. */
internal fun Strand.hasOpen(): Boolean {
    val x = Strand.INNERMOST.getOpaque(this) as Execution?
    return x != null && x !== bottom
}

/**
 * Lets [c] go from this thread after an [Strand.enter] or [Strand.exit] that did not put it on: listed
 * while it has something open, and a line in the log, as [takeOff] does.
 */
internal fun OpSlot.setDown(c: Strand) {
    if (c.hasOpen()) park(c)
    val listed = Strand.PARKED_ON.getOpaque(c) != null
    Strand.ON.setRelease(c, null)
    if (listed) note(c)
}

/** A strand put on a thread, with what its mount saved, put back when it comes off. Made once per depth, reused. */
internal class Frame {
    @JvmField var context: Strand? = null

    /** The thread's hand-placed fine labels: one entered after and still open when the strand comes off crossed it. */
    @JvmField var savedDepth: Int = 0

    /**
     * The fine label the thread showed as the strand came on: none, unless a fine op was open across
     * the switch, which fails the run. Put back as it comes off, so the strand below goes on as it was.
     */
    @JvmField var savedCurrent: Int = NO_OP

    /** Times it was put on again while on top, `proceed` inside `proceed`: each comes off before it does. */
    @JvmField var remounts: Int = 0

    /** Put on by `mount()`, so another thread's `mount()` may take it over. */
    @JvmField var byMount: Boolean = false
}

/** How a failure names a strand: `thread 'main'`, `the strand made by strand()`, `coroutine#5 launched in 'x'`. */
internal fun Strand.describe(): String = when (kind) {
    OWN -> describeThread(slot?.thread?.get())
    COROUTINE -> name?.describe() ?: "a coroutine"
    else -> "the strand made by `strand()`"
}

/**
 * How a failure names a thread: a platform thread by its name; a virtual thread by its name, or by its
 * id when it has none, as most have none.
 */
internal fun describeThread(t: Thread?): String = when {
    t == null -> "a thread that has ended"
    !t.isVirtual -> "thread ${code(t.name)}"
    t.name.isEmpty() -> "virtual thread #${t.threadId()}"
    else -> "virtual thread ${code(t.name)}"
}

/**
 * Puts [c] on this thread: saves the thread's fine depth in a frame, and makes [c]'s innermost what the
 * thread is inside. False, and the run fails, when [c] is on another thread already: a strand is one
 * line of work, on one thread at a time - but for the hand-over a `mount()` [byMount] may make, see
 * [Strand.mount].
 */
@PublishedApi
internal fun OpSlot.mount(c: Strand, byMount: Boolean = false): Boolean {
    if (context === c && frameCount > 0) {
        frames[frameCount - 1]!!.remounts++
        return true
    }
    val taken = if (byMount) c.markOn(this) else Strand.ON.compareAndSet(c, null, this)
    if (!taken) {
        Profiler.failInUse(c, this)
        return false
    }
    // The calls and bytes so far belong to what the thread was inside.
    flushCounts(executionOpaque())
    // A fine op stays in one strand: one open here would have [c]'s work billed to it. It is shown
    // again when [c] comes off.
    val fine = getOpaque()
    if (fine != NO_OP) {
        Profiler.failFineSwitch(Profiler.nameOf(fine), c.describe(), suspended = false)
        setOpaque(NO_OP)
    }
    pushFrame(c, byMount, fine)
    setContextOpaque(c)
    // Back from waiting: the sampler counts it on no thread until it reads this, then leaves it to the walk.
    if (Strand.PARKED_ON.getOpaque(c) != null) note(c)
    return true
}

/**
 * Marks [c] on this thread for a `mount()`. Refused when it is on another thread by `using`, or by a
 * `mount()` not on top there: two lines of work in one context. On top there by `mount()`, it is a
 * coroutine resumed here before that thread has let it go, which runs none of its work by now: taken.
 * That thread still shows what the coroutine left open as it suspended, which must hold no fine op: its
 * `op` block, ending here, will put that thread's label back before that thread can look.
 */
private fun Strand.markOn(slot: OpSlot): Boolean {
    while (true) {
        val o = Strand.ON.getAcquire(this) as OpSlot?
        if (o == null) break
        if (o.onTopByMount(this)) {
            o.fineLeftOnTop()?.let { Profiler.failFineSwitch(Profiler.nameOf(it), describe(), suspended = true) }
            break
        }
        if (o === slot) return false
        // That thread may have let it go since `on` was read, its mark off before its frame: look again.
        if (Strand.ON.getAcquire(this) === o) return false
    }
    Strand.ON.setRelease(this, slot)
    return true
}

/** Takes [c] off this thread at the end of a `proceed` block, on the thread it began on. See [takeOff]. */
@PublishedApi
internal fun OpSlot.unmount(c: Strand) {
    if (Thread.currentThread().threadId() != threadId) {
        // A coroutine moved the block to another thread: this slot is not that thread's to write.
        Profiler.failMoved(c, this)
        return
    }
    takeOff(c, byMount = false)
}

/**
 * Takes [c] off this thread, the calling one, and puts back the strand below it. A fine label opened
 * while [c] was on must be closed by now, since a fine op stays in one strand - at a coroutine's
 * suspension, [suspending], as at the end of a block. [c] keeps its innermost; nothing of it is written
 * but its mark, and that only while the mark is this thread's: another thread's `mount()` may have taken
 * it meanwhile.
 */
@PublishedApi
internal fun OpSlot.takeOff(c: Strand, byMount: Boolean, suspending: Boolean = false) {
    val f = frameOf(c)
    if (f < 0) {
        // Not on this thread: taken off already, or closed on a thread it was not put on.
        val o = c.on
        if (o != null) Profiler.failMoved(c, o)
        return
    }
    val top = frameCount - 1
    val frame = frames[f]!!
    if (f == top && frame.remounts > 0) {
        frame.remounts--
        return
    }
    // A `mount()` inside the block was never closed: taken off too.
    if (f < top) Profiler.failMountLeftOn(c, context)
    if (depth > frame.savedDepth || getOpaque() != frame.savedCurrent) {
        // Closed here, on the thread that opened it; its `exit` elsewhere finds nothing open, and is ignored.
        val left = Profiler.nameOf(if (depth > frame.savedDepth) entered[depth - 1] else getOpaque())
        when {
            suspending -> Profiler.failFineSwitch(left, c.describe(), suspended = true)
            byMount -> Profiler.failLeftOpen(left, "`close()` of `mount()`")
            else -> Profiler.failLeftOpen(left, "the end of `proceed`")
        }
        setOpaque(frame.savedCurrent)
        depth = frame.savedDepth
    }
    flushCounts(executionOpaque())
    for (i in top downTo f) {
        val fi = frames[i]!!
        val ci = fi.context!!
        // Off every thread with an execution open: listed here, where the sampler finds what waits, and a
        // line in this thread's log, which tells it the context changed. A listed one leaving with nothing
        // open gets its line too: the sampler may still count it from before. Listed before it is let go,
        // so a thread that takes it next finds it listed and writes its own line.
        if (ci.hasOpen()) park(ci)
        val listed = Strand.PARKED_ON.getOpaque(ci) != null
        ci.letGo(this)
        if (listed) note(ci)
        fi.context = null
    }
    val below = if (f == 0) own else frames[f - 1]!!.context!!
    // After the marks come off: a thread that finds the frame gone finds the mark gone too.
    OpSlot.FRAME_COUNT.setRelease(this, f)
    setContextOpaque(below)
}

/** Lets this strand go from [slot]'s thread: the mark comes off if it is that thread's. */
private fun Strand.letGo(slot: OpSlot) {
    if (Strand.ON.getAcquire(this) === slot) Strand.ON.setRelease(this, null)
}

/** Saves this thread's fine depth, and the fine label it showed, as [c] comes on. */
private fun OpSlot.pushFrame(c: Strand, byMount: Boolean, fine: Int) {
    if (frameCount == frames.size) frames = frames.copyOf(frameCount * 2)
    val f = frames[frameCount] ?: Frame().also { frames[frameCount] = it }
    f.context = c
    f.savedDepth = depth
    f.savedCurrent = fine
    f.remounts = 0
    f.byMount = byMount
    OpSlot.FRAME_COUNT.setRelease(this, frameCount + 1)
}

/** The frame [c] is in on this thread, or -1. */
private fun OpSlot.frameOf(c: Strand): Int {
    var i = frameCount - 1
    while (i >= 0 && frames[i]!!.context !== c) i--
    return i
}

/**
 * The fine label open on this thread over what its top context's frame saved, or null: read by a thread
 * taking that context over, while this one, between the coroutine's suspension and letting it go, runs
 * none of its work.
 */
private fun OpSlot.fineLeftOnTop(): Int? {
    val n = OpSlot.FRAME_COUNT.getAcquire(this) as Int
    val fs = frames
    if (n <= 0 || n > fs.size) return null
    val f = fs[n - 1] ?: return null
    val shown = getOpaque()
    return when {
        depth > f.savedDepth -> entered.getOrNull(depth - 1) ?: shown
        shown != f.savedCurrent -> shown
        else -> null
    }
}

/** Whether [c] is on top of this thread, put there by `mount()`. Read by another thread, to take [c] over. */
private fun OpSlot.onTopByMount(c: Strand): Boolean {
    val n = OpSlot.FRAME_COUNT.getAcquire(this) as Int
    val fs = frames
    if (n <= 0 || n > fs.size) return false
    val f = fs[n - 1] ?: return false
    return f.context === c && f.byMount
}

/**
 * Drops this thread's executions down to [bottom], each marked closed, none recorded: after a failure,
 * so the labels that follow are not billed to one left open.
 */
internal fun OpSlot.unwindTo(bottom: Execution?) {
    markAllClosed(executionOpaque(), bottom)
    flushCounts(executionOpaque())
    setExecutionOpaque(bottom)
}

/** Marks the executions from [top] down to [bottom], exclusive, closed. */
private fun markAllClosed(top: Execution?, bottom: Execution?) {
    var e = top
    var n = 0
    while (e != null && e !== bottom && n++ < MAX_UNWIND) {
        e.markClosed()
        e = e.parent
    }
}
