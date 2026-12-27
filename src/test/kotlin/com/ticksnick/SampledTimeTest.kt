package com.ticksnick

import java.lang.Thread.onSpinWait
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletableFuture.delayedExecutor
import java.util.concurrent.CompletableFuture.runAsync
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit.MILLISECONDS
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The step every case here runs at, the default: 1 ms. */
private const val STEP = 1_000_000L

/** How long the long cases wait or work, in milliseconds. */
private const val LONG_MS = 1000L

/**
 * How far one execution's sampled time may be from the time it was open, in steps: it began and ended between
 * two ticks, and two ticks can be up to two steps apart.
 */
private const val ENDS = 2.0

/** The short waits of the many-waits case: how many, and how long each, in milliseconds. */
private const val SHORT_WAITS = 400
private const val SHORT_MIN_MS = 40L
private const val SHORT_MAX_MS = 60L

/** The held-back tick's case: how many executions open in its gap, the hold, and how long they stay open, in ms. */
private const val HELD_OPEN = 100
private const val HOLD_MS = 10L
private const val HELD_OPEN_MS = 100L

/** The session stopped with its sampler behind: the hold, longer than the session, and the work in it, in ms. */
private const val STOP_HOLD_MS = 10_000L
private const val BEHIND_MS = 30L

/** The short executions inside a held-back tick's gap: how long each, in microseconds, and how much of the gap they fill. */
private const val SHORT_IN_GAP_US = 200L
private const val GAP_FILLED = 0.8

/** The strands one thread takes up in turn in a held-back tick's gap: how long the last stays on it past the hold, in steps. */
private const val PAST_HOLD_STEPS = 3L

/** Strands handed between threads from a queue: how many, the threads, a turn on a thread in microseconds, and how long, in ms. */
private const val HANDED_STRANDS = 64
private const val HANDING_THREADS = 8
private const val TURN_US = 50L
private const val HANDING_MS = 1000L

/** The handed strands with forks at work: how many, the threads, and how long the forks get to start, in ms. */
private const val HANDED_WITH_FORKS = 8
private const val FEW_HANDING_THREADS = 2
private const val FORKS_START_MS = 20L

/**
 * The most the many short waits may read off, on average per wait, in steps. Each wait's error is a step or less
 * at each end and averages out; a bias does not.
 */
private const val MEAN_ERROR = 0.15

/**
 * **A sample stands for its tick's time, and the ticks keep to the grid.** The base of every figure in the
 * report: an execution sampled from tick to tick reads the time it was open, to within a step at each end,
 * however the ticks fell. Each case here sets what the sampler made of an op against the op's own clock.
 */
class SampledTimeTest {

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

    private val batch = Profiler.registerCoarse("sampled-batch")
    private val query = Profiler.registerCoarse("sampled-query")
    private val query2 = Profiler.registerCoarse("sampled-query2")
    private val work = Profiler.registerCoarse("sampled-work")
    private val step = Profiler.registerFine("sampled-step")

    @Volatile
    private var sink: Long = 0

    private fun busy(ms: Long) {
        val until = System.nanoTime() + ms * 1_000_000
        var s = sink or 1L
        while (System.nanoTime() < until) {
            for (i in 0 until 256) s = s * 31 + i
        }
        sink = s
    }

    /** A query out for [ms] on no thread: entered here, exited on a timer thread. */
    private fun send(s: Strand, l: CoarseOp, ms: Long): CompletableFuture<Void> {
        s.open(l)
        return runAsync({ s.close(l) }, delayedExecutor(ms, MILLISECONDS))
    }

    /** Runs [case] once to warm it, then once under a session, and gives the profile of that run. */
    private fun profile(case: () -> Unit): Profile {
        case()
        Profiler.start()
        case()
        val run = Profiler.stop()
        return Profile("p", listOf(Path.of("0.tsr")), listOf(run))
    }

    /** The wall table's row at [path], names from the top. */
    private fun Profile.wall(vararg path: String): Row {
        var rows = wallTable.rows
        var row: Row? = null
        for (name in path) {
            row = rows.firstOrNull { it.name == name } ?: throw AssertionError("no row $name in ${rows.map { it.name }}")
            rows = row.children
        }
        return row!!
    }

    private fun Row.of(c: Column): Double = figures[c]?.mean ?: Double.NaN

    /** [sampled] within [steps] steps of [open], both in nanoseconds. */
    private fun close(open: Double, sampled: Double, steps: Double, what: String) =
        assertTrue(
            abs(sampled - open) <= steps * STEP,
            "$what: sampled %.3f ms, open %.3f ms, %+.3f ms, allowed +/- %.3f ms".format(
                sampled / 1e6, open / 1e6, (sampled - open) / 1e6, steps * STEP / 1e6,
            ),
        )

    // The schedule ////////////////////////////////////////////////////////////////////////////////////////////////

    /** A million ticks, each run when due: the mean interval is the step in the first second and in the last. */
    @Test
    fun `the ticks keep to the grid, in the first second as in the thousandth`() {
        val s = TickSchedule(STEP, 0.5)
        val ticks = 1_000_000
        val due = LongArray(ticks + 1)
        due[1] = s.start(0)
        for (k in 2..ticks) due[k] = s.next(due[k - 1])
        fun meanSteps(from: Int, to: Int) = (due[to] - due[from]).toDouble() / (to - from) / STEP
        assertTrue(abs(meanSteps(0, 1000) - 1) <= 0.001, "first second: ${meanSteps(0, 1000)} steps apart")
        assertTrue(abs(meanSteps(ticks - 1000, ticks) - 1) <= 0.001, "thousandth second: ${meanSteps(ticks - 1000, ticks)} steps apart")
        for (k in 1..ticks) assertTrue(abs(due[k] - k * STEP) <= STEP / 2, "tick $k due ${due[k]}, half a step or less from ${k * STEP}")
        assertEquals(0L, s.behind)
    }

    /** Where a tick falls in its step: anywhere, evenly, so no rhythm in the program keeps out of the samples' way. */
    @Test
    fun `a tick can fall anywhere in its step`() {
        val s = TickSchedule(STEP, 0.5)
        val bins = IntArray(10)
        val ticks = 100_000
        var due = s.start(0)
        for (k in 1..ticks) {
            bins[((due - k * STEP + STEP / 2) * bins.size / STEP).toInt().coerceIn(0, bins.size - 1)]++
            due = s.next(due)
        }
        for (b in bins) assertTrue(abs(b - ticks / bins.size) <= ticks / bins.size / 10, "ticks by tenth of their step: ${bins.toList()}")
    }

    /** A sampler that fell behind, by a pause, skips to the grid point after it, rather than ticking in a burst to catch up. */
    @Test
    fun `a sampler a whole step behind skips ahead, one a little late does not`() {
        val s = TickSchedule(STEP, 0.0)
        assertEquals(STEP, s.start(0))
        assertEquals(2 * STEP, s.next(STEP + STEP * 9 / 10))
        assertEquals(0L, s.behind)
        assertEquals(53 * STEP, s.next(52 * STEP + 1))
        assertEquals(1L, s.behind)
        assertEquals(54 * STEP, s.next(53 * STEP))
    }

    // Sampled against open ////////////////////////////////////////////////////////////////////////////////////////

    /** One query out on no thread for a second, sent as the session starts: its off-thread time is the time it was out. */
    @Test
    fun `a query on no thread reads the time it was out`() {
        val p = profile { op(batch) { send(strand(), query, LONG_MS).join() } }
        close(p.wall("sampled-batch", "sampled-query").of(WALL), p.wall("sampled-batch", "sampled-query", OFF_THREAD_ROW).of(WALL), ENDS, "query")
    }

    /**
     * Two queries of a second, the second sent when the first is back: each reads its own second, though ticks
     * counted 1 each at the mean step would read one long where they fell closer together than the mean.
     */
    @Test
    fun `two queries one after the other each read the time they were out`() {
        val p = profile {
            op(batch) {
                send(strand(), query, LONG_MS).join()
                send(strand(), query2, LONG_MS).join()
            }
        }
        for (q in listOf("sampled-query", "sampled-query2")) {
            close(p.wall("sampled-batch", q).of(WALL), p.wall("sampled-batch", q, OFF_THREAD_ROW).of(WALL), ENDS, q)
        }
    }

    /** Work on a thread for a second, in a fine op inside a coarse one: the fine op's time is the time it ran. */
    @Test
    fun `work on a thread reads the time it ran`() {
        var ran = 0L
        val p = profile {
            op(batch) {
                op(work) {
                    val t0 = System.nanoTime()
                    op(step) { busy(LONG_MS) }
                    ran = System.nanoTime() - t0
                }
            }
        }
        close(ran.toDouble(), p.wall("sampled-batch", "sampled-work", "sampled-step").of(WALL), ENDS, "step")
    }

    /** An op begun the moment start() returns: the first tick is taken before, so it does not catch the op begun after it. */
    @Test
    fun `an op begun as the session starts reads the time it ran`() {
        repeat(5) {
            op(work) { busy(10) }
            Profiler.start()
            val t0 = System.nanoTime()
            op(work) { busy(10) }
            val ran = System.nanoTime() - t0
            val run = Profiler.stop()
            val sampled = run.coarseTree.first { it.name == "sampled-work" }.inclusiveHits * run.sampleNanos
            close(ran.toDouble(), sampled, ENDS, "work, session ${it + 1}")
        }
    }

    /**
     * A row marked `-` over its parent op's Wall by 2% or less reads the Wall: a hundred waits that begin and end
     * together keep their ends' error in their sum, 101% of the parent. Further over it reads as sampled, so a fault
     * shows; under it, as sampled.
     */
    @Test
    fun `a part read a little over its whole is the whole, and far over it stays as read`() {
        assertEquals(200.0, cappedToWall(202.0, 200.0))
        assertEquals(200.0, cappedToWall(204.0, 200.0))
        assertEquals(204.5, cappedToWall(204.5, 200.0))
        assertEquals(206.0, cappedToWall(206.0, 200.0))
        assertEquals(198.0, cappedToWall(198.0, 200.0))
    }

    /**
     * Four hundred waits of 40 to 60 ms, each sent at its own moment within a second. Each reads within a step
     * or two of its time; together the errors average out, and what is left is a bias.
     */
    @Test
    fun `many short waits read their time, on average`() {
        val random = Random(20261213)
        val waits = List(SHORT_WAITS) { random.nextLong(LONG_MS) to random.nextLong(SHORT_MIN_MS, SHORT_MAX_MS + 1) }
        val p = profile {
            op(batch) {
                waits.map { (at, ms) ->
                    val s = strand()
                    CompletableFuture.supplyAsync({ send(s, query, ms) }, delayedExecutor(at, MILLISECONDS)).thenCompose { it }
                }.forEach { it.join() }
            }
        }
        // The sums, not the rows: a row divides both by the waits' Concurrent, here about 20.
        val run = p.runs[0]
        val q = run.coarseTree.first { it.name == "sampled-batch" }.children.first { it.name == "sampled-query" }
        // Each wait's error spreads about 0.4 of a step; three of its standard errors on top of the bias allowed.
        close(
            q.spanSumNanos.toDouble(), q.offOwnTicks * run.sampleNanos,
            SHORT_WAITS * MEAN_ERROR + 3 * 0.41 * sqrt(SHORT_WAITS.toDouble()), "$SHORT_WAITS waits, summed",
        )
    }

    /**
     * A hundred queries sent together at the end of a late tick's gap, as a scheduler keeping the sampler off a core
     * makes one, held 10 ms here: each reads the time it was out. A tick stands for the time since the tick before;
     * counted whole for an execution that opened at its end, it would give each query the 10 ms before its send.
     */
    @Test
    fun `executions opened together late in a late tick's gap read the time they were open`() {
        val gap = CountDownLatch(1)
        val held = 10L
        var holdFrom = 0L
        Profiler.start()
        holdTick = { k -> if (k == held) HOLD_MS * STEP.also { holdFrom = System.nanoTime(); gap.countDown() } else 0L }
        gap.await()
        // The gap's last step: the tick comes a step or so after the hold.
        while (System.nanoTime() - holdFrom < HOLD_MS * STEP) onSpinWait()
        op(batch) {
            List(HELD_OPEN) { strand() }.map { s ->
                s.open(query)
                runAsync({ s.close(query) }, delayedExecutor(HELD_OPEN_MS, MILLISECONDS))
            }.forEach { it.join() }
        }
        val run = Profiler.stop()
        val q = run.coarseTree.first { it.name == "sampled-batch" }.children.first { it.name == "sampled-query" }
        close(q.spanSumNanos.toDouble() / HELD_OPEN, q.offOwnTicks * run.sampleNanos / HELD_OPEN, ENDS, "a query, on average")
    }

    /**
     * A hundred queries replied to together in the middle of a late tick's gap, held 10 ms here: each reads the time
     * it was out. Its reply came before the tick, so the tick does not find it open; counted only by what the tick
     * finds, each query would lose the half of the gap it waited through.
     */
    @Test
    fun `executions closed together in a late tick's gap read the time they were open`() {
        val gap = CountDownLatch(1)
        val held = 10L
        var holdFrom = 0L
        Profiler.start()
        holdTick = { k -> if (k == held) HOLD_MS * STEP.also { holdFrom = System.nanoTime(); gap.countDown() } else 0L }
        op(batch) {
            val sent = List(HELD_OPEN) { strand().also { it.open(query) } }
            gap.await()
            while (System.nanoTime() - holdFrom < HOLD_MS * STEP / 2) onSpinWait()
            sent.forEach { it.close(query) }
            // The late tick comes after the hold: a session stopped before it would never take it.
            Thread.sleep(2 * HOLD_MS)
        }
        val run = Profiler.stop()
        val q = run.coarseTree.first { it.name == "sampled-batch" }.children.first { it.name == "sampled-query" }
        close(q.spanSumNanos.toDouble() / HELD_OPEN, q.offOwnTicks * run.sampleNanos / HELD_OPEN, ENDS, "a query, on average")
    }

    /**
     * Steps of 0.2 ms one after the other on a thread, all inside a late tick's gap, held 10 ms here: together they
     * read the time they ran. None is open when the tick comes; counted only by what the tick finds, they would read
     * nothing, and the batch around them all of it.
     */
    @Test
    fun `short executions inside a late tick's gap read the time they ran, together`() {
        val gap = CountDownLatch(1)
        val held = 10L
        var holdFrom = 0L
        Profiler.start()
        holdTick = { k -> if (k == held) HOLD_MS * STEP.also { holdFrom = System.nanoTime(); gap.countDown() } else 0L }
        op(batch) {
            gap.await()
            val until = holdFrom + (HOLD_MS * STEP * GAP_FILLED).toLong()
            while (System.nanoTime() < until) {
                op(query) {
                    val end = System.nanoTime() + SHORT_IN_GAP_US * 1000
                    while (System.nanoTime() < end) onSpinWait()
                }
            }
            Thread.sleep(2 * HOLD_MS)
        }
        val run = Profiler.stop()
        val st = run.coarseTree.first { it.name == "sampled-batch" }.children.first { it.name == "sampled-query" }
        close(st.spanSumNanos.toDouble(), st.inclusiveHits * run.sampleNanos, ENDS, "the steps, summed")
    }

    /**
     * Two strands taken up in turn by one thread in a late tick's gap, held 10 ms here, as a pool thread runs two
     * coroutines: the first one's query closes halfway through the gap, the second's runs past the tick. Both queries
     * were sent before the gap. The thread is counted once: the second query was not on it before the first closed,
     * so that part of the gap is its time on no thread, and none of the thread's.
     */
    @Test
    fun `a thread that takes up another strand in a late tick's gap is counted once`() {
        val (run, onThread) = strandsTakenUpInGap(2)
        val q = run.coarseTree.first { it.name == "sampled-batch" }.children.first { it.name == "sampled-query" }
        close(onThread.toDouble(), q.inclusiveHits * run.sampleNanos, ENDS, "the thread's time in the queries")
        close(q.spanSumNanos.toDouble(), (q.inclusiveHits + q.offOwnTicks) * run.sampleNanos, 2 * ENDS, "the queries, on a thread and off")
    }

    /**
     * Three strands taken up in turn by one thread in a late tick's gap, held 10 ms here: the thread closes two
     * strands' queries in the gap and is in the third's at the tick. One thread was ever in a query, so `Peak
     * threads` reads 1, not one for each execution the tick credited.
     */
    @Test
    fun `a thread that closes several strands' executions in a late tick's gap is one thread at once`() {
        val (run, _) = strandsTakenUpInGap(3)
        assertEquals(1, run.coarse.first { it.name == "sampled-query" }.selfPeak, "the most threads in a query at one tick")
    }

    /**
     * A session that stops while the sampler is behind: the gap since its last tick holds an op's work, and another's
     * wait on no thread. Both read their time, the work as running: the session's end is a late tick of its own.
     */
    @Test
    fun `a session stopped while its sampler is behind counts the time since its last tick`() {
        val held = CountDownLatch(1)
        holdTick = { k -> if (k == 20L) (STOP_HOLD_MS * 1_000_000).also { held.countDown() } else 0L }
        Profiler.start()
        held.await()
        val s = strand(null)
        s.open(query)
        op(work) { busy(BEHIND_MS) }
        s.close(query)
        val run = Profiler.stop()
        assertNull(run.failure)
        val worked = run.coarseTree.single { it.name == "sampled-work" }
        val waited = run.coarseTree.single { it.name == "sampled-query" }
        close(worked.spanSumNanos.toDouble(), worked.inclusiveHits * run.sampleNanos, ENDS, "the work")
        close(worked.spanSumNanos.toDouble(), worked.runningInclusiveHits * run.sampleNanos, ENDS, "the work, running")
        close(waited.spanSumNanos.toDouble(), waited.offOwnTicks * run.sampleNanos, ENDS, "the wait")
    }

    /**
     * Strands handed between threads as a pool hands coroutines: 64 queries open in strands of their own, taken up
     * from a queue by 8 threads in turns of 50 us. Each query counts once a tick, on a thread or on no thread, so the
     * queries read the time they were open: a strand that moves while the sampler reads the threads is neither
     * missed nor counted twice.
     */
    @Test
    fun `strands handed between threads read the time they were open`() {
        val queue = ConcurrentLinkedQueue<Strand>()
        val done = AtomicBoolean(false)
        Profiler.start()
        op(batch) {
            val sent = List(HANDED_STRANDS) { strand().also { it.open(query) } }
            queue.addAll(sent)
            val threads = List(HANDING_THREADS) {
                thread {
                    while (!done.get()) {
                        val s = queue.poll() ?: continue
                        s.mount {
                            val until = System.nanoTime() + TURN_US * 1000
                            while (System.nanoTime() < until) onSpinWait()
                        }
                        queue.add(s)
                    }
                }
            }
            Thread.sleep(HANDING_MS)
            done.set(true)
            threads.forEach { it.join() }
            sent.forEach { it.close(query) }
        }
        val run = Profiler.stop()
        val q = run.coarseTree.first { it.name == "sampled-batch" }.children.first { it.name == "sampled-query" }
        val allowed = HANDED_STRANDS * ENDS
        close(q.spanSumNanos.toDouble(), q.instanceTicks * run.sampleNanos, allowed, "the queries' ticks, summed")
        close(q.spanSumNanos.toDouble(), (q.ownFineCovered.sum() + q.offOwnTicks) * run.sampleNanos, allowed, "the queries, on a thread and off")
    }

    /**
     * The same, each query with a fork at work on a thread of its own all along. The walk finds the query open under its
     * fork, and that says nothing of where its own strand is: its own time, on a thread and off, is still all of the
     * time it was open.
     */
    @Test
    fun `strands handed between threads keep their own time while forks of theirs work`() {
        val queue = ConcurrentLinkedQueue<Strand>()
        val done = AtomicBoolean(false)
        Profiler.start()
        op(batch) {
            val sent = List(HANDED_WITH_FORKS) { strand().also { it.open(query) } }
            // The forks first, so that the walk comes to their threads before those the queries are handed between.
            val forks = sent.map { s ->
                val fork = s.mount { strand() }
                thread { fork.op(work) { while (!done.get()) onSpinWait() } }
            }
            Thread.sleep(FORKS_START_MS)
            queue.addAll(sent)
            val threads = List(FEW_HANDING_THREADS) {
                thread {
                    while (!done.get()) {
                        val s = queue.poll() ?: continue
                        s.mount {
                            val end = System.nanoTime() + TURN_US * 1000
                            while (System.nanoTime() < end) onSpinWait()
                        }
                        queue.add(s)
                    }
                }
            }
            Thread.sleep(HANDING_MS)
            done.set(true)
            (threads + forks).forEach { it.join() }
            sent.forEach { it.close(query) }
        }
        val run = Profiler.stop()
        assertNull(run.failure)
        val q = run.coarseTree.first { it.name == "sampled-batch" }.children.first { it.name == "sampled-query" }
        val allowed = HANDED_WITH_FORKS * ENDS
        close(q.spanSumNanos.toDouble(), q.instanceTicks * run.sampleNanos, allowed, "the queries' ticks, summed")
        close(q.spanSumNanos.toDouble(), (q.ownFineCovered.sum() + q.offOwnTicks) * run.sampleNanos, allowed, "the queries, on a thread and off")
    }

    /**
     * Sends [strands] queries, each in a strand of its own under a batch, then holds a tick back 10 ms; in its gap
     * one thread takes the strands up in turn, closing each query on the thread after its share of the gap, the
     * last past the tick. Returns the run and the time the thread spent in the queries, from the start of the gap: a
     * tick does not know when in its gap a thread took a strand up, so the hold waits until the first is taken up.
     */
    private fun strandsTakenUpInGap(strands: Int): Pair<Run, Long> {
        val gap = CountDownLatch(1)
        val takenUp = CountDownLatch(1)
        val held = 10L
        var holdFrom = 0L
        var onThread = 0L
        Profiler.start()
        op(batch) {
            val sent = List(strands) { strand().also { it.open(query) } }
            // The first tick from [held] on, once: this thread may be so slow to get here that [held] is past.
            holdTick = { k -> if (k >= held && gap.count > 0) HOLD_MS * STEP.also { holdFrom = System.nanoTime(); gap.countDown(); takenUp.await() } else 0L }
            thread {
                gap.await()
                sent.forEachIndexed { i, s ->
                    val until = if (i == sent.lastIndex) holdFrom + HOLD_MS * STEP + PAST_HOLD_STEPS * STEP
                    else holdFrom + (i + 1) * HOLD_MS * STEP / strands
                    s.mount {
                        takenUp.countDown()
                        while (System.nanoTime() < until) onSpinWait()
                        exit(query)
                    }
                }
                onThread = System.nanoTime() - holdFrom
            }.join()
        }
        return Profiler.stop() to onThread
    }

    /**
     * Work on a thread with two collections in it. A pause is no thread's time: the work's time and its pauses add
     * up to the time it was open. The head of each pause, before the tick that came due in it, reads as the work's
     * time, and so one step a pause is allowed beside the ends.
     */
    @Test
    fun `a pause is no op's time`() {
        val p = profile {
            op(batch) {
                op(work) {
                    op(step) { busy(200) }
                    System.gc()
                    op(step) { busy(200) }
                    System.gc()
                    op(step) { busy(200) }
                }
            }
        }
        val w = p.wall("sampled-batch", "sampled-work")
        val paused = w.of(PAUSED).takeIf { !it.isNaN() } ?: 0.0
        // Every row under the work: the steps, the collections' calls outside them, unlabelled, and the pauses.
        close(w.of(WALL), w.children.sumOf { it.of(WALL) }, ENDS + 2, "work and its rows")
        close(paused, w.children.single { it.name == PAUSED_ROW }.of(WALL), 0.1, "the pauses' row and the column")
        // The batch had none in its own time: they fell in the work.
        assertTrue(p.wall("sampled-batch").children.none { it.name == PAUSED_ROW }, "the batch's own time has the work's pauses")
    }

    /** Four works at once, on no thread but one, through a collection: each was stopped by it, on a thread or waiting. */
    @Test
    fun `a pause is in the own time of each execution it stopped, waiting on no thread too`() {
        val p = profile {
            val waiting = (1..3).map { strand(null).also { s -> s.open(work) } }
            val s = strand(null)
            s.mount {
                enter(work)
                busy(100)
                System.gc()
                busy(100)
                exit(work)
            }
            waiting.forEach { it.close(work) }
        }
        val w = p.wall("sampled-work")
        val paused = w.children.single { it.name == PAUSED_ROW }.of(WALL)
        assertTrue(paused > 0, "no pause on the row")
        close(w.of(WALL), w.children.sumOf { it.of(WALL) }, ENDS + 2, "work and its rows")
    }

    // The run file ////////////////////////////////////////////////////////////////////////////////////////////////

    /** A run saved keeps its samples' time; a run file from before, whose samples count 1 each, reads them as such. */
    @Test
    fun `a run file keeps its samples' time, and one from before reads its counts`() {
        Profiler.start()
        op(work) { busy(50) }
        val run = Profiler.stop()
        val dir = createTempDirectory()
        val now = dir.resolve("now.tsr").also { RunStore.save(run, it) }
        val back = RunStore.load(now)
        assertEquals(run.sampledNanos, back.sampledNanos)
        assertEquals(run.sampleNanos, back.sampleNanos)

        val lines = Files.readAllLines(now).filter { !it.startsWith("sampledNanos\t") }.toMutableList()
        lines[0] = "ticksnick-run 3"
        val before = RunStore.load(dir.resolve("before.tsr").also { Files.write(it, lines) })
        assertEquals(-1L, before.sampledNanos)
        assertEquals(before.stepNanos, before.sampleNanos)
    }
}
