package com.ticksnick

import java.nio.file.Files
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The time in no op, split by the coarse op its thread closed last, on threads whose time outside every op is known. */
class NoOpAfterTest {

    private fun work(micros: Long) {
        val until = System.nanoTime() + micros * 1_000
        while (System.nanoTime() < until) Thread.onSpinWait()
    }

    private fun session(vararg bodies: () -> Unit): Run {
        Profiler.start()
        bodies.map { b -> thread { b() } }.forEach { it.join() }
        return Profiler.stop()
    }

    private fun Run.after(op: String?): NoOpAfter = noOpAfter!!.single { it.op == op }
    private fun Run.millis(hits: Long) = hits * sampleNanos / 1e6

    private fun Run.brief() = render(this, View.BRIEF)
    private fun render(run: Run, view: View) = Profile("p", listOf(Path.of("0.tsr")), listOf(run)).render(false, view, setOf(Lens.PARALLELISM))
    private fun rowsOf(text: String) = text.lines().filter { it.startsWith("  - after ") && '|' in it }.map { it.substringBefore('|').trim() }

    @Test
    fun `a spin and a sleep go to the op before them, each thread to its own`() {
        val task = Profiler.registerCoarse("after task")
        val inner = Profiler.registerCoarse("after inner")
        val mail = Profiler.registerCoarse("after mail")
        val spinner = { repeat(100) { op(task) { op(inner) { work(500) }; work(500) }; work(3_000) } }
        val run = session(spinner, spinner, { repeat(100) { op(mail) { work(1_000) }; Thread.sleep(3) } })

        val spins = run.after("after task")
        assertEquals(600.0, run.millis(spins.hits), 60.0, "3 ms after each of 200 tasks, over both threads")
        assertTrue(spins.runningHits > spins.hits * 0.95, "spinning is running")
        assertEquals(2.0, spins.hits.toDouble() / spins.activeTicks, 0.3, "two threads at once")
        assertTrue(run.after("after mail").let { it.runningHits < it.hits * 0.2 }, "asleep")
        assertTrue(run.noOpAfter!!.none { it.op == "after inner" }, "the op around it closed after it")
        assertEquals(run.unlabelledHits.toDouble(), run.noOpAfter.sumOf { it.hits }.toDouble(), run.unlabelledHits * 0.001, "the parts are all of it")
    }

    @Test
    fun `ops far shorter than a tick are told apart`() {
        val long = Profiler.registerCoarse("after long wait")
        val short = Profiler.registerCoarse("after short wait")
        val run = session({ repeat(8_000) { op(long) { work(5) }; work(40); op(short) { work(5) }; work(10) } })
        val a = run.after("after long wait").hits.toDouble()
        val b = run.after("after short wait").hits.toDouble()
        assertEquals(0.8, a / (a + b), 0.06)
    }

    @Test
    fun `three rows and one for the others, all in the full view, and the same once saved`() {
        val ops = (1..6).map { Profiler.registerCoarse("after n$it") }
        val run = session({ repeat(40) { ops.forEachIndexed { i, o -> op(o) { work(100) }; work(400L * (i + 1)) } } })
        val brief = rowsOf(run.brief())
        assertEquals(listOf("- after `after n6`", "- after `after n5`", "- after `after n4`"), brief.take(3))
        assertEquals(4, brief.size)
        assertTrue(Regex("- after \\d+ other ops").matches(brief[3]), brief[3])
        val full = rowsOf(render(run, View.FULL))
        assertTrue((1..6).all { "- after `after n$it`" in full }, "$full")

        val folder = Files.createTempDirectory("no-op-after")
        run.save(folder)
        val file: Path = folder.toFile().listFiles()!!.single().toPath()
        assertEquals(brief, rowsOf(Run.load(file).brief()), "saved and loaded")
        folder.toFile().deleteRecursively()
    }

    @Test
    fun `little time in no op is not split in the brief view`() {
        val busy = Profiler.registerCoarse("after busy")
        val run = session({ repeat(100) { op(busy) { work(4_000) }; work(20) } })
        assertFalse("after `" in run.brief())
    }
}
