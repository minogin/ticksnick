package com.ticksnick.co

import com.ticksnick.Kind
import com.ticksnick.OFF_THREAD_ROW
import com.ticksnick.Profiler
import com.ticksnick.Run
import com.ticksnick.op
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The step the sampler runs at, the default: 1 ms. */
private const val STEP = 1_000_000.0

/** How far one execution's sampled time may be from the time it was open, in steps: a step at each end. */
private const val ENDS = 2.0

/** The many-coroutines case: how many, each one's work before and after its delay, and the delay, in milliseconds. */
private const val MANY = 100
private const val MANY_WORK_MS = 20L
private const val MANY_DELAY_MS = 100L

/**
 * **Coroutines followed with [TickSnick]**, case by case, each the plainest program that shows one thing: what the
 * report must read, with tolerances for a busy machine.
 */
class TickSnickTest {

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
            // Not sampling: the test stopped it itself.
        }
        Profiler.reclaimDeadSlots()
    }

    private val batch = Profiler.registerCoarse("co-batch")
    private val work = Profiler.registerCoarse("co-work")

    @Volatile
    private var sink: Long = 0

    private fun spinFor(millis: Long) {
        val until = System.nanoTime() + millis * 1_000_000
        var s = sink or 1L
        while (System.nanoTime() < until) {
            for (i in 0 until 256) s = s * 31 + i
        }
        sink = s
    }

    private fun assertNear(expected: Double, actual: Double, tolerance: Double, what: String) =
        assertTrue(abs(actual - expected) <= tolerance, "$what: expected $expected +/- $tolerance, was $actual")

    private fun offThreadShare(p: Run, name: String): Double =
        p.ownRowsOf(p.coarseTree.flatMap { it.flatten() }.first { it.name == name })!!.firstOrNull { it.name == OFF_THREAD_ROW }?.share ?: 0.0

    /**
     * One coroutine on kotlinx's pool, launched inside `batch` and joined, its op around a `delay`. `work` is a fork
     * under `batch`; the `delay` is `work`'s time on no thread, the `join` `batch`'s; nothing fails, whichever pool
     * thread the coroutine resumes on, and no coroutine goes unfollowed.
     */
    @Test
    fun `a coroutine is a fork under the op open at its launch, and a suspension inside its op is that op's time off thread`() {
        Profiler.start()
        runBlocking(TickSnick) {
            op(batch) {
                launch(Dispatchers.Default) {
                    op(work) {
                        spinFor(50)
                        delay(100)
                        spinFor(50)
                    }
                }.join()
            }
        }
        val p = Profiler.stop()

        assertNull(p.failure)
        val b = p.coarseTree.single { it.name == "co-batch" }
        val w = b.children.single { it.name == "co-work" }
        assertTrue(w.forked, "the coroutine is a fork of batch")
        assertNear(0.5, offThreadShare(p, "co-work"), 0.15, "work's own time off thread, its delay")
        assertNear(1.0, offThreadShare(p, "co-batch"), 0.1, "batch's own time off thread, its join")
        assertTrue(p.warnings().none { it.kind == Kind.COROUTINES_UNFOLLOWED }, "no coroutine unfollowed")
    }

    /**
     * A hundred coroutines launched at once inside `batch` on kotlinx's pool, more than it has threads, each its op
     * around a `delay`. They are a hundred executions of one fork, open side by side. Each one's time is its time on
     * a thread and its time on no thread, nothing counted twice; on no thread are its `delay` and its waits for a
     * free thread, one row, since the element cannot tell them apart. `batch` waits its `joinAll` on no thread.
     */
    @Test
    fun `a hundred coroutines are a hundred executions of one fork, side by side, each its time on a thread and off it`() {
        Profiler.start()
        runBlocking(TickSnick) {
            op(batch) {
                List(MANY) {
                    launch(Dispatchers.Default) {
                        op(work) {
                            spinFor(MANY_WORK_MS)
                            delay(MANY_DELAY_MS)
                            spinFor(MANY_WORK_MS)
                        }
                    }
                }.joinAll()
            }
        }
        val p = Profiler.stop()

        assertNull(p.failure)
        val b = p.coarseTree.single { it.name == "co-batch" }
        val w = b.children.single { it.name == "co-work" }
        assertTrue(w.forked, "the coroutines are a fork of batch")
        assertEquals(MANY.toLong(), w.count, "one execution a coroutine")
        val concurrent = w.spanSumNanos.toDouble() / b.spanSumNanos
        assertTrue(concurrent > 10, "the coroutines open side by side: $concurrent at once on average")
        val onThread = w.inclusiveHits * p.sampleNanos / MANY
        val offThread = w.offOwnTicks * p.sampleNanos / MANY
        val open = w.spanSumNanos.toDouble() / MANY
        assertTrue(onThread >= 2 * MANY_WORK_MS * STEP - ENDS * STEP, "on a thread at least its work: ${onThread / 1e6} ms a coroutine")
        assertTrue(offThread >= MANY_DELAY_MS * STEP - ENDS * STEP, "off thread at least its delay: ${offThread / 1e6} ms a coroutine")
        assertNear(open, onThread + offThread, ENDS * STEP, "a coroutine's time on and off a thread against its time open, in ns")
        assertNear(1.0, offThreadShare(p, "co-batch"), 0.1, "batch's own time off thread, its joinAll")
        assertTrue(p.warnings().none { it.kind == Kind.COROUTINES_UNFOLLOWED }, "no coroutine unfollowed")
    }
}
