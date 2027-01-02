package com.ticksnick

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val PHASES = 60
private const val MILLI = 1e6

/** `Fork work` and `Busiest thread`, on phases whose work and its sharing out are known. */
class ForkWorkTest {

    private val workers = List(2) { Executors.newSingleThreadExecutor() }

    @AfterTest
    fun close() = workers.forEach { it.shutdownNow() }

    private fun work(millis: Int) {
        val until = System.nanoTime() + millis * 1_000_000L
        while (System.nanoTime() < until) Thread.onSpinWait()
    }

    /** Runs [body] [PHASES] times in the op [name], each time told its number, and gives the op's row in the tree. */
    private fun phases(name: String, allocations: Boolean = false, body: (Int) -> Unit): CoarseNode {
        val phase = Profiler.registerCoarse(name)
        Profiler.start(allocations = allocations)
        repeat(PHASES) { i -> op(phase) { body(i) } }
        val run = Profiler.stop()
        val folder = Files.createTempDirectory("fork-work").toFile()
        run.save(folder.toPath())
        val node = run.coarseTree.single { it.name == name }
        val loaded = Run.load(folder.listFiles()!!.single().toPath()).coarseTree.single { it.name == name }
        folder.deleteRecursively()
        assertEquals(node.forkWork, loaded.forkWork, "saved and loaded")
        assertEquals(node.busiestThread, loaded.busiestThread, "saved and loaded")
        return node
    }

    /** Two parts of 1 ms on this thread, one of 4 ms on a worker and one of 1 ms on the other: 7 ms of work, 4 the busiest. */
    private fun share(part: Int, long: Int) {
        val done = CountDownLatch(2)
        val strands = List(4) { strand() }
        workers.forEachIndexed { w, pool ->
            pool.execute {
                strands[w].mount { op(CoarseOp(part)) { work(if (w == long) 4 else 1) } }
                done.countDown()
            }
        }
        repeat(2) { strands[2 + it].mount { op(CoarseOp(part)) { work(1) } } }
        assertTrue(done.await(10, TimeUnit.SECONDS))
    }

    @Test
    fun `the work of a phase's parts, and the busiest thread's share of it, another thread each time`() {
        val part = Profiler.registerCoarse("part shared").id
        val p = phases("phase shared") { i -> share(part, long = i % 2) }
        assertEquals(7.0, p.forkWork / MILLI, 0.7)
        assertEquals(4.0, p.busiestThread / MILLI, 0.4, "not the 2.5 each worker has on average")
    }

    @Test
    fun `one thread that does it all is the busiest with all of it`() {
        val part = Profiler.registerCoarse("part alone")
        val p = phases("phase alone") { repeat(3) { strand().mount { op(part) { work(1) } } } }
        assertEquals(3.0, p.forkWork / MILLI, 0.3)
        assertEquals(p.forkWork, p.busiestThread)
    }

    @Test
    fun `a nested op is no fork, and a phase without forks has neither figure`() {
        val part = Profiler.registerCoarse("part nested")
        val p = phases("phase nested") { op(part) { work(1) } }
        assertEquals(0L, p.forkCount)
        assertEquals(0.0, p.forkWork)
    }

    @Test
    fun `work of forks that waited on no thread is unknown`() {
        val part = Profiler.registerCoarse("part waits")
        val p = phases("phase waits") {
            val s = strand()
            s.open(part)
            work(1)
            s.close(part)
        }
        assertEquals(PHASES.toLong(), p.forkCount)
        assertTrue(p.forkWork.isNaN() && p.busiestThread.isNaN())
    }

    @Test
    fun `work of a fork left and taken up again, or covered by another, is unknown`() {
        val part = Profiler.registerCoarse("part left")
        val left = phases("phase left") {
            val s = strand()
            s.mount { enter(part) }
            s.mount { exit(part) }
        }
        assertTrue(left.forkWork.isNaN())
        val covered = phases("phase covered") { strand().mount { op(part) { strand(null).mount { work(1) } } } }
        assertTrue(covered.forkWork.isNaN())
    }

    @Test
    fun `work of forks nobody waited for is unknown`() {
        val part = Profiler.registerCoarse("part late")
        val p = phases("phase late") { i ->
            // The last phase has none, so that the last fork is over when the session stops.
            if (i < PHASES - 1) {
                val s = strand()
                val open = CountDownLatch(1)
                workers[0].execute { s.mount { op(part) { open.countDown(); work(2) } } }
                assertTrue(open.await(10, TimeUnit.SECONDS))
            } else work(20)
        }
        assertTrue(p.forkWork.isNaN())
    }

    @Test
    fun `counting the work adds nothing to the op's bytes`() {
        val part = Profiler.registerCoarse("part bytes")
        fun forks() = phases("phase bytes", allocations = true) { strand().mount { op(part) { } } }.children.single { it.forked }
        // Opened under no op, the same strand makes no fork: what is left is the profiler's own, as the arrays of lengths grow.
        fun apart(): CoarseNode {
            Profiler.start(allocations = true)
            repeat(PHASES) { strand(null).mount { op(part) { } } }
            return Profiler.stop().coarseTree.single { it.name == "part bytes" }
        }
        // The first time each, the tree's nodes are made.
        forks()
        apart()
        val fork = forks()
        val apart = apart()
        assertTrue(abs(fork.allocated - apart.allocated) < 8 * PHASES, "${fork.allocated} bytes in forks, ${apart.allocated} apart")
    }
}
