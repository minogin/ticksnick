package com.ticksnick

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Coarse names other tests register too: a session resets every figure, so sharing a name shares nothing else. */
private const val BATCH = "sampler-shared"
private const val REQUEST = "sampler-outer"
private const val STATEMENT = "sampler-inner"

/**
 * **The Parallelism lens of the wall table**: `In flight`, `Threads [Running Blocked]` and `Off thread`, and the
 * `- off thread` row, on plain non-blocking work - requests and statements in contexts of their own, set down off
 * their thread while they wait, as a non-blocking server holds them. No coroutines: the lens is core's.
 *
 * Each test knows how many executions, threads and waiting contexts there are at once, and checks the figures
 * against that, with tolerances for a busy machine.
 */
class ParallelismLensTest {

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
            // Not sampling: the test stopped it itself.
        }
        Profiler.reclaimDeadSlots()
    }

    private val batch = Profiler.registerCoarse(BATCH)
    private val request = Profiler.registerCoarse(REQUEST)
    private val statement = Profiler.registerCoarse(STATEMENT)

    private val ms = 1_000_000L

    @Volatile
    private var sink: Long = 0

    private fun spinFor(nanos: Long) {
        val until = System.nanoTime() + nanos
        var s = sink or 1L
        while (System.nanoTime() < until) {
            for (i in 0 until 256) s = s * 31 + i
        }
        sink = s
    }

    /** A request waiting on no thread, and its statements, each open in a context of its own under it. */
    private class Waiting(val request: Context, val requestExecution: Execution, val statements: List<Context>)

    /** Opens a request under [parent] and [statements] statements under it on this thread, and sets them all down off it. */
    private fun open(statements: Int, parent: Execution? = null): Waiting {
        val r = Profiler.newContext(parent)
        val e = using(r) {
            Profiler.enter(request)
            Profiler.currentExecution()!!
        }
        val ss = (1..statements).map { Profiler.newContext(e).also { c -> using(c) { Profiler.enter(statement) } } }
        return Waiting(r, e, ss)
    }

    /** Answers [w]: its statements, then the request. */
    private fun close(w: Waiting) {
        w.statements.forEach { c ->
            using(c) { Profiler.exit(statement) }
            c.end()
        }
        using(w.request) { Profiler.exit(request) }
        w.request.end()
    }

    private fun nodeOf(p: Run, name: String): CoarseNode = p.coarseTree.flatMap { it.flatten() }.first { it.name == name }

    private fun ownOf(p: Run, coarse: String, row: String): Run.OwnRow? = p.ownRowsOf(nodeOf(p, coarse))!!.firstOrNull { it.name == row }

    private fun assertNear(expected: Double, actual: Double, tolerance: Double, what: String) =
        assertTrue(kotlin.math.abs(actual - expected) <= tolerance, "$what: expected $expected +/- $tolerance, was $actual")

    /**
     * Eight requests waiting on no thread, each with two statements waiting too: the requests read 8 in flight, no
     * thread, and 24 contexts off thread - their own and their statements' -; the statements 2 in flight and 2 off
     * thread in each request, the sum that holds on a row with no child ops. The requests wait for their statements,
     * so none of their time is their own off thread; the statements' is all theirs.
     */
    @Test
    fun `requests and statements waiting on no thread read in flight and off thread, and a request waits for its statements`() {
        Profiler.start()
        val ws = (1..8).map { open(2) }
        Thread.sleep(400)
        ws.forEach { close(it) }
        val p = Profiler.stop()

        val req = nodeOf(p, REQUEST)
        val stmt = nodeOf(p, STATEMENT)
        assertNear(8.0, req.parallel, 0.8, "requests in flight")
        assertNear(0.0, req.threads, 0.05, "threads inside the requests")
        assertNear(24.0, req.offThread, 2.4, "contexts off thread inside the requests: theirs and their statements'")
        assertNear(2.0, stmt.parallel, 0.2, "statements in flight in one request")
        assertNear(2.0, stmt.offThread, 0.2, "statements off thread in one request")
        // A tick may fall between a request set down and its statements opened, or after they close: a request
        // then waits alone, for a moment.
        assertTrue((ownOf(p, REQUEST, OFF_THREAD_ROW)?.share ?: 0.0) < 0.05, "a request waiting for its statements counted as waiting on its own")
        assertNear(1.0, ownOf(p, STATEMENT, OFF_THREAD_ROW)!!.share, 0.1, "a statement's own time off thread")

        val text = p.render()
        val head = text.lines().first { it.startsWith("Op ") }
        assertTrue(Regex("""In flight\s+Threads\s+\[Running\s+Blocked]\s+Off thread""").containsMatchIn(head), head)
        assertTrue(
            "  In flight, Executions and Per parent count the row's own executions; every other column includes its child ops" in text,
            text,
        )
        assertTrue("  - off thread is the parent op's own time on no thread" in text, text)
    }

    /**
     * A request that works 20 ms on a thread, then waits 80 ms on no thread with nothing under it, reads 80% of its
     * time in `- off thread` and 20% in `- unlabelled`: the `-` rows add up to its own time again.
     */
    @Test
    fun `a request waiting 80 of 100 ms on its own reads 80 percent off thread`() {
        Profiler.start()
        val drivers = (1..4).map {
            thread {
                repeat(6) {
                    val r = Profiler.newContext(null)
                    using(r) {
                        Profiler.enter(request)
                        spinFor(20 * ms)
                    }
                    Thread.sleep(80)
                    using(r) { Profiler.exit(request) }
                    r.end()
                }
            }
        }
        drivers.forEach { it.join() }
        val p = Profiler.stop()

        assertNear(4.0, nodeOf(p, REQUEST).parallel, 0.4, "requests in flight")
        assertNear(0.8, ownOf(p, REQUEST, OFF_THREAD_ROW)!!.share, 0.08, "the request's own time off thread")
        assertNear(0.2, ownOf(p, REQUEST, UNLABELLED_ROW)!!.share, 0.06, "the request's own time on its thread")
        // Four at once: 3.2 waiting and 0.8 on a thread, the 4 in flight.
        assertNear(3.2, nodeOf(p, REQUEST).offThread, 0.4, "contexts off thread in the requests, at once")
        assertNear(0.8, nodeOf(p, REQUEST).threads, 0.2, "threads in the requests, at once")
    }

    /**
     * A request set down off its thread while another thread works under it, with nothing of its own open: it waits
     * for that thread, so its time off thread is not its own, and the thread's is.
     */
    @Test
    fun `a request off thread with a thread working under it waits for that thread`() {
        Profiler.start()
        repeat(4) {
            val w = open(0)
            val forked = Profiler.newContext(w.requestExecution)
            val t = thread { using(forked) { spinFor(100 * ms) } }
            t.join()
            forked.end()
            close(w)
        }
        val p = Profiler.stop()

        assertNull(ownOf(p, REQUEST, OFF_THREAD_ROW)?.takeIf { it.share > 0.05 }, "a request waiting for its thread counted as waiting on its own")
        assertNear(1.0, ownOf(p, REQUEST, UNLABELLED_ROW)!!.share, 0.1, "the thread's work under the request")
        assertNear(1.0, nodeOf(p, REQUEST).offThread, 0.1, "the request's context off thread")
        assertNear(1.0, nodeOf(p, REQUEST).threads, 0.1, "the thread inside the request")
    }

    /**
     * A request whose thread sleeps, with no label, while its statement waits on no thread: the thread waits for
     * the statement, so the time is the statement's, as a caller parked on its join leaves its time to its workers.
     */
    @Test
    fun `a thread parked while its child waits on no thread leaves the time to the child`() {
        Profiler.start()
        repeat(4) {
            val r = Profiler.newContext(null)
            using(r) {
                Profiler.enter(request)
                val s = Profiler.newContext(Profiler.currentExecution())
                using(s) { Profiler.enter(statement) }
                Thread.sleep(100)
                using(s) { Profiler.exit(statement) }
                s.end()
                Profiler.exit(request)
            }
            r.end()
        }
        val p = Profiler.stop()

        assertTrue((ownOf(p, REQUEST, UNLABELLED_ROW)?.share ?: 0.0) < 0.1, "the parked thread counted as the request's own time")
        val walls = p.wallsOf()
        assertNear(1.0, walls.getValue(nodeOf(p, STATEMENT)) / walls.getValue(nodeOf(p, REQUEST)), 0.05, "the statement's part of the request")
        assertNear(1.0, nodeOf(p, REQUEST).threads, 0.1, "the parked thread, inside the request")
        assertNear(1.0, nodeOf(p, REQUEST).offThread, 0.1, "the statement off thread, inside the request")
    }

    /**
     * A batch whose thread waits on its join while two workers run under it reads 1.0 in flight and 3 threads, 2
     * running and 1 blocked: Threads nests what is inside, the caller holding its own thread; In flight counts the
     * row's own executions.
     */
    @Test
    fun `a parent's threads count its workers and the caller waiting on them`() {
        Profiler.start()
        repeat(3) {
            op(batch) {
                val parent = Profiler.currentExecution()
                val workers = (1..2).map { thread { within(parent) { spinFor(150 * ms) } } }
                workers.forEach { it.join() }
            }
        }
        val p = Profiler.stop()

        val b = nodeOf(p, BATCH)
        assertNear(1.0, b.parallel, 0.05, "batches in flight")
        assertNear(3.0, b.threads, 0.3, "threads inside a batch")
        assertNear(2.0, b.running, 0.3, "of them running")
        assertNear(1.0, b.threads - b.running, 0.3, "of them blocked: the caller on its join")
        assertEquals(0.0, b.offThread, "nothing off thread")
        val head = p.render().lines().first { it.startsWith("Op ") }
        assertTrue("Off thread" in head, head)
    }

    /**
     * Eight threads on one lock, inside a fine label: one running, the rest blocked. They finish one after another,
     * so Concurrency is under 8; whatever it is, one of it runs.
     */
    @Test
    fun `threads on a lock read one running and the rest blocked in the own table`() {
        val locked = Profiler.registerFine("lens.locked")
        val lock = Any()
        val go = CountDownLatch(1)
        Profiler.start()
        val threads = (1..8).map {
            thread {
                go.await()
                repeat(8) { op(locked) { synchronized(lock) { spinFor(5 * ms) } } }
            }
        }
        go.countDown()
        threads.forEach { it.join() }
        val p = Profiler.stop()

        val row = p.tableRows().first { it.name == "lens.locked" }
        assertTrue(row.concurrency > 4.0, "threads inside at once: ${row.concurrency}")
        assertNear(1.0, row.running, 0.3, "running: the one holding the lock")
        assertNear(row.concurrency - 1.0, row.concurrency - row.running, 0.3, "blocked on the lock")
    }

    /**
     * Two threads working outside every label read about two running in `(no op)`, over the ticks a thread was in
     * no op, as an operation's threads are: never under one, however short the stretch against the run.
     */
    @Test
    fun `threads in no op read their count at once while any is there`() {
        val touch = Profiler.registerFine("lens.touch")
        Profiler.start()
        // This thread waits inside batch, not in no op, so most of the run has no thread in no op.
        op(batch) {
            Thread.sleep(300)
            val threads = (1..2).map {
                thread {
                    op(touch) { spinFor(1 * ms) }
                    spinFor(150 * ms)
                }
            }
            threads.forEach { it.join() }
            Thread.sleep(300)
        }
        val p = Profiler.stop()

        val row = p.tableRows().first { it.name == Run.NO_OPERATION }
        assertNear(2.0, row.running, 0.3, "threads running in no op, at once")
        assertTrue(row.concurrency >= row.running, "concurrency ${row.concurrency} under running ${row.running}")
        assertTrue(row.activeTicks * p.stepNanos < 300 * ms, "no op's clock time: ${row.activeTicks * p.stepNanos / ms} ms")
    }

    /** A run saved before Off thread was recorded loads with it unknown, and no off-thread row. */
    @Test
    fun `a run saved without off thread loads it as unknown`() {
        Profiler.start()
        val ws = (1..4).map { open(1) }
        Thread.sleep(100)
        ws.forEach { close(it) }
        val run = Profiler.stop()
        val dir = Files.createTempDirectory("lens")
        try {
            val file = run.save(dir)
            val old = Files.readAllLines(file).filter { l -> listOf("offThreadTicks", "offOwnTicks", "ownFineRunning").none { "$it\t" in l } }
            Files.write(file, old)
            val loaded = Run.load(file)
            val stmt = nodeOf(loaded, STATEMENT)
            assertTrue(stmt.offThread.isNaN(), "off thread from a run without it: ${stmt.offThread}")
            assertNull(loaded.ownRowsOf(stmt)!!.firstOrNull { it.name == OFF_THREAD_ROW })
            val line = loaded.render().lines().first { it.trimStart().startsWith("$STATEMENT ") }
            assertTrue(line.trimEnd().endsWith("?") || "?" in line, line)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
