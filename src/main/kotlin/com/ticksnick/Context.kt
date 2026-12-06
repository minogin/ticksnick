package com.ticksnick

import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle

/** The furthest [OpSlot.unwindTo] walks: past the depth any program nests, short of a cycle. */
internal const val MAX_UNWIND = 1 shl 16

/** Contexts one on another a thread holds room for before its frames grow. */
internal const val MOUNT_FRAMES = 4

/** A thread's own context, the one it starts with. */
@PublishedApi
internal const val OWN = 0

/** A context made by `within`, for one task working within an execution it borrowed. */
@PublishedApi
internal const val WITHIN = 1

/** A context made by `newContext`, carried across threads by hand with `using`. */
@PublishedApi
internal const val NEW = 2

/** A coroutine's own context, put on and taken off a thread at each of its switches. */
@PublishedApi
internal const val COROUTINE = 3

/** How a failure names the strand a context belongs to, when the context cannot say it from its kind. */
internal fun interface StrandName {
    fun describe(): String
}

/**
 * Everything one line of work has open: its coarse executions, the innermost and its parents, down
 * to the one it borrowed, if any, which it never closes.
 *
 * Every thread has one of its own. Work that runs within an execution of another thread gets one for
 * its run, from [within]. A line of work that moves between threads - an async request whose stages
 * run on different pools - gets one from [Profiler.newContext], and takes it onto each thread it runs
 * on with [using], for the length of a block; [end] ends it.
 *
 * **A label closes as the last one open in its own context**, and a context closes everything it
 * opened before it ends. A label closed anywhere else, or left open when its context ends, fails the
 * run: its time went to the wrong label.
 *
 * A context is on one thread at a time, but for the hand-over of [mount].
 */
class Context @PublishedApi internal constructor(
    /** [OWN], [WITHIN], [NEW] or [COROUTINE]: what made it, and how a failure names it. */
    @JvmField @field:JvmSynthetic internal val kind: Int,
    /**
     * The execution it borrowed: the parent of whatever it opens first. Another context opened it, and
     * only that one closes it. Null for none.
     */
    @JvmField @field:JvmSynthetic @PublishedApi internal val bottom: Execution?,
    /** For a thread's own context, its thread's slot, to name the thread by. */
    @JvmField @field:JvmSynthetic internal val slot: OpSlot? = null,
) {
    /**
     * Its innermost open execution. Always here, on a thread or off: a thread it is on reads and writes
     * it here (see [OpSlot.executionOpaque]), so nothing is copied when it comes on or goes off.
     */
    @JvmField @field:JvmSynthetic internal var innermost: Execution? = bottom

    /**
     * The slot it is on, or null. `using` takes it by compare-and-set, so a context is never on two
     * threads by hand. `mount()` marks it with plain stores, a mark for the failure only: a coroutine's
     * context is for a moment on the thread it resumes on and on the one still letting it go. What a
     * thread saved when the context came on is in that thread's frames, not here.
     */
    @JvmField @field:JvmSynthetic internal var on: OpSlot? = null

    /** The slot whose list of contexts set down holds it, or null; see [OpSlot.park]. */
    @JvmField @field:JvmSynthetic internal var parkedOn: OpSlot? = null

    /**
     * The innermost execution the sampler counts open in this context on no thread, and the sampler that
     * does ([countedBy]): what it takes out of its tables when the context comes back or moves on. Written
     * and read only by the sampling thread.
     */
    @JvmField @field:JvmSynthetic internal var countedTop: Execution? = null
    @JvmField @field:JvmSynthetic internal var countedBy: Any? = null

    /** For a [COROUTINE] context, what names its coroutine in a failure; read only when one is written. */
    @JvmField @field:JvmSynthetic internal var strand: StrandName? = null

    /** What [mount] returns, made on the first. */
    private var handle: Mount? = null

    /**
     * Puts this context on the calling thread until [Mount.close], for an adapter whose two hooks are not
     * one block: a coroutine's resume and suspend, a framework's before and after. Prefer [using].
     *
     * It takes the context over from another thread that put it on with `mount()` and has not taken it
     * off yet: a coroutine can resume on a second thread before the first has finished suspending. The
     * first thread runs none of the work by then, and its own late [Mount.close] puts back only that
     * thread. So a context must stay one line of work: two at once would pass it back and forth.
     */
    fun mount(): Mount {
        val slot = Profiler.slot()
        if (!slot.mount(this, byMount = true)) return Mount.REFUSED
        return handle ?: Mount(this).also { handle = it }
    }

    /**
     * Ends this context: whatever it opened must be closed by now. A label still open fails the run, as
     * it would at the end of `within`: from its missed `exit` on, its time went to it. Call it where the
     * line of work is over, off every thread.
     */
    fun end() = finish(byEnd = true)

    /**
     * Ends this context, as [end] does: by `end()` [byEnd], or at the end of its strand, a coroutine's,
     * which the failure for a label left open names instead.
     */
    internal fun finish(byEnd: Boolean) {
        val left = Profiler.leftOpen(innermost, bottom) ?: return
        Profiler.failLeftOpen(left, if (byEnd) "`end()` of ${describe()}" else "the end of ${describe()}")
        val slot = Profiler.slot()
        if (slot.context === this) slot.unwindTo(bottom)
        else {
            // Read before it closes: a list let go of it once nothing is open in it, but the sampler counts
            // it open until it reads the line.
            val listed = Context.PARKED_ON.getOpaque(this) != null
            markAllClosed(innermost, bottom)
            innermost = bottom
            if (listed) slot.note(this)
        }
    }

    /** Takes a context off the thread that closes it, the thread it was put on. */
    class Mount internal constructor(private val context: Context?) : AutoCloseable {
        override fun close() {
            val c = context ?: return
            Profiler.slot().takeOff(c, byMount = true)
        }

        internal companion object {
            /** For a mount that was refused: there is nothing to take off. */
            val REFUSED = Mount(null)
        }
    }

    internal companion object {
        @JvmStatic
        val ON: VarHandle = MethodHandles.lookup().findVarHandle(Context::class.java, "on", OpSlot::class.java)

        /** [innermost], for the thread it is on and for the sampler. */
        @JvmStatic
        val INNERMOST: VarHandle = MethodHandles.lookup().findVarHandle(Context::class.java, "innermost", Execution::class.java)

        /** [parkedOn], for the slots that list it and the sampler. */
        @JvmStatic
        val PARKED_ON: VarHandle = MethodHandles.lookup().findVarHandle(Context::class.java, "parkedOn", OpSlot::class.java)
    }
}

/** Whether an execution of its own is open in this context: one it opened, above the one it borrowed. */
internal fun Context.hasOpen(): Boolean {
    val x = Context.INNERMOST.getOpaque(this) as Execution?
    return x != null && x !== bottom
}

/** A context put on a thread, with what its mount saved, put back when it comes off. Made once per depth, reused. */
internal class Frame {
    @JvmField var context: Context? = null

    /** The thread's hand-placed fine labels: one entered after and still open when the context comes off crossed it. */
    @JvmField var savedDepth: Int = 0

    /**
     * The fine label the thread showed as the context came on: none, unless a fine op was open across
     * the switch, which fails the run. Put back as it comes off, so the strand below goes on as it was.
     */
    @JvmField var savedCurrent: Int = NO_OP

    /** Times it was put on again while on top, `using` inside `using`: each comes off before it does. */
    @JvmField var remounts: Int = 0

    /** Put on by `mount()`, so another thread's `mount()` may take it over. */
    @JvmField var byMount: Boolean = false
}

/** How a failure names a context's strand: `thread 'main'`, `a task working within 'search'`, `coroutine#5 launched in 'x'`. */
internal fun Context.describe(): String = when (kind) {
    OWN -> describeThread(slot?.thread?.get())
    WITHIN -> "a task working within ${bottom?.let { code(Profiler.coarseNameOf(it.type)) } ?: "no op"}"
    COROUTINE -> strand?.describe() ?: "a coroutine"
    else -> "the context made by `newContext`"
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
 * Runs [body] on this thread as a task working within [parent], an execution of another thread: what
 * it opens is placed under [parent], and the samples that catch it count in [parent] too.
 *
 * [parent] comes from [Profiler.currentExecution] on the thread that hands the work over. The task
 * gets a context of its own, which borrows [parent] and never closes it; anything it opens must be
 * closed by the end of the block, and [parent] must stay open until then - wait for the task inside
 * the block that started it. Null means the task runs within nothing.
 *
 * `Executor.propagating()` does this for every task of a pool.
 */
inline fun <T> within(parent: Execution?, body: () -> T): T {
    val slot = Profiler.slot()
    val c = Context(WITHIN, parent)
    slot.mount(c)
    try {
        return body()
    } finally {
        slot.unmount(c)
    }
}

/**
 * Runs [body] on this thread with [context] on it: what the block opens goes to [context], and an
 * `exit` here closes what [context] has open, whichever thread opened it. Taking it off at the end
 * keeps what it has open in it, for the next thread; [Context.end] ends it.
 */
inline fun <T> using(context: Context, body: () -> T): T {
    val slot = Profiler.slot()
    val mounted = slot.mount(context)
    try {
        return body()
    } finally {
        if (mounted) slot.unmount(context)
    }
}

/**
 * Puts [c] on this thread: saves the thread's fine depth in a frame, and makes [c]'s innermost what the
 * thread is inside. False, and the run fails, when [c] is on another thread already: a context is one
 * line of work, on one thread at a time - but for the hand-over a `mount()` [byMount] may make, see
 * [Context.mount].
 */
@PublishedApi
internal fun OpSlot.mount(c: Context, byMount: Boolean = false): Boolean {
    if (context === c && frameCount > 0) {
        frames[frameCount - 1]!!.remounts++
        return true
    }
    val taken = when {
        c.kind == WITHIN -> true.also { c.on = this }
        byMount -> c.markOn(this)
        else -> Context.ON.compareAndSet(c, null, this)
    }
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
    if (Context.PARKED_ON.getOpaque(c) != null) note(c)
    return true
}

/**
 * Marks [c] on this thread for a `mount()`. Refused when it is on another thread by `using`, or by a
 * `mount()` not on top there: two lines of work in one context. On top there by `mount()`, it is a
 * coroutine resumed here before that thread has let it go, which runs none of its work by now: taken.
 * That thread still shows what the coroutine left open as it suspended, which must hold no fine op: its
 * `op` block, ending here, will put that thread's label back before that thread can look.
 */
private fun Context.markOn(slot: OpSlot): Boolean {
    while (true) {
        val o = Context.ON.getAcquire(this) as OpSlot?
        if (o == null) break
        if (o.onTopByMount(this)) {
            o.fineLeftOnTop()?.let { Profiler.failFineSwitch(Profiler.nameOf(it), describe(), suspended = true) }
            break
        }
        if (o === slot) return false
        // That thread may have let it go since `on` was read, its mark off before its frame: look again.
        if (Context.ON.getAcquire(this) === o) return false
    }
    Context.ON.setRelease(this, slot)
    return true
}

/** Takes [c] off this thread at the end of a `within` or `using` block, on the thread it began on. See [takeOff]. */
@PublishedApi
internal fun OpSlot.unmount(c: Context) {
    if (Thread.currentThread().threadId() != threadId) {
        // A coroutine moved the block to another thread: this slot is not that thread's to write.
        Profiler.failMoved(c, this)
        return
    }
    takeOff(c, byMount = false)
}

/**
 * Takes [c] off this thread, the calling one, and puts back the context below it. A `within` context
 * ends here, so whatever it opened must be closed; a fine label opened while [c] was on must be closed
 * by now, since a fine op stays in one strand - at a coroutine's suspension, [suspending], as at the
 * end of a block. [c] keeps its innermost; nothing of it is written but its mark, and that only while
 * the mark is this thread's: another thread's `mount()` may have taken it meanwhile.
 */
@PublishedApi
internal fun OpSlot.takeOff(c: Context, byMount: Boolean, suspending: Boolean = false) {
    val f = frameOf(c)
    if (f < 0) {
        // Not on this thread: taken off already, or a `mount()` closed on a thread it was not put on.
        val o = c.on
        if (byMount && o != null) Profiler.failMoved(c, o)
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
            c.kind == WITHIN -> Profiler.failLeftOpen(left, "the end of `within`")
            byMount -> Profiler.failLeftOpen(left, "`close()` of `mount()`")
            else -> Profiler.failLeftOpen(left, "the end of `using`")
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
        var listed = false
        if (ci.kind != WITHIN) {
            if (ci.hasOpen()) park(ci)
            listed = Context.PARKED_ON.getOpaque(ci) != null
        }
        ci.letGo(this)
        if (listed) note(ci)
        fi.context = null
    }
    val below = if (f == 0) own else frames[f - 1]!!.context!!
    // After the marks come off: a thread that finds the frame gone finds the mark gone too.
    OpSlot.FRAME_COUNT.setRelease(this, f)
    setContextOpaque(below)
}

/** Lets this context go from [slot]'s thread: a `within` context ends, and the mark comes off if it is that thread's. */
private fun Context.letGo(slot: OpSlot) {
    if (kind == WITHIN) {
        val left = Profiler.leftOpen(innermost, bottom)
        if (left != null) {
            Profiler.failLeftOpen(left, "the end of `within`")
            markAllClosed(innermost, bottom)
        }
        innermost = bottom
        on = null
    } else if (Context.ON.getAcquire(this) === slot) {
        Context.ON.setRelease(this, null)
    }
}

/** Saves this thread's fine depth, and the fine label it showed, as [c] comes on. */
private fun OpSlot.pushFrame(c: Context, byMount: Boolean, fine: Int) {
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
private fun OpSlot.frameOf(c: Context): Int {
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
private fun OpSlot.onTopByMount(c: Context): Boolean {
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
