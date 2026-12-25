package com.ticksnick

import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** Coarse names other tests already register: the registry holds 64 coarse types for the life of the test JVM. */
private const val REQUEST = "sampler-outer"
private const val STATEMENT = "sampler-inner"

/**
 * Executions waiting on no thread: requests set down off their thread, statements open under them, each in a
 * context of its own, as a non-blocking server holds them. The sampler counts them from tables it keeps by
 * the threads' logs. Each test knows how many wait at once and checks `Concurrent`, and Wall where it says more.
 */
class OffThreadTest {

    @AfterTest
    fun stopSampling() {
        holdTick = null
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
    private class Waiting(val request: Strand, val statements: List<Strand>)

    /** Opens a request and [statements] statements under it on this thread, and sets them all down off it. */
    private fun open(statements: Int): Waiting {
        val r = strand(null)
        val parent = r.mount {
            Profiler.enter(request)
            Profiler.currentExecution()
        }
        val ss = (1..statements).map { strand(parent).also { c -> c.mount { Profiler.enter(statement) } } }
        return Waiting(r, ss)
    }

    /** Answers [w]: its statements still open, then the request. */
    private fun close(w: Waiting, statements: List<Strand> = w.statements) {
        statements.forEach { c ->
            c.mount { Profiler.exit(statement) }
        }
        w.request.mount { Profiler.exit(request) }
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
        val sampler = Profiler.runningSampler()!!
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
        assertEquals(0L, sampler.netFixes, "lines the safety net found missed")
    }

    /** Requests set down before the session starts: found on the threads' lists at its first tick. */
    @Test
    fun `requests waiting before the session starts count from its first tick`() {
        val ws = (1..8).map { open(1) }
        Profiler.start()
        val sampler = Profiler.runningSampler()!!
        Thread.sleep(300)
        ws.forEach { close(it) }
        val p = Profiler.stop()

        assertNear(8.0, nodeOf(p, REQUEST).parallel, 0.8, "requests at a time")
        assertNear(1.0, nodeOf(p, STATEMENT).parallel, 0.1, "statements at a time in one request")
        assertEquals(0L, sampler.netFixes, "lines the safety net found missed")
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
        ws.map { w -> thread { w.request.mount { Thread.sleep(100) } } }.forEach { it.join() }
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
                w.statements[0].mount {
                    Profiler.exit(statement)
                    Thread.sleep(200)
                }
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
                w.statements[0].mount {
                    on.countDown()
                    go.await()
                    Profiler.exit(statement)
                    Thread.sleep(200)
                }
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

    /**
     * Requests set down by a thread that has ended since, and so listed on no list a live thread keeps: a
     * session that starts after it finds them on the shared list the thread left them to.
     */
    @Test
    fun `requests set down by a thread that ended count in the next session`() {
        val ws = (1..8).map { open(1) }
        // Taken onto another thread and set down there: listed on its list, which goes when it ends.
        thread { ws.forEach { w -> (w.statements + w.request).forEach { it.mount { } } } }.join()
        Profiler.reclaimDeadSlots()
        Profiler.start()
        Thread.sleep(300)
        ws.forEach { close(it) }
        val p = Profiler.stop()

        assertNear(8.0, nodeOf(p, REQUEST).parallel, 0.8, "requests at a time")
        assertNear(1.0, nodeOf(p, STATEMENT).parallel, 0.1, "statements at a time in one request")
    }

    /**
     * Requests taken by other threads while the thread that set them down copies its list, round after
     * round: the copy must not drop one a taker holds before that taker writes its line, or the tables
     * count it open after it ended, for the rest of the session. The race is narrow and a run this short
     * seldom meets it: the test keeps the tables whole under takers and copies, not more.
     */
    @Test
    fun `requests taken while their list is copied leave nothing counted once they end`() {
        Profiler.start()
        val sampler = Profiler.runningSampler()!!
        val takers = 8
        val rounds = 300
        // The same takers every round: threads made anew would run past the slot ceiling.
        val phaser = java.util.concurrent.Phaser(takers + 1)
        val box = java.util.concurrent.atomic.AtomicReference<List<Waiting>>(emptyList())
        val pool = (0 until takers).map { k ->
            thread {
                repeat(rounds) {
                    phaser.arriveAndAwaitAdvance()
                    val ws = box.get()
                    for (j in k until ws.size step takers) {
                        ws[j].request.mount { Profiler.exit(request) }
                    }
                    phaser.arriveAndAwaitAdvance()
                }
            }
        }
        repeat(rounds) {
            box.set((1..PARKED_ROOM).map { open(0) })
            // A tick, so the tables count them waiting before they are taken.
            Thread.sleep(1)
            phaser.arriveAndAwaitAdvance()
            // Set down here and answered at once while they are taken: the list is copied many times over.
            repeat(4 * PARKED_ROOM) { close(open(0)) }
            phaser.arriveAndAwaitAdvance()
        }
        pool.forEach { it.join() }
        Thread.sleep(20)
        Profiler.stop()

        assertEquals(0, sampler.offHeld(), "executions the tables still count open")
    }

    /**
     * A request closed by one thread while the thread that opened it copies its list, between the close and the
     * closer's line: the copy drops the request, as it has ended, and the closer must write its line all the same, or
     * the tables count it open for the rest of the session. The sampler is held back meanwhile, so its safety net,
     * which reads the lists, cannot put it right.
     */
    @Test
    fun `a request closed while its list is copied is not counted once it ends`() {
        val held = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val copied = CountDownLatch(1)
        holdTick = { k -> if (k == 30L) 50_000_000L.also { held.countDown() } else 0L }
        Profiler.start()
        val sampler = Profiler.runningSampler()!!
        val s = strand(null)
        var dropped = false
        // A thread of its own: its list starts at its first size.
        val opener = thread {
            s.open(request)
            closed.await()
            val others = List(PARKED_ROOM + 1) { strand(null).also { it.open(request) } }
            dropped = s.parkedOn == null
            copied.countDown()
            others.forEach { it.close(request) }
        }
        held.await()
        // The key is read after the strand lets the execution go and before the line.
        s.close(request, object {
            override fun toString() = "closed".also { closed.countDown(); copied.await() }
        })
        opener.join()
        Thread.sleep(100)
        Profiler.stop()

        assertTrue(dropped, "the copy kept the closed request, so the case is not made")
        assertEquals(0, sampler.offHeld(), "executions the tables still count open")
        assertEquals(0L, sampler.netFixes, "lines the safety net found missed")
    }

    /**
     * Requests closed behind the tables' back, as a line lost would leave them: the safety net finds each
     * on its list, counts the miss, and the tables let it go.
     */
    @Test
    fun `the safety net puts right a request whose line was lost`() {
        Profiler.start()
        val sampler = Profiler.runningSampler()!!
        val ws = (1..8).map { open(0) }
        Thread.sleep(50)
        ws.forEach { w ->
            w.request.innermost!!.markClosed()
            w.request.innermost = w.request.bottom
        }
        Thread.sleep(50)
        Profiler.stop()

        assertEquals(8L, sampler.netFixes, "lines the safety net found missed")
        assertEquals(0, sampler.offHeld(), "executions the tables still count open")
    }

    /** A request waiting while a task works within it, on another thread: counted once, by the tables. */
    @Test
    fun `a request waiting while a task works within it counts once`() {
        Profiler.start()
        val ws = (1..4).map { open(0) }
        Thread.sleep(50)
        ws.map { w ->
            val parent = w.request.innermost
            thread { strand(parent).mount { Profiler.enter(statement); Thread.sleep(200); Profiler.exit(statement) } }
        }.forEach { it.join() }
        ws.forEach { close(it) }
        val p = Profiler.stop()

        assertNear(4.0, nodeOf(p, REQUEST).parallel, 0.4, "requests at a time")
        assertNear(1.0, nodeOf(p, STATEMENT).parallel, 0.1, "statements at a time in one request")
    }

    /** Four requests waiting and four on threads of their own: eight at a time, the walk's and the tables'. */
    @Test
    fun `requests waiting and requests on threads count together`() {
        Profiler.start()
        val ws = (1..4).map { open(0) }
        (1..4).map {
            thread {
                val r = strand(null)
                r.mount {
                    Profiler.enter(request)
                    Thread.sleep(300)
                    Profiler.exit(request)
                }
            }
        }.forEach { it.join() }
        ws.forEach { close(it) }
        val p = Profiler.stop()

        assertNear(8.0, nodeOf(p, REQUEST).parallel, 0.8, "requests at a time")
    }

    /** Requests counted by one session and closed before the next starts: nothing of them in the next. */
    @Test
    fun `requests closed between two sessions do not count in the second`() {
        val ws = (1..8).map { open(1) }
        Profiler.start()
        Thread.sleep(100)
        Profiler.stop()
        ws.forEach { close(it) }
        Profiler.start()
        val sampler = Profiler.runningSampler()!!
        Thread.sleep(100)
        Profiler.stop()

        assertEquals(0, sampler.offHeld(), "executions the second session counts open")
        assertEquals(0, sampler.offNodeCount(), "nodes the second session holds anything on")
    }

    /**
     * Requests set down by threads that ended, each with its own tree: once they are answered, the
     * sampler holds none of those nodes and its tick no longer adds to them.
     */
    @Test
    fun `nodes nothing waits on any more leave the sampler's list`() {
        Profiler.start()
        val sampler = Profiler.runningSampler()!!
        val ws = (1..100).map {
            var w: Waiting? = null
            thread { w = open(1) }.join()
            w!!
        }
        Thread.sleep(50)
        ws.forEach { close(it) }
        Thread.sleep(50)
        Profiler.stop()

        assertEquals(0, sampler.offNodeCount(), "nodes the sampler still adds to")
    }

    /** What the tables marked - contexts, executions, nodes - keeps the session's mark, not its sampler. */
    @Test
    fun `what the tables marked does not keep the sampler once it stops`() {
        Profiler.start()
        val ws = (1..8).map { open(1) }
        Thread.sleep(50)
        Profiler.stop()
        val marks = ws.flatMap { w ->
            val c = w.statements[0]
            val e = c.innermost!!
            val parent = e.parent!!
            listOf(c.countedBy, e.off, (e.off as? OffMark)?.by, e.path?.offBy, parent.off, (parent.off as? OffMark)?.by)
        }
        ws.forEach { close(it) }

        assertTrue(marks.count { it != null } >= 3 * ws.size, "marks the tables left: $marks")
        assertFalse(marks.any { it is Sampler }, "a mark that holds the sampler")
    }

    /** A session that failed reads no log any more: the threads stop writing them, or they would only grow. */
    @Test
    fun `a session that failed stops the threads' logs`() {
        Profiler.start()
        val sampler = Profiler.runningSampler()!!
        sampler.fail("failed on purpose by a test")
        sampler.join(5_000)
        val slot = Profiler.slot()
        val before = slot.logWritten
        val ws = (1..3 * LOG_ROOM).map { open(0) }
        val after = slot.logWritten
        ws.forEach { close(it) }
        Profiler.stop()

        assertEquals(before, after, "lines written after the session failed")
    }

    /**
     * Requests set down by a thread past the slot ceiling, which the sampler does not read: its lines go
     * to the shared log, where the sampler counts them, and its own log stays empty.
     */
    @Test
    fun `requests set down by a thread past the slot ceiling count`() {
        Profiler.start()
        val past = OpSlot(-1)
        val ws = (1..8).map {
            val w = open(0)
            past.mount(w.request)
            past.takeOff(w.request)
            w
        }
        Thread.sleep(300)
        ws.forEach { close(it) }
        val p = Profiler.stop()

        assertNear(8.0, nodeOf(p, REQUEST).parallel, 0.8, "requests at a time")
        assertEquals(0L, past.logWritten, "lines in the log of the thread past the ceiling")
    }

    /**
     * A log the sampler is behind on: written past its room, read part way, written past its room again.
     * It wraps over lines read and grows over lines unread, and every unread line is in order in its place.
     */
    @Test
    fun `a log keeps every unread line in its place as it grows`() {
        val s = OpSlot(0)
        val cs = (0 until 3 * LOG_ROOM).map { strand(null) }
        Profiler.logging = true
        try {
            cs.take(LOG_ROOM + 10).forEach { s.note(it) }
            OpSlot.LOG_READ.setRelease(s, 500L)
            cs.drop(LOG_ROOM + 10).forEach { s.note(it) }
        } finally {
            Profiler.logging = false
        }

        assertEquals(cs.size.toLong(), s.logWritten)
        val m = s.log.size - 1
        for (q in 500 until cs.size) assertSame(cs[q], s.log[q and m], "line $q")
    }
}
