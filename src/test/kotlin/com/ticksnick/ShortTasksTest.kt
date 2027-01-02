package com.ticksnick

import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertTrue

private const val TASKS = 4
private const val TASK_NANOS = 5_000L

/**
 * Phases of a few microseconds, one after the other, each a task on each of four threads: the samples must be of one
 * moment, or the sampler, which takes longer over the threads than a task does, sees two phases at once and misses tasks.
 */
class ShortTasksTest {

    @Volatile
    private var sink = 0L

    @Volatile
    private var round = 0

    @Volatile
    private var over = false

    private fun work(nanos: Long) {
        val until = System.nanoTime() + nanos
        var s = sink or 1L
        while (System.nanoTime() < until) for (i in 0 until 16) s = s * 31 + i
        if (s == 42L) sink = s
    }

    @Test
    fun `short tasks on four threads are sampled for as long as they ran, and their phases one at a time`() {
        // The sampler and the test's other threads need cores too.
        if (Runtime.getRuntime().availableProcessors() < TASKS + 2) return
        val phase = Profiler.registerCoarse("phase")
        val task = Profiler.registerCoarse("task")
        val strands = arrayOfNulls<Strand>(TASKS)
        val pending = AtomicInteger()
        fun run(i: Int) = strands[i]!!.mount { op(task) { work(TASK_NANOS) } }
        fun phases(millis: Long) {
            val until = System.nanoTime() + millis * 1_000_000
            while (System.nanoTime() < until) {
                op(phase) {
                    for (i in 0 until TASKS) strands[i] = strand()
                    pending.set(TASKS - 1)
                    round++
                    run(0)
                    while (pending.get() > 0) Thread.onSpinWait()
                }
                work(TASK_NANOS / 3)
            }
        }
        val workers = (1 until TASKS).map { i ->
            thread {
                var last = 0
                while (true) {
                    while (round == last && !over) Thread.onSpinWait()
                    if (over) break
                    last = round
                    run(i)
                    pending.decrementAndGet()
                }
            }
        }
        phases(500)
        Profiler.start()
        phases(5_000)
        val r = Profiler.stop()
        over = true
        workers.forEach { it.join() }

        val p = r.coarseTree.single { it.name == "phase" }
        val t = p.children.single { it.name == "task" }
        val sampled = r.coarse.single { it.name == "task" }.selfHits * r.sampleNanos
        val lost = 1 - sampled / t.spanSumNanos
        val atOnce = p.instanceTicks.toDouble() / p.coveredTicks
        assertTrue(lost < 0.07, "the samples miss ${percent(lost * 100)} of the tasks' time")
        assertTrue(atOnce < 1.05, "$atOnce phases at a time, and they never overlap")
    }
}
