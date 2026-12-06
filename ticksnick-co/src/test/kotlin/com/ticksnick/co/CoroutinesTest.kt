package com.ticksnick.co

import com.ticksnick.CoarseNode
import com.ticksnick.Kind
import com.ticksnick.Profiler
import com.ticksnick.Run
import com.ticksnick.op
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.future.await
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How long a session waits after its body for a failure still being raised on a thread a coroutine left. */
private const val GRACE_MILLIS = 200L

/**
 * Coroutines followed by `Profiler.Coroutines`: a label stays with its coroutine across suspensions and
 * threads, the coroutines it starts are placed under it, and each coroutine's context ends with it.
 * The tests run with assertions on, so kotlinx is in its debug mode and names coroutines `coroutine#N`.
 */
class CoroutinesTest {

    /**
     * Two threads taken in turn, one per dispatch: a coroutine resumes on the other thread after every
     * suspension, so a label it opens closes on another thread, whatever kotlinx's version prefers.
     */
    private class Alternating(name: String) : CoroutineDispatcher() {
        private val threads = listOf("$name-a", "$name-b").map { n ->
            Executors.newSingleThreadExecutor { r -> Thread(r, n).apply { isDaemon = true } }
        }
        private val turn = AtomicInteger()

        override fun dispatch(context: CoroutineContext, block: Runnable) = threads[turn.getAndIncrement() % 2].execute(block)
    }

    /**
     * One session around [body]. It stops a moment after [body] returns: a failure at a suspension is
     * raised by the thread the coroutine left, which can still be letting it go when the coroutine has
     * finished on another, the first time slowly, while the failure's classes load.
     */
    private fun session(body: () -> Unit): Run {
        Profiler.start(tickMillis = 1.0)
        try {
            body()
            Thread.sleep(GRACE_MILLIS)
        } finally {
            return Profiler.stop()
        }
    }

    private fun Run.nodes(name: String): List<CoarseNode> = coarseTree.flatMap { it.flatten() }.filter { it.name == name }

    private fun Run.node(name: String): CoarseNode = nodes(name).single()

    private fun Run.isRoot(name: String): Boolean = coarseTree.any { it.name == name }

    private fun assertFails(run: Run, vararg parts: String) {
        val f = assertNotNull(run.failure, "the run did not fail")
        for (p in parts) assertTrue(p in f, "missing [$p] in: $f")
    }

    @Test
    fun `a label stays with its coroutine across threads`() {
        val fetch = Profiler.registerCoarse("co:hop-fetch")
        val parse = Profiler.registerCoarse("co:hop-parse")
        val threads = ConcurrentHashMap.newKeySet<String>()
        val run = session {
            runBlocking(Profiler.Coroutines) {
                op(fetch) {
                    withContext(Alternating("co-hop")) {
                        repeat(50) {
                            op(parse) {
                                val opened = Thread.currentThread().name
                                // One dispatch: it resumes on the other thread.
                                yield()
                                threads += "$opened > ${Thread.currentThread().name}"
                            }
                        }
                    }
                }
            }
        }
        assertNull(run.failure)
        assertTrue(threads.any { val (a, b) = it.split(" > "); a.substringBefore(" @") != b.substringBefore(" @") }, "never changed threads: $threads")
        assertEquals(50, run.node("co:hop-fetch").children.single { it.name == "co:hop-parse" }.count)
    }

    @Test
    fun `coroutines started inside a label are placed under it`() {
        val search = Profiler.registerCoarse("co:children-search")
        val shard = Profiler.registerCoarse("co:children-shard")
        val run = session {
            runBlocking(Profiler.Coroutines) {
                op(search) {
                    (1..8).map { async(Dispatchers.Default) { op(shard) { delay(2) } } }.awaitAll()
                }
            }
        }
        assertNull(run.failure)
        assertEquals(8, run.node("co:children-search").children.single { it.name == "co:children-shard" }.count)
        assertTrue(!run.isRoot("co:children-shard"))
    }

    /** Coroutines suspended inside a label wait on no thread: each counts in Parallel all the same. */
    @Test
    fun `coroutines suspended inside a label count as many at a time`() {
        val batch = Profiler.registerCoarse("co:suspended-batch")
        val wait = Profiler.registerCoarse("co:suspended-wait")
        val run = session {
            runBlocking(Profiler.Coroutines) {
                op(batch) {
                    coroutineScope { repeat(8) { launch(Dispatchers.Default) { op(wait) { delay(300) } } } }
                }
            }
        }
        assertNull(run.failure)
        val waiting = run.node("co:suspended-wait").parallel
        assertTrue(kotlin.math.abs(waiting - 8.0) <= 0.8, "coroutines at a time: expected 8 +/- 0.8, was $waiting")
    }

    @Test
    fun `coroutines taking turns on one thread do not nest under each other`() {
        val slow = Profiler.registerCoarse("co:turns-slow")
        val quick = Profiler.registerCoarse("co:turns-quick")
        val run = session {
            runBlocking(Profiler.Coroutines) {
                launch { op(slow) { delay(20) } }
                launch { op(quick) { } }
            }
        }
        assertNull(run.failure)
        assertTrue(run.isRoot("co:turns-quick"), "the second coroutine's label went under the first one's")
        assertTrue(run.node("co:turns-slow").children.isEmpty())
    }

    @Test
    fun `a coroutine resumed by a future follows`() {
        val wait = Profiler.registerCoarse("co:future-wait")
        val run = session {
            runBlocking(Profiler.Coroutines) {
                launch(Dispatchers.Default) {
                    repeat(20) { op(wait) { CompletableFuture.supplyAsync { Thread.sleep(1); 1 }.await() } }
                }
            }
        }
        assertNull(run.failure)
        assertEquals(20, run.node("co:future-wait").count)
    }

    @Test
    fun `an unconfined coroutine follows wherever it resumes`() {
        val wait = Profiler.registerCoarse("co:unconfined")
        val run = session {
            runBlocking(Profiler.Coroutines) {
                launch(Dispatchers.Unconfined) { repeat(10) { op(wait) { delay(1) } } }
            }
        }
        assertNull(run.failure)
        assertEquals(10, run.node("co:unconfined").count)
    }

    @Test
    fun `a cancelled coroutine closes its labels`() {
        val wait = Profiler.registerCoarse("co:cancelled")
        val run = session {
            runBlocking(Profiler.Coroutines) {
                val job = launch(Dispatchers.Default) { op(wait) { delay(Long.MAX_VALUE) } }
                delay(10)
                job.cancelAndJoin()
            }
        }
        assertNull(run.failure)
        assertEquals(1, run.node("co:cancelled").count)
    }

    @Test
    fun `a coroutine that throws closes its labels`() {
        val work = Profiler.registerCoarse("co:throws")
        val run = session {
            runBlocking(Profiler.Coroutines) {
                runCatching {
                    coroutineScope { launch(Dispatchers.Default) { op(work) { delay(1); error("boom") } } }
                }
            }
        }
        assertNull(run.failure)
        assertEquals(1, run.node("co:throws").count)
    }

    @Test
    fun `a parent waiting for its children ends after them`() {
        val parent = Profiler.registerCoarse("co:wait-parent")
        val child = Profiler.registerCoarse("co:wait-child")
        val run = session {
            runBlocking(Profiler.Coroutines) {
                launch(Dispatchers.Default) {
                    op(parent) { launch { op(child) { delay(5) } } }
                }
            }
        }
        assertNull(run.failure)
        assertEquals(1, run.node("co:wait-parent").children.single { it.name == "co:wait-child" }.count)
    }

    @Test
    fun `a nested runBlocking with the element is placed under the label around it`() {
        val outer = Profiler.registerCoarse("co:nested-outer")
        val inner = Profiler.registerCoarse("co:nested-inner")
        val run = session {
            runBlocking(Profiler.Coroutines) {
                op(outer) { runBlocking(Profiler.Coroutines) { op(inner) { delay(1) } } }
            }
        }
        assertNull(run.failure)
        assertEquals(1, run.node("co:nested-outer").children.single { it.name == "co:nested-inner" }.count)
    }

    @Test
    fun `a coroutine that ends with a label entered and not exited fails`() {
        val leak = Profiler.registerCoarse("co:leak")
        val run = session {
            runBlocking(Profiler.Coroutines) {
                launch(Dispatchers.Default) { Profiler.enter(leak) }.join()
            }
        }
        assertFails(run, "`co:leak` was still open at the end of coroutine#", "launched outside any op")
    }

    @Test
    fun `a fine op open across a suspension fails, naming the coroutine`() {
        val parse = Profiler.registerFine("co:fine-suspends")
        val fetch = Profiler.registerCoarse("co:fine-fetch")
        val run = session {
            runBlocking(Profiler.Coroutines) {
                op(fetch) {
                    // `yield()`, not a short `delay`: a timer can fire before the coroutine has suspended.
                    launch(Dispatchers.Default + CoroutineName("fetch")) { op(parse) { yield() } }.join()
                }
            }
        }
        assertFails(
            run,
            "`co:fine-suspends` was still open when coroutine `fetch#",
            "launched in `co:fine-fetch` suspended",
            "a fine op cannot span a suspension",
        )
    }

    @Test
    fun `a coroutine started without the element fails as before`() {
        val fetch = Profiler.registerCoarse("co:unfollowed")
        val run = session {
            runBlocking {
                launch(Alternating("co-unfollowed")) { op(fetch) { yield() } }
            }
        }
        assertFails(run, "TickSnick follows coroutines only where ticksnick-co is switched on")
    }

    @Test
    fun `labels opened at the top of a pool thread by a coroutine not followed are warned about`() {
        val load = Profiler.registerCoarse("co:unfollowed-root")
        val unfollowed = session {
            runBlocking { launch(Dispatchers.Default) { repeat(3) { op(load) { } } } }
        }
        val warning = unfollowed.warnings().single { it.kind == Kind.COROUTINES_UNFOLLOWED }.text()
        assertTrue("`co:unfollowed-root` opened 3 times at the top of a coroutine pool thread" in warning, warning)
        assertTrue("add `Profiler.Coroutines` where those coroutines start" in warning, warning)
        val followed = session {
            runBlocking(Profiler.Coroutines) { launch(Dispatchers.Default) { repeat(3) { op(load) { } } } }
        }
        assertTrue(followed.warnings().none { it.kind == Kind.COROUTINES_UNFOLLOWED })
    }

    @Test
    fun `outside kotlinx's debug mode a coroutine is numbered as a failure names it`() {
        var n = 0
        assertEquals("coroutine #1", describeCoroutine(null) { ++n })
        assertEquals("coroutine `fetch` #2", describeCoroutine(CoroutineName("fetch")) { ++n })
    }
}
