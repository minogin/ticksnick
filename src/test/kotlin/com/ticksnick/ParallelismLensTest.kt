package com.ticksnick

import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Coarse names other tests register too: a session resets every figure, so sharing a name shares nothing else. */
private const val BATCH = "sampler-shared"
private const val REQUEST = "sampler-outer"
private const val STATEMENT = "sampler-inner"

/**
 * **The Parallelism lens of the wall table**: `Concurrent` and `Thread load [Running Blocked]`, and the `- off thread`
 * row, on plain non-blocking work - requests and statements in contexts of their own, set down off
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
    private class Waiting(val request: Strand, val requestExecution: Execution, val statements: List<Strand>)

    /** Opens a request under [parent] and [statements] statements under it on this thread, and sets them all down off it. */
    private fun open(statements: Int, parent: Execution? = null): Waiting {
        val r = strand(parent)
        val e = r.mount {
            Profiler.enter(request)
            Profiler.currentExecution()!!
        }
        val ss = (1..statements).map { strand(e).also { c -> c.mount { Profiler.enter(statement) } } }
        return Waiting(r, e, ss)
    }

    /** Answers [w]: its statements, then the request. */
    private fun close(w: Waiting) {
        w.statements.forEach { c ->
            c.mount { Profiler.exit(statement) }
        }
        w.request.mount { Profiler.exit(request) }
    }

    private fun nodeOf(p: Run, name: String): CoarseNode = p.coarseTree.flatMap { it.flatten() }.first { it.name == name }

    private fun ownOf(p: Run, coarse: String, row: String): Run.OwnRow? = p.ownRowsOf(nodeOf(p, coarse))!!.firstOrNull { it.name == row }

    private fun assertNear(expected: Double, actual: Double, tolerance: Double, what: String) =
        assertTrue(kotlin.math.abs(actual - expected) <= tolerance, "$what: expected $expected +/- $tolerance, was $actual")

    /**
     * Eight requests waiting on no thread, each with two statements waiting too: the requests read 8 in flight and
     * no thread, the statements 2 in flight in each request. The statements are forks of the requests, beside them:
     * each request's time off thread is all its own, and so is each statement's.
     */
    @Test
    fun `requests and statements waiting on no thread read in flight and off thread, each its own time beside the other`() {
        Profiler.start()
        val ws = (1..8).map { open(2) }
        Thread.sleep(400)
        ws.forEach { close(it) }
        val p = Profiler.stop()

        val req = nodeOf(p, REQUEST)
        val stmt = nodeOf(p, STATEMENT)
        assertNear(8.0, req.parallel, 0.8, "requests in flight")
        assertNear(0.0, req.threads, 0.05, "threads inside the requests")
        assertNear(2.0, stmt.parallel, 0.2, "statements in flight in one request")
        assertTrue(stmt.forked, "a statement in a strand of its own is a fork of the request")
        assertNear(1.0, ownOf(p, REQUEST, OFF_THREAD_ROW)!!.share, 0.1, "a request's own time off thread, its forks waiting beside it")
        assertNear(1.0, ownOf(p, STATEMENT, OFF_THREAD_ROW)!!.share, 0.1, "a statement's own time off thread")

        val text = p.render()
        val head = text.lines().first { it.startsWith("Op ") }
        assertTrue(Regex("""Concurrent\s+Waiting\s+Wait efficiency \|\s+Thread load\s+\[Running\s+Blocked]""").containsMatchIn(head), head)
        assertFalse("Off thread" in head, "the Off thread column, dropped: $head")
        // The list under the table: each column under whose work it holds, and the - row's own line.
        fun at(line: String) = text.indexOf("\n$line").also { assertTrue(it >= 0, "no '$line': $text") }
        val order = listOf(
            "  Columns, the op's own executions", "    Concurrent ", "  Columns, with its child ops\n", "    Wall ",
            "  Columns, with its child ops and forks", "    Waiting ", "    Thread load ",
        ).map { at(it) }
        assertEquals(order.sorted(), order, text)
        at("    - off thread ")

        // The own table's Off thread: each op's `- off thread` time summed, so an op that only waited is a row.
        val statementsOff = p.rows().first { it.name == STATEMENT }.offOwnTicks * p.sampleNanos / 1e9
        assertNear(16 * 0.4, statementsOff, 1.0, "sixteen statements' own time off thread, summed")
        assertTrue(text.lines().any { it.startsWith("$STATEMENT *") }, "a statement that only waited has its own row: $text")
        assertFalse(Regex("never sampled: [^\n]*$STATEMENT").containsMatchIn(text), text)
    }

    /**
     * `Wait efficiency`: a request whose two statements wait on no thread one after the other could have waited half as
     * long, had they waited together - 50%; waiting together, 100%. A row with no forks waiting has none.
     */
    @Test
    fun `forks waiting one after the other read half the wait efficiency of forks waiting together`() {
        fun requests(together: Boolean): Run {
            Profiler.start()
            repeat(3) {
                val r = strand(null)
                r.mount {
                    Profiler.enter(request)
                    val e = Profiler.currentExecution()
                    if (together) {
                        val ss = (1..2).map { strand(e).also { c -> c.mount { Profiler.enter(statement) } } }
                        Thread.sleep(150)
                        ss.forEach { c ->
                            c.mount { Profiler.exit(statement) }
                        }
                    } else repeat(2) {
                        val s = strand(e)
                        s.mount { Profiler.enter(statement) }
                        Thread.sleep(150)
                        s.mount { Profiler.exit(statement) }
                    }
                    Profiler.exit(request)
                }
            }
            return Profiler.stop()
        }
        val inARow = requests(together = false)
        val together = requests(together = true)

        assertNear(0.5, nodeOf(inARow, REQUEST).waitEfficiency, 0.1, "two statements waiting one after the other")
        assertNear(1.0, nodeOf(together, REQUEST).waitEfficiency, 0.1, "two statements waiting together")
        assertTrue(nodeOf(inARow, STATEMENT).waitEfficiency.isNaN(), "a statement has no forks")
        val text = inARow.render()
        assertTrue("Wait efficiency" in text.lines().first { it.startsWith("Op ") }, text)
    }

    /**
     * A batch that only waits for two forks keeps its `- unlabelled` row: the batch's row counts the forks' threads,
     * so only this row says the batch's own strand was blocked the whole time.
     */
    @Test
    fun `unlabelled beside forks only is drawn, the parent's own strand blocked`() {
        Profiler.start()
        repeat(4) {
            op(batch) {
                val forks = (1..2).map { strand() }
                forks.map { s -> thread { s.mount { op(request) { spinFor(50 * ms) } } } }.forEach { it.join() }
            }
        }
        val p = Profiler.stop()

        assertTrue(nodeOf(p, REQUEST).forked, "a request in a strand of its own is a fork of the batch")
        val own = ownOf(p, BATCH, UNLABELLED_ROW)!!
        assertNear(1.0, own.share, 0.1, "the batch's own time, waiting")
        assertNear(1.0, own.threads - own.running, 0.15, "the batch's own strand blocked in its joins")
        val lines = p.render().lines()
        val under = lines.dropWhile { !it.startsWith("$BATCH ") }.drop(1).takeWhile { it.startsWith("  ") && !it.startsWith("  -  ") }
        assertTrue(under.any { it.trimStart().startsWith("$SPLIT_MARK $UNLABELLED_ROW") }, "the unlabelled row: $under")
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
                    val r = strand(null)
                    r.mount {
                        Profiler.enter(request)
                        spinFor(20 * ms)
                    }
                    Thread.sleep(80)
                    r.mount { Profiler.exit(request) }
                }
            }
        }
        drivers.forEach { it.join() }
        val p = Profiler.stop()

        assertNear(4.0, nodeOf(p, REQUEST).parallel, 0.4, "requests in flight")
        assertNear(0.8, ownOf(p, REQUEST, OFF_THREAD_ROW)!!.share, 0.08, "the request's own time off thread")
        assertNear(0.2, ownOf(p, REQUEST, UNLABELLED_ROW)!!.share, 0.06, "the request's own time on its thread")
        // Four at once: 0.8 on a thread, the rest waiting.
        assertNear(0.8, nodeOf(p, REQUEST).threads, 0.2, "threads in the requests, at once")
    }

    /**
     * A request set down off its thread while a fork of it works on another thread, with nothing of its own open:
     * the fork runs beside the request, so the request's time off thread is its own, and none of the fork's work is.
     * The fork's thread still counts inside the request, which it worked for.
     */
    @Test
    fun `a request off thread with a fork working beside it waits on its own`() {
        Profiler.start()
        repeat(4) {
            val w = open(0)
            val forked = strand(w.requestExecution)
            val t = thread { forked.mount { spinFor(100 * ms) } }
            t.join()
            close(w)
        }
        val p = Profiler.stop()

        assertNear(1.0, ownOf(p, REQUEST, OFF_THREAD_ROW)!!.share, 0.1, "the request's own time off thread")
        assertNull(ownOf(p, REQUEST, UNLABELLED_ROW)?.takeIf { it.share > 0.05 }, "the fork's work counted as the request's own time")
        assertNear(1.0, nodeOf(p, REQUEST).threads, 0.1, "the thread inside the request")
    }

    /**
     * A request whose thread sleeps, with no label, while a statement forked from it waits on no thread: the
     * sleep is the request's own time, whatever the statement does beside it; TickSnick cannot tell what the
     * request waits for.
     */
    @Test
    fun `a thread parked while its fork waits on no thread is the parent's own time`() {
        Profiler.start()
        repeat(4) {
            val r = strand(null)
            r.mount {
                Profiler.enter(request)
                val s = strand(Profiler.currentExecution())
                s.mount { Profiler.enter(statement) }
                Thread.sleep(100)
                s.mount { Profiler.exit(statement) }
                Profiler.exit(request)
            }
        }
        val p = Profiler.stop()

        assertNear(1.0, ownOf(p, REQUEST, UNLABELLED_ROW)!!.share, 0.1, "the parked thread, the request's own time")
        assertTrue(nodeOf(p, STATEMENT).forked, "the statement is a fork of the request")
        assertNear(1.0, nodeOf(p, REQUEST).threads, 0.1, "the parked thread, inside the request")
    }

    /**
     * A batch whose thread waits on its join while two workers run under it reads 1.0 in flight and 3 threads, 2
     * running and 1 blocked: Thread load nests what is inside, the caller holding its own thread; Concurrent counts the
     * row's own executions.
     */
    @Test
    fun `a parent's threads count its workers and the caller waiting on them`() {
        Profiler.start()
        repeat(3) {
            op(batch) {
                val parent = Profiler.currentExecution()
                val workers = (1..2).map { thread { strand(parent).mount { spinFor(150 * ms) } } }
                workers.forEach { it.join() }
            }
        }
        val p = Profiler.stop()

        val b = nodeOf(p, BATCH)
        assertNear(1.0, b.parallel, 0.05, "batches in flight")
        assertNear(3.0, b.threads, 0.3, "threads inside a batch")
        assertNear(2.0, b.running, 0.3, "of them running")
        assertNear(1.0, b.threads - b.running, 0.3, "of them blocked: the caller on its join")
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
        val together = CountDownLatch(2)
        var lastSleep = 0L
        val from = System.nanoTime()
        Profiler.start()
        // This thread waits inside batch, not in no op, so most of the run has no thread in no op.
        op(batch) {
            Thread.sleep(300)
            val threads = (1..2).map {
                thread {
                    together.countDown()
                    together.await()
                    op(touch) { spinFor(1 * ms) }
                    spinFor(150 * ms)
                }
            }
            threads.forEach { it.join() }
            val joined = System.nanoTime()
            Thread.sleep(300)
            lastSleep = System.nanoTime() - joined
        }
        val p = Profiler.stop()
        val took = System.nanoTime() - from

        val row = p.tableRows().first { it.name == Run.NO_OPERATION }
        assertNear(2.0, row.running, 0.3, "threads running in no op, at once")
        assertTrue(row.concurrency >= row.running, "concurrency ${row.concurrency} under running ${row.running}")
        // Against the time the run took, not a nominal one: a busy machine can make the threads, or a tick, late. No thread
        // was in no op in the last sleep, and half of it is left for the edges.
        val clock = row.activeTicks * p.sampleNanos
        assertTrue(clock < took - lastSleep / 2, "no op's clock time: ${clock / ms} ms of ${took / ms} ms")
    }

    /** A run saved before the time off thread was recorded loads with no off-thread row. */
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
            assertNull(loaded.ownRowsOf(stmt)!!.firstOrNull { it.name == OFF_THREAD_ROW })
            // A statement in a strand of its own is a fork of its request: `> sampler-inner`.
            val line = loaded.render().lines().first { it.trimStart().startsWith("$FORK_MARK $STATEMENT ") }
            assertTrue(line.trimEnd().endsWith("?") || "?" in line, line)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }
}
