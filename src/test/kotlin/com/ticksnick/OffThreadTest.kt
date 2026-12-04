package com.ticksnick

import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertTrue

/** Coarse names other tests already register: the registry holds 64 coarse types for the life of the test JVM. */
private const val REQUEST = "sampler-outer"
private const val STATEMENT = "sampler-inner"

/**
 * Executions waiting on no thread: requests set down off their thread, statements open under them, each in a
 * context of its own, as a non-blocking server holds them. The sampler counts them from tables it keeps by
 * the threads' logs. Each test knows how many wait at once and checks `Parallel`, and Wall where it says more.
 */
class OffThreadTest {

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
            // Not sampling: the test stopped it itself.
        }
        Profiler.reclaimDeadSlots()
    }

    private val request = Profiler.registerCoarse(REQUEST)
    private val statement = Profiler.registerCoarse(STATEMENT)

    /** A request waiting on no thread, and its statements, each open in a context of its own under it. */
    private class Waiting(val request: Context, val statements: List<Context>)

    /** Opens a request and [statements] statements under it on this thread, and sets them all down off it. */
    private fun open(statements: Int): Waiting {
        val r = Profiler.newContext(null)
        val parent = using(r) {
            Profiler.enter(request)
            Profiler.currentExecution()
        }
        val ss = (1..statements).map { Profiler.newContext(parent).also { c -> using(c) { Profiler.enter(statement) } } }
        return Waiting(r, ss)
    }

    /** Answers [w]: its statements still open, then the request. */
    private fun close(w: Waiting, statements: List<Context> = w.statements) {
        statements.forEach { c ->
            using(c) { Profiler.exit(statement) }
            c.end()
        }
        using(w.request) { Profiler.exit(request) }
        w.request.end()
    }

    private fun nodeOf(p: Run, name: String): CoarseNode = p.coarseTree.flatMap { it.flatten() }.first { it.name == name }

    private fun assertNear(expected: Double, actual: Double, tolerance: Double, what: String) =
        assertTrue(kotlin.math.abs(actual - expected) <= tolerance, "$what: expected $expected +/- $tolerance, was $actual")

    /**
     * Ten thousand requests waiting, each with two statements: more parents than the walk's table for a tick
     * holds, which read the statements one at a time when the waiting were read each tick.
     */
    @Test
    fun `ten thousand requests waiting count as many, each with its two statements`() {
        Profiler.start()
        val opened = System.nanoTime()
        val ws = (1..10_000).map { open(2) }
        Thread.sleep(400)
        ws.forEach { close(it) }
        val spanned = (System.nanoTime() - opened).toDouble()
        val p = Profiler.stop()

        val walls = p.wallsOf()
        val req = nodeOf(p, REQUEST)
        val stmt = nodeOf(p, STATEMENT)
        assertNear(10_000.0, req.parallel, 1_500.0, "requests at a time")
        assertNear(2.0, stmt.parallel, 0.1, "statements at a time in one request")
        assertNear(1.0, walls.getValue(req) / spanned, 0.15, "the requests' Wall against the time they spanned")
        assertNear(1.0, walls.getValue(stmt) / walls.getValue(req), 0.1, "the statements of the requests")
    }

    /** Requests set down before the session starts: found on the threads' lists at its first tick. */
    @Test
    fun `requests waiting before the session starts count from its first tick`() {
        val ws = (1..8).map { open(1) }
        Profiler.start()
        Thread.sleep(300)
        ws.forEach { close(it) }
        val p = Profiler.stop()

        assertNear(8.0, nodeOf(p, REQUEST).parallel, 0.8, "requests at a time")
        assertNear(1.0, nodeOf(p, STATEMENT).parallel, 0.1, "statements at a time in one request")
    }

    /**
     * Each request taken onto a thread of its own for a while, then set down there, and that thread gone:
     * counted once the whole time - by the walk while a thread has it, by the tables before and after.
     */
    @Test
    fun `a request that moves to another thread and waits again counts once`() {
        Profiler.start()
        val ws = (1..8).map { open(1) }
        Thread.sleep(100)
        ws.map { w -> thread { using(w.request) { Thread.sleep(100) } } }.forEach { it.join() }
        Thread.sleep(100)
        ws.forEach { close(it) }
        val p = Profiler.stop()

        assertNear(8.0, nodeOf(p, REQUEST).parallel, 0.8, "requests at a time")
        assertNear(1.0, nodeOf(p, STATEMENT).parallel, 0.1, "statements at a time in one request")
    }

    /**
     * One statement of each request answered on a thread that keeps its context on 200 ms more: two
     * statements a request for 200 ms, then one for 200, so 1.5 at a time - 2 if the tables kept it.
     */
    @Test
    fun `a statement closed while its context stays on a thread stops counting`() {
        Profiler.start()
        val ws = (1..8).map { open(2) }
        Thread.sleep(200)
        ws.map { w ->
            thread {
                using(w.statements[0]) {
                    Profiler.exit(statement)
                    Thread.sleep(200)
                }
                w.statements[0].end()
            }
        }.forEach { it.join() }
        ws.forEach { close(it, it.statements.drop(1)) }
        val p = Profiler.stop()

        assertNear(1.5, nodeOf(p, STATEMENT).parallel, 0.15, "statements at a time in one request")
    }

    /**
     * As the one before, but the list holding the statements is copied while they are on the other threads,
     * by many more contexts set down on it, which drops them from it: still 1.5 at a time, the tables having
     * let them go when they came onto those threads.
     */
    @Test
    fun `a statement closed on a thread after its list was copied stops counting`() {
        Profiler.start()
        val ws = (1..8).map { open(2) }
        Thread.sleep(200)
        val on = java.util.concurrent.CountDownLatch(ws.size)
        val go = java.util.concurrent.CountDownLatch(1)
        val ts = ws.map { w ->
            thread {
                using(w.statements[0]) {
                    on.countDown()
                    go.await()
                    Profiler.exit(statement)
                    Thread.sleep(200)
                }
                w.statements[0].end()
            }
        }
        on.await()
        // Set down here and answered at once: they fill this thread's list, which is copied many times over.
        repeat(200) { close(open(1)) }
        go.countDown()
        ts.forEach { it.join() }
        ws.forEach { close(it, it.statements.drop(1)) }
        val p = Profiler.stop()

        assertNear(1.5, nodeOf(p, STATEMENT).parallel, 0.15, "statements at a time in one request")
    }

    /** Requests waiting across two sessions: counted in each, the first's tables leaving nothing in the second. */
    @Test
    fun `requests waiting across two sessions count in both`() {
        val ws = (1..8).map { open(1) }
        Profiler.start()
        Thread.sleep(200)
        val first = Profiler.stop()
        Profiler.start()
        Thread.sleep(200)
        ws.forEach { close(it) }
        val second = Profiler.stop()

        // The first session sees them open and none closed: its tree may have no row for them to read.
        first.coarseTree.flatMap { it.flatten() }.firstOrNull { it.name == REQUEST }?.let {
            assertNear(8.0, it.parallel, 0.8, "requests at a time, first session")
        }
        assertNear(8.0, nodeOf(second, REQUEST).parallel, 0.8, "requests at a time, second session")
        assertNear(1.0, nodeOf(second, STATEMENT).parallel, 0.1, "statements at a time, second session")
    }
}
