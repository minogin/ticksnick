package com.ticksnick

import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** Programs a way, by their seeds from 0. */
private const val PROGRAMS = 100

/** How far the sampled times of all programs together may be off, as a share: what is off by chance evens out, a bias does not. */
private const val TOTAL_OFF = 0.05

/**
 * How far the work of virtual forks may read over where Java does not say which are on a platform thread, from 24 on with no flag:
 * one that is ready and waits for a core reads as running there.
 */
private const val READY_OVER = 0.2

/**
 * **What no one thought of: programs drawn at random**, each run on platform threads, as code that never blocks, and on virtual threads
 * with and without a strand. Every tree, count and measured time must be what the program saw; the sampled times of all
 * together, within a small share. A failure names its seed.
 */
class RandomProgramTest {

    private val ops = ProgramOps("random", 6, 4)

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
        }
    }

    private fun run(way: Way) {
        val runner = Runner(ops, way)
        runner.run(randomProgram(0, ops))
        val expected = HashMap<String, Double>()
        val actual = HashMap<String, Double>()
        for (seed in 0 until PROGRAMS) {
            val program = randomProgram(seed, ops)
            runner.forget()
            Profiler.start()
            runner.run(program)
            val run = Profiler.stop()
            val c = Compared(run, runner, ops, way)
            assertTrue(c.wrong.isEmpty(), "$way, seed $seed: ${c.wrong.joinToString("\n")}\n$program\n${run.render()}")
            for (s in c.sampled) {
                expected.merge(s.what, s.expected / 1e6, Double::plus)
                actual.merge(s.what, s.actual / 1e6, Double::plus)
            }
        }
        for ((what, e) in expected) {
            val a = actual.getValue(what)
            val over = if (way.virtual && !tellsPlatformThread) READY_OVER else TOTAL_OFF
            assertTrue(a - e in -TOTAL_OFF * e..over * e, "$way, $what over all programs: $e ms, the reports have $a")
        }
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
}
