package com.ticksnick

import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Virtual threads in a crowd, each an op and a fine call. */
private const val CROWD = 50_000

/** Programs drawn for one run, each run over and over: TickSnick keeps a node for each path a program has, so ever new ones would grow it. */
private const val PROGRAMS = 40

/** The most the heap may hold at the end over what it held after the first third, in bytes. */
private const val MOST_GROWN = 16L shl 20

/**
 * **Without end**: random programs, every way in turn, session after session, with crowds of short virtual threads in a session and
 * between them, for as many minutes as `-Psoak=` says; skipped without it. It fails on a wrong figure, on a program that does not end,
 * naming its seed and what every thread did, and on a heap that grows.
 */
class SoakTest {

    private val ops = ProgramOps("soak", 6, 4)

    private fun heap(): Long {
        repeat(3) { System.gc(); Thread.sleep(50) }
        return Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() }
    }

    private fun crowd() {
        val done = CountDownLatch(CROWD)
        repeat(CROWD) { Thread.startVirtualThread { op(ops.coarse[0]) { op(ops.fine[0]) { }; if (it % 10 == 0) Thread.sleep(1) }; done.countDown() } }
        if (!done.await(60, TimeUnit.SECONDS)) {
            throw AssertionError("a crowd hung\n" + Thread.getAllStackTraces().entries.joinToString("\n") { (t, s) -> "$t ${t.state}\n  " + s.joinToString("\n  ") })
        }
    }

    @Test
    fun soak() {
        val minutes = System.getProperty("soak")?.toDoubleOrNull()
        assumeTrue(minutes != null, "no -Psoak=<minutes>")
        val length = (minutes!! * 60e9).toLong()
        val began = System.nanoTime()
        val runners = ways().map { it to Runner(ops, it) }
        val virtual = Runtime.version().feature() >= 21
        val first = Random.nextInt(1 shl 30)
        var runs = 0
        var crowds = 0
        var settled = -1L
        var shown = 0L
        while (System.nanoTime() - began < length) {
            for ((way, runner) in runners) {
                val seed = first + Random.nextInt(PROGRAMS)
                runs++
                val program = randomProgram(seed, ops)
                runner.forget()
                Profiler.start()
                runner.run(program)
                val run = Profiler.stop()
                val wrong = Compared(run, runner, ops, way).wrong
                assertTrue(wrong.isEmpty(), "$way, seed $seed: ${wrong.joinToString("\n")}\n$program")
            }
            if (virtual && runs % 80 == 0) {
                crowds++
                crowd()
                Profiler.start()
                crowd()
                val run = Profiler.stop()
                val n = run.coarse.first { it.name == "soak-c0" }.count
                val f = run.operations.first { it.name == "soak-f0" }.calls
                assertTrue(run.failure == null && n == CROWD.toLong() && f == CROWD.toLong(), "crowd $crowds: $n ops and $f calls, ${run.failure}")
            }
            val spent = System.nanoTime() - began
            if (settled < 0 && spent > length / 3) settled = heap()
            if (spent / 60_000_000_000 > shown) {
                shown = spent / 60_000_000_000
                println("SOAK $shown min, $runs programs, $crowds crowds, heap ${heap() / 1024} KB, slots ${Profiler.slots().size}")
            }
        }
        val end = heap()
        println("SOAK end, $runs programs, $crowds crowds, heap ${settled / 1024} -> ${end / 1024} KB")
        assertTrue(end - settled < MOST_GROWN, "the heap grew from $settled to $end bytes")
    }
}
