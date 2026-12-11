package com.ticksnick

import com.ticksnick.core.Strand
import com.ticksnick.core.currentExecution
import com.ticksnick.core.currentStrand

/*
 * The forms derivable from the primitives in `com.ticksnick.core`. Each is defined by the spelling in primitives
 * its KDoc opens with, and records what that spelling records: the tests run each beside its spelling. The body
 * below it is written for speed, not to that spelling.
 */

/**
 * Defined as `strand(currentExecution())`: a strand made under the execution this thread is inside now.
 * `op(BATCH) { val request = strand() }` puts the request under `BATCH`.
 *
 * Call it on the thread that is inside the parent. Called anywhere else - a callback, say - it reads
 * whatever that thread is inside, often nothing. Java: `Profiler.strand()`.
 */
fun strand(): Strand = com.ticksnick.core.strand(currentExecution())

/**
 * Defined as `currentStrand().enter(op)`: an execution of the coarse op [op] opened in the strand on this
 * thread, until a matching [exit]. For a boundary of two callbacks rather than a block, which is most of
 * what third-party code offers.
 *
 * **There is no `finally` here**, so a body that throws leaves the execution open, and everything the
 * thread does afterwards is billed to it. See `Profiler.expectBalanced()`. Java: `Profiler.enterCoarse(op)`.
 */
fun enter(op: CoarseOp) {
    // From Java a handle is an int, and a fine one past the coarse ids would otherwise reach the
    // sampler's arrays and stop it.
    require(op.id in 0 until MAX_COARSE_TYPES) { "not a coarse operation: ${op.id}" }
    Profiler.slot().openCoarse(op.id, byEnter = true)
}

/**
 * Defined as `currentStrand().exit(op)`: closes the innermost execution of the strand on this thread, the
 * one [enter] opened, and records its time. Checked against [op]; anything else fails the run, and is
 * never thrown. Java: `Profiler.exitCoarse(op)`.
 */
fun exit(op: CoarseOp) = Profiler.slot().exitEntered(op.id)

/**
 * Defined as `currentStrand().exit(op, key)`: the same, and keeps [key] when the execution is among the
 * slowest of its op so far. Java: `Profiler.exitCoarse(op, key)`.
 */
fun exit(op: CoarseOp, key: Any?) = Profiler.slot().exitEntered(op.id, key)

/**
 * Defined as:
 * ```
 * val s = currentStrand()
 * s.enter(op)
 * try { body() } finally { s.exit(op) }
 * ```
 * The form to reach for: its `finally` is written by the compiler and cannot leak. Written shorter here:
 * the execution it opened is held in a local and closed as itself.
 *
 * **What it costs is not the fine tier's ~2 ns.** An allocation, two `nanoTime` calls and a handful of
 * writes come to tens of nanoseconds, which is why the tier boundary exists at all: an op under about a
 * microsecond cannot afford this and belongs in the fine tier. Java: `try (var c = Profiler.coarse(op))`.
 */
inline fun <T> op(op: CoarseOp, body: () -> T): T {
    val slot = Profiler.slot()
    val ctx = slot.openCoarse(op.id)
    try {
        return body()
    } finally {
        slot.closeOp(ctx)
    }
}

/**
 * Defined as:
 * ```
 * val s = currentStrand()
 * s.enter(op)
 * try { body() } finally { s.exit(op, key()) }
 * ```
 * `op(op) { }` that keeps the [SLOWEST_KEPT] slowest executions under their keys, so the report can say which
 * ones they were: `op(resolveRoot, key = { root }) { ... }`. Written shorter here, and [key] called only for an
 * execution among the slowest so far, so a key that is a plain value records the same.
 *
 * [key] is called only for an execution that makes the slowest so far, and after the end timestamp,
 * so it is never part of the span it names. An execution that is not slow pays one compare more
 * than the plain form. The few that are - about `SLOWEST_KEPT x ln(executions / SLOWEST_KEPT)` in a
 * run in random order - pay for the key's `toString` and five longs scanned.
 *
 * The time is the execution's wall time, pauses included, so a key can be slowest only because a
 * collection landed in it.
 */
inline fun <T> op(op: CoarseOp, key: () -> Any?, body: () -> T): T {
    val slot = Profiler.slot()
    val ctx = slot.openCoarse(op.id)
    try {
        return body()
    } finally {
        // As the plain form, and the one compare.
        slot.closeOp(ctx) { node, nanos ->
            if (node != null && nanos > node.slowFloor) node.recordSlow(nanos, keyOf(key))
        }
    }
}

/**
 * Defined as:
 * ```
 * enter(op)
 * try { body() } finally { exit(op) }
 * ```
 * with the fine primitives `enter` and `exit`. Written shorter here: what the thread was inside is held in
 * a local, not pushed on the thread's stack. Java: `try (var f = Profiler.fine(op))`.
 */
inline fun <T> op(op: FineOp, body: () -> T): T {
    val slot = Profiler.slot()
    val prev = slot.getOpaque()
    slot.setOpaque(op.id)
    // After the label, deliberately. Before it, the increment would be billed to the caller and
    // would add to the attribution bias; after it, the time lands on the operation it belongs to.
    // That inflates busy operations by calls x counterCost - the one distortion that can be
    // subtracted exactly, since the counter measures precisely the quantity the correction needs.
    slot.count(op.id)
    try {
        return body()
    } finally {
        slot.setOpaque(prev)
    }
}

/**
 * Defined as `enter(op, times); try { body() } finally { exit(op) }`: the block performs [times] units of
 * the op rather than one.
 *
 * Below about 50 nanoseconds an op should not carry a label of its own: the hook is a visible fraction of
 * it, the sampler reads it low, and C2 can move work across the boundaries of adjacent short labels without
 * leaving a trace. The remedy is to label the loop instead - and then the report speaks in loop-executions,
 * which is not the unit anybody thinks in. This says how many units the block contains, so the counts and
 * the implied duration per call come back in the caller's terms.
 *
 * `op(probe, times = keys.size) { for (k in keys) table.find(k) }` reports the probe, not the loop.
 */
inline fun <T> op(op: FineOp, times: Int, body: () -> T): T {
    val slot = Profiler.slot()
    val prev = slot.getOpaque()
    slot.setOpaque(op.id)
    slot.count(op.id, times)
    try {
        return body()
    } finally {
        slot.setOpaque(prev)
    }
}

/**
 * Defined as:
 * ```
 * val p = proceed()
 * try { body() } finally { p.close() }
 * ```
 * The ops [body] opens go to this strand. For a callback that works for the strand and calls code with
 * ops inside it, `s.proceed { toJson(rows) }`. The block runs on one thread: no suspend call inside it.
 * Written shorter here: no scope object.
 */
@JvmSynthetic
inline fun <T> Strand.proceed(body: () -> T): T {
    val slot = Profiler.slot()
    val mounted = slot.mount(this)
    try {
        return body()
    } finally {
        if (mounted) slot.unmount(this)
    }
}

/**
 * Defined as:
 * ```
 * enter(op)
 * try { proceed { body() } } finally { exit(op) }
 * ```
 * [body] runs in this strand, inside an execution of [op], on this thread. Written shorter here: the
 * strand is put on the thread once, and the op opened and closed on it as `op(op) { }` does.
 */
@JvmSynthetic
inline fun <T> Strand.op(op: CoarseOp, body: () -> T): T = proceed { com.ticksnick.op(op, body) }

/**
 * Defined as `proceed { op(op) { body() } }`: [body] runs in this strand, inside the fine op [op], on this
 * thread. A fine op has no strand of its own, so there is no shorter spelling to define it by.
 */
@JvmSynthetic
inline fun <T> Strand.op(op: FineOp, body: () -> T): T = proceed { com.ticksnick.op(op, body) }
