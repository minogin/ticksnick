package com.ticksnick

import kotlin.test.Test
import kotlin.test.assertEquals

private const val TIMES = 150

/** A strand with another mounted over it, on one thread: it waits, on no thread, for as long as it is covered. */
class CoveredStrandTest {

    private fun work(millis: Long) {
        val until = System.nanoTime() + millis * 1_000_000
        while (System.nanoTime() < until) Thread.onSpinWait()
    }

    /** A draw with its own part for 6 ms, 2 ms of its own work, and a part of nobody's for 2 ms, [TIMES] times. */
    private fun draws(name: String, around: (() -> Unit) -> Unit): CoarseNode {
        val draw = Profiler.registerCoarse("draw $name")
        val part = Profiler.registerCoarse("part $name")
        val other = Profiler.registerCoarse("other $name")
        Profiler.start()
        repeat(TIMES) {
            around {
                op(draw) {
                    strand().mount { op(part) { work(6) } }
                    work(2)
                    strand(null).mount { op(other) { work(2) } }
                }
            }
        }
        return Profiler.stop().coarseTree.single { it.name == "draw $name" }
    }

    private fun check(draw: CoarseNode) {
        val open = draw.instanceTicks.toDouble()
        assertEquals(1.0, open / draw.spanSumNanos, 0.05, "the draw is counted for as long as it was open")
        assertEquals(0.2, 1 - draw.working, 0.05, "nothing under the draw runs while its thread does the other's part")
        assertEquals(0.8, draw.offOwnTicks / open, 0.05, "the draw's own strand is on no thread while another covers it")
        assertEquals(1.0, draw.parallel, 0.05)
    }

    @Test
    fun `the thread's own work, covered by a strand, waits`() = check(draws("own") { it() })

    @Test
    fun `a strand covered by another waits`() = check(draws("made") { body -> strand(null).mount { body() } })

    @Test
    fun `a strand covered by two waits`() = check(draws("two") { body -> strand(null).mount { strand(null).mount { body() } } })
}
