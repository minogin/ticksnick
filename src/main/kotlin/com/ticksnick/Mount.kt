package com.ticksnick

/** The furthest [OpSlot.unwindTo] walks: past the depth any program nests, short of a cycle. */
internal const val MAX_UNWIND = 1 shl 16

/** Strands one on another a thread holds room for before its frames grow. */
internal const val MOUNT_FRAMES = 4

/**
 * A thread's own work, outside any strand: its context, made with its slot. Not a strand to the user: it never
 * leaves its thread, `currentStrand()` never hands it out, and `mount` refuses it.
 */
@PublishedApi
internal const val OWN = 0

/** A strand made by `strand()`, mounted on a thread by `mount` and moved between threads by hand. */
@PublishedApi
internal const val MADE = 2

/** A coroutine's own strand, put on and taken off a thread at each of its switches. */
@PublishedApi
internal const val COROUTINE = 3

/** How a failure names a coroutine's strand, which its kind cannot say. */
internal fun interface StrandName {
    fun describe(): String
}


/** Whether an execution of its own is open in this strand: one it opened, above the one it was made under. */
internal fun Strand.hasOpen(): Boolean {
    val x = Strand.INNERMOST.getOpaque(this) as Execution?
    return x != null && x !== bottom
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

    /** Times it was put on again while on top, `mount` inside `mount`: each comes off before it does. */
    @JvmField var remounts: Int = 0

    /** Put on by `resume()`, so another thread's `resume()` may take it over. */
    @JvmField var byResume: Boolean = false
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
 * thread is inside. A strand made by `strand()` on another thread is taken over: a strand is where it was
 * last put on, and the thread it left goes on in what it ran below it (see [takeBack]). A callback that runs
 * before the thread that registered it has left its `mount { }` block is that. False, and the run fails,
 * when [c] is on this thread already under another strand, or for a coroutine's strand on another thread -
 * but for the hand-over a `resume()` [byResume] may make, see [Strand.resume]. A thread's own work is never
 * mounted: it is not a strand, and no `on` marks it.
 */
@PublishedApi
internal fun OpSlot.mount(c: Strand, byResume: Boolean = false): Boolean {
    if (context === c && frameCount > 0) {
        if (c.kind == MADE) takeBack(c)
        frames[frameCount - 1]!!.remounts++
        return true
    }
    val taken = when {
        c.kind == OWN -> false
        byResume -> c.markOn(this)
        c.kind == MADE -> c.takeOver(this)
        else -> Strand.ON.compareAndSet(c, null, this)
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
    pushFrame(c, byResume, fine)
    setContextOpaque(c)
    // Back from waiting: the sampler counts it on no thread until it reads this, then leaves it to the walk.
    if (Strand.PARKED_ON.getOpaque(c) != null) note(c)
    return true
}

/** Marks this strand on [slot], taking it from any other thread. False when it is on [slot] already, under another strand. */
private fun Strand.takeOver(slot: OpSlot): Boolean {
    while (true) {
        val o = Strand.ON.getAcquire(this) as OpSlot?
        if (o === slot) return false
        if (Strand.ON.compareAndSet(this, o, slot)) return true
    }
}

/**
 * Marks [c], a strand made by `strand()` and on top of this thread, on this thread again when another thread took
 * it and has let it go since: this thread goes on in it, one step after the other thread's. While another thread
 * has it, the strand would run on two threads at once, so the run fails, and [type], the op opened ([opened]) or
 * closed, is named.
 */
@PublishedApi
internal fun OpSlot.takeBack(c: Strand, type: Int = -1, opened: Boolean = true) {
    val o = Strand.ON.getAcquire(c) as OpSlot?
    if (o === this) return
    if (o == null && Strand.ON.compareAndSet(c, null, this)) {
        // Back from waiting: the sampler counts it on no thread until it reads this.
        if (Strand.PARKED_ON.getOpaque(c) != null) note(c)
        return
    }
    if (type >= 0) Profiler.failRunsElsewhere(c, type, this, opened) else Strand.ON.setRelease(c, this)
}

/**
 * Checks, at a coarse boundary on this thread, that its top strand is still its own: see [takeBack]. One read and
 * a compare for a strand made by `strand()`, nothing more for a thread's own work.
 */
@PublishedApi
internal fun OpSlot.holdTop(type: Int, opened: Boolean) {
    val c = context
    if (c.kind == MADE && Strand.ON.getOpaque(c) !== this) takeBack(c, type, opened)
}

/**
 * The context the sampler counts this thread in: its top one, or, when another thread has taken that strand from
 * it, the first one below that is still this thread's. Read by the sampler, as [onTopByResume] reads the frames.
 */
internal fun OpSlot.sampledContext(top: Strand): Strand {
    if (top.kind != MADE || Strand.ON.getOpaque(top) === this) return top
    val n = OpSlot.FRAME_COUNT.getAcquire(this) as Int
    val fs = frames
    var i = minOf(n, fs.size) - 2
    while (i >= 0) {
        val c = fs[i]?.context
        if (c != null && (c.kind != MADE || Strand.ON.getOpaque(c) === this)) return c
        i--
    }
    return own
}

/**
 * Marks [c] on this thread for a `resume()`. Refused when it is on another thread by `mount`, or by a
 * `resume()` not on top there: two lines of work in one context. On top there by `resume()`, it is a
 * coroutine resumed here before that thread has let it go, which runs none of its work by now: taken.
 * That thread still shows what the coroutine left open as it suspended, which must hold no fine op: its
 * `op` block, ending here, will put that thread's label back before that thread can look.
 */
private fun Strand.markOn(slot: OpSlot): Boolean {
    while (true) {
        val o = Strand.ON.getAcquire(this) as OpSlot?
        if (o == null) break
        if (o.onTopByResume(this)) {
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

/** Takes [c] off this thread at the end of a `mount { }` block, on the thread it began on. See [takeOff]. */
@PublishedApi
internal fun OpSlot.unmount(c: Strand) {
    if (Thread.currentThread().threadId() != threadId) {
        // A coroutine moved the block to another thread: this slot is not that thread's to write.
        Profiler.failMoved(c, this)
        return
    }
    takeOff(c, byResume = false)
}

/**
 * Takes [c] off this thread, the calling one, and puts back the strand below it. A fine label opened
 * while [c] was on must be closed by now, since a fine op stays in one strand - at a coroutine's
 * suspension, [suspending], as at [Strand.unmount]. [c] keeps its innermost; nothing of it is written
 * but its mark, and that only while the mark is this thread's: another thread's `resume()` may have taken
 * it meanwhile.
 */
@PublishedApi
internal fun OpSlot.takeOff(c: Strand, byResume: Boolean, suspending: Boolean = false) {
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
    // A `mount()` inside the block was never unmounted: taken off too.
    if (f < top) Profiler.failMountLeftOn(c, context)
    if (depth > frame.savedDepth || getOpaque() != frame.savedCurrent) {
        // Closed here, on the thread that opened it; its `exit` elsewhere finds nothing open, and is ignored.
        val left = Profiler.nameOf(if (depth > frame.savedDepth) enteredAt(depth - 1) else getOpaque())
        when {
            suspending -> Profiler.failFineSwitch(left, c.describe(), suspended = true)
            byResume -> Profiler.failLeftOpen(left, "`close()` of `resume()`", "exitFine")
            else -> Profiler.failLeftOpen(left, "`unmount()`", "exitFine")
        }
        setOpaque(frame.savedCurrent)
        depth = frame.savedDepth
    }
    // The calls so far go to what the sampler counts this thread in: another thread may have taken the strand.
    flushCounts(Strand.INNERMOST.getOpaque(sampledContext(context)) as Execution?)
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
private fun OpSlot.pushFrame(c: Strand, byResume: Boolean, fine: Int) {
    if (frameCount == frames.size) frames = frames.copyOf(frameCount * 2)
    val f = frames[frameCount] ?: Frame().also { frames[frameCount] = it }
    f.context = c
    f.savedDepth = depth
    f.savedCurrent = fine
    f.remounts = 0
    f.byResume = byResume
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
        depth > f.savedDepth -> fineStack.let { st -> if (depth - 1 < st.size) st[depth - 1].toInt() else shown }
        shown != f.savedCurrent -> shown
        else -> null
    }
}

/** Whether [c] is on top of this thread, put there by `resume()`. Read by another thread, to take [c] over. */
private fun OpSlot.onTopByResume(c: Strand): Boolean {
    val n = OpSlot.FRAME_COUNT.getAcquire(this) as Int
    val fs = frames
    if (n <= 0 || n > fs.size) return false
    val f = fs[n - 1] ?: return false
    return f.context === c && f.byResume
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

/**
 * [unwindTo] for [c], a strand not on top of this thread, [top] its innermost: its executions down to [bottom]
 * marked closed, none recorded, unless another thread changed it meanwhile.
 */
internal fun OpSlot.unwindStrand(c: Strand, top: Execution?, bottom: Execution?) {
    markAllClosed(top, bottom)
    if (Strand.INNERMOST.compareAndSet(c, top, bottom)) tellSampler(c)
}

/**
 * Tells the sampler that [c], not on top of this thread, has changed: listed here with an execution open, and a
 * line in this thread's log if it is listed anywhere, as [takeOff] does. On a thread or not, it does no harm: the
 * sampler reads [c] itself and counts it waiting only while it is on none.
 */
internal fun OpSlot.tellSampler(c: Strand) {
    if (c.hasOpen()) park(c)
    if (Strand.PARKED_ON.getOpaque(c) != null) note(c)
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
