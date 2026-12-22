package com.ticksnick

import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * **Each derivable form against the spelling in primitives it is defined as.** A form in `com.ticksnick` may be written
 * for speed, but it must record what its spelling records: the same ops under the same parents, as many
 * executions and calls, and the same failure. Each test runs a small program twice, once with the form and once
 * with its spelling from the KDoc, and compares the two runs' tables, counts only: times differ run to run.
 */
class DerivableTest {

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
            // Not sampling: the test stopped it itself.
        }
        Profiler.reclaimDeadSlots()
    }

    private val batch = Profiler.registerCoarse("derivable-batch")
    private val work = Profiler.registerCoarse("derivable-work")
    private val inner = Profiler.registerCoarse("derivable-inner")
    private val step = Profiler.registerFine("derivable-step")

    /** A body with an op of its own inside, so that where the form puts its body shows. */
    private fun body() {
        op(inner) { op(step) { } }
    }

    /**
     * What a run records, as counts: each op's row in the wall table, fine ops included, with its executions,
     * whether it is a fork and the keys it kept, down the tree, then the failure. Rows that only sampling fills - unlabelled, off
     * thread, paused - and the own table, which lists an op only once a sample lands in it, are left out: sampling
     * differs run to run.
     */
    private fun recorded(program: () -> Unit): String {
        Profiler.start()
        program()
        val run = Profiler.stop()
        val p = Profile("p", listOf(Path.of("0.tsr")), listOf(run))
        val sampledOnly = setOf("unlabelled", "off thread", "paused")
        val out = StringBuilder()
        fun walk(r: Row, depth: Int) {
            if (r.name in sampledOnly) return
            out.append("  ".repeat(depth)).append(if (r.forked) "> " else "").append(r.name).append(' ')
                .append(r.figures[EXECUTIONS]?.mean)
            // The keys kept, as a set: which execution is slowest depends on the run.
            if (r.slowest.isNotEmpty()) out.append(" keys ").append(r.slowest.map { it.key }.sorted())
            out.append('\n')
            r.children.forEach { walk(it, depth + 1) }
        }
        p.wallTable.rows.forEach { walk(it, 0) }
        out.append("failure ").append(run.failure)
        return out.toString()
    }

    private fun same(form: () -> Unit, spelling: () -> Unit) {
        // Each once before the session, so that what a first call sets up is not in either run.
        form()
        spelling()
        val a = recorded(form)
        val b = recorded(spelling)
        assertTrue("derivable-batch 1.0" in a, "the run recorded nothing to compare:\n$a")
        assertEquals(b, a, "the form recorded something other than its spelling")
        if (System.getenv("DERIVABLE_PRINT") != null) println(a)
    }

    /** Runs [body] on a thread of its own, giving its slot back. */
    private fun onAnotherThread(body: () -> Unit) {
        thread {
            try {
                body()
            } finally {
                Profiler.release()
            }
        }.join()
    }

    @Test
    fun `op of a coarse op is enter and exit around the body`() = same(
        { op(batch) { repeat(3) { op(work) { body() } } } },
        {
            op(batch) {
                repeat(3) {
                    enter(work)
                    try {
                        body()
                    } finally {
                        exit(work)
                    }
                }
            }
        },
    )

    @Test
    fun `op of a coarse op closes when the body throws, as its spelling does`() = same(
        { op(batch) { runCatching { op(work) { body(); error("boom") } } } },
        {
            op(batch) {
                runCatching {
                    enter(work)
                    try {
                        body(); error("boom")
                    } finally {
                        exit(work)
                    }
                }
            }
        },
    )

    @Test
    fun `op of a fine op is the fine enter and exit around the body`() = same(
        { op(batch) { repeat(5) { op(step) { } } } },
        {
            op(batch) {
                repeat(5) {
                    enterFine(step)
                    try {
                    } finally {
                        exitFine(step)
                    }
                }
            }
        },
    )

    @Test
    fun `op of a fine op with times is the fine enter with times and exit around the body`() = same(
        { op(batch) { op(step, times = 7) { } } },
        {
            op(batch) {
                enterFine(step, 7)
                try {
                } finally {
                    exitFine(step)
                }
            }
        },
    )

    @Test
    fun `strand() is a strand made under the current execution`() = same(
        { op(batch) { val s = strand(); onAnotherThread { s.mount { op(work) { body() } } } } },
        { op(batch) { val s = strand(currentExecution()); onAnotherThread { s.mount { op(work) { body() } } } } },
    )

    @Test
    fun `a strand's mount block is mount and unmount around the body`() = same(
        { op(batch) { val s = strand(); onAnotherThread { s.mount { op(work) { body() } } } } },
        {
            op(batch) {
                val s = strand()
                onAnotherThread {
                    s.mount()
                    try {
                        op(work) { body() }
                    } finally {
                        s.unmount()
                    }
                }
            }
        },
    )

    @Test
    fun `a strand's mount scope closes as unmount does`() = same(
        { op(batch) { val s = strand(); onAnotherThread { s.mount().use { op(work) { body() } } } } },
        {
            op(batch) {
                val s = strand()
                onAnotherThread {
                    s.mount()
                    try {
                        op(work) { body() }
                    } finally {
                        s.unmount()
                    }
                }
            }
        },
    )

    @Test
    fun `a strand's op of a coarse op is the op inside its mount`() = same(
        { op(batch) { val s = strand(); onAnotherThread { repeat(2) { s.op(work) { body() } } } } },
        { op(batch) { val s = strand(); onAnotherThread { repeat(2) { s.mount { op(work) { body() } } } } } },
    )

    @Test
    fun `a strand's op of a coarse op on the thread the strand is on is the same`() = same(
        { op(batch) { val s = strand(); s.mount { s.op(work) { body() } } } },
        { op(batch) { val s = strand(); s.mount { s.mount { op(work) { body() } } } } },
    )

    @Test
    fun `a strand's op of a fine op is the fine op inside its mount`() = same(
        { op(batch) { val s = strand(); onAnotherThread { s.op(step) { } } } },
        { op(batch) { val s = strand(); onAnotherThread { s.mount { op(step) { } } } } },
    )

    @Test
    fun `Java's coarse block is enterCoarse and exitCoarse around the body`() = same(
        { op(batch) { Profiler.coarse(work).use { body() } } },
        {
            op(batch) {
                enter(work)
                try {
                    body()
                } finally {
                    exit(work)
                }
            }
        },
    )

    @Test
    fun `Java's fine block is enterFine and exitFine around the body`() = same(
        { op(batch) { repeat(4) { Profiler.fine(step).use { } } } },
        {
            op(batch) {
                repeat(4) {
                    enterFine(step)
                    try {
                    } finally {
                        exitFine(step)
                    }
                }
            }
        },
    )

    @Test
    fun `a keyed op block is enter, and exit with the key`() = same(
        { op(batch) { for (k in listOf("a", "b", "c")) op(work, key = { k }) { body() } } },
        {
            op(batch) {
                for (k in listOf("a", "b", "c")) {
                    enter(work)
                    try {
                        body()
                    } finally {
                        exit(work, k)
                    }
                }
            }
        },
    )

    @Test
    fun `a keyed op block with a null key keeps none`() = same(
        { op(batch) { op(work, key = { null }) { body() } } },
        { op(batch) { enter(work); try { body() } finally { exit(work, null) } } },
    )

    @Test
    fun `a bare coarse exit without a key is its exit with a null key`() = same(
        { op(batch) { enter(work); body(); exit(work) } },
        { op(batch) { enter(work); body(); exit(work, null) } },
    )

    @Test
    fun `a strand's close without a key is its close with a null key`() = same(
        { op(batch) { val s = strand(); s.open(work); onAnotherThread { s.close(work) } } },
        { op(batch) { val s = strand(); s.open(work); onAnotherThread { s.close(work, null) } } },
    )

    @Test
    fun `a strand's close with a key from another thread keeps the key`() {
        val keys = recorded { op(batch) { val s = strand(); s.open(work); onAnotherThread { s.close(work, "request-7") } } }
        assertTrue("keys [request-7]" in keys, "the key was not kept:\n$keys")
    }

    /** A reply that comes later, on another thread. */
    private fun reply(): CompletableFuture<String> =
        CompletableFuture.supplyAsync({ "reply" }, CompletableFuture.delayedExecutor(5, TimeUnit.MILLISECONDS))

    @Test
    fun `a strand's opAsync is open, and close when the reply comes`() = same(
        { op(batch) { strand().opAsync(work) { reply() }.join() } },
        { op(batch) { val s = strand(); s.open(work); reply().whenComplete { _, _ -> s.close(work) }.join() } },
    )

    @Test
    fun `a strand's opAsync closes and throws on when the call throws, as its spelling does`() = same(
        { op(batch) { runCatching { strand().opAsync<String>(work) { throw IllegalStateException() } } } },
        { op(batch) { val s = strand(); s.open(work); runCatching { try { throw IllegalStateException() } catch (e: Throwable) { s.close(work); throw e } } } },
    )

    @Test
    fun `a strand's opAsync returns a future that completes after the close`() {
        Profiler.start()
        op(batch) {
            val s = strand()
            val held = CompletableFuture<String>()
            val f = s.opAsync(work) { held }
            held.complete("reply")
            assertEquals("reply", f.join())
            assertNull(s.innermost?.takeIf { it.type == work.id }, "the op was still open when the future completed")
        }
        assertNull(Profiler.stop().failure)
    }

    @Test
    fun `currentStrand is the strand mounted on this thread, or null`() {
        Profiler.start()
        assertNull(currentStrand(), "a thread's own work was handed out as a strand")
        val s = strand(null)
        val t = strand(null)
        s.mount {
            assertSame(s, currentStrand())
            t.mount { assertSame(t, currentStrand()) }
            assertSame(s, currentStrand())
        }
        assertNull(currentStrand())
        var other: Strand? = s
        onAnotherThread { other = currentStrand() }
        assertNull(other, "another thread's own work was handed out as a strand")
        assertNull(Profiler.stop().failure)
    }
}
