package com.ticksnick

import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Coarse names other tests already register: the registry holds 64 coarse types for the life of the
 * test JVM, and the suite is near it. A session resets every figure, so sharing a name shares nothing else.
 */
private const val JOB = "sampler-outer"
private const val PART = "sampler-inner"

/**
 * The fine rows under a coarse row, through a real sampler, where fine labels run in parallel.
 *
 * Each part of each execution is a timed spin, so the true share of every row is known: a row is
 * checked against it, not against what the code happened to print. The executions are a few
 * milliseconds and there are dozens of them, so every row rests on hundreds of samples, and the
 * tolerances are wide enough for a busy machine and narrow enough to fail a split of the row's
 * samples by label, which reads a leaf half on one thread and half on two as 25% / 26% / 49%.
 */
class OwnTimeTest {

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
            // Not sampling: the test stopped it itself.
        }
        // The pools' and drivers' threads have exited by now; give their slots back, as a session
        // would within a second, so the registry tests after this one start from a clean ceiling.
        Profiler.reclaimDeadSlots()
    }

    /** Shuts [pool] down and waits for its threads to exit, so their slots can be reclaimed. */
    private fun close(pool: java.util.concurrent.ExecutorService) {
        pool.shutdown()
        pool.awaitTermination(10, java.util.concurrent.TimeUnit.SECONDS)
    }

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

    private val ms = 1_000_000L

    private fun nodeOf(p: Run, name: String): CoarseNode =
        p.coarseTree.flatMap { it.flatten() }.first { it.name == name }

    private fun ownOf(p: Run, coarse: String, fine: String): Run.OwnRow? =
        p.ownRowsOf(nodeOf(p, coarse))!!.firstOrNull { it.name == fine }

    private fun share(p: Run, coarse: String, fine: String): Double = ownOf(p, coarse, fine)?.share ?: 0.0

    private fun assertNear(expected: Double, actual: Double, tolerance: Double, what: String) =
        assertTrue(kotlin.math.abs(actual - expected) <= tolerance, "$what: expected $expected +/- $tolerance, was $actual")

    /**
     * Every fine op under a coarse one is a row, however many and however small: TickSnick does not decide which
     * ops matter, and a row that is missing reads as never called. A filter is the reader's way to fewer rows.
     */
    @Test
    fun `every fine op under a coarse one is a row, however small`() {
        val job = Profiler.registerCoarse(JOB)
        val big = Profiler.registerFine("own.big")
        val tiny = (0 until 9).map { Profiler.registerFine("own.tiny$it") }
        Profiler.start()
        repeat(20) {
            op(job) {
                op(big) { spinFor(10 * ms) }
                for (t in tiny) repeat(100) { op(t) { } }
            }
        }
        val p = Profiler.stop()
        val profile = Profile("p", listOf(java.nio.file.Path.of("0.tsr")), listOf(p))
        val names = profile.wallTable.rows.flatMap { it.children }.map { it.name }
        for (name in listOf("own.big") + (0 until 9).map { "own.tiny$it" }) assertTrue(name in names, "$name is not a row: $names")
    }

    /**
     * A job half on its own thread and half handed to two helpers, on two drivers at once. Each helper task is a fork
     * of the job that opens no coarse op of its own, only the fine `b`: work beside the job, not in it. So `b` is a
     * fork's row under the job, with no share of it; the job's own time is `a` and its thread parked on the helpers.
     */
    @Test
    fun `a fine op on forks with no coarse op of their own is a fork's row under the origin, no part of its own time`() {
        val job = Profiler.registerCoarse(JOB)
        val a = Profiler.registerFine("own.a")
        val b = Profiler.registerFine("own.b")
        val helpers = Executors.newFixedThreadPool(4)
        Profiler.start()
        val drivers = (1..2).map {
            thread {
                repeat(60) {
                    op(job) {
                        op(a) { spinFor(4 * ms) }
                        (1..2).map { val s = strand(); helpers.submit(Callable { s.mount { op(b) { spinFor(4 * ms) } } }) }.forEach { it.get() }
                    }
                }
            }
        }
        drivers.forEach { it.join() }
        val p = Profiler.stop()
        close(helpers)

        assertNear(2.0, nodeOf(p, JOB).parallel, 0.4, "jobs at a time")
        assertNull(ownOf(p, JOB, "own.b"), "b ran on forks of the job, beside it, yet is in its own time")
        // A sample may catch a helper in the strand and not yet in b: the only other row there can be.
        val fork = p.forkRowsOf(nodeOf(p, JOB)).single { it.name != UNLABELLED_ROW }
        assertEquals("own.b", fork.name)
        assertEquals(240L, fork.calls, "two drivers, 60 jobs, two helpers")
        assertNear(2.0, fork.threads, 0.4, "b on two helpers at once under one job")
        assertNear(1.0, fork.wallNanos / ownOf(p, JOB, "own.a")!!.wallNanos, 0.3, "b's Wall: the helpers side by side, as long as a")
        val text = p.render()
        val row = text.lines().first { it.trimStart().startsWith("> own.b ") }
        assertEquals("", row.split("|")[2].trim(), "a fork's row has no share of its origin: $row")
        assertTrue(text.lines().none { "own.b (" in it }, "b has one parent op: $text")
        val loaded = java.nio.file.Files.createTempDirectory("ticksnick").resolve("r.tsr").also { RunStore.save(p, it) }.let { RunStore.load(it) }
        assertEquals(text.lines().filter { "own.b" in it }, loaded.render().lines().filter { "own.b" in it }, "the row, saved and loaded")
        assertNear(0.5, share(p, JOB, "own.a"), 0.12, "a, on the job's own thread")
        assertNear(0.5, share(p, JOB, "unlabelled"), 0.12, "the job's thread, parked on its helpers")
        val aRow = p.rows().first { it.name == "own.a" }
        val bRow = p.rows().first { it.name == "own.b" }
        assertEquals(240L, bRow.calls, "b's calls in the own table: two drivers, 60 jobs, two helpers")
        assertNear(2.0, bRow.hits.toDouble() / aRow.hits, 0.5, "b's thread-time against a's in the own table: two helpers, each as long as a")
    }

    /**
     * A fork's strand on a helper thread with no op of its own open, while its origin waits on the join: the fork's
     * work is beside the origin, not in it, so it is in no op - `(no op)` in the own table - and the origin's own row
     * counts only its own thread. Read off the origin's row: `(no op)` also holds idle pool threads other tests left.
     */
    @Test
    fun `work on a fork with no op open is in no op, not its origin's own time`() {
        val job = Profiler.registerCoarse(JOB)
        Profiler.start()
        op(job) {
            val s = strand()
            thread { s.mount { spinFor(200 * ms) } }.join()
        }
        val p = Profiler.stop()
        val jobRow = p.rows().first { it.name == JOB }
        assertEquals(1, jobRow.peakInside, "threads at once in the job's own time: only its own, parked on the join")
        assertNear(200.0, jobRow.hits * p.sampleNanos / 1e6, 40.0, "the job's own time in ms: its thread alone, not the fork's too")
    }

    /**
     * Eight requests set down off their thread, each with a statement open under it, waiting for a reply
     * on no thread: all eight are in flight the whole time, so they count at once, and each row's Wall is
     * the time they span, not eight times it.
     */
    @Test
    fun `executions waiting on no thread count in flight, and Wall is the time they span`() {
        val request = Profiler.registerCoarse(JOB)
        val statement = Profiler.registerCoarse(PART)
        Profiler.start()
        val opened = System.nanoTime()
        val requests = (1..8).map { strand(null).also { c -> c.mount { Profiler.enter(request) } } }
        val statements = requests.map { r ->
            strand(r.mount { Profiler.currentExecution() }).also { c -> c.mount { Profiler.enter(statement) } }
        }
        Thread.sleep(300)
        statements.forEach { c -> c.mount { Profiler.exit(statement) } }
        requests.forEach { c -> c.mount { Profiler.exit(request) } }
        val spanned = (System.nanoTime() - opened).toDouble()
        val p = Profiler.stop()

        val walls = p.wallsOf()
        val req = nodeOf(p, JOB)
        val stmt = nodeOf(p, PART)
        assertNear(8.0, req.parallel, 0.8, "requests at a time")
        assertNear(1.0, stmt.parallel, 0.1, "statements at a time in one request")
        assertNear(1.0, walls.getValue(req) / spanned, 0.1, "the requests' Wall against the time they spanned")
        assertNear(1.0, walls.getValue(stmt) / walls.getValue(req), 0.1, "the statements of the requests")
    }

    /**
     * A request that forks three coarse parts, waits, then merges on its own thread: the parts run beside it, so its
     * own time is the wait and the merge, all of it.
     */
    @Test
    fun `a fine label beside forked coarse children shares the parent's time with its wait`() {
        val request = Profiler.registerCoarse(JOB)
        val part = Profiler.registerCoarse(PART)
        val merge = Profiler.registerFine("own.merge")
        val pool = Executors.newFixedThreadPool(3)
        Profiler.start()
        repeat(60) {
            op(request) {
                (1..3).map { val s = strand(); pool.submit(Callable { s.mount { op(part) { spinFor(6 * ms) } } }) }.forEach { it.get() }
                op(merge) { spinFor(2 * ms) }
            }
        }
        val p = Profiler.stop()
        close(pool)

        val req = nodeOf(p, JOB)
        val parts = nodeOf(p, PART)
        val walls = p.wallsOf()
        assertNear(3.0, parts.parallel, 0.6, "parts at a time")
        assertTrue(parts.forked, "the parts are forks of the request")
        assertNear(0.75, walls.getValue(parts) / walls.getValue(req), 0.1, "the parts' Wall against the request's")
        assertNear(0.25, share(p, JOB, "own.merge"), 0.08, "merge of the request")
        assertNear(0.75, share(p, JOB, "unlabelled"), 0.1, "the request parked on its parts, its own time")
    }

    /** A step the job runs itself and on a fork of it: a row for each, and still one parent op. */
    @Test
    fun `a fine op run by the op and by a fork of it has a row for each, under one parent`() {
        val job = Profiler.registerCoarse(JOB)
        val step = Profiler.registerFine("own.step")
        Profiler.start()
        repeat(20) {
            op(job) {
                val s = strand()
                val t = thread { s.mount { op(step) { spinFor(4 * ms) } } }
                op(step) { spinFor(4 * ms) }
                t.join()
            }
        }
        val p = Profiler.stop()
        assertEquals(20L, ownOf(p, JOB, "own.step")!!.calls)
        assertEquals(20L, p.forkRowsOf(nodeOf(p, JOB)).single { it.name == "own.step" }.calls)
        val lines = p.render().lines().map { it.trimStart() }
        assertTrue(lines.any { it.startsWith("- own.step ") } && lines.any { it.startsWith("> own.step ") }, lines.joinToString("\n"))
        assertTrue(lines.none { "own.step (" in it }, "two rows under one parent op read as two parents")
    }

    /** Four threads each running the same request, which is all one fine label: side by side, not inside. */
    @Test
    fun `executions side by side divide their fine rows as they divide themselves`() {
        val request = Profiler.registerCoarse(JOB)
        val work = Profiler.registerFine("own.sidework")
        Profiler.start()
        val threads = (1..4).map { thread { repeat(60) { op(request) { op(work) { spinFor(4 * ms) } } } } }
        threads.forEach { it.join() }
        val p = Profiler.stop()

        assertNear(4.0, nodeOf(p, JOB).parallel, 0.8, "requests at a time")
        assertNear(1.0, share(p, JOB, "own.sidework"), 0.12, "the work of the request")
        assertTrue(ownOf(p, JOB, "own.sidework")!!.threads < PARALLEL_NOISE, "one thread per request read as parallel")
    }

    /**
     * One fine label under two rows: 4 ms inside the part and 2 ms in the request's own time, so the
     * tree shows it twice and its total, about three quarters of the request, once - beside the part.
     */
    @Test
    fun `a fine label under two rows says so on both, and its whole is under the table`() {
        val request = Profiler.registerCoarse(JOB)
        val part = Profiler.registerCoarse(PART)
        val work = Profiler.registerFine("own.spread")
        Profiler.start()
        repeat(60) {
            op(request) {
                op(part) { op(work) { spinFor(4 * ms) } }
                op(work) { spinFor(2 * ms) }
            }
        }
        val p = Profiler.stop()

        val text = p.render()
        val lines = text.lines()
        val block = lines.indexOf(SHARED_HEADING)
        assertTrue(block > 0, "no block of operations under multiple parents:\n$text")
        val inTree = lines.take(block).filter { it.trimStart().startsWith("- own.spread") }
        assertEquals(2, inTree.size, text)
        assertTrue(inTree.all { it.trimStart().startsWith("- own.spread (2 parents)") }, "a row does not say it is a part:\n$text")
        val whole = lines.drop(block).first { it.trimStart().startsWith("- own.spread") }
        assertTrue(whole.trimStart().startsWith("- own.spread ") && "parents" !in whole, whole)
        assertTrue("120" in whole, "its calls over both rows: $whole")
    }

    /**
     * A fine label that runs only inside the part, last before the part closes, has no row in the
     * request's own time. The sampler reads a thread's fine label and its coarse execution one after
     * the other; if a thread caught in the label closed the part before the second read, the sample
     * would land as the label in the request's own time, where it was never called. The loop is all
     * such closes, and the tick is short, so tens of thousands of samples get the chance.
     */
    @Test
    fun `a fine label is never charged to a parent it did not run under`() {
        val request = Profiler.registerCoarse(JOB)
        val part = Profiler.registerCoarse(PART)
        val last = Profiler.registerFine("own.last")
        Profiler.start(tickMillis = 0.1)
        val until = System.nanoTime() + 3_000 * ms
        while (System.nanoTime() < until) {
            op(request) { repeat(10_000) { op(part) { op(last) { sink = sink * 31 + 1 } } } }
        }
        val p = Profiler.stop()

        val stray = ownOf(p, JOB, "own.last")
        assertNull(stray, "own.last in the request's own time: share ${stray?.share}, calls ${stray?.calls}")
    }

    /** A plain thread does not carry the context: its fine label ran inside no coarse op at all. */
    @Test
    fun `a fine label on a thread that does not carry the context is not under the request`() {
        val request = Profiler.registerCoarse(JOB)
        val work = Profiler.registerFine("own.plainwork")
        Profiler.start()
        repeat(40) { op(request) { thread { op(work) { spinFor(4 * ms) } }.join() } }
        val p = Profiler.stop()

        assertNull(ownOf(p, JOB, "own.plainwork"), "work on a thread with no context was put under the request")
        // Nobody else was under the request, so the caller's wait is the request's own time - and the
        // report's line about work under no coarse span names the label.
        assertNear(1.0, share(p, JOB, "unlabelled"), 0.15, "the request waiting alone")
        assertTrue(p.labelledOutsideCoarse > 0, "work under no coarse span was not counted as such")
        assertFalse(p.render().contains("- own.plainwork"), "the report drew the label under the request")
    }
}
