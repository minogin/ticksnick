package com.ticksnick

/*
 * TickSnick's primitives: what no other part of the API can be written with. Here, and the members of [Strand]:
 *
 *   strand(parent)          a strand made under an execution, or under nothing
 *   currentStrand()         the strand mounted on this thread now, or null
 *   currentExecution()      the execution this thread is inside
 *   s.mount() / unmount()   this thread's work goes to strand s, from one to the other
 *   enter(op) / exit(op)    where this thread's work in a coarse op begins and ends;
 *   exit(op, key)           keeping a key if slow
 *   enterFine / exitFine    a fine op's start and end in two places, not one block
 *   s.open(op) / close(op)  a step of strand s, from any thread, which puts s on none; close with a key too
 *
 * An optional argument is a default of its function, never a second function: `strand()` is `strand(parent)`
 * with its default. Everything else - `op { }`, `s.mount { }`, `s.op { }`, `s.opAsync { }` - is derivable from
 * these, each with its spelling in primitives, in Derivable.kt; `s.opAsync`, a member so Java finds it, in Strand.kt. The session - registering ops, `start`, `stop` - is in `Profiler`, which
 * also carries Java's form of everything here.
 */

/**
 * A strand made under [parent], for work that runs apart from the thread making it: the first op it opens
 * is a fork of [parent]. A null [parent] places it under nothing: the first op it opens is a root op.
 *
 * [parent] defaults to `currentExecution()`, the execution this thread is inside now: `op(BATCH) { val request =
 * strand() }` puts the request under `BATCH`. Call it so on the thread that is inside the parent; called
 * anywhere else - a callback, say - it reads whatever that thread is inside, often nothing. Java:
 * `Profiler.strand()`, `Profiler.strand(parent)`.
 *
 * A virtual thread needs none: it is under the execution its starter was inside, unless it was started with
 * `inheritInheritableThreadLocals(false)`.
 */
fun strand(parent: Execution? = currentExecution()): Strand = if (Labels.OFF) Strand.NONE else Strand(MADE, parent)

/**
 * The strand mounted on this thread now, or null when none is: then the thread runs its own work, which is
 * not a strand. It reads this thread only, so it does not follow a strand to another thread: a callback or a
 * pool task starts on a thread with none mounted. It is for code that hands work over: read it there, before
 * the hand-over, carry the strand into the callback, and mount it where the work runs, `s.mount { }`. Java:
 * `Profiler.currentStrand()`.
 */
fun currentStrand(): Strand? {
    if (Labels.OFF) return null
    val slot = Profiler.slot()
    val c = slot.context
    return if (c === slot.own) null else c
}

/**
 * The coarse execution this thread is inside now, or null: the parent to pass to `strand(parent)` for work
 * that starts here and runs apart from this thread.
 *
 * Call it on the thread that is inside the parent. It reads the thread, so inside a coroutine it gives what
 * the thread is inside now. On a virtual thread with nothing open it is the one the thread was started in.
 * Java: `Profiler.currentExecution()`.
 */
fun currentExecution(): Execution? = if (Labels.OFF) null else Profiler.slot().executionOpaque()

/**
 * Enters the coarse op [op] until a matching [exit]: where this thread's work in it begins, in the strand
 * mounted on the thread, or with none in the thread's own work. For a boundary of two callbacks rather than a
 * block, which is most of what third-party code offers. From Java an `int` that is not a coarse op throws
 * [IllegalArgumentException].
 *
 * **There is no `finally` here**, so a body that throws leaves the execution open, and everything the
 * thread does afterwards is billed to it. See `Profiler.expectBalanced()`. Java: `Profiler.enterCoarse(op)`.
 */
fun enter(op: CoarseOp) {
    if (Labels.OFF) return
    // From Java a handle is an int, and a fine one past the coarse ids would otherwise reach the
    // sampler's arrays and stop it.
    require(op.id in 0 until MAX_COARSE_TYPES) { "not a coarse operation: ${op.id}" }
    Profiler.slot().openCoarse(op.id, byEnter = true)
}

/**
 * Closes the innermost execution of what this thread runs now - the strand mounted on it, or its own work -
 * the one [enter] opened, and records its time; keeps [key] when it is not null and the execution is among
 * the 5 slowest on its row so far. [key] defaults to null, which keeps none. Checked against [op]: with
 * nothing open it is ignored and counted, and the run fails at `stop()` if a thread is still inside [op] then;
 * [op] still open in a strand on no thread is a warning - except, in a strand, the op the strand was made under, which fails the run at once; any other mismatch fails
 * the run at once. A failure is never thrown. Java: `Profiler.exitCoarse(op)`,
 * `Profiler.exitCoarse(op, key)`.
 */
fun exit(op: CoarseOp, key: Any? = null) {
    if (Labels.OFF) return
    val slot = Profiler.slot()
    if (key == null) slot.exitEntered(op.id) else slot.exitEntered(op.id, key)
}

/**
 * Enters the fine op [op] on this thread until a matching [exitFine]: for a fine op whose start and end are in
 * two places of the code, not one block - a host's "before" and "after" callbacks, or two methods of your own.
 * **Not for normal use: where the op is one block, use `op(op) { }`**, which records the same for much less. The
 * pair is the expensive fine form: it keeps a stack per thread, looks the thread up twice and checks the close.
 * Beside a host's callback, which costs more itself, that does not matter; around a short op of your own it does.
 * [times] is how many units of the op the boundary holds, 1 by default; see `op(op, times) { }`.
 *
 * **There is no `finally` here, so a body that throws leaves the op set**, and every later sample on this
 * thread is billed to it, a plausible wrong number. `Profiler.expectBalanced()` finds it and fails the run,
 * and an op still open at `stop()` is a warning. A library's "after" callback is often not inside a
 * `finally`, so this is not hypothetical. Java: `Profiler.enterFine(op)`, `Profiler.enterFine(op, times)`.
 */
fun enterFine(op: FineOp, times: Int = 1) {
    if (Labels.OFF) return
    val s = Profiler.slot()
    val prev = s.pathOpaque()
    s.pushEntered(op.id, prev)
    s.setPath(finePath(prev, op.id))
    // One unit takes the plain count, which writes nothing for batches.
    if (times == 1) s.count(op.id) else s.count(op.id, times)
}

/**
 * Leaves the fine op [op] that [enterFine] entered on this thread, restoring what the thread was inside before
 * it. Not for normal use, as [enterFine] says.
 *
 * **It takes what you are closing, and that is not symmetry for its own sake.** A no-argument form could not
 * tell a correct unwind from a crossed one: `enterFine(a); enterFine(b); exitFine(); exitFine()` closes `b`
 * then `a` whether or not that is what the code meant. Naming the op lets the library check, and a mismatch is
 * the same fault as a leak: an op ends up covering work that was never inside it, and the number that comes
 * out is plausible rather than obviously wrong.
 *
 * A mismatch fails the run, and is never thrown - throwing would turn a measurement problem into a crash in
 * somebody else's process - and it still unwinds, so one mistake does not cascade into every op after it.
 *
 * With nothing open, it is ignored: the slot is empty before and after, so no time goes to a wrong op. It
 * is counted, though, and if [op] is still open somewhere when the session stops, it was entered in one
 * thread and exited in another, and the run fails then. Java: `Profiler.exitFine(op)`.
 */
fun exitFine(op: FineOp) {
    if (Labels.OFF) return
    val s = Profiler.slot()
    val id = op.id
    val current = s.getOpaque()
    val top = s.depth - 1
    // The common case in one pass: the op is what the thread is in, and the last `enterFine` opened it.
    if (current != id || top < 0 || s.enteredAt(top) != id) {
        Profiler.fineExitRare(s, id, current)
        return
    }
    s.depth = top
    s.setPath(s.prevAt(top))
}
