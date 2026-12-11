package com.ticksnick

import com.ticksnick.core.*
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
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
     * thread - and the own table, which lists an op only once a sample lands in it, are left out: sampling
     * differs run to run.
     */
    private fun recorded(program: () -> Unit): String {
        Profiler.start()
        program()
        val run = Profiler.stop()
        val p = Profile("p", listOf(Path.of("0.tsr")), listOf(run))
        val sampledOnly = setOf("unlabelled", "off thread")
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
    fun `op of a coarse op is enter and exit on the current strand around the body`() = same(
        { op(batch) { repeat(3) { op(work) { body() } } } },
        {
            op(batch) {
                repeat(3) {
                    val s = currentStrand()
                    s.enter(work)
                    try {
                        body()
                    } finally {
                        s.exit(work)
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
                    val s = currentStrand()
                    s.enter(work)
                    try {
                        body(); error("boom")
                    } finally {
                        s.exit(work)
                    }
                }
            }
        },
    )

    @Test
    fun `a bare coarse enter and exit are the current strand's`() = same(
        { op(batch) { enter(work); body(); exit(work) } },
        { op(batch) { currentStrand().enter(work); body(); currentStrand().exit(work) } },
    )

    @Test
    fun `a bare coarse enter and exit inside a proceed are the strand's that proceed put on`() {
        same(
            { op(batch) { val s = strand(); onAnotherThread { s.proceed { enter(work); body(); exit(work) } } } },
            {
                op(batch) {
                    val s = strand()
                    onAnotherThread { s.proceed { currentStrand().enter(work); body(); currentStrand().exit(work) } }
                }
            },
        )
    }

    @Test
    fun `op of a fine op is the fine enter and exit around the body`() = same(
        { op(batch) { repeat(5) { op(step) { } } } },
        {
            op(batch) {
                repeat(5) {
                    enter(step)
                    try {
                    } finally {
                        exit(step)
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
                enter(step, 7)
                try {
                } finally {
                    exit(step)
                }
            }
        },
    )

    @Test
    fun `strand() is a strand made under the current execution`() = same(
        { op(batch) { val s = strand(); onAnotherThread { s.proceed { op(work) { body() } } } } },
        { op(batch) { val s = strand(currentExecution()); onAnotherThread { s.proceed { op(work) { body() } } } } },
    )

    @Test
    fun `a strand's proceed block is proceed and close around the body`() = same(
        { op(batch) { val s = strand(); onAnotherThread { s.proceed { op(work) { body() } } } } },
        {
            op(batch) {
                val s = strand()
                onAnotherThread {
                    val p = s.proceed()
                    try {
                        op(work) { body() }
                    } finally {
                        p.close()
                    }
                }
            }
        },
    )

    @Test
    fun `a strand's op of a coarse op is its enter, its proceed around the body, and its exit`() = same(
        { op(batch) { val s = strand(); onAnotherThread { repeat(2) { s.op(work) { body() } } } } },
        {
            op(batch) {
                val s = strand()
                onAnotherThread {
                    repeat(2) {
                        s.enter(work)
                        try {
                            s.proceed { body() }
                        } finally {
                            s.exit(work)
                        }
                    }
                }
            }
        },
    )

    @Test
    fun `a strand's op of a coarse op on the thread the strand is on is the same`() = same(
        { op(batch) { val s = strand(); s.proceed { s.op(work) { body() } } } },
        {
            op(batch) {
                val s = strand()
                s.proceed {
                    s.enter(work)
                    try {
                        s.proceed { body() }
                    } finally {
                        s.exit(work)
                    }
                }
            }
        },
    )

    @Test
    fun `a strand's op of a fine op is its proceed around the fine op`() = same(
        { op(batch) { val s = strand(); onAnotherThread { s.op(step) { } } } },
        { op(batch) { val s = strand(); onAnotherThread { s.proceed { op(step) { } } } } },
    )

    @Test
    fun `Java's coarse block is enterCoarse and exitCoarse around the body`() = same(
        { op(batch) { Profiler.coarse(work).use { body() } } },
        {
            op(batch) {
                currentStrand().enter(work)
                try {
                    body()
                } finally {
                    currentStrand().exit(work)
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
                    enter(step)
                    try {
                    } finally {
                        exit(step)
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
                    val s = currentStrand()
                    s.enter(work)
                    try {
                        body()
                    } finally {
                        s.exit(work, k)
                    }
                }
            }
        },
    )

    @Test
    fun `a keyed op block with a null key keeps none`() = same(
        { op(batch) { op(work, key = { null }) { body() } } },
        { op(batch) { val s = currentStrand(); s.enter(work); try { body() } finally { s.exit(work, null) } } },
    )

    @Test
    fun `a strand's exit without a key is its exit with a null key`() = same(
        { op(batch) { val s = strand(); s.enter(work); onAnotherThread { s.exit(work) } } },
        { op(batch) { val s = strand(); s.enter(work); onAnotherThread { s.exit(work, null) } } },
    )

    @Test
    fun `a bare coarse exit with a key is the current strand's`() = same(
        { op(batch) { enter(work); body(); exit(work, "k") } },
        { op(batch) { currentStrand().enter(work); body(); currentStrand().exit(work, "k") } },
    )

    @Test
    fun `a strand's exit with a key from another thread keeps the key`() {
        val keys = recorded { op(batch) { val s = strand(); s.enter(work); onAnotherThread { s.exit(work, "request-7") } } }
        assertTrue("keys [request-7]" in keys, "the key was not kept:\n$keys")
    }

    @Test
    fun `a thread's own strand fails the run when marked from another thread`() {
        Profiler.start()
        val own = currentStrand()
        onAnotherThread { own.enter(work) }
        val run = Profiler.stop()
        assertEquals(
            true, run.failure?.contains("was put on"),
            "marking a thread's own strand from another thread passed: ${run.failure}"
        )
    }

    @Test
    fun `currentStrand on a thread with nothing put on it is the thread's own, and marks like a bare op`() {
        Profiler.start()
        op(batch) { currentStrand().enter(work); currentStrand().exit(work) }
        val run = Profiler.stop()
        assertNull(run.failure)
    }
}
