package com.ticksnick

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletableFuture.delayedExecutor
import java.util.concurrent.CompletableFuture.supplyAsync
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.math.abs

/** How long a case's work runs on a thread, in milliseconds. */
private const val WORK_MS = 200L

/** How long a blocking query runs on its thread, in milliseconds. */
private const val QUERY_MS = 120L

/** A clock step longer than this inside a case's work, in nanoseconds: the machine took its thread off the core. */
private const val HELD_UP_NANOS = 1_000_000L

/** The most a case may be held up, in milliseconds, for its figures to be checked, and how often it is run again. */
private const val HELD_UP_MAX_MS = 5L
private const val CASE_TRIES = 10

/**
 * **Small programs, each one way work leaves its thread or forks a strand**, read as the wall and own tables show
 * them: blocking work on one thread and on several, strands waiting on no thread for a reply, forks awaited one
 * after the other and together, and forks with and without an op of their own. Each test says what the report
 * should tell a reader of that program, and checks the figures that tell it.
 */
class StrandCasesTest {

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
            // Not sampling: the test stopped it itself.
        }
        Profiler.reclaimDeadSlots()
    }

    private val batch = Profiler.registerCoarse("case-batch")
    private val work = Profiler.registerCoarse("case-work")
    private val work1 = Profiler.registerCoarse("case-work1")
    private val work2 = Profiler.registerCoarse("case-work2")
    private val query = Profiler.registerCoarse("case-query")
    private val query1 = Profiler.registerCoarse("case-query1")
    private val query2 = Profiler.registerCoarse("case-query2")
    private val coroutine1 = Profiler.registerCoarse("case-coroutine1")
    private val coroutine2 = Profiler.registerCoarse("case-coroutine2")
    private val coroutine3 = Profiler.registerCoarse("case-coroutine3")
    private val step = Profiler.registerFine("case-step")

    @Volatile
    private var sink: Long = 0

    /** How long the machine held this case's work up, by the work's own clock. */
    private val heldUp = AtomicLong()

    private fun work(ms: Long) {
        var now = System.nanoTime()
        val until = now + ms * 1_000_000
        var s = sink or 1L
        while (now < until) {
            for (i in 0 until 256) s = s * 31 + i
            val then = now
            now = System.nanoTime()
            if (now - then > HELD_UP_NANOS) heldUp.addAndGet(now - then)
        }
        sink = s
    }

    private fun blockingQuery(ms: Long = QUERY_MS) = work(ms)

    private fun nonBlockingQuery(ms: Long = QUERY_MS): CompletableFuture<String> =
        supplyAsync({ "rows" }, delayedExecutor(ms, MILLISECONDS))

    private fun <T> CompletableFuture<T>.exitOnComplete(s: Strand, l: CoarseOp): CompletableFuture<T> =
        whenComplete { _: T?, _: Throwable? -> s.close(l) }

    /**
     * Runs [case] once to warm it, then once under a session, and gives the profile of that run. The tests know how
     * long a case takes on a machine that lets it run: a run the machine held up, by the case's own clock and not by
     * the profile, is another program, and the case is run again.
     */
    private fun profile(case: () -> Unit): Profile {
        case()
        var best: Run? = null
        var least = Long.MAX_VALUE
        var tries = 0
        while (tries++ < CASE_TRIES && least > HELD_UP_MAX_MS * 1_000_000) {
            heldUp.set(0)
            Profiler.start()
            case()
            val run = Profiler.stop()
            if (heldUp.get() < least) {
                least = heldUp.get()
                best = run
            }
        }
        return Profile("p", listOf(Path.of("0.tsr")), listOf(best!!))
    }

    // The cases ////////////////////////////////////////////////////////////////////////////////////////////////

    private fun `blocking single thread`() {
        op(batch) {
            op(query1) { blockingQuery() }
            op(query2) { blockingQuery() }
            op(work) { work(WORK_MS) }
        }
    }

    private fun `blocking parallel`() {
        op(batch) {
            val s1 = strand()
            val t1 = thread { s1.op(query1) { blockingQuery() } }
            val s2 = strand()
            val t2 = thread { s2.op(query2) { blockingQuery() } }
            op(work) { work(WORK_MS) }
            t1.join()
            t2.join()
        }
    }

    private fun `parallel job split`() {
        op(batch) {
            val s1 = strand()
            val t1 = thread { s1.op(work1) { work(WORK_MS) } }
            val s2 = strand()
            val t2 = thread { s2.op(work2) { work(WORK_MS) } }
            t1.join()
            t2.join()
        }
    }

    private fun `blocking parallel 2`() {
        op(batch) {
            lateinit var t: Thread
            op(query1) { t = thread { blockingQuery() } }
            val s = strand()
            val t2 = thread {
                s.open(query2)
                blockingQuery()
                s.close(query2)
            }
            work(WORK_MS)
            t.join()
            t2.join()
        }
    }

    private fun `off thread`() {
        op(batch) {
            val q1 = strand()
            val q2 = strand()
            q1.open(query1)
            q2.open(query2)
            work(WORK_MS)
            q1.close(query1)
            q2.close(query2)
        }
    }

    private fun `off thread halved`() {
        op(batch) {
            val q = strand()
            q.open(query)
            val t = thread { q.mount { work(WORK_MS / 2) } }
            work(WORK_MS)
            t.join()
            q.close(query)
        }
    }

    private fun `non blocking query, batch works`() {
        op(batch) {
            val qs = strand()
            qs.open(query1)
            val f = nonBlockingQuery().exitOnComplete(qs, query1)
            val qs2 = strand()
            qs2.open(query2)
            val f2 = nonBlockingQuery().exitOnComplete(qs2, query2)
            work(WORK_MS)
            f.join()
            f2.join()
        }
    }

    private fun `non blocking query, batch waits`() {
        op(batch) {
            val qs = strand()
            qs.open(query1)
            val f = nonBlockingQuery().exitOnComplete(qs, query1)
            val qs2 = strand()
            qs2.open(query2)
            val f2 = nonBlockingQuery().exitOnComplete(qs2, query2)
            Thread.sleep(WORK_MS)
            f.join()
            f2.join()
        }
    }

    private fun `awaits in a loop`() {
        op(batch) {
            val qs = strand()
            qs.open(query1)
            nonBlockingQuery(WORK_MS).exitOnComplete(qs, query1).join()
            val qs2 = strand()
            qs2.open(query2)
            nonBlockingQuery(WORK_MS).exitOnComplete(qs2, query2).join()
        }
    }

    private fun `awaits together`() {
        op(batch) {
            val qs = strand()
            qs.open(query1)
            val f = nonBlockingQuery(WORK_MS).exitOnComplete(qs, query1)
            val qs2 = strand()
            qs2.open(query2)
            val f2 = nonBlockingQuery(WORK_MS).exitOnComplete(qs2, query2)
            f.join()
            f2.join()
        }
    }

    private fun `awaits half time`() {
        op(batch) {
            val qs = strand()
            qs.open(query)
            nonBlockingQuery(WORK_MS / 2)
                .thenAccept { qs.mount { work(WORK_MS / 2) } }
                .exitOnComplete(qs, query)
                .join()
        }
    }

    private fun `awaits two`() {
        op(batch) {
            val qs = strand()
            val qs2 = strand()
            qs.open(query)
            qs2.open(query)
            val f = nonBlockingQuery(WORK_MS)
            val f2 = nonBlockingQuery(WORK_MS)
            f.join()
            f2.join()
            qs.close(query)
            qs2.close(query)
        }
    }

    private fun `fan out in a loop`() {
        op(batch) {
            repeat(5) {
                val qs = strand()
                qs.open(query)
                nonBlockingQuery(WORK_MS / 5).exitOnComplete(qs, query).join()
            }
        }
    }

    private fun `fan out together`() {
        op(batch) {
            (1..5).map {
                val qs = strand()
                qs.open(query)
                nonBlockingQuery(WORK_MS / 5).exitOnComplete(qs, query)
            }.forEach { it.join() }
        }
    }

    private fun `coroutine split`() {
        op(batch) {
            val c1 = strand()
            val c2 = strand()
            val c3 = strand()
            c1.open(coroutine1)
            c2.open(coroutine2)
            c3.open(coroutine3)
            c1.mount { work(WORK_MS) }
            c1.close(coroutine1)
            c2.mount { work(WORK_MS / 2) }
            c3.mount { work(WORK_MS / 2) }
            c2.close(coroutine2)
            c3.close(coroutine3)
        }
    }

    private fun `fork with only a fine op`() {
        op(batch) {
            val s = strand()
            thread { s.mount { op(step) { work(WORK_MS) } } }.join()
        }
    }

    private fun `fork with no op`() {
        op(batch) {
            val s = strand()
            thread { s.mount { work(WORK_MS) } }.join()
        }
    }

    private fun `fork with a coarse op`() {
        op(batch) {
            val s = strand()
            thread { s.mount { op(work) { work(WORK_MS) } } }.join()
        }
    }

    private fun `fork with a fine op under two ops`() {
        op(batch) {
            val s = strand()
            thread {
                s.mount {
                    op(work1) { op(step) { work(WORK_MS / 2) } }
                    op(work2) { op(step) { work(WORK_MS / 2) } }
                }
            }.join()
        }
    }

    /** One execution worked on by three threads in turn, each gone before the next; the last one closes it. */
    private fun `one op moves across three threads`() {
        op(batch) {
            val s = strand()
            s.open(work)
            thread { s.mount { work(WORK_MS / 2) } }.join()
            thread { s.mount { op(step) { work(WORK_MS / 2) } } }.join()
            thread { s.mount { work(WORK_MS / 2); exit(work) } }.join()
        }
    }

    /** As [`one op moves across three threads`], with the three threads alive to the end. */
    private fun `one op moves across a pool`() {
        val threads = List(3) { Executors.newSingleThreadExecutor() }
        try {
            op(batch) {
                val s = strand()
                s.open(work)
                for (t in threads) t.submit { s.mount { work(WORK_MS / 2); if (t === threads.last()) exit(work) } }.get()
            }
        } finally {
            threads.forEach { it.shutdown(); it.awaitTermination(10, SECONDS) }
        }
    }

    // Reading the tables ///////////////////////////////////////////////////////////////////////////////////////

    /** The wall table's row at [path], names from the top: an op's name, or `unlabelled` and `off thread`. */
    private fun Profile.wall(vararg path: String): Row {
        var rows = wallTable.rows
        var row: Row? = null
        for (name in path) {
            row = rows.firstOrNull { it.name == name } ?: throw AssertionError("no row $name in ${rows.map { it.name }}")
            rows = row.children
        }
        return row!!
    }

    private fun Profile.own(name: String): Row = ownTable.rows.first { it.name == name }

    private fun Row.of(c: Column): Double = figures[c]?.mean ?: Double.NaN

    private fun Row.ms(c: Column = WALL): Double = of(c) / 1e6

    private fun near(expected: Double, actual: Double, tolerance: Double, what: String) =
        assertTrue(abs(actual - expected) <= tolerance, "$what: expected $expected +/- $tolerance, was $actual")

    /** Every row of the wall table, at any depth. */
    private fun Profile.allWallRows(): List<Row> {
        fun walk(r: Row): List<Row> = listOf(r) + r.children.flatMap { walk(it) }
        return wallTable.rows.flatMap { walk(it) }
    }

    // The tests ///////////////////////////////////////////////////////////////////////////////////////////////

    /** Three steps one after another on one thread: the batch is their sum, each its share of it. */
    @Test
    fun `blocking single thread - the batch is its steps one after another`() {
        val p = profile { `blocking single thread`() }
        near(2.0 * QUERY_MS + WORK_MS, p.wall("case-batch").ms(), 40.0, "batch")
        near(27.0, p.wall("case-batch", "case-query1").of(PARENT_SHARE), 6.0, "query1's share")
        near(27.0, p.wall("case-batch", "case-query2").of(PARENT_SHARE), 6.0, "query2's share")
        near(45.0, p.wall("case-batch", "case-work").of(PARENT_SHARE), 6.0, "work's share")
        near(1.0, p.wall("case-batch").of(THREADS), 0.15, "batch's threads")
    }

    /** Two queries forked onto threads of their own while the batch works: forks beside it, with no share of it. */
    @Test
    fun `blocking parallel - forks run beside the batch with no share of it`() {
        val p = profile { `blocking parallel`() }
        near(WORK_MS.toDouble(), p.wall("case-batch").ms(), 30.0, "batch")
        near(100.0, p.wall("case-batch", "case-work").of(PARENT_SHARE), 5.0, "work's share")
        for (q in listOf("case-query1", "case-query2")) {
            val r = p.wall("case-batch", q)
            assertTrue(r.forked, "$q is a fork")
            assertTrue(r.of(PARENT_SHARE).isNaN(), "$q has a share of the batch")
            near(QUERY_MS.toDouble(), r.ms(), 30.0, q)
        }
        near(2.2, p.wall("case-batch").of(THREADS), 0.3, "batch's threads: its own and the forks' while they ran")
    }

    /** A batch split onto two threads, waiting on both: its own thread blocked, two running. */
    @Test
    fun `parallel job split - the batch blocked on two forks working`() {
        val p = profile { `parallel job split`() }
        val batch = p.wall("case-batch")
        near(WORK_MS.toDouble(), batch.ms(), 30.0, "batch")
        near(3.0, batch.of(THREADS), 0.3, "batch's threads")
        near(2.0, batch.of(RUNNING), 0.3, "running")
        near(1.0, batch.of(BLOCKED), 0.2, "blocked: its own thread on the joins")
        near(1.0, p.wall("case-batch", UNLABELLED_ROW).of(BLOCKED), 0.15, "the batch's own time, blocked")
        for (w in listOf("case-work1", "case-work2")) near(WORK_MS.toDouble(), p.wall("case-batch", w).ms(), 30.0, w)
    }

    /**
     * A strand entered from a thread, and the thread then working: `enter` puts the strand on the thread only for
     * itself, so the work is the thread's own, outside the query, and the query only waited. As the marks say.
     */
    @Test
    fun `blocking parallel 2 - entering a strand does not put the work after it in the strand`() {
        val p = profile { `blocking parallel 2`() }
        val q2 = p.wall("case-batch", "case-query2")
        near(100.0, q2.of(WAITING), 5.0, "query2 waiting")
        near(QUERY_MS.toDouble(), q2.ms(), 30.0, "query2")
        near(0.0, p.wall("case-batch").of(WAITING), 5.0, "batch waiting")
    }

    /** Two queries left open on no thread while the batch works: each waited the whole time. */
    @Test
    fun `off thread - queries wait on no thread while the batch works`() {
        val p = profile { `off thread`() }
        for (q in listOf("case-query1", "case-query2")) {
            near(WORK_MS.toDouble(), p.wall("case-batch", q).ms(), 30.0, q)
            near(100.0, p.wall("case-batch", q).of(WAITING), 5.0, "$q waiting")
            near(100.0, p.wall("case-batch", q, OFF_THREAD_ROW).of(PARENT_SHARE), 5.0, "$q off thread")
        }
        near(0.0, p.wall("case-batch").of(WAITING), 5.0, "batch waiting")
    }

    /** A query put on a thread for half its time: half working, half waiting. */
    @Test
    fun `off thread halved - a query working half its time`() {
        val p = profile { `off thread halved`() }
        val q = p.wall("case-batch", "case-query")
        near(50.0, q.of(WAITING), 12.0, "query waiting")
        near(1.5, p.wall("case-batch").of(THREADS), 0.25, "batch's threads")
    }

    /** Two non-blocking queries out while the batch works: the batch worked all along, the queries only waited. */
    @Test
    fun `non blocking query, batch works - the batch works while its queries wait`() {
        val p = profile { `non blocking query, batch works`() }
        near(0.0, p.wall("case-batch").of(WAITING), 5.0, "batch waiting")
        for (q in listOf("case-query1", "case-query2")) near(100.0, p.wall("case-batch", q).of(WAITING), 5.0, "$q waiting")
    }

    /** The same, the batch asleep meanwhile: nothing worked, so the batch waited all along, blocked on its thread. */
    @Test
    fun `non blocking query, batch waits - nothing works, the batch waits`() {
        val p = profile { `non blocking query, batch waits`() }
        val batch = p.wall("case-batch")
        near(100.0, batch.of(WAITING), 5.0, "batch waiting")
        near(1.0, batch.of(BLOCKED), 0.15, "batch blocked")
        near(WORK_MS.toDouble(), batch.ms(), 40.0, "batch")
    }

    /** Two queries awaited one after the other: the batch is both, and their waiting could be half as long. */
    @Test
    fun `awaits in a loop - waits in a row are 50 percent efficient`() {
        val p = profile { `awaits in a loop`() }
        val batch = p.wall("case-batch")
        near(p.wall("case-batch", "case-query1").ms() + p.wall("case-batch", "case-query2").ms(), batch.ms(), 30.0, "batch, both queries")
        near(50.0, batch.of(WAIT_EFFICIENCY), 10.0, "Wait efficiency")
    }

    /** Two queries awaited together: the batch is one of them, nothing to gain by moving their waits. */
    @Test
    fun `awaits together - overlapping waits are 100 percent efficient`() {
        val p = profile { `awaits together`() }
        val batch = p.wall("case-batch")
        near(p.wall("case-batch", "case-query1").ms(), batch.ms(), 30.0, "batch, one query")
        near(100.0, batch.of(WAIT_EFFICIENCY), 10.0, "Wait efficiency")
    }

    /** A query whose reply is worked on in its strand: half waiting, then half working. */
    @Test
    fun `awaits half time - a query waits, then works on its reply`() {
        val p = profile { `awaits half time`() }
        val q = p.wall("case-batch", "case-query")
        near(50.0, q.of(WAITING), 12.0, "query waiting")
        near(50.0, p.wall("case-batch").of(WAITING), 12.0, "batch waiting, through its fork")
    }

    /** Two executions of one op out at once: one row, two at a time. */
    @Test
    fun `awaits two - two executions of one op read 2 at once`() {
        val p = profile { `awaits two`() }
        val q = p.wall("case-batch", "case-query")
        near(2.0, q.of(EXECUTIONS), 0.0, "executions")
        near(2.0, q.of(IN_FLIGHT), 0.2, "Concurrent")
        near(100.0, q.of(WAITING), 5.0, "waiting")
    }

    /** Five queries awaited one by one: their waiting could be a fifth as long. */
    @Test
    fun `fan out in a loop - five waits in a row are 20 percent efficient`() {
        val p = profile { `fan out in a loop`() }
        near(20.0, p.wall("case-batch").of(WAIT_EFFICIENCY), 8.0, "Wait efficiency")
        val q = p.wall("case-batch", "case-query")
        near(5.0, q.of(EXECUTIONS), 0.0, "executions")
        near(1.0, q.of(IN_FLIGHT), 0.2, "one at a time")
    }

    /** Five queries awaited together: five at once, the batch as long as one. */
    @Test
    fun `fan out together - five waits together are 100 percent efficient, five at once`() {
        val p = profile { `fan out together`() }
        val batch = p.wall("case-batch")
        near(100.0, batch.of(WAIT_EFFICIENCY), 10.0, "Wait efficiency")
        near(5.0, p.wall("case-batch", "case-query").of(IN_FLIGHT), 0.5, "five at once")
        near(p.wall("case-batch", "case-query").ms(), batch.ms(), 15.0, "batch, one query")
    }

    /** Three strands taking turns on one thread: the two waiting for it read waiting, a quarter of it removable. */
    @Test
    fun `coroutine split - strands waiting for the one thread are 75 percent efficient`() {
        val p = profile { `coroutine split`() }
        near(75.0, p.wall("case-batch").of(WAIT_EFFICIENCY), 10.0, "Wait efficiency")
        near(WORK_MS.toDouble(), p.wall("case-batch", "case-coroutine1").ms(), 30.0, "coroutine1")
        for (c in listOf("case-coroutine2", "case-coroutine3")) {
            near(2.0 * WORK_MS, p.wall("case-batch", c).ms(), 40.0, c)
            near(75.0, p.wall("case-batch", c).of(WAITING), 8.0, "$c waiting")
        }
    }

    /** A fork that opens only a fine op: a > row under the batch, as a coarse op's is, and no part of the batch. */
    @Test
    fun `fork with only a fine op - a fork row under the batch`() {
        val p = profile { `fork with only a fine op`() }
        val step = p.wall("case-batch", "case-step")
        assertTrue(step.forked, "step ran on a fork")
        near(WORK_MS.toDouble(), step.ms(), 30.0, "step")
        near(1.0, step.of(EXECUTIONS), 0.0, "step's calls")
        assertTrue(PARENT_SHARE !in step.figures, "a fork's row has no share of its origin")
        near(WORK_MS.toDouble(), p.own("case-step").ms(THREAD_TIME), 30.0, "step's thread-time")
        near(2.0, p.wall("case-batch").of(THREADS), 0.25, "batch's threads, the fork's included")
    }

    /** A fork that opens no op: its work is a > row under the batch, beside the batch's own thread blocked in the join. */
    @Test
    fun `fork with no op - its work is a fork row under the batch`() {
        val p = profile { `fork with no op`() }
        val rows = p.wall("case-batch").children.filter { it.name == UNLABELLED_ROW }
        val fork = rows.single { it.forked }
        near(WORK_MS.toDouble(), fork.ms(), 30.0, "the fork's work")
        near(1.0, fork.of(RUNNING), 0.15, "running")
        assertTrue(listOf(PARENT_SHARE, EXECUTIONS, PER_PARENT, MEAN).none { it in fork.figures }, "no share, and nothing called")
        near(1.0, rows.single { !it.forked }.of(BLOCKED), 0.15, "the batch's own thread, blocked")
        near(2.0, p.wall("case-batch").of(THREADS), 0.25, "batch's threads: the two rows'")
    }

    /** A fork that opens a coarse op: a > row under the batch, the batch's own peak its own thread alone. */
    @Test
    fun `fork with a coarse op - a fork row under the batch`() {
        val p = profile { `fork with a coarse op`() }
        val w = p.wall("case-batch", "case-work")
        assertTrue(w.forked, "work is a fork")
        near(WORK_MS.toDouble(), w.ms(), 30.0, "work")
        near(1.0, w.of(RUNNING), 0.15, "work running")
        near(1.0, p.own("case-batch").of(PEAK_THREADS), 0.0, "batch's own peak")
    }

    @Test
    fun `fork with a fine op under two ops - no percent root past a fork`() {
        val p = profile { `fork with a fine op under two ops`() }
        val text = p.render(view = View.FULL)
        val keys = text.substringAfter("NESTED WALL TIME").substringBefore("OWN THREAD-TIME")
        assertTrue(Regex("""$FORK_MARK op\s+a fork: it runs beside the op above it""") in keys, keys)
        assertTrue(SHARED_HEADING in keys, "step has two parent ops: $keys")
        // Past a fork no op has a share of its root op, so the block names no % root and no line explains it.
        assertTrue(keys.lines().none { it.trim().startsWith("$ROOT_SHARE ") }, keys)
        val lines = keys.lines()
        val heading = lines[lines.indexOf(SHARED_HEADING) + 1]
        assertTrue(ROOT_SHARE !in heading, heading)
    }

    /** A strand's op never exited: still open at `stop()` on no thread, so named in the warning, as one a thread holds is. */
    @Test
    fun `strand op never exited - named open at stop`() {
        lateinit var s: Strand
        Profiler.start()
        op(batch) {
            s = strand()
            s.open(query)
        }
        val run = try {
            Profiler.stop()
        } finally {
            s.close(query)
        }
        assertEquals(1, run.openExecutionsAtEndByName["case-query"], "${run.openExecutionsAtEndByName}")
        val text = Profile("p", listOf(Path.of("0.tsr")), listOf(run)).render()
        assertTrue("`case-query`: 1 execution was still open at `stop()`" in text, text)
    }

    @Test
    fun `an op that moves across threads is on one at a time`() {
        for (case in listOf(::`one op moves across three threads`, ::`one op moves across a pool`)) {
            val p = profile { case() }
            assertEquals(1.0, p.own("case-work").of(PEAK_THREADS), "${case.name}: at once")
        }
    }
}
