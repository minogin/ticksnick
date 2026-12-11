package com.ticksnick.core

import com.ticksnick.*
import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle

/**
 * A line of work of its own: an async request that waits for its reply, a task handed to a pool. It
 * holds what it has open - its coarse executions, down to the one it was made under, which it never
 * closes - on a thread or waiting on none.
 *
 * Every thread has a strand of its own, [currentStrand] when nothing else is on it, and a bare `op`,
 * `enter` or `exit` acts on the strand on the thread now: the thread's own, or one [proceed] put there.
 * Make a strand with [strand] where the work starts, and mark it from any thread. Its primitives are
 * [enter], [exit] with a key, and [proceed], which [StrandScope.close] ends; [exit] without a key is that one with
 * a null key, a member too so that Java finds it.
 *
 * ```
 * val s = strand(currentExecution())   // under the op this thread is inside
 * s.enter(QUERY)                       // the query is out; this thread goes on with its own work
 * s.exit(QUERY)                        // in the callback, on whatever thread runs it
 * val p = s.proceed()                  // the ops this thread opens now go to s
 * try { toJson(rows) } finally { p.close() }
 * ```
 *
 * Derivable from them, in `com.ticksnick`: `s.proceed { }` and `s.op(op) { }`.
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
     * Puts this strand on this thread until [StrandScope.close]: the ops the thread opens go to this strand,
     * under its innermost open op, and an `exit` closes what this strand has open, whichever thread opened
     * it. For a callback that works for the strand and calls code with ops inside it, `toJson(rows)` with
     * its `op(SERIALIZE) { }`: without it, they go to the callback thread's own strand. At the close the
     * strand comes off, keeping what it has open, and the thread is back in the strand it was in before.
     *
     * Ended on the thread it began on: no suspend call in between. Java: `try (var p = s.proceed()) { }`;
     * Kotlin: `s.proceed { }`.
     *
     * A strand on another thread now cannot come on this one: that fails the run, and the scope returned
     * does nothing. A fine op stays in one strand: one open on this thread as the strand comes on, or one
     * left open at the close, fails the run. A failure is never thrown.
     */
    fun proceed(): StrandScope {
        if (!Profiler.slot().mount(this)) return StrandScope.REFUSED
        return scope ?: StrandScope(this, byMount = false).also { scope = it }
    }

    /**
     * Opens an execution of [op] in this strand, from any thread, and leaves the strand where it was: off
     * every thread, it waits with [op] open until an [exit], whichever thread calls it. The calling thread
     * goes on in its own strand. Coarse only: a fine op stays on one thread.
     *
     * It fails the run, and is never thrown, when this strand is on another thread now, or is another
     * thread's own strand. From Java an `int` that is not a coarse op throws [IllegalArgumentException].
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
        // A thread's own strand is always on its thread, though no compare-and-set marks it.
        if (kind == OWN || !ON.compareAndSet(this, null, slot)) {
            Profiler.failInUse(this, slot)
            return
        }
        val parent = innermost
        val e = Execution(op.id, parent, System.nanoTime(), slot.pathFor(parent, op.id, this), this, byEnter = true)
        INNERMOST.setOpaque(this, e)
        slot.setDown(this)
    }

    /**
     * Defined as `exit(op, null)`: closes this strand's innermost execution, the one [enter] opened, from any
     * thread, records its time, and keeps no key. Checked against [op], as [exit] with a key is.
     */
    @JvmName("exit")
    fun exit(op: CoarseOp) {
        val slot = Profiler.slot()
        if (slot.context === this) {
            slot.exitEntered(op.id)
            return
        }
        if (kind == OWN || !ON.compareAndSet(this, null, slot)) {
            Profiler.failInUse(this, slot)
            return
        }
        val e = innermost
        if (e == null || e === bottom || e.type != op.id || !e.byEnter) {
            // Closed wrong: named as on a thread, with the strand on it.
            slot.setDown(this)
            proceed { slot.exitEntered(op.id) }
            return
        }
        // As a thread's close: the innermost first, then the mark, then the span.
        INNERMOST.setOpaque(this, e.parent)
        e.markClosed()
        slot.recordSpan(e, System.nanoTime() - e.startNanos)
        slot.setDown(this)
    }

    /**
     * Closes this strand's innermost execution, the one [enter] opened, from any thread, and records its time.
     * When [key] is not null and the execution is among the 5 slowest on its row so far, it is kept under
     * `key.toString()`, for the report to name: `s.exit(QUERY, request.id)`. A key whose `toString` throws is
     * kept as `(the key threw X)`. Java: `s.exit(QUERY, key)`.
     *
     * Checked against [op]. With nothing open in the strand it is ignored and counted, and the run fails at
     * `stop()` if [op] is still open somewhere then; any other mismatch fails the run at once. A failure is
     * never thrown. It fails the run, too, when this strand is on another thread now, or is another thread's
     * own strand.
     */
    @JvmName("exit")
    fun exit(op: CoarseOp, key: Any?) {
        val slot = Profiler.slot()
        if (slot.context === this) {
            slot.exitEntered(op.id, key)
            return
        }
        if (kind == OWN || !ON.compareAndSet(this, null, slot)) {
            Profiler.failInUse(this, slot)
            return
        }
        val e = innermost
        if (e == null || e === bottom || e.type != op.id || !e.byEnter) {
            // Closed wrong: named as on a thread, with the strand on it.
            slot.setDown(this)
            proceed { slot.exitEntered(op.id) }
            return
        }
        // As a thread's close: the innermost first, then the mark, then the span, then the key.
        INNERMOST.setOpaque(this, e.parent)
        e.markClosed()
        val nanos = System.nanoTime() - e.startNanos
        val node = slot.recordSpan(e, nanos)
        if (key != null && node != null && nanos > node.slowFloor) keyOf { key }?.let { node.recordSlow(nanos, it) }
        slot.setDown(this)
    }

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

/**
 * What [Strand.proceed] returns: `close()` takes the strand off this thread and puts back the one that was on
 * it. Close it on the thread that called `proceed`. A refused `proceed` returns one whose `close()` does nothing.
 */
class StrandScope internal constructor(private val strand: Strand?, private val byMount: Boolean) : AutoCloseable {
    /** Takes the strand off this thread, and puts back the one that was on it. */
    override fun close() {
        val c = strand ?: return
        Profiler.slot().takeOff(c, byMount)
    }

    internal companion object {
        /** For a strand that could not be put on: there is nothing to take off. */
        val REFUSED = StrandScope(null, byMount = false)
    }
}
