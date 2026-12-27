package com.ticksnick

import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

private const val MS = 1_000_000L

/** How far a path's sampled time may be off: a share of it, and steps for each stretch of work or wait. */
private const val SHARE_OFF = 0.05
private const val STEPS_OFF = 2.0

/** How often a program whose sampled times are off is run again: a machine that held a thread up changes them, a bias stays. */
private const val TRIES = 5

/**
 * **One program reads the same whichever way it runs**: on platform threads, as code that never blocks, on virtual threads with a
 * strand mounted and with none. The tree, the counts and the measured times are as the program itself saw them; a wait is
 * `Blocked` on a platform thread and `- off thread` everywhere else. Each test is one program, run every way.
 */
class SameProgramTest {

    private val ops = ProgramOps("same", 5, 3)

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
        }
    }

    private fun check(vararg lines: List<Step>) {
        val program = Program(lines.toList())
        for (way in ways()) {
            val runner = Runner(ops, way)
            runner.run(program)
            var off = emptyList<String>()
            for (attempt in 1..TRIES) {
                runner.forget()
                Profiler.start()
                runner.run(program)
                val run = Profiler.stop()
                val c = Compared(run, runner, ops, way)
                assertTrue(c.wrong.isEmpty(), "$way: ${c.wrong.joinToString("\n")}\n${run.render()}")
                off = c.sampled.filter { abs(it.actual - it.expected) > SHARE_OFF * it.expected + STEPS_OFF * MS * (it.stretches + 1) }
                    .map { "${it.path} ${it.what}: ${it.expected / 1e6} ms, the report has ${it.actual / 1e6}" }
                if (off.isEmpty()) break
            }
            assertTrue(off.isEmpty(), "$way: $off")
        }
    }

    private fun work(ms: Long) = Work(ms * MS)
    private fun wait(ms: Long) = Wait(ms * MS)
    private fun op(n: Int, vararg body: Step) = Coarse(n, body.toList())
    private fun fine(n: Int, ms: Long, times: Int = 1) = Fine(n, times, listOf(work(ms)))

    @Test
    fun `work and a wait`() = check(listOf(op(0, work(40), wait(80), work(40))))

    @Test
    fun `an op that only waits`() = check(listOf(op(0, work(20), op(1, wait(80)), work(20), op(1, wait(40)))))

    @Test
    fun `ops nested, each with work and a wait of its own`() =
        check(listOf(op(0, wait(30), op(1, work(30), op(2, wait(30), work(30)), wait(30)), work(30))))

    @Test
    fun `fine ops, nested and with times, around waits`() = check(
        listOf(op(0, fine(0, 30), wait(30), fine(1, 20, times = 50), Fine(0, 1, listOf(work(10), fine(2, 20), work(10))), wait(20), fine(0, 10))),
    )

    @Test
    fun `forks that wait together`() =
        check(listOf(op(0, work(20), Fork(List(4) { listOf(op(1, wait(60), work(5))) }), work(20))))

    @Test
    fun `forks one after another`() =
        check(listOf(op(0, *Array(4) { Fork(listOf(listOf(op(1, wait(30), work(10))))) })))

    @Test
    fun `one op as a child and as a fork of its parent`() =
        check(listOf(op(0, op(1, work(30)), Fork(List(2) { listOf(op(1, wait(40), work(20))) }), op(1, wait(30)))))

    @Test
    fun `forks with fine ops alone`() =
        check(listOf(op(0, Fork(List(3) { listOf(fine(0, 40), wait(20), fine(1, 20)) }), work(20))))

    /** After its op has closed, a fork is in no op of its own again: what it does then is its origin's fork's. */
    @Test
    fun `a fork that works on after its op`() =
        check(listOf(op(0, Fork(List(3) { listOf(op(1, work(20)), fine(0, 30), wait(20), fine(0, 20)) }))))

    @Test
    fun `forks of forks`() = check(
        listOf(op(0, Fork(List(2) { listOf(op(1, Fork(List(3) { listOf(op(2, wait(40), work(5))) }), work(10))) }), work(10))),
    )

    /** The fork between has no op: what is started from it is a fork of the outer op. */
    @Test
    fun `forks of a fork with no op`() =
        check(listOf(op(0, Fork(listOf(listOf(fine(0, 10), Fork(List(3) { listOf(op(1, wait(40), work(5))) })))), work(10))))

    @Test
    fun `an op inside itself`() = check(listOf(op(0, work(20), op(0, wait(20), op(0, work(20), wait(20)), work(20)))))

    @Test
    fun `one op under two parents`() =
        check(listOf(op(0, op(2, work(30), wait(20))), op(1, op(2, wait(40), work(20)))))

    @Test
    fun `a body that throws after a wait`() =
        check(listOf(op(0, Coarse(1, listOf(work(20), wait(40)), throws = true), work(20), Coarse(2, listOf(op(1, wait(20))), throws = true))))

    /** Six of a row, more than are kept, each longer than the one before. */
    @Test
    fun `the slowest are kept by their keys`() =
        check(listOf(op(0, *Array(8) { Coarse(1, listOf(wait(10L + 5 * it), work(3)), keyed = true) })))

    @Test
    fun `many clients at once`() =
        check(*Array(12) { listOf(op(0, work(2), op(1, wait(30)), fine(0, 3), op(1, wait(50)), work(2))) })

    @Test
    fun `clients that do different things`() = check(
        listOf(op(0, wait(60), work(20))), listOf(op(1, work(60), wait(20))), listOf(op(0, op(1, wait(40), work(20)), fine(2, 20))),
        listOf(fine(1, 40), wait(20), op(2, wait(40))),
    )
}

/** Every way this Java can run a program. */
internal fun ways(): List<Way> = Way.values().filter { !it.virtual || Runtime.version().feature() >= 21 }
