package com.ticksnick

import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The rule every label follows - **a label closes as the last one open in its own context** - and the
 * failures for each way to break it: closed wrong, left open when its context ends, exited where it
 * was not open and still open at the end.
 *
 * A coroutine's switch is played by hand: an `op` block compiles to `openCoarse` and `closeOp` on the
 * slot it opened on, so opening on one thread and closing on another is what the inlined block does
 * after a coroutine resumes elsewhere.
 */
class ContextTest {

    /** Named threads that stay alive until the test ends, each releasing its slot as it exits. */
    private val workers = mutableListOf<ExecutorService>()

    private fun worker(name: String): ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread({
            try {
                r.run()
            } finally {
                Profiler.release()
            }
        }, name)
    }.also { workers += it }

    private fun <T> ExecutorService.run(body: () -> T): T = submit(Callable { body() }).get()

    @AfterTest
    fun shutDown() {
        workers.forEach { it.shutdown() }
        workers.forEach { it.awaitTermination(5, TimeUnit.SECONDS) }
    }

    /** One session around [body]; its failure, or null. */
    private fun session(body: () -> Unit): String? {
        Profiler.start(tickMillis = 1.0)
        try {
            body()
        } finally {
            return Profiler.stop().failure
        }
    }

    private fun assertFails(failure: String?, vararg parts: String) {
        val f = assertNotNull(failure, "the run did not fail")
        for (p in parts) assertTrue(p in f, "missing [$p] in: $f")
    }

    // ---------------------------------------------------------------- one thread

    @Test
    fun `1 nested op blocks close in order`() {
        val a = Profiler.registerCoarse("ctx:1a")
        val b = Profiler.registerCoarse("ctx:1b")
        val failure = session { worker("w1").run { op(a) { op(b) { } } } }
        assertNull(failure)
    }

    @Test
    fun `2 a crossed exit fails, naming the exit missed`() {
        val a = Profiler.registerCoarse("ctx:2a")
        val b = Profiler.registerCoarse("ctx:2b")
        val failure = session {
            worker("w2").run {
                Profiler.enter(a)
                Profiler.enter(b)
                Profiler.exit(a)
                // Closed with `b` above it, so what follows is not billed to either.
                assertNull(Profiler.currentExecution())
            }
        }
        assertFails(failure, "`ctx:2a` closed while `ctx:2b` was still open", "`exit(ctx:2b)` was missed")
    }

    @Test
    fun `2 a crossed close in a strand not mounted fails, naming two steps at once first`() {
        val user = Profiler.registerCoarse("ctx:2user")
        val orders = Profiler.registerCoarse("ctx:2orders")
        val failure = session {
            val s = strand(null)
            s.open(user)
            s.open(orders)
            worker("w2-reply").run { s.close(user) }
            assertFalse(s.hasOpen(), "the close left `orders` open above it")
        }
        assertFails(
            failure, "`ctx:2user` closed in the strand made by `strand()` while `ctx:2orders` was still open",
            "most likely `ctx:2user` and `ctx:2orders` ran at once", "make a strand for each part",
            "Or a `close(ctx:2orders)` was missed",
        )
    }

    @Test
    fun `2 a crossed close in a strand mounted on its thread fails as an exit missed`() {
        val a = Profiler.registerCoarse("ctx:2mounted-a")
        val b = Profiler.registerCoarse("ctx:2mounted-b")
        val failure = session {
            val s = strand(null)
            worker("w2-mounted").run {
                s.mount {
                    s.open(a)
                    s.open(b)
                    s.close(a)
                }
            }
        }
        assertFails(failure, "`ctx:2mounted-a` closed while `ctx:2mounted-b` was still open", "`exit(ctx:2mounted-b)` was missed")
    }

    @Test
    fun `3 an enter left open inside an op fails at the op's close`() {
        val a = Profiler.registerCoarse("ctx:3a")
        val b = Profiler.registerCoarse("ctx:3b")
        val failure = session {
            worker("w3").run {
                op(a) { Profiler.enter(b) }
                assertNull(Profiler.currentExecution(), "the op did not close with what was left above it")
            }
        }
        assertFails(failure, "`ctx:3a` closed while `ctx:3b` was still open", "`exit(ctx:3b)` was missed")
    }

    @Test
    fun `4 an exit with nothing open is ignored`() {
        val a = Profiler.registerCoarse("ctx:4a")
        val f = Profiler.registerFine("ctx:4f")
        val failure = session {
            worker("w4").run {
                Profiler.exit(a)
                Profiler.exitFine(f)
            }
        }
        assertNull(failure)
    }

    @Test
    fun `an exit inside the op block of the label it closes fails`() {
        val a = Profiler.registerCoarse("ctx:own-block")
        val failure = session { worker("w-own").run { op(a) { Profiler.exit(a) } } }
        assertFails(failure, "`exit(ctx:own-block)` found `ctx:own-block` opened by an `op` block")
    }

    @Test
    fun `an exit inside another label's op block fails`() {
        val a = Profiler.registerCoarse("ctx:crossed-a")
        val b = Profiler.registerCoarse("ctx:crossed-b")
        val failure = session {
            worker("w-crossed").run {
                Profiler.enter(a)
                op(b) { Profiler.exit(a) }
                Profiler.exit(a)
            }
        }
        assertFails(failure, "the `exit` is inside the `op` block of `ctx:crossed-b`")
    }

    // ---------------------------------------------------------------- a fork: a strand made under an op

    @Test
    fun `5 a pool task's own ops in a strand made under the op`() {
        val search = Profiler.registerCoarse("ctx:5search")
        val shard = Profiler.registerCoarse("ctx:5shard")
        val pool = worker("w5")
        val failure = session {
            op(search) {
                val parent = Profiler.currentExecution()
                val s = strand()
                pool.run { s.mount { op(shard) { assertSame(parent, Profiler.currentExecution()?.parent) } } }
            }
        }
        assertNull(failure)
    }

    @Test
    fun `6 a task that enters and never exits is named open at stop`() {
        val search = Profiler.registerCoarse("ctx:6search")
        val shard = Profiler.registerCoarse("ctx:6shard")
        val pool = worker("w6")
        Profiler.start(tickMillis = 1.0)
        op(search) {
            val s = strand()
            pool.run {
                s.mount { Profiler.enter(shard) }
                assertNull(Profiler.currentExecution(), "the task's thread was left inside something")
            }
        }
        val run = Profiler.stop()
        assertNull(run.failure)
        assertEquals(1, run.openExecutionsAtEndByName["ctx:6shard"], "${run.openExecutionsAtEndByName}")
    }

    @Test
    fun `7 a task closing the op its strand was made under fails, and closes nothing`() {
        val search = Profiler.registerCoarse("ctx:7search")
        val failure = session {
            op(search) {
                val parent = assertNotNull(Profiler.currentExecution())
                worker("w7").run { strand(parent).mount { Profiler.exit(search) } }
                assertSame(parent, Profiler.currentExecution(), "the borrowed execution was closed")
            }
        }
        assertFails(failure, "`ctx:7search` was opened in thread", "closed in the strand made by `strand()`", "a strand cannot close the op it was made under")
    }

    // Row 8, a task still running within an op after it closed, is the stale failure: SamplerCoarseTest.

    // ---------------------------------------------------------------- a move: a coroutine's switch, by hand

    @Test
    fun `9 an op block that ends on another thread fails and writes no other thread's slot`() {
        val download = Profiler.registerCoarse("ctx:9download")
        val other = Profiler.registerCoarse("ctx:9other")
        val first = worker("worker-1")
        val second = worker("worker-3")
        val failure = session {
            val (slot, e) = first.run { Profiler.slot().let { it to it.openCoarse(download.id) } }
            second.run {
                op(other) {
                    slot.closeOp(e)
                    assertEquals(other.id, Profiler.currentExecution()?.type, "the closing thread's slot was changed")
                }
            }
            assertSame(e, first.run { Profiler.currentExecution() }, "the opening thread's slot was written")
            first.run { Profiler.slot().unwindTo(null) }
        }
        assertFails(
            failure,
            "`ctx:9download` opened in thread `worker-1` and closed in thread `worker-3`",
            "a coroutine suspended inside it; keep suspend calls out of `op { }` and `mount { }`",
        )
    }

    @Test
    fun `an op block closing over another op block still open fails as a suspension`() {
        val a = Profiler.registerCoarse("ctx:susp-a")
        val b = Profiler.registerCoarse("ctx:susp-b")
        val failure = session {
            worker("w-susp").run {
                val slot = Profiler.slot()
                val ea = slot.openCoarse(a.id)
                slot.openCoarse(b.id) // another coroutine's op, opened while the first was suspended
                slot.closeOp(ea)
                assertNull(Profiler.currentExecution())
            }
        }
        assertFails(failure, "`ctx:susp-a` closed while `ctx:susp-b` was still open", "a coroutine suspended inside one of them")
    }

    @Test
    fun `11 a coroutine resuming on the same thread is not caught - the known gap`() {
        val a = Profiler.registerCoarse("ctx:11a")
        val b = Profiler.registerCoarse("ctx:11b")
        val failure = session {
            worker("w11").run {
                val slot = Profiler.slot()
                val ea = slot.openCoarse(a.id)
                op(b) { } // another coroutine's whole op, run while the first was suspended
                slot.closeOp(ea)
            }
        }
        assertNull(failure)
    }

    // ---------------------------------------------------------------- enter and exit on different threads

    @Test
    fun `12 an exit where the label is not open, inside something else, fails`() {
        val request = Profiler.registerCoarse("ctx:12request")
        val handler = Profiler.registerCoarse("ctx:12handler")
        val a = worker("w12a")
        val failure = session {
            a.run { Profiler.enter(request) }
            worker("w12b").run { op(handler) { Profiler.exit(request) } }
            a.run { Profiler.exit(request) }
        }
        assertFails(failure, "`ctx:12request` closed in thread `w12b`, where it was not open and `ctx:12handler` was")
    }

    @Test
    fun `13 an exit where the label is not open, inside nothing, fails at stop if it is still open`() {
        val request = Profiler.registerCoarse("ctx:13request")
        val a = worker("w13a")
        val failure = session {
            a.run { Profiler.enter(request) }
            worker("w13b").run { Profiler.exit(request) }
        }
        a.run { Profiler.slot().unwindTo(null) }
        assertFails(
            failure,
            "`ctx:13request` was exited 1 time in a thread or coroutine where it was not open, and is still open in thread `w13a`",
            "across threads, `open` and `close` it on a strand",
        )
    }

    @Test
    fun `12 a fine exit where the label is not open, inside something else, fails`() {
        val request = Profiler.registerFine("ctx:12f-request")
        val handler = Profiler.registerFine("ctx:12f-handler")
        val a = worker("w12fa")
        val failure = session {
            a.run { Profiler.enterFine(request) }
            worker("w12fb").run { op(handler) { Profiler.exitFine(request) } }
            a.run { Profiler.exitFine(request) }
        }
        assertFails(failure, "`ctx:12f-request` closed in thread `w12fb`, where it was not open and `ctx:12f-handler` was")
    }

    @Test
    fun `13 a fine exit where the label is not open, inside nothing, fails at stop if it is still open`() {
        val request = Profiler.registerFine("ctx:13f-request")
        val a = worker("w13fa")
        val failure = session {
            a.run { Profiler.enterFine(request) }
            worker("w13fb").run { Profiler.exitFine(request) }
        }
        a.run { Profiler.exitFine(request) }
        assertFails(
            failure,
            "`ctx:13f-request` was exited 1 time in a thread or coroutine where it was not open, and is still open in thread `w13fa`",
            "a fine op stays on one thread, so make `ctx:13f-request` coarse",
        )
    }

    @Test
    fun `a fine scope closed on another thread is ignored there and fails at stop`() {
        val request = Profiler.registerFine("ctx:scope-elsewhere")
        val a = worker("w-scope-a")
        lateinit var scope: FineScope
        val failure = session {
            scope = a.run { Profiler.fine(request) }
            worker("w-scope-b").run { scope.close() }
        }
        a.run { scope.close() }
        assertFails(
            failure,
            "`ctx:scope-elsewhere` was exited 1 time in a thread or coroutine where it was not open, and is still open in thread `w-scope-a`",
        )
    }

    @Test
    fun `a fine scope puts back what the thread was inside, and a second close does nothing`() {
        val outer = Profiler.registerFine("ctx:scope-outer")
        val inner = Profiler.registerFine("ctx:scope-inner")
        val failure = session {
            worker("w-scope-back").run {
                op(outer) {
                    val scope = Profiler.fine(inner)
                    assertEquals(inner.id, Profiler.slot().getOpaque())
                    scope.close()
                    assertEquals(outer.id, Profiler.slot().getOpaque())
                    scope.close()
                    assertEquals(outer.id, Profiler.slot().getOpaque())
                }
                assertEquals(NO_OP, Profiler.slot().getOpaque())
            }
        }
        assertNull(failure)
    }

    @Test
    fun `a fine scope closed before one opened inside it fails`() {
        val a = Profiler.registerFine("ctx:scope-crossed-a")
        val b = Profiler.registerFine("ctx:scope-crossed-b")
        val failure = session {
            worker("w-scope-crossed").run {
                val fa = Profiler.fine(a)
                val fb = Profiler.fine(b)
                fa.close()
                fb.close()
            }
        }
        assertFails(
            failure,
            "`ctx:scope-crossed-a` closed while `ctx:scope-crossed-b` was still open",
            "a scope was closed before one opened inside it; open every scope in a `try`",
        )
    }

    @Test
    fun `a fine scope closed with an exitFine missed inside it fails`() {
        val a = Profiler.registerFine("ctx:scope-missed-a")
        val b = Profiler.registerFine("ctx:scope-missed-b")
        val failure = session {
            worker("w-scope-missed").run {
                Profiler.fine(a).use { Profiler.enterFine(b) }
            }
        }
        assertFails(failure, "`ctx:scope-missed-a` closed while `ctx:scope-missed-b` was still open", "an `exitFine(ctx:scope-missed-b)` was missed")
    }

    @Test
    fun `an exitFine inside the op block of the op it closes fails`() {
        val f = Profiler.registerFine("ctx:fine-own-block")
        val failure = session { worker("w-fine-own").run { op(f) { Profiler.exitFine(f) } } }
        assertFails(failure, "`exitFine(ctx:fine-own-block)` found `ctx:fine-own-block` opened by an `op` block or a scope")
    }

    @Test
    fun `an exitFine inside a fine scope of the same op fails`() {
        val f = Profiler.registerFine("ctx:fine-in-scope")
        val failure = session { worker("w-fine-scope").run { Profiler.fine(f).use { Profiler.exitFine(f) } } }
        assertFails(failure, "`exitFine(ctx:fine-in-scope)` found `ctx:fine-in-scope` opened by an `op` block or a scope")
    }

    @Test
    fun `13 with a context of its own, a request entered on one thread exits on another`() {
        val request = Profiler.registerCoarse("ctx:13ctx-request")
        val render = Profiler.registerCoarse("ctx:13ctx-render")
        val failure = session {
            val ctx = strand(Profiler.currentExecution())
            worker("w13c").run { ctx.mount { Profiler.enter(request) } }
            worker("w13d").run {
                ctx.mount {
                    op(render) { assertEquals(request.id, Profiler.currentExecution()?.parent?.type) }
                }
                assertNull(Profiler.currentExecution(), "the context stayed on the thread")
            }
            worker("w13e").run { ctx.mount { Profiler.exit(request) } }
        }
        assertNull(failure)
        val stat = assertNotNull(Profiler.coarseTotals()[request.id])
        assertEquals(1, stat.count, "the request's span was not recorded once")
    }

    @Test
    fun `a context made with no parent given is placed under the execution its thread is inside`() {
        val batch = Profiler.registerCoarse("ctx:here-batch")
        val request = Profiler.registerCoarse("ctx:here-request")
        val failure = session {
            val (inBatch, outside) = op(batch) { strand() } to strand()
            worker("w-here").run {
                inBatch.mount { op(request) { assertEquals(batch.id, Profiler.currentExecution()?.parent?.type) } }
                outside.mount { op(request) { assertNull(Profiler.currentExecution()?.parent, "a context made inside nothing has a parent") } }
            }
        }
        assertNull(failure)
    }

    @Test
    fun `a fine label must not cross unmount`() {
        val parse = Profiler.registerFine("ctx:using-fine")
        val failure = session {
            val ctx = strand(null)
            worker("w-uf").run { ctx.mount { Profiler.enterFine(parse) } }
        }
        assertFails(failure, "`ctx:using-fine` was still open at `unmount()`")
    }

    // ---------------------------------------------------------------- a fine op stays in one strand

    @Test
    fun `a fine op open when another context comes onto its thread fails, and shows again after it`() {
        val parse = Profiler.registerFine("ctx:came-on")
        val failure = session {
            val ctx = strand(null)
            worker("w-came-on").run {
                op(parse) {
                    ctx.mount { assertEquals(NO_OP, Profiler.slot().getOpaque(), "the fine op shown under another context") }
                    assertEquals(parse.id, Profiler.slot().getOpaque(), "the fine op not shown again")
                }
            }
        }
        assertFails(failure, "`ctx:came-on` was still open when the strand made by `strand()` came onto its thread", "make `ctx:came-on` coarse")
    }

    @Test
    fun `a fine op open when a coroutine suspends fails, and is closed on its thread`() {
        val parse = Profiler.registerFine("ctx:suspended")
        val failure = session {
            val ctx = Strand(COROUTINE, null).also { it.name = StrandName { "coroutine#7 launched outside any op" } }
            worker("w-suspends").run {
                val slot = Profiler.slot()
                slot.mount(ctx, byResume = true)
                // What `op(parse) { delay(1) }` leaves at the suspension.
                slot.setOpaque(parse.id)
                slot.takeOff(ctx, byResume = true, suspending = true)
                assertEquals(NO_OP, slot.getOpaque(), "the fine op left shown on the thread")
            }
        }
        assertFails(failure, "`ctx:suspended` was still open when coroutine#7 launched outside any op suspended", "a fine op cannot span a suspension")
    }

    @Test
    fun `a fine label entered after a mount and open at its close fails`() {
        val parse = Profiler.registerFine("ctx:mount-fine")
        val failure = session {
            val ctx = strand(null)
            worker("w-mount-fine").run {
                val m = ctx.resume()
                Profiler.enterFine(parse)
                m.close()
                assertEquals(0, Profiler.depth(), "the fine label left entered")
            }
        }
        assertFails(failure, "`ctx:mount-fine` was still open at `close()` of `resume()`")
    }

    @Test
    fun `an unnamed virtual thread is named by its id`() {
        val a = Profiler.registerCoarse("ctx:vt-a")
        val b = Profiler.registerCoarse("ctx:vt-b")
        var id = 0L
        val failure = session {
            Thread.ofVirtual().start {
                id = Thread.currentThread().threadId()
                Profiler.enter(a)
                Profiler.enter(b)
                Profiler.exit(a)
                Profiler.slot().unwindTo(null)
            }.join()
        }
        assertFails(failure, "`ctx:vt-a` closed while `ctx:vt-b` was still open")
        assertTrue(describeThread(Thread.ofVirtual().unstarted { }).startsWith("virtual thread #"))
        assertEquals("virtual thread `vt`", describeThread(Thread.ofVirtual().name("vt").unstarted { }))
        assertEquals("thread `main-like`", describeThread(Thread.ofPlatform().name("main-like").unstarted { }))
        assertTrue(id > 0)
    }

    @Test
    fun `a mount takes over a strand made by strand() from another thread`() {
        val failure = session {
            val ctx = strand(null)
            val m = worker("w-in-use-a").run { ctx.resume() }
            worker("w-in-use-b").run { ctx.mount { assertSame(Profiler.slot(), ctx.on, "the mount did not take it over") } }
            workers[0].run { m.close() }
        }
        assertNull(failure)
    }

    @Test
    fun `a mount taken over before its first thread takes it off passes - a coroutine resumed early`() {
        val fetch = Profiler.registerCoarse("ctx:early-fetch")
        val a = worker("w-early-a")
        val b = worker("w-early-b")
        val failure = session {
            val ctx = strand(null)
            // Suspended inside `fetch` on the first thread, resumed on the second before the first let go.
            val (m, opened) = a.run { ctx.resume() to Profiler.slot().let { it to it.openCoarse(fetch.id) } }
            val (aSlot, e) = opened
            b.run {
                ctx.resume()
                assertSame(e, Profiler.currentExecution(), "the second thread did not get the label open")
                a.run {
                    m.close()
                    assertSame(Profiler.slot().own, Profiler.slot().context, "the first thread was not put back")
                }
                assertSame(e, Profiler.currentExecution(), "the first thread's late take-off changed the second")
                aSlot.closeOp(e)
                m.close()
            }
            assertNull(ctx.on)
            assertNull(ctx.innermost)
        }
        assertNull(failure)
    }

    @Test
    fun `a first thread taking a mount off after the second leaves the context as the second left it`() {
        val fetch = Profiler.registerCoarse("ctx:late-fetch")
        val parse = Profiler.registerCoarse("ctx:late-parse")
        val a = worker("w-late-a")
        val b = worker("w-late-b")
        val failure = session {
            val ctx = strand(null)
            val (m, opened) = a.run { ctx.resume() to Profiler.slot().let { it to it.openCoarse(fetch.id) } }
            val (aSlot, e) = opened
            // The second thread closes `fetch`, suspends inside `parse`, and lets go: all before the first.
            val (bSlot, p) = b.run {
                ctx.resume()
                aSlot.closeOp(e)
                val p = Profiler.slot().let { it to it.openCoarse(parse.id) }
                m.close()
                p
            }
            a.run { m.close() }
            assertSame(p, ctx.innermost, "the first thread's late take-off wrote its stale innermost")
            worker("w-late-c").run {
                ctx.resume()
                bSlot.closeOp(p)
                m.close()
            }
        }
        assertNull(failure)
    }

    @Test
    fun `a mount does not take over a context a using block has on another thread`() {
        val failure = session {
            val ctx = strand(null)
            val slot = worker("w-using-held").run { Profiler.slot().also { it.mount(ctx) } }
            worker("w-using-taker").run { ctx.resume().close() }
            workers[0].run { slot.unmount(ctx) }
        }
        assertFails(failure, "was put on thread `w-using-taker` while still on thread `w-using-held`")
    }

    @Test
    fun `using nested on one thread is one mount`() {
        val failure = session {
            val ctx = strand(null)
            worker("w-nested").run {
                ctx.mount { ctx.mount { } }
                assertSame(Profiler.slot().own, Profiler.slot().context)
            }
        }
        assertNull(failure)
    }

    @Test
    fun `a mount that ends on another thread fails and writes no other thread's slot`() {
        val failure = session {
            val ctx = strand(null)
            val slot = worker("w-using-moved-a").run { Profiler.slot().also { it.mount(ctx) } }
            worker("w-using-moved-b").run { slot.unmount(ctx) }
            assertSame(ctx, workers[0].run { Profiler.slot().context }, "the first thread's slot was written")
            workers[0].run { slot.unmount(ctx) }
        }
        assertFails(failure, "`mount { }` began in thread `w-using-moved-a` and ended in thread `w-using-moved-b`")
    }

    @Test
    fun `a mount() left on inside a mount block fails at its end, and is taken off`() {
        val failure = session {
            val ctx = strand(null)
            worker("w-left-on").run {
                strand(null).mount { ctx.mount() }
                assertSame(Profiler.slot().own, Profiler.slot().context, "the thread was left with a context on it")
            }
        }
        assertFails(failure, "`mount { }` ended while the strand made by `strand()` was still on its thread", "use `mount { }`")
    }

    @Test
    fun `an op that ends with a mount() left on fails`() {
        val a = Profiler.registerCoarse("ctx:op-left-on")
        val failure = session {
            val ctx = strand(null)
            worker("w-op-left-on").run {
                val m = op(a) { ctx.mount() }
                m.close()
            }
        }
        assertFails(failure, "`ctx:op-left-on` opened in thread `w-op-left-on` and closed in the strand made by `strand()`")
    }

    // ---------------------------------------------------------------- expectBalanced and virtual threads

    @Test
    fun `expectBalanced in a task checks only what the task opened`() {
        val search = Profiler.registerCoarse("ctx:eb-search")
        val shard = Profiler.registerCoarse("ctx:eb-shard")
        val failure = session {
            op(search) {
                val parent = Profiler.currentExecution()
                worker("w-eb").run {
                    strand(parent).mount {
                        assertTrue(Profiler.expectBalanced(), "the borrowed execution read as a leak")
                        Profiler.enter(shard)
                        assertFalse(Profiler.expectBalanced())
                        assertSame(parent, Profiler.currentExecution(), "the reset went past what the task opened")
                    }
                }
            }
        }
        assertFails(failure, "`ctx:eb-shard` was still open at `expectBalanced()` on thread `w-eb`")
    }

    @Test
    fun `15 virtual threads follow the rule as any thread does`() {
        val search = Profiler.registerCoarse("ctx:15search")
        val shard = Profiler.registerCoarse("ctx:15shard")
        val pool = Executors.newVirtualThreadPerTaskExecutor()
        val failure = session {
            op(search) {
                val parent = Profiler.currentExecution()
                (1..8).map { pool.submit(Callable { strand(parent).mount { op(shard) { Thread.sleep(1) } } }) }.forEach { it.get() }
            }
        }
        pool.shutdown()
        assertNull(failure)
    }
}
