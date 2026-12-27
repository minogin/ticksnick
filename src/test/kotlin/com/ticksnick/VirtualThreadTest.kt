package com.ticksnick

import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.concurrent.thread
import kotlin.io.path.createTempDirectory
import kotlin.math.abs
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The step every case here runs at, the default: 1 ms. */
private const val STEP = 1_000_000L

/** How far one execution's sampled time may be from the time it was open, in steps: up to one at each end. */
private const val ENDS = 2.0

/** How long the waits and the work of the single cases are, in milliseconds. */
private const val WAIT_MS = 300L
private const val WORK_MS = 200L

/** Virtual threads at once in the case of many, and how often each waits, for a random time up to so many milliseconds. */
private const val MANY = 100
private const val WAITS_EACH = 10
private const val SHORT_WAIT_MS = 30

/** The most an execution may read off on average, in steps: an error at its ends evens out over many, a bias does not. */
private const val MEAN_ERROR = 0.3

/** The most of an op's time that may read as blocked where the program blocks nowhere: a virtual thread in the JDK's own locks. */
private const val MOST_BLOCKED = 0.005

/** How far the time of an op that outlives its parent may be off, in milliseconds. */
private const val OUTLIVED_MS = 10.0

/** Virtual threads in the cases of a crowd, and how far their summed waits may be off, as a share: one tick late, or one pause, is so for all of them. */
private const val CROWD = 10_000
private const val CROWD_ERROR = 0.2

/** Ops each virtual thread runs where all record at once. */
private const val OPS_EACH = 50_000

/** Virtual threads that wake together, and how late the tick is that finds them awake. */
private const val WOKEN = 1_000
private const val LATE_NANOS = 60_000_000L

/** How often the sampler is held back, and for how long, in the case with late ticks. */
private const val HELD_EVERY = 25L
private const val HELD_NANOS = 8_000_000L

/**
 * **A virtual thread is a strand: one that waits is off thread, on no platform thread, and never `Blocked`.** With a
 * strand mounted on it or none, the time it waits is its innermost op's `- off thread`, the time it runs `- unlabelled`.
 */
class VirtualThreadTest {

    private val batch = Profiler.registerCoarse("vt-batch")
    private val request = Profiler.registerCoarse("vt-request")
    private val query = Profiler.registerCoarse("vt-query")
    private val step = Profiler.registerFine("vt-step")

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

    private fun busy(ms: Long) {
        val until = System.nanoTime() + ms * 1_000_000
        while (System.nanoTime() < until) Thread.onSpinWait()
    }

    /** Runs [case] once to warm it, then once under a session, which must not fail, and gives its run. */
    private fun run(case: () -> Unit): Run {
        case()
        Profiler.start()
        case()
        val run = Profiler.stop()
        assertEquals(null, run.failure)
        return run
    }

    private fun Run.node(vararg path: String): CoarseNode {
        var nodes = coarseTree
        var node: CoarseNode? = null
        for (name in path) {
            node = nodes.firstOrNull { it.name == name } ?: throw AssertionError("no $name in ${nodes.map { it.name }}")
            nodes = node.children
        }
        return node!!
    }

    private fun Run.ms(ticks: Long) = ticks * sampleNanos / 1e6

    /** Own time on a thread, and the part of it whose thread ran, in ms. */
    private fun Run.onThread(n: CoarseNode) = ms(n.ownFine.sum())
    private fun Run.running(n: CoarseNode) = ms(n.ownFineRunning.sum())
    private fun Run.off(n: CoarseNode) = ms(n.offOwnTicks)

    private fun near(expected: Double, actual: Double, tolerance: Double, what: String) =
        assertTrue(abs(actual - expected) <= tolerance, "$what: expected $expected +/- $tolerance, was $actual")

    /** Work, a wait and work, in a strand under the batch: the wait is off thread, the work on a thread that ran. */
    @Test
    fun `a virtual thread that waits in a strand is off thread`() {
        needsVirtualThreads()
        var waited = 0L
        val r = run {
            op(batch) {
                val s = strand()
                Thread.ofVirtual().start {
                    s.mount {
                        op(request) {
                            busy(WORK_MS / 2)
                            val t0 = System.nanoTime()
                            Thread.sleep(WAIT_MS)
                            waited = System.nanoTime() - t0
                            busy(WORK_MS / 2)
                        }
                    }
                }.join()
            }
        }
        val n = r.node("vt-batch", "vt-request")
        near(waited / 1e6, r.off(n), ENDS, "off thread")
        near((n.spanSumNanos - waited) / 1e6, r.onThread(n), ENDS, "on a thread")
        assertEquals(r.onThread(n), r.running(n), "a virtual thread read as blocked")
        // The caller is a platform thread and waits on it.
        val b = r.node("vt-batch")
        assertEquals(0L, b.offOwnTicks, "the batch, on a platform thread, off thread")
        near(b.spanSumNanos / 1e6, r.onThread(b), ENDS, "the batch blocked on its thread")
    }

    /** The same with no strand: the thread's own work, a query nested in a request. Each has its own wait and work. */
    @Test
    fun `a virtual thread that waits with no strand is off thread`() {
        needsVirtualThreads()
        val r = run {
            Thread.ofVirtual().start {
                op(request) {
                    Thread.sleep(WAIT_MS)
                    op(query) { Thread.sleep(WAIT_MS) }
                    busy(WORK_MS)
                }
            }.join()
        }
        val q = r.node("vt-request", "vt-query")
        val n = r.node("vt-request")
        near(q.spanSumNanos / 1e6, r.off(q), ENDS, "the query off thread")
        near((n.spanSumNanos - q.spanSumNanos) / 1e6 - WORK_MS, r.off(n), 2 * ENDS, "the request's own time off thread")
        near(WORK_MS.toDouble(), r.onThread(n), ENDS, "the request on a thread")
    }

    /** Each way to start one: the request is a fork of the batch that started its thread, with no strand in the code. */
    @Test
    fun `a virtual thread is under the op that started it`() {
        needsVirtualThreads()
        val task = Runnable { op(request) { op(query) { Thread.sleep(SHORT_WAIT_MS.toLong()) } } }
        val starts = listOf<(Runnable) -> Unit>(
            { Thread.ofVirtual().start(it).join() },
            { Thread.startVirtualThread(it).join() },
            { t -> Executors.newVirtualThreadPerTaskExecutor().use { it.submit(t) } },
            // Through a virtual thread that opens nothing itself.
            { t -> Thread.startVirtualThread { Thread.startVirtualThread(t).join() }.join() },
            // Under an op of another virtual thread's strand.
            { t -> strand().let { s -> Thread.startVirtualThread { s.mount { Thread.startVirtualThread(t).join() } }.join() } },
            // After the thread gave its place back.
            { t -> Thread.startVirtualThread { op(query) { }; Profiler.release(); t.run() }.join() },
        )
        val r = run { op(batch) { for (start in starts) start(task) } }
        assertEquals(listOf("vt-batch"), r.coarseTree.map { it.name }, "the root ops")
        val n = r.node("vt-batch", "vt-request")
        assertEquals(starts.size.toLong(), n.count)
        assertTrue(n.forked, "the request, a child op of the batch")
        assertEquals(starts.size.toLong(), r.node("vt-batch", "vt-request", "vt-query").count)
    }

    /** A pool's platform thread was started in the op of its first task, which says nothing of the next; nor does a switched-off inheritance. */
    @Test
    fun `a platform thread and one that inherits nothing are under no op`() {
        needsVirtualThreads()
        val r = run {
            op(batch) {
                val pool = Executors.newFixedThreadPool(1)
                pool.submit { op(request) { busy(5) } }.get()
                // A platform thread with no op of its own passes nothing on.
                pool.shutdown()
                val bare = Thread { Thread.startVirtualThread { op(request) { busy(5) } }.join() }
                bare.start()
                bare.join()
                Thread.ofVirtual().inheritInheritableThreadLocals(false).start { op(request) { busy(5) } }.join()
            }
        }
        assertEquals(3L, r.node("vt-request").count, "at the top")
        assertTrue(r.node("vt-batch").children.isEmpty())
    }

    /** One that goes on after the op that started it, as a strand may: its own op has all its time, and work in no op is warned about. */
    @Test
    fun `a virtual thread that outlives its op keeps the time of its own`() {
        needsVirtualThreads()
        fun outlive(work: () -> Unit) = run {
            var v: Thread? = null
            op(batch) {
                v = Thread.startVirtualThread(work)
                busy(WAIT_MS / 3)
            }
            v!!.join()
        }
        val labelled = outlive { op(request) { busy(WAIT_MS) } }
        val n = labelled.node("vt-batch", "vt-request")
        // Wide, since a JVM's first session may be some ms off: what this is about is the 200 ms after the batch has ended.
        near(n.spanSumNanos / 1e6, labelled.onThread(n), OUTLIVED_MS, "the request")
        assertTrue(labelled.warnings().none { it.kind == Kind.STALE_TIME }, labelled.render())
        // TickSnick knows a thread from its first op on: one that never opens any is no concern of its.
        val bare = outlive {
            op(query) { busy(1) }
            busy(WAIT_MS)
        }
        assertTrue(bare.warnings().any { it.kind == Kind.STALE_TIME }, bare.render())
    }

    /**
     * More that compute than cores: no more run at once than there are cores, and the rest wait for one, off thread. A fine op
     * open meanwhile is not told off for waiting. Where Java does not tell, from 24 on with no flag, they read as running, and a
     * warning says so and names the flag.
     */
    @Test
    fun `virtual threads that are ready and have no core are off thread`() {
        needsVirtualThreads()
        val cores = Runtime.getRuntime().availableProcessors()
        val r = run {
            Executors.newVirtualThreadPerTaskExecutor().use { server ->
                // Each lets the others in now and then, so that one with an op open is left without a core.
                repeat(4 * cores) { server.submit { op(request) { op(step) { repeat(20) { busy(2); Thread.yield() } } } } }
            }
        }
        val n = r.node("vt-request")
        val most = n.spanSumNanos / 1e6
        near(most, r.onThread(n) + r.off(n), 4.0 * cores * ENDS, "on a thread and off")
        if (!tellsPlatformThread) {
            val dir = createTempDirectory("vt")
            try {
                r.save(dir)
                for (text in listOf(r.render(), Profile.load(dir).render())) assertTrue(OPEN_JAVA_LANG in text, text)
            } finally {
                dir.toFile().deleteRecursively()
            }
            return
        }
        assertTrue(r.onThread(n) <= r.samplingSpanNanos / 1e6 * cores * 1.02, "more on threads than the cores have time: ${r.onThread(n)} ms")
        val peak = r.operations.first { it.name == "vt-step" }.peakInside
        assertTrue(peak <= cores + cores / 2, "$peak threads at once on $cores cores")
        assertTrue(r.off(n) > most / 4, "off thread ${r.off(n)} of $most ms")
        assertEquals(r.onThread(n), r.running(n))
        assertTrue(r.warnings().none { it.kind == Kind.FINE_WAITED || it.kind == Kind.READY_AS_RUNNING }, r.render())
    }

    /** Before Java 24 one that waits inside `synchronized` keeps its platform thread: blocked, as a platform thread is. Since, off thread. */
    @Test
    fun `a virtual thread that waits inside synchronized`() {
        needsVirtualThreads()
        val lock = Any()
        val r = run { Thread.startVirtualThread { op(request) { synchronized(lock) { Thread.sleep(WAIT_MS) } } }.join() }
        val n = r.node("vt-request")
        val open = n.spanSumNanos / 1e6
        if (Runtime.version().feature() < 24) {
            near(open, r.onThread(n), ENDS, "on its thread")
            near(0.0, r.running(n), ENDS, "running")
        } else near(open, r.off(n), ENDS, "off thread")
    }

    /** A platform thread that sleeps holds itself: blocked, as ever, and never off thread. */
    @Test
    fun `a platform thread that waits stays blocked`() {
        val r = run { op(request) { Thread.sleep(WAIT_MS) } }
        val n = r.node("vt-request")
        assertEquals(0L, n.offOwnTicks)
        near(n.spanSumNanos / 1e6, r.onThread(n), ENDS, "on its thread")
        near(0.0, r.running(n), ENDS, "running")
    }

    /**
     * Many at once, each in turn working and waiting for short random times: on average each execution reads the time
     * it was open, on a thread and off, and so does the count of executions open. Nothing is left in the tables.
     */
    private fun manyWaits(meanError: Double) {
        val seed = 42
        val r = run {
            Executors.newVirtualThreadPerTaskExecutor().use { server ->
                for (i in 0 until MANY) server.submit {
                    val random = Random(seed + i)
                    try {
                        repeat(WAITS_EACH) {
                            op(request) {
                                Thread.sleep(random.nextInt(1, SHORT_WAIT_MS).toLong())
                                op(query) { Thread.sleep(random.nextInt(1, SHORT_WAIT_MS).toLong()) }
                                busy(1)
                            }
                        }
                    } finally {
                        Profiler.release()
                    }
                }
            }
        }
        for (n in listOf(r.node("vt-request"), r.node("vt-request", "vt-query"))) {
            assertEquals(MANY.toLong() * WAITS_EACH, n.count)
            val own = (n.spanSumNanos - n.children.sumOf { it.spanSumNanos }) / 1e6 / n.count
            near(own, (r.onThread(n) + r.off(n)) / n.count, meanError, "${n.name}, its own time, on average")
            // Not to the tick: one may be caught where the JDK's own code holds its platform thread for a moment.
            near(0.0, (r.onThread(n) - r.running(n)) / (n.spanSumNanos / 1e6), MOST_BLOCKED, "${n.name}, on a virtual thread, its blocked part")
            near(n.spanSumNanos / 1e6 / n.count, r.ms(n.instanceTicks) / n.count, meanError, "${n.name}, open, on average")
        }
        assertEquals(0, Profiler.runningSampler()?.offHeld() ?: 0, "executions left in the tables")
    }

    @Test
    fun `many short waits read their time, on average`() {
        needsVirtualThreads()
        manyWaits(MEAN_ERROR)
    }

    @Test
    fun `many short waits read their time under late ticks`() {
        needsVirtualThreads()
        holdTick = { k -> if (k % HELD_EVERY == 0L) HELD_NANOS else 0L }
        manyWaits(2 * MEAN_ERROR)
    }

    /** A strand on a virtual thread that waits, taken over by a platform thread: one execution all along, on that thread from then on. */
    @Test
    fun `a strand taken over from a virtual thread that waits counts once`() {
        needsVirtualThreads()
        val r = run {
            val s = strand()
            val mounted = CountDownLatch(1)
            val v = Thread.ofVirtual().start {
                s.mount {
                    enter(request)
                    mounted.countDown()
                    Thread.sleep(WAIT_MS)
                }
            }
            mounted.await()
            Thread.sleep(WAIT_MS / 3)
            thread {
                s.mount {
                    busy(WAIT_MS)
                    exit(request)
                }
            }.join()
            v.join()
        }
        val n = r.node("vt-request")
        near(n.spanSumNanos / 1e6, r.ms(n.instanceTicks), ENDS, "open")
        near(WAIT_MS.toDouble(), r.onThread(n), 2 * ENDS, "on the thread that took it")
        near(n.spanSumNanos / 1e6, r.onThread(n) + r.off(n), 2 * ENDS, "on a thread and off")
    }

    /** A fine op that waits: its row has the time it ran alone, the wait is the request's, and a warning names it, once saved too. */
    @Test
    fun `a fine op that waits on a virtual thread is warned about`() {
        needsVirtualThreads()
        var waited = 0L
        val r = run {
            Thread.ofVirtual().start {
                op(request) {
                    op(step) {
                        busy(WORK_MS)
                        val t0 = System.nanoTime()
                        Thread.sleep(WAIT_MS)
                        waited = System.nanoTime() - t0
                    }
                }
            }.join()
        }
        val n = r.node("vt-request")
        near(waited / 1e6, r.off(n), ENDS, "the request off thread")
        near(WORK_MS.toDouble(), r.onThread(n), ENDS, "the fine op on a thread")
        val dir = createTempDirectory("vt")
        try {
            val file: Path = r.save(dir)
            val loaded = Profile.load(dir)
            for (text in listOf(r.render(), loaded.render())) {
                assertTrue("`vt-step`: it waited on virtual threads for" in text, text)
                assertTrue("of the time of `vt-request`" in text, text)
            }
            assertTrue(file.toFile().delete())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** With no states sampled nobody asks whether a virtual thread waits: all its op's time reads as on a thread. */
    @Test
    fun `with sampleState off a virtual thread that waits reads as on a thread`() {
        needsVirtualThreads()
        val case = { Thread.startVirtualThread { op(request) { busy(WORK_MS); Thread.sleep(WAIT_MS) } }.join() }
        case()
        Profiler.start(sampleState = false)
        case()
        val r = Profiler.stop()
        assertEquals(null, r.failure)
        val n = r.node("vt-request")
        assertEquals(1L, n.count)
        near(n.spanSumNanos / 1e6, r.onThread(n), ENDS, "on a thread")
        near(0.0, r.off(n), ENDS, "off thread")
    }

    /** A lock met now and then is no reason for a word: under 1% of the request's time. */
    @Test
    fun `a fine op that hardly waits is not warned about`() {
        needsVirtualThreads()
        val r = run {
            Thread.ofVirtual().start {
                op(request) {
                    // A sleep of 1 ms may take 15 on Windows.
                    op(step) { Thread.sleep(1) }
                    busy(10 * WAIT_MS)
                }
            }.join()
        }
        assertTrue(r.warnings().none { it.kind == Kind.FINE_WAITED }, r.render())
    }

    /** Its op closes the moment its thread has ended: a thread the sampler found alive just before did not work on past it. */
    @Test
    fun `a virtual thread that ends just before its op closes did not work past it`() {
        needsVirtualThreads()
        val until = System.nanoTime() + 3_000 * STEP
        Profiler.start()
        while (System.nanoTime() < until) op(batch) { Thread.startVirtualThread { op(step) { }; val t = System.nanoTime(); while (System.nanoTime() - t < 20_000) Thread.onSpinWait() }.join() }
        val r = Profiler.stop()
        assertEquals(null, r.failure)
        assertEquals(0L, r.coarse.sumOf { it.staleHits }, "time past the op's end")
    }

    /** Far more virtual threads at once than a program has platform threads: each is followed from its start to its end. */
    @Test
    fun `ten thousand virtual threads at once are all followed`() {
        needsVirtualThreads()
        val r = run {
            (0 until CROWD).map { Thread.ofVirtual().start { op(request) { op(query) { Thread.sleep(WAIT_MS) } } } }.forEach { it.join() }
        }
        val q = r.node("vt-request", "vt-query")
        assertEquals(0, r.untrackedSlots, "threads not followed")
        assertEquals(CROWD.toLong(), q.count)
        assertEquals(CROWD.toLong(), r.node("vt-request").count)
        near(1.0, r.off(q) / (q.spanSumNanos / 1e6), CROWD_ERROR, "the part of the waits that is off thread")
    }

    /** One after another, most over before a tick sees them: their executions and fine calls outlive them, their slots do not. */
    @Test
    fun `short virtual threads leave their counts and no slots`() {
        needsVirtualThreads()
        val r = run {
            repeat(CROWD) { Thread.ofVirtual().start { op(request) { op(step) { } } }.join() }
        }
        assertEquals(CROWD.toLong(), r.node("vt-request").count)
        assertEquals(CROWD.toLong(), r.node("vt-request").calls.sum())
        // With no session nobody looks for the ended ones but the threads that arrive.
        repeat(CROWD) { Thread.ofVirtual().start { op(step) { } }.join() }
        var left = 0
        Profiler.forEachSlot { if (it.virtual) left++ }
        assertTrue(left <= CROWD / 5, "$left slots of ended threads kept")
    }

    /** Virtual threads share the trees their executions are recorded in: with all of them recording at once, none is lost. */
    @Test
    fun `virtual threads recording at once lose nothing`() {
        needsVirtualThreads()
        val threads = 4 * Runtime.getRuntime().availableProcessors()
        val r = run {
            (0 until threads).map {
                Thread.ofVirtual().start { op(request) { repeat(OPS_EACH) { op(query) { op(step) { } } } } }
            }.forEach { it.join() }
        }
        val q = r.node("vt-request", "vt-query")
        assertEquals(threads.toLong() * OPS_EACH, q.count)
        assertEquals(threads.toLong() * OPS_EACH, q.calls.sum())
        assertEquals(threads.toLong(), r.node("vt-request").count)
    }

    /**
     * A thread can lose its platform thread while it has the shared trees claimed, as in a lock of the JDK's. Those that
     * wait for a tree must not hold every platform thread meanwhile, or it never goes on.
     */
    @Test
    fun `threads that wait for a shared tree let the one that has it go on`() {
        needsVirtualThreads()
        val claimed = CountDownLatch(1)
        val holder = Thread.ofVirtual().start {
            for (t in Profiler.trees) while (!t.claim()) Thread.yield()
            claimed.countDown()
            Thread.sleep(WAIT_MS)
            for (t in Profiler.trees) t.free()
        }
        claimed.await()
        val waiting = (0 until 4 * Runtime.getRuntime().availableProcessors()).map { Thread.ofVirtual().start { op(request) { op(query) { } } } }
        for (t in waiting + holder) assertTrue(t.join(java.time.Duration.ofSeconds(10)), "threads wait for a tree for good")
    }

    /**
     * All of them wake and end their wait while the sampler is held back: they waited until they woke, and no more of them
     * ran at once than there are cores.
     */
    @Test
    fun `threads that wake together in a late tick are not counted as running`() {
        needsVirtualThreads()
        val cores = Runtime.getRuntime().availableProcessors()
        val gate = CountDownLatch(1)
        val inside = CountDownLatch(WOKEN)
        Profiler.start()
        val threads = (0 until WOKEN).map { Thread.ofVirtual().start { op(query) { inside.countDown(); gate.await() } } }
        inside.await()
        Thread.sleep(20)
        val held = CountDownLatch(1)
        holdTick = { if (held.count == 1L) { held.countDown(); LATE_NANOS } else 0L }
        held.await()
        Thread.sleep(LATE_NANOS / 2_000_000)
        gate.countDown()
        threads.forEach { it.join() }
        Thread.sleep(LATE_NANOS / 1_000_000)
        val r = Profiler.stop()
        assertEquals(null, r.failure)
        val q = r.node("vt-query")
        assertTrue(r.onThread(q) <= cores * LATE_NANOS / 1e6, "${r.onThread(q)} ms on threads, of threads that only waited")
        near(1.0, (r.off(q) + r.onThread(q)) / (q.spanSumNanos / 1e6), CROWD_ERROR, "the waits, all of their time")
    }
}
