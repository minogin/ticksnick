package com.ticksnick.core

import com.ticksnick.*

/*
 * TickSnick's primitives: what no other part of the API can be written with. Here, and the members of [Strand]:
 *
 *   strand(parent)        a strand made under an execution, or under nothing
 *   currentStrand()       the strand on this thread now
 *   currentExecution()    the execution this thread is inside
 *   s.enter(op)           a coarse op opened in strand s, from any thread
 *   s.exit(op, key)       and closed, keeping a key if slow; s.exit(op) is s.exit(op, null)
 *   s.proceed()           strand s put on this thread, until the scope's close()
 *   enter(op) / exit(op)  a fine op on this thread: a fine op has no strand
 *
 * Everything else - `op { }`, a bare coarse `enter` and `exit`, `strand()`, `s.proceed { }`, `s.op { }` - is
 * derivable from these and is in `com.ticksnick`, each with its spelling in primitives. The session -
 * registering ops, `start`, `stop` - is in `Profiler`, which also carries Java's form of everything here.
 */

/**
 * A strand made under [parent], for work that runs apart from the thread making it: the first op it opens
 * is a fork of [parent]. A null [parent] places it under nothing: the first op it opens is a top row.
 * Java: `Profiler.strand(parent)`.
 */
fun strand(parent: Execution?): Strand = Strand(MADE, parent)

/**
 * The strand on this thread now: the thread's own, or the one a `proceed` put on it. A bare op acts on it.
 * A thread's own strand stays on its thread: its `enter` and `exit` from another thread fail the run.
 * Java: `Profiler.currentStrand()`.
 */
fun currentStrand(): Strand = Profiler.slot().context

/**
 * The coarse execution the calling thread is inside, or null: the parent for a strand made for work that
 * starts here and is not open on the thread that makes it, `strand(parent)`.
 *
 * Call it on the thread that is inside the parent. It reads the thread, so inside a coroutine it gives what
 * the thread is inside now. Java: `Profiler.currentExecution()`.
 */
fun currentExecution(): Execution? = Profiler.slot().executionOpaque()

/**
 * Enters the fine op [op] on this thread until a matching [exit]: a boundary of two callbacks, one before and
 * one after, as third-party code often offers. `op(op) { }` is the block form, defined by it.
 *
 * **There is no `finally` here, so a body that throws leaves the op set**, and every later sample on this
 * thread is billed to it, a plausible wrong number. `Profiler.expectBalanced()` finds it and fails the run,
 * and an op still open at `stop()` is a warning. A library's "after" callback is often not inside a
 * `finally`, so this is not hypothetical. Java: `Profiler.enterFine(op)`.
 */
fun enter(op: FineOp) {
    val s = Profiler.slot()
    s.pushEntered(op.id)
    s.setOpaque(op.id)
    s.count(op.id)
}

/** The same, for a boundary around [times] units of the op rather than one. See `op(op, times) { }`. */
fun enter(op: FineOp, times: Int) {
    val s = Profiler.slot()
    s.pushEntered(op.id)
    s.setOpaque(op.id)
    s.count(op.id, times)
}

/**
 * Leaves the fine op [op], restoring what the thread was inside before it.
 *
 * **It takes what you are closing, and that is not symmetry for its own sake.** A no-argument form could not
 * tell a correct unwind from a crossed one: `enter(a); enter(b); exit(); exit()` closes `b` then `a` whether
 * or not that is what the code meant. Naming the op lets the library check, and a mismatch is the same
 * fault as a leak: an op ends up covering work that was never inside it, and the number that comes out is
 * plausible rather than obviously wrong.
 *
 * A mismatch fails the run, and is never thrown - throwing would turn a measurement problem into a crash in
 * somebody else's process - and it still unwinds, so one mistake does not cascade into every op after it.
 *
 * With nothing open, it is ignored: the slot is empty before and after, so no time goes to a wrong op. It
 * is counted, though, and if [op] is still open somewhere when the session stops, it was entered in one
 * thread and exited in another, and the run fails then. Java: `Profiler.exitFine(op)`.
 */
fun exit(op: FineOp) {
    val s = Profiler.slot()
    val current = s.getOpaque()
    if (current < 0) {
        Profiler.stray(Profiler.strayFine, op.id)
        return
    }
    if (current != op.id) Profiler.fineClosedWrong(s, op.id, current)
    s.setOpaque(if (s.depth > 0) s.stack[--s.depth] else NO_OP)
}
