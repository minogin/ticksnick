package com.ticksnick

/** The seed of every session's schedule, so that runs repeat. */
private const val SEED = 20260820L

/**
 * When each tick is due: tick k at the first tick's time plus k steps, moved at random by up to
 * [jitterFraction] of a step either way.
 *
 * Ticking on an exact beat can lock onto a workload that has a rhythm of its own near the same
 * period - the wagon-wheel effect, where more samples do not help because every sample catches the
 * same phase. The move makes that impossible: at half a step either way, a tick can fall anywhere
 * in its step.
 *
 * Each tick's move is its own and never carries over to the next one, so the ticks keep to the
 * grid: over any n ticks the mean interval is the step, give or take a step / n, in the first second
 * of a session as in its thousandth. Seeded, so runs repeat.
 */
internal class TickSchedule(private val stepNanos: Long, private val jitterFraction: Double, seed: Long = SEED) {
    private val rnd = java.util.Random(seed)
    private var origin = 0L
    private var k = 0L

    /** How many times the sampler fell a whole step behind the grid, and the schedule skipped ahead. */
    var behind: Long = 0; private set

    /** Makes [now] tick 0, the grid's origin, and returns when tick 1 is due. */
    fun start(now: Long): Long {
        origin = now
        k = 0
        return next(now)
    }

    /**
     * When the next tick is due, after a tick that ran at [now]: the next point of the grid, moved.
     * A sampler a whole step behind the grid skips to the first point after [now] instead: a burst of
     * catch-up ticks would bunch samples.
     */
    fun next(now: Long): Long {
        k++
        if (now - (origin + k * stepNanos) >= stepNanos) {
            k = (now - origin) / stepNanos + 1
            behind++
        }
        return origin + k * stepNanos + offset()
    }

    private fun offset(): Long =
        if (jitterFraction <= 0.0) 0L else ((rnd.nextDouble() * 2 - 1) * jitterFraction * stepNanos).toLong()
}
