package com.ticksnick

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * `In flight`: an op's summed durations over the time at least one execution of it was open under the same
 * parent execution. Timed, so it counts executions on no thread, which the samples cannot see.
 */
class InFlightTest {

    /** Two ops for every test here, whose runs are their own: the coarse types a JVM can register are few. */
    private val parent = Profiler.registerCoarse("inFlight:parent")
    private val child = Profiler.registerCoarse("inFlight:child")

    /** The time at least one was open, credited at each close: overlaps once, gaps never. */
    @Test
    fun `a flight credits the time at least one execution was open`() {
        val f = Flight(0, 0L, null)                                   // one opens at 0
        f.open(5)                                                     // a second at 5
        assertEquals(6, f.close(6), "from the first open to this close")
        assertEquals(4, f.close(10), "from the last close: 10 in all, not 11")
        f.open(20)
        assertEquals(10, f.close(30), "the gap from 10 to 20 is not credited")
    }

    /** Executions one after another read exactly 1.0: each one's span is its own cover. */
    @Test
    fun `executions one after another are 1 in flight`() {
        Profiler.start()
        val run = try {
            op(parent) { repeat(5) { op(child) { Thread.sleep(2) } } }
            Profiler.stop()
        } finally {
            Profiler.release()
        }
        val row = run.coarseTree.single { it.name == "inFlight:parent" }.children.single()
        assertEquals(5, row.count)
        assertEquals(1.0, row.inFlight, "${row.spanSumNanos} over ${row.coveredNanos}")
    }

    /** Four executions at once on four threads, under one parent execution, read 4. */
    @Test
    fun `executions side by side on threads are counted`() {
        val pool = Executors.newFixedThreadPool(4)
        Profiler.start()
        val run = try {
            op(parent) {
                val p = Profiler.currentExecution()
                val all = CountDownLatch(4)
                (1..4).map {
                    pool.submit {
                        within(p) {
                            op(child) {
                                all.countDown()
                                all.await()
                                Thread.sleep(50)
                            }
                        }
                    }
                }.forEach { it.get() }
            }
            Profiler.stop()
        } finally {
            pool.submit { Profiler.release() }.get()
            pool.shutdown()
            Profiler.release()
        }
        val row = run.coarseTree.single { it.name == "inFlight:parent" }.children.single()
        assertEquals(4, row.count)
        assertTrue(row.inFlight in 3.5..4.0, "in flight ${row.inFlight}")
    }

    /**
     * Ten requests open together, each waiting with no thread under it: 10 in flight, and so a Wall no
     * longer than the batch's. Sampled, they read as one at a time, and their Wall as ten times the batch's.
     */
    @Test
    fun `executions waiting on no thread are counted`() {
        val batch = parent
        val request = child
        val pool = Executors.newFixedThreadPool(2)
        Profiler.start()
        val run = try {
            op(batch) {
                val p = Profiler.currentExecution()
                val contexts = (1..10).map { Profiler.newContext(p) }
                contexts.map { c -> pool.submit { using(c) { Profiler.enter(request) } } }.forEach { it.get() }
                Thread.sleep(100)
                contexts.map { c -> pool.submit { using(c) { Profiler.exit(request) } } }.forEach { it.get() }
                contexts.forEach { it.end() }
            }
            Profiler.stop()
        } finally {
            pool.submit { Profiler.release() }.get()
            pool.shutdown()
            Profiler.release()
        }
        val batchRow = run.coarseTree.single { it.name == "inFlight:parent" }
        val row = batchRow.children.single()
        assertEquals(10, row.count)
        assertTrue(row.inFlight > 8.0, "in flight ${row.inFlight}")
        val walls = run.wallsOf()
        assertTrue(walls.getValue(row) <= walls.getValue(batchRow), "request ${walls.getValue(row)}, batch ${walls.getValue(batchRow)}")
    }
}
