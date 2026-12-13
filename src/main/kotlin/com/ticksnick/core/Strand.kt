package com.ticksnick.core

import com.ticksnick.*
import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle

/**
 * A line of work in the program's logic: an async request that waits for its reply, a task handed to a pool.
 * It holds what it has open - its coarse executions, down to the one it was made under, which it never
 * closes - while it runs on a thread or waits on none.
 *
 * A strand is not a thread. A thread runs its own work until a strand is mounted on it: from [mount] to
 * [unmount], the ops the thread opens go to the strand, and a bare `op`, `enter` or `exit` acts on it. Many
 * strands take turns on one thread, and one strand runs on many threads over its life. Make a strand with
 * [strand] where the work starts. Its primitives are [mount] and [unmount].
 *
 * ```
 * val s = strand()          // under the op this thread is inside
 * s.mount { toJson(rows) }  // this thread's work, for the block, goes to s
 * s.open(QUERY)             // the query is out: QUERY opens in s; this thread goes on with its own work
 * s.close(QUERY)            // in the callback, on whatever thread runs it
 * ```
 *
 * Derivable from them, in `com.ticksnick`: `s.mount { }` and `s.op(op) { }`; and [open] and [close], members
 * so that Java finds them.
 *
 * **A strand is on one thread at a time**: work in parallel needs a strand for each part. **An op
 * closes as the last one open in its own strand**; closed anywhere else, the run fails, since its time
 * went to the wrong op. An op left open at `stop()` is named there.
 *
 * **Coroutines:** `op { }` and `mount { }` run on one thread, so keep suspend calls out of them, and
 * put [open] and [close] around a suspend call instead: a coroutine can resume on another thread, and
 * another coroutine can run on this one meanwhile.
 */
class Strand @PublishedApi internal constructor(
    /** [OWN], [MADE] or [COROUTINE]: what made it, and how a failure names it. */
    @JvmField @field:JvmSynthetic internal val kind: Int,
    /**
     * The execution it was made under: the parent of whatever it opens first. Another line of work opened
     * it, and only that one closes it. Null for none.
     */
    @JvmField @field:JvmSynthetic @PublishedApi internal val bottom: Execution?,
    /** For a thread's own work, its thread's slot, to name the thread by. */
    @JvmField @field:JvmSynthetic internal val slot: OpSlot? = null,
) {
    /**
     * Its innermost open execution. Always here, on a thread or off: a thread it is on reads and writes
     * it here (see [OpSlot.executionOpaque]), so nothing is copied when it comes on or goes off.
     */
    @JvmField @field:JvmSynthetic internal var innermost: Execution? = bottom

    /**
     * The slot it is on, or null. [mount] takes it by compare-and-set, so a strand is never on two threads
     * by hand. [resume] marks it with plain stores, a mark for the failure only: a coroutine's strand is for
     * a moment on the thread it resumes on and on the one still letting it go. What a thread saved when the
     * strand came on is in that thread's frames, not here.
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

    /** What [mount] returns, made on the first. */
    private var scope: StrandScope? = null

    /** What [resume] returns, made on the first. */
    private var resumeScope: StrandScope? = null

    /**
     * Mounts this strand on this thread until [unmount]: the ops the thread opens go to this strand, under its
     * innermost open op, and an `exit` closes what this strand has open, whichever thread opened it. For a
     * callback that works for the strand and calls code with ops inside it, `toJson(rows)` with its
     * `op(SERIALIZE) { }`: without it, they go to the callback thread's own work. At [unmount] the strand comes
     * off, keeping what it has open, and the thread is back in what it ran before.
     *
     * Unmounted on the thread it was mounted on: no suspend call in between. Kotlin's block form is
     * `s.mount { }`. The scope it returns is for Java's try-with-resources, `try (var m = s.mount()) { }`: its
     * `close()` is [unmount]; Kotlin ignores it.
     *
     * A strand on another thread now cannot come on this one: that fails the run, and the scope returned
     * does nothing. A fine op stays in one strand: one open on this thread as the strand comes on, or one
     * left open at [unmount], fails the run. A failure is never thrown.
     */
    fun mount(): StrandScope {
        if (!Profiler.slot().mount(this)) return StrandScope.REFUSED
        return scope ?: StrandScope(this, byResume = false).also { scope = it }
    }

    /**
     * Takes this strand off this thread, keeping what it has open, and puts back what the thread ran before
     * [mount]. Called on another thread than the one it was mounted on, it fails the run.
     */
    fun unmount() = Profiler.slot().takeOff(this, byResume = false)

    /**
     * Defined as `mount(); enter(op); unmount()`: opens an execution of [op] in this strand, from any thread,
     * and leaves the strand off this thread, waiting with [op] open until a [close], whichever thread calls it.
     * The calling thread's own work never goes into [op]. Coarse only: a fine op stays on one thread.
     *
     * It fails the run, and is never thrown, as [mount] does: when this strand is on another thread now, or
     * when a fine op is open on this thread. From Java an `int` that is not a coarse op throws
     * [IllegalArgumentException].
     */
    @JvmName("open")
    fun open(op: CoarseOp) {
        // From Java a handle is an int, and a fine one past the coarse ids would otherwise reach the
        // sampler's arrays and stop it.
        require(op.id in 0 until MAX_COARSE_TYPES) { "not a coarse operation: ${op.id}" }
        val slot = Profiler.slot()
        if (!slot.mount(this)) return
        try {
            slot.openCoarse(op.id, byEnter = true)
        } finally {
            slot.unmount(this)
        }
    }

    /**
     * Defined as `close(op, null)`: closes this strand's innermost execution, the one [open] opened, from any
     * thread, records its time, and keeps no key. Checked against [op], as [close] with a key is.
     */
    @JvmName("close")
    fun close(op: CoarseOp) {
        val slot = Profiler.slot()
        if (!slot.mount(this)) return
        try {
            slot.exitEntered(op.id)
        } finally {
            slot.unmount(this)
        }
    }

    /**
     * Defined as `mount(); exit(op, key); unmount()`: closes this strand's innermost execution, the one [open]
     * opened, from any thread, and records its time. When [key] is not null and the execution is among the 5
     * slowest on its row so far, it is kept under `key.toString()`, for the report to name:
     * `s.close(QUERY, request.id)`. A key whose `toString` throws is kept as `(the key threw X)`.
     *
     * Checked against [op], as `exit` is: with nothing open in the strand it is ignored and counted, and the
     * run fails at `stop()` if [op] is still open somewhere then; any other mismatch fails the run at once. It
     * fails the run, too, as [mount] does. A failure is never thrown.
     */
    @JvmName("close")
    fun close(op: CoarseOp, key: Any?) {
        val slot = Profiler.slot()
        if (!slot.mount(this)) return
        try {
            slot.exitEntered(op.id, key)
        } finally {
            slot.unmount(this)
        }
    }

    /**
     * Puts this strand on the calling thread until [StrandScope.close], for an adapter whose two hooks are
     * not one block: a coroutine's resume and suspend.
     *
     * It takes the strand over from another thread that put it on with `resume()` and has not taken it
     * off yet: a coroutine can resume on a second thread before the first has finished suspending. The
     * first thread runs none of the work by then, and its own late [StrandScope.close] puts back only that
     * thread. So a strand must stay one line of work: two at once would pass it back and forth.
     */
    internal fun resume(): StrandScope {
        if (!Profiler.slot().mount(this, byResume = true)) return StrandScope.REFUSED
        return resumeScope ?: StrandScope(this, byResume = true).also { resumeScope = it }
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
 * What [Strand.mount] returns, for Java's try-with-resources: `close()` is [Strand.unmount]. Close it on the
 * thread that mounted the strand. A refused `mount` returns one whose `close()` does nothing.
 */
class StrandScope internal constructor(private val strand: Strand?, private val byResume: Boolean) : AutoCloseable {
    /** Takes the strand off this thread, and puts back what the thread ran before it. */
    override fun close() {
        val c = strand ?: return
        Profiler.slot().takeOff(c, byResume)
    }

    internal companion object {
        /** For a strand that could not be put on: there is nothing to take off. */
        val REFUSED = StrandScope(null, byResume = false)
    }
}
