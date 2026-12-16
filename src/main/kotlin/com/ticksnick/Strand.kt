package com.ticksnick

import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.util.concurrent.CompletableFuture
import java.util.function.Supplier

/**
 * A line of work in the program's logic: an async request that waits for its reply, a task handed to a pool.
 * It holds what it has open - its coarse executions, down to the one it was made under, which it never
 * closes - while it runs on a thread or waits on none.
 *
 * A strand is not a thread. A thread runs its own work until a strand is mounted on it: from [mount] to
 * [unmount], the ops the thread opens go to the strand, and a bare `op`, `enter` or `exit` acts on it. Many
 * strands take turns on one thread, and one strand runs on many threads over its life. Make a strand with
 * [strand] where the work starts. Its primitives are [mount] and [unmount], and [open] and [close].
 *
 * ```
 * val s = strand()          // under the op this thread is inside
 * s.mount { toJson(rows) }  // this thread's work, for the block, goes to s
 * s.open(QUERY)             // the query is out: QUERY opens in s; this thread goes on with its own work
 * s.close(QUERY)            // in the callback, on whatever thread runs it
 * ```
 *
 * [mount] and [unmount] say which line of work a thread's work goes to; [open] and [close] mark a step of the
 * strand itself, from any thread, and put it on none. Derivable from them, in Derivable.kt: `s.mount { }` and
 * `s.op(op) { }`; and here, [opAsync], an async call timed in the strand.
 *
 * **A strand is on one thread at a time**: work in parallel needs a strand for each part. A thread that mounts a
 * strand made by `strand()` that another thread has takes it over, and the thread it left goes on in what it ran
 * below it. **An op
 * closes as the last one open in its own strand**; closed anywhere else, the run fails, since its time
 * went to the wrong op. An op left open at `stop()` is named there.
 *
 * **Coroutines:** `op { }` and `mount { }` run on one thread, so keep suspend calls out of them, and
 * put [open] and [close] around a suspend call instead: a coroutine can resume on another thread, and
 * another coroutine can run on this one meanwhile.
 */
class Strand @PublishedApi internal constructor(
    /** [OWN], [MADE] or [COROUTINE]: what made it, and how a failure names it. */
    @JvmField @field:JvmSynthetic @PublishedApi internal val kind: Int,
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
     * A strand made by `strand()` that is on another thread now is taken over: a reply's callback may mount it
     * before the block that sent
     * the request has ended. That thread goes on in what it ran below the strand, and takes the strand back at its
     * next op in it if the strand is free by then; an op it opens or closes in the strand while this thread has it
     * fails the run, since the strand would run on two threads at once. A strand on this thread already, under
     * another one, cannot come on top: that fails the run, and the scope returned does nothing. A fine op stays in
     * one strand: one open on this thread as the strand comes on, or one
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
     * Opens an execution of [op] in this strand, under its innermost open op, from any thread, and puts the
     * strand on no thread: a step of the strand, which counts no work of its own. The calling thread's work
     * stays where it was. The strand is in [op] until a [close], whichever thread calls it: a thread that has
     * it mounted works in [op] meanwhile, and with none it waits in [op]. Coarse only: a fine op stays on one
     * thread. On a thread that has this strand mounted on top, it is that thread's `enter(op)`.
     *
     * Steps from two threads at the same moment are taken one after the other. From Java an `int` that is not a
     * coarse op throws [IllegalArgumentException].
     */
    @JvmName("open")
    fun open(op: CoarseOp) {
        // From Java a handle is an int, and a fine one past the coarse ids would otherwise reach the
        // sampler's arrays and stop it.
        require(op.id in 0 until MAX_COARSE_TYPES) { "not a coarse operation: ${op.id}" }
        val slot = Profiler.slot()
        if (slot.context === this && Strand.ON.getOpaque(this) === slot) slot.openCoarse(op.id, byEnter = true)
        else slot.openInStrand(this, op.id)
    }

    /**
     * Closes this strand's innermost execution, the one [open] opened, from any thread, and records its time;
     * like [open], it puts the strand on no thread and counts no work of its own. When [key] is not null and the
     * execution is among the 5 slowest on its row so far, it is kept under `key.toString()`, for the report to
     * name: `s.close(QUERY, request.id)`. [key] defaults to null, which keeps none. A key whose `toString` throws
     * is kept as `(the key threw X)`. On a thread that has this strand mounted on top, it is that thread's
     * `exit(op, key)`.
     *
     * Checked against [op], as `exit` is: with nothing open in the strand it is ignored and counted, and the
     * run fails at `stop()` if [op] is still open somewhere then - except the op the strand was made under,
     * which fails the run at once; any other mismatch fails the run at once. A failure is never thrown.
     */
    @JvmName("close")
    @JvmOverloads
    fun close(op: CoarseOp, key: Any? = null) {
        val slot = Profiler.slot()
        if (slot.context === this && Strand.ON.getOpaque(this) === slot) {
            if (key == null) slot.exitEntered(op.id) else slot.exitEntered(op.id, key)
        } else slot.closeInStrand(this, op.id, key)
    }

    /**
     * Defined as:
     * ```
     * open(op)
     * val reply = try { async.get() } catch (e: Throwable) { close(op); throw e }
     * return reply.whenComplete { _, _ -> close(op) }
     * ```
     * An async call timed in this strand: [op] is open from the request to the reply, and no thread is held
     * meanwhile. `s.opAsync(DOWNLOAD) { client.get(url) }`. The future returned completes after the close, so the
     * caller's next stage runs with [op] closed. The work in the caller's callbacks is not in [op]: for that, the
     * callback mounts the strand, `s.mount { }`. A throw from [async] is thrown on after the close, and a failed
     * reply fails the future returned, as without the op. A member, so Java finds it.
     */
    @JvmName("opAsync")
    fun <T> opAsync(op: CoarseOp, async: Supplier<CompletableFuture<T>>): CompletableFuture<T> {
        open(op)
        val reply = try {
            async.get()
        } catch (e: Throwable) {
            close(op)
            throw e
        }
        return reply.whenComplete { _, _ -> close(op) }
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
