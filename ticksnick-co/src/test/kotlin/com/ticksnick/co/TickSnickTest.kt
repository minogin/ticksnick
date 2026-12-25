package com.ticksnick.co

import com.ticksnick.CoarseNode
import com.ticksnick.Kind
import com.ticksnick.Profiler
import com.ticksnick.Run
import com.ticksnick.op
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit.SECONDS
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.assertEquals
import kotlin.test.Test
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The step the sampler runs at, the default: 1 ms. */
private const val STEP = 1_000_000.0

/** How far one execution's sampled time may be from the time it was open, in steps: a step at each end. */
private const val ENDS = 2.0

/** The many-coroutines case: how many, each one's work before and after its delay, and the delay, in milliseconds. */
private const val MANY = 100
private const val MANY_WORK_MS = 20L
private const val MANY_DELAY_MS = 100L

/** The overlap case: how many yields, and the work after each, while the thread left still has the strand and after. */
private const val YIELDS = 40
private const val HELD_WORK_MS = 2L
private const val FREE_WORK_MS = 3L

/** The never-suspending op: how many coroutines, how often each waits and then opens it, the yields in
 * a wait, each a hand-over from thread to thread, and its work in milliseconds. */
private const val HOPPERS = 64
private const val HOPS = 300
private const val HOP_YIELDS = 20
private const val HOP_WORK_MS = 1L

/**
 * **Coroutines followed with [TickSnick]**, case by case, each the plainest program that shows one thing: what the
 * report must read, with tolerances for a busy machine.
 */
class TickSnickTest {

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
            // Not sampling: the test stopped it itself.
        }
        Profiler.reclaimDeadSlots()
    }

    private val batch = Profiler.registerCoarse("co-batch")
    private val work = Profiler.registerCoarse("co-work")
    private val wait = Profiler.registerCoarse("co-wait")

    @Volatile
    private var sink: Long = 0

    private fun spinFor(millis: Long) {
        val until = System.nanoTime() + millis * 1_000_000
        var s = sink or 1L
        while (System.nanoTime() < until) {
            for (i in 0 until 256) s = s * 31 + i
        }
        sink = s
    }

    private fun assertNear(expected: Double, actual: Double, tolerance: Double, what: String) =
        assertTrue(abs(actual - expected) <= tolerance, "$what: expected $expected +/- $tolerance, was $actual")

    /**
     * [n]'s own time on no thread is a wait that took [waited] ns by the program's clock and [atLeast] ns for sure, within a tenth, and
     * the rows of its own time add up to the time it was open. Bounds and not a share: on a busy machine a wait ends
     * late, and its thread, runnable, waits for a core before and after it, which is time on a thread.
     */
    private fun assertOffThread(p: Run, n: CoarseNode, atLeast: Double, waited: Long, what: String) {
        val off = n.offOwnTicks * p.sampleNanos
        assertTrue(off >= 0.9 * atLeast, "$what: ${off / 1e6} ms off thread, under ${atLeast / 1e6} ms")
        assertTrue(off <= 1.1 * waited, "$what: ${off / 1e6} ms off thread, over ${waited / 1e6} ms")
        assertNear(1.0, p.ownRowsOf(n)!!.sumOf { it.share }, 0.03, "$what: the rows of its own time against its time open")
    }

    /** A library's coroutine, started inside `batch` and awaited, works and opens no op: its work is a fork's, in no op, under `batch`. */
    @Test
    fun `work of a coroutine with no op is a fork's under the op it was started in`() {
        Profiler.start()
        runBlocking(TickSnick) { op(batch) { withContext(Dispatchers.Default) { spinFor(5) }; async(Dispatchers.Default) { spinFor(200) }.await() } }
        val p = Profiler.stop()
        assertNull(p.failure)
        val fork = p.forkRowsOf(p.coarseTree.single { it.name == "co-batch" }).single { it.name == "unlabelled" }
        assertTrue(fork.wallNanos >= 0.9 * 200e6, "${fork.wallNanos / 1e6} ms of the coroutine's work, not 200")
    }

    /**
     * One coroutine on kotlinx's pool, launched inside `batch` and joined, its op around a `delay`. `work` is a fork
     * under `batch`; the `delay` is `work`'s time on no thread, the `join` `batch`'s; nothing fails, whichever pool
     * thread the coroutine resumes on, and no coroutine goes unfollowed.
     */
    @Test
    fun `a coroutine is a fork under the op open at its launch, and a suspension inside its op is that op's time off thread`() {
        var delayed = 0L
        var joined = 0L
        Profiler.start()
        runBlocking(TickSnick) {
            op(batch) {
                val launched = launch(Dispatchers.Default) {
                    op(work) {
                        spinFor(50)
                        val from = System.nanoTime()
                        delay(100)
                        delayed = System.nanoTime() - from
                        spinFor(50)
                    }
                }
                val from = System.nanoTime()
                launched.join()
                joined = System.nanoTime() - from
            }
        }
        val p = Profiler.stop()

        assertNull(p.failure)
        val b = p.coarseTree.single { it.name == "co-batch" }
        val w = b.children.single { it.name == "co-work" }
        assertTrue(w.forked, "the coroutine is a fork of batch")
        assertOffThread(p, w, 100 * STEP, delayed, "work, in its delay")
        assertOffThread(p, b, 100 * STEP, joined, "batch, in its join")
        assertTrue(p.warnings().none { it.kind == Kind.COROUTINES_UNFOLLOWED }, "no coroutine unfollowed")
    }

    /**
     * A hundred coroutines launched at once inside `batch` on kotlinx's pool, more than it has threads, each its op
     * around a `delay`. They are a hundred executions of one fork, open side by side. Each one's time is its time on
     * a thread and its time on no thread, nothing counted twice; on no thread are its `delay` and its waits for a
     * free thread, one row, since the element cannot tell them apart. `batch` waits its `joinAll` on no thread.
     */
    @Test
    fun `a hundred coroutines are a hundred executions of one fork, side by side, each its time on a thread and off it`() {
        var waited = 0L
        Profiler.start()
        runBlocking(TickSnick) {
            op(batch) {
                val launched = List(MANY) {
                    launch(Dispatchers.Default) {
                        op(work) {
                            spinFor(MANY_WORK_MS)
                            delay(MANY_DELAY_MS)
                            spinFor(MANY_WORK_MS)
                        }
                    }
                }
                val from = System.nanoTime()
                launched.joinAll()
                waited = System.nanoTime() - from
            }
        }
        val p = Profiler.stop()

        assertNull(p.failure)
        val b = p.coarseTree.single { it.name == "co-batch" }
        val w = b.children.single { it.name == "co-work" }
        assertTrue(w.forked, "the coroutines are a fork of batch")
        assertEquals(MANY.toLong(), w.count, "one execution a coroutine")
        val concurrent = w.spanSumNanos.toDouble() / b.spanSumNanos
        assertTrue(concurrent > 10, "the coroutines open side by side: $concurrent at once on average")
        val onThread = w.inclusiveHits * p.sampleNanos / MANY
        val offThread = w.offOwnTicks * p.sampleNanos / MANY
        val open = w.spanSumNanos.toDouble() / MANY
        assertTrue(onThread >= 2 * MANY_WORK_MS * STEP - ENDS * STEP, "on a thread at least its work: ${onThread / 1e6} ms a coroutine")
        assertTrue(offThread >= MANY_DELAY_MS * STEP - ENDS * STEP, "off thread at least its delay: ${offThread / 1e6} ms a coroutine")
        assertNear(open, onThread + offThread, ENDS * STEP, "a coroutine's time on and off a thread against its time open, in ns")
        assertOffThread(p, b, MANY_DELAY_MS * STEP, waited, "batch, in its joinAll")
        assertTrue(p.warnings().none { it.kind == Kind.COROUTINES_UNFOLLOWED }, "no coroutine unfollowed")
    }

    /**
     * Two threads that hand a coroutine to each other at each `yield`. The one that yields is held in `dispatch`,
     * before it can take the strand off, until the coroutine, running on the other by then, calls [letGo]: so the two
     * overlap at every yield, and not by chance.
     */
    private class Overlapping : CoroutineDispatcher(), AutoCloseable {
        // Told apart by the thread, not its name, which kotlinx changes while a coroutine runs on it in debug mode.
        private val threads = arrayOfNulls<Thread>(2)
        private val executors = List(2) { i -> Executors.newSingleThreadExecutor { r -> Thread(r).also { threads[i] = it } } }

        /** What holds the thread that yielded last: one for each yield, so that no other thread can take its release. */
        @Volatile
        private var hold = CountDownLatch(1)

        /** How many times a thread was held while the coroutine ran on the other. */
        val overlaps = AtomicInteger()

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            val from = threads.indexOf(Thread.currentThread())
            val mine = CountDownLatch(1)
            hold = mine
            executors[if (from == 0) 1 else 0].execute(block)
            if (from >= 0 && mine.await(10, SECONDS)) overlaps.incrementAndGet()
        }

        fun letGo() = hold.countDown()

        override fun close() = executors.forEach {
            it.shutdown()
            it.awaitTermination(10, SECONDS)
        }
    }

    /**
     * A coroutine that yields and runs on a second thread before the first has taken its strand off, at every yield.
     * Nothing fails. It stays one execution of `work`, on a thread all its time, and the thread held meanwhile adds
     * none to it.
     */
    @Test
    fun `a coroutine resumed on a second thread before the first let it go is one execution, its time counted once`() {
        val overlapping = Overlapping()
        Profiler.start()
        overlapping.use { threads ->
            runBlocking(TickSnick) {
                op(batch) {
                    launch(threads) {
                        op(work) {
                            repeat(YIELDS) {
                                yield()
                                spinFor(HELD_WORK_MS)
                                threads.letGo()
                                spinFor(FREE_WORK_MS)
                            }
                        }
                    }.join()
                }
            }
        }
        val p = Profiler.stop()

        assertEquals(YIELDS, overlapping.overlaps.get(), "a thread held at every yield while the coroutine ran on the other")
        assertNull(p.failure)
        val b = p.coarseTree.single { it.name == "co-batch" }
        val w = b.children.single { it.name == "co-work" }
        assertTrue(w.forked, "the coroutine is a fork of batch")
        assertEquals(1L, w.count, "one execution, however often it yields")
        val open = w.spanSumNanos.toDouble()
        val onThread = w.inclusiveHits * p.sampleNanos
        val offThread = w.offOwnTicks * p.sampleNanos
        assertNear(1.0, (onThread + offThread) / open, 0.03, "its time on and off a thread against its time open")
        assertNear(1.0, onThread / open, 0.05, "its time on a thread against its time open")
        assertTrue(p.warnings().none { it.kind == Kind.COROUTINES_UNFOLLOWED }, "no coroutine unfollowed")
    }

    /**
     * An op that never suspends reads no time on no thread, though its coroutine waited just before: the sampler may
     * read the coroutine waiting, and find the op open in it a moment later, in the same tick; and a thread may take
     * the coroutine up while the one before is still letting it go.
     */
    @Test
    fun `an op that never suspends is never off thread, right after its coroutine waited`() {
        Profiler.start(tickMillis = 0.2)
        runBlocking(TickSnick + Dispatchers.Default) {
            op(batch) {
                repeat(HOPPERS) {
                    launch {
                        repeat(HOPS) {
                            op(wait) {
                                delay(1)
                                repeat(HOP_YIELDS) { yield() }
                            }
                            op(work) { spinFor(HOP_WORK_MS) }
                        }
                    }
                }
            }
        }
        val p = Profiler.stop()

        assertNull(p.failure)
        val w = p.coarseTree.single { it.name == "co-batch" }.children.single { it.name == "co-work" }
        assertEquals(HOPPERS.toLong() * HOPS, w.count)
        assertEquals(0L, w.offOwnTicks, "time on no thread of an op that never left its thread")
    }

    /**
     * Coroutines of a scope without [TickSnick], each op over before its coroutine suspends: the figures are right, but
     * the ops sit at the top, not under `batch`, and one warning counts them and says how to follow them.
     */
    @Test
    fun `ops in coroutines of a scope without TickSnick give a warning that names it`() {
        Profiler.start()
        op(batch) {
            runBlocking { List(3) { launch(Dispatchers.Default) { op(work) { spinFor(5) }; delay(5); op(work) { spinFor(5) } } }.joinAll() }
        }
        val p = Profiler.stop()

        assertNull(p.failure)
        assertEquals(6, p.coarseTree.single { it.name == "co-work" }.count, "work at the top")
        assertEquals(
            "`co-work` opened 6 times at the top of a coroutine pool thread, in coroutines TickSnick does not follow, " +
                    "so not under the labels that started them - put `TickSnick`, from ticksnick-co, in the context of the scope that starts them",
            p.warnings().single { it.kind == Kind.COROUTINES_UNFOLLOWED }.text(),
        )
    }

    /**
     * A coroutine without [TickSnick] suspended inside its op, and resumed on another thread for sure: the op closes
     * where it did not open, so the run fails, and the failure says how to follow the coroutine. With [TickSnick] in the
     * scope the same program passes.
     */
    @Test
    fun `an op around a suspension fails the run without TickSnick, and the failure names it`() {
        fun run(followed: Boolean): Run {
            val threads = List(2) { Executors.newSingleThreadExecutor() }
            val turn = AtomicInteger()
            // Each dispatch goes to the thread the one before did not.
            val inTurns = object : CoroutineDispatcher() {
                override fun dispatch(context: CoroutineContext, block: Runnable) = threads[turn.getAndIncrement() % 2].execute(block)
            }
            Profiler.start()
            runBlocking(if (followed) TickSnick else EmptyCoroutineContext) { launch(inTurns) { op(work) { yield() } }.join() }
            val p = Profiler.stop()
            threads.forEach { it.shutdown(); it.awaitTermination(10, SECONDS) }
            Profiler.reclaimDeadSlots()
            return p
        }
        val failure = run(followed = false).failure ?: throw AssertionError("the run passed")
        assertTrue("a coroutine suspended inside it; put `TickSnick`, from ticksnick-co, in the context of the scope that starts it" in failure, failure)
        assertNull(run(followed = true).failure)
    }

    /**
     * A suspend call inside a fine op: the thread would run other coroutines with the op still set, so the run fails, and
     * the failure says what the program did, not that an `exitFine` was missed.
     */
    @Test
    fun `a fine op around a suspension fails the run, and the failure says so`() {
        val parse = Profiler.registerFine("co-parse")
        Profiler.start()
        runBlocking(TickSnick) { op(parse) { delay(5) } }
        assertEquals(
            "`co-parse` was still open when its strand left the thread, so time went to the wrong label - " +
                    "a fine op cannot hold a suspend call or an `unmount()`; keep it out, or make `co-parse` coarse",
            Profiler.stop().failure,
        )
    }

    /** `withContext` goes on in the same coroutine, on other threads: its op is nested in the op around it, no fork. */
    @Test
    fun `an op inside withContext is nested in the op around it`() {
        Profiler.start()
        runBlocking(TickSnick) { op(batch) { withContext(Dispatchers.IO) { op(work) { delay(5) } } } }
        val p = Profiler.stop()
        assertNull(p.failure)
        val w = p.coarseTree.single { it.name == "co-batch" }.children.single { it.name == "co-work" }
        assertTrue(!w.forked, "nested, not a fork")
        assertEquals(1L, w.count)
    }

    /** An exception and a cancellation leave the ops they pass through closed, each execution counted, wherever they resume. */
    @Test
    fun `an exception and a cancellation inside an op close it`() {
        Profiler.start()
        runBlocking(TickSnick) {
            op(batch) {
                try {
                    withContext(Dispatchers.Default) { op(work) { delay(5); error("no rows") } }
                } catch (_: IllegalStateException) {
                }
                val waiting = launch(Dispatchers.Default) { op(wait) { delay(60_000) } }
                delay(20)
                waiting.cancelAndJoin()
            }
        }
        val p = Profiler.stop()
        assertNull(p.failure)
        val b = p.coarseTree.single { it.name == "co-batch" }
        assertEquals(1L, b.count)
        assertEquals(1L, b.children.single { it.name == "co-work" }.count, "the execution the exception left")
        assertEquals(1L, b.children.single { it.name == "co-wait" }.count, "the execution cancelled")
    }

    /**
     * [TickSnick] brought in where the coroutine already runs, as code called by a framework can: from there on the
     * coroutine is followed, and giving [TickSnick] a second time breaks nothing.
     */
    @Test
    fun `withContext with TickSnick follows a coroutine started without it, and again changes nothing`() {
        Profiler.start()
        runBlocking(Dispatchers.Default) {
            List(MANY) {
                launch { withContext(TickSnick) { op(batch) { delay(2); withContext(TickSnick) { op(work) { delay(2) } } } } }
            }.joinAll()
        }
        val p = Profiler.stop()
        assertNull(p.failure)
        val b = p.coarseTree.single { it.name == "co-batch" }
        assertEquals(MANY.toLong(), b.count)
        assertEquals(MANY.toLong(), b.children.single { it.name == "co-work" }.count, "each under its own batch")
        assertTrue(p.warnings().none { it.kind == Kind.COROUTINES_UNFOLLOWED }, "no coroutine unfollowed")
    }
}
