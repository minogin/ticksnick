package com.ticksnick

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Sessions started and stopped a way while the work goes on, and the longest one, in milliseconds. */
private const val SESSIONS = 40
private const val LONGEST_MS = 60L

/** Programs that run beside each other meanwhile, each over and over. */
private const val BESIDE = 4

/**
 * **Sessions that begin and end in the middle of the work**: requests open at the start, open at the stop, waiting at either. Each counts
 * what closed while it ran: no less than the program saw close from the return of `start` to the call of `stop`, and no more than from
 * the call of `start` to the return of `stop`. No session fails, or warns of a mistake the program did not make.
 */
class SessionEdgesTest {

    private val ops = ProgramOps("edges", 6, 4)

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
        }
    }

    /** What the programs saw close so far, by coarse op, and call, by fine op. */
    private fun seen(runners: List<Runner>): LongArray {
        val out = LongArray(ops.coarse.size + ops.fine.size)
        for (r in runners) for (s in r.root.flatten()) {
            if (s.op >= 0) out[s.op] += s.count.get()
            for (i in ops.fine.indices) out[ops.coarse.size + i] += s.own.calls.get(i) + s.forks.calls.get(i)
        }
        return out
    }

    private fun run(way: Way) {
        val stop = AtomicBoolean()
        val failed = AtomicReference<Throwable?>()
        val runners = List(BESIDE) { Runner(ops, way) }
        val drivers = runners.mapIndexed { i, r ->
            thread {
                var seed = 1000 * i
                try {
                    while (!stop.get()) r.run(randomProgram(seed++, ops))
                } catch (e: Throwable) {
                    failed.compareAndSet(null, e)
                }
            }
        }
        try {
            val random = Random(1)
            repeat(SESSIONS) { n ->
                Thread.sleep(random.nextLong(20))
                val before = seen(runners)
                Profiler.start()
                val started = seen(runners)
                Thread.sleep(random.nextLong(LONGEST_MS))
                val stopping = seen(runners)
                val run = Profiler.stop()
                // The program counts an execution, or a call, a moment before or after TickSnick does.
                Thread.sleep(2)
                val after = seen(runners)
                assertEquals(null, run.failure, "$way, session $n")
                for ((i, op) in (ops.coarse.map { Profiler.nameOf(it) } + ops.fine.map { Profiler.nameOf(it) }).withIndex()) {
                    val count = if (i < ops.coarse.size) run.coarse.first { it.name == op }.count else run.operations.first { it.name == op }.calls
                    val slack = if (i < ops.coarse.size) UNDER_WAY else UNDER_WAY * MOST_TIMES
                    val least = stopping[i] - started[i] - slack
                    val most = after[i] - before[i] + slack
                    assertTrue(count in least..most, "$way, session $n, $op: $count, the program saw $least to $most")
                }
                val wrong = run.warnings().map { it.kind }.filter { it in NEVER }
                assertTrue(wrong.isEmpty(), "$way, session $n: $wrong\n${run.render()}")
            }
        } finally {
            stop.set(true)
            for (d in drivers) d.join()
        }
        failed.get()?.let { throw it }

        // Quiet again: nothing the sessions left behind is counted, and the next one reads its own program alone.
        val runner = Runner(ops, way)
        Profiler.start()
        runner.run(randomProgram(7, ops))
        val run = Profiler.stop()
        val c = Compared(run, runner, ops, way)
        assertTrue(c.wrong.isEmpty(), "$way, the session after: ${c.wrong}\n${run.render()}")
    }

    @Test
    fun `on platform threads`() = run(Way.PLATFORM)

    @Test
    fun `as code that never blocks`() = run(Way.NON_BLOCKING)

    @Test
    fun `on virtual threads`() {
        needsVirtualThreads()
        run(Way.VIRTUAL)
    }

    @Test
    fun `on virtual threads with a strand mounted`() {
        needsVirtualThreads()
        run(Way.VIRTUAL_MOUNTED)
    }

    private companion object {
        /** Threads that may be between the program's own count and TickSnick's at one moment. */
        const val UNDER_WAY = 32L

        /** The most calls one `times` of a random program counts. */
        const val MOST_TIMES = 100L

        val NEVER = setOf(Kind.COARSE_NOT_IN_TREE, Kind.THREADS_UNSAMPLED, Kind.FINE_WAITED, Kind.STALE_TIME)
    }
}
