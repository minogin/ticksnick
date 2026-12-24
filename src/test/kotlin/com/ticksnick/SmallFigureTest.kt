package com.ticksnick

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The one rule for a small figure: all of it under 1% of the whole it is a part of, in every column and unit. */
class SmallFigureTest {

    private fun e(vararg runs: Double) = Estimate(runs.toList())

    private fun row(vararg figures: Pair<Column, Estimate>, wholes: Map<Column, Double> = emptyMap(), forked: Boolean = false) =
        Row("op", mapOf(*figures), present = 3, forked = forked, wholes = wholes)

    /** What a cell reads, value and interval. */
    private fun text(c: Column, r: Row) = ruledText(c, r).let { (value, interval) -> value + interval }

    @Test
    fun `small is all of the interval under one percent of the whole`() {
        assertTrue(e(0.5).smallAgainst(100.0), "one run: the figure alone")
        assertTrue(e(0.50, 0.51, 0.52).smallAgainst(100.0), "certain")
        assertTrue(e(0.0, 0.0, 0.3).smallAgainst(100.0), "its interval reaches 0, and its top is 0.53")
        assertFalse(e(0.0, 0.0, 0.9).smallAgainst(100.0), "its interval reaches 1.6")
        assertFalse(e(1.0).smallAgainst(100.0), "one percent is not under it")
    }

    @Test
    fun `a zero, a negative figure and a part of nothing are not small`() {
        assertFalse(e(0.0, 0.0, 0.0).smallAgainst(100.0))
        assertFalse(e(-0.1, 0.2, 0.2).smallAgainst(100.0), "a negative run is a fault to be seen")
        assertFalse(e(-0.1).smallAgainst(100.0))
        assertFalse(e(0.001).smallAgainst(Double.NaN))
    }

    /** `Blocked` at 0 in most runs and a hair over in one read `?`, though every run had it at about 0. */
    @Test
    fun `threads are small against one thread`() {
        val r = row(BLOCKED to e(0.0, 0.0, 0.001), OWN_BLOCKED to e(0.0, 0.0, 0.001), RUNNING to e(0.03), THREADS to e(0.0, 0.0, 0.0))
        assertEquals("<0.01", text(BLOCKED, r))
        assertEquals("<0.01", text(OWN_BLOCKED, r))
        assertEquals("0.03", text(RUNNING, r), "not small, so its value shows")
        assertEquals("0.0", text(THREADS, r), "0 in every run is 0")
    }

    @Test
    fun `an op's time and its share are small together, against its parent op's Wall`() {
        val small = row(WALL to e(1.1e6), PARENT_SHARE to e(0.09))
        assertEquals("<1%", text(PARENT_SHARE, small))
        assertEquals("<13ms", text(WALL, small), "1% of 1.22s, rounded up")
        val large = row(WALL to e(20e6), PARENT_SHARE to e(1.6))
        assertFalse("<" in text(WALL, large) + text(PARENT_SHARE, large))
    }

    @Test
    fun `a root op's and a fork's Wall are a part of nothing`() {
        assertEquals("1.10ms", text(WALL, row(WALL to e(1.1e6))))
        assertEquals("1.10ms", text(WALL, row(WALL to e(1.1e6), forked = true)))
    }

    @Test
    fun `thread-time and its share are small together, against the run's active time`() {
        // 1.26 s of active time on 37 threads: one thread is 2.7% of the thread-time.
        val r = row(THREAD_TIME to e(1.1e6), THREAD_SHARE to e(0.0024), wholes = mapOf(THREAD_TIME to 1.26e9, THREAD_SHARE to 2.7))
        assertEquals("<13ms", text(THREAD_TIME, r))
        assertEquals("<0.027%", text(THREAD_SHARE, r))
    }

    @Test
    fun `a mean and a count are never small`() {
        val r = row(MEAN to e(3.0), EXECUTIONS to e(1.0), WALL to e(1.1e6), PARENT_SHARE to e(0.09))
        assertFalse("<" in text(MEAN, r) + text(EXECUTIONS, r))
    }

    @Test
    fun `a header time follows the rule when it is a part of another`() {
        assertEquals("<13ms", durationWithInterval(e(1e6, 1e6, 3e6), whole = 1.26e9))
        assertEquals("?", durationWithInterval(e(1e6, 1e6, 3e6)), "the wall time itself is a part of nothing")
    }

    @Test
    fun `the limit is rounded up to two digits`() {
        assertEquals("1%", smallLimitText(Form.PARENT_SHARE, 0.01 * 100))
        assertEquals("0.01", smallLimitText(Form.ONE_DECIMAL, 0.01 * 1.0))
        assertEquals("9.9ms", smallLimitText(Form.TIME, 9.86e6))
        assertEquals("1.3s", smallLimitText(Form.TIME, 1.21e9))
    }
}
