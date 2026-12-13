package com.ticksnick

import com.ticksnick.core.*
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * A strand on a thread and off it: `mount` puts it on and `unmount` puts back what was there; a strand's
 * `open` and `close` leave the thread in its own work.
 *
 * These check the mechanism rather than the measurement: that the right execution is what the thread
 * is inside, and that it is put back afterwards.
 */
class MountTest {

    /** What the calling thread is inside, read the way the sampler reads it. */
    private fun current(): Execution? = Profiler.slot().executionOpaque()

    /** Runs [body] on a thread of its own, giving its slot back, and hands back what it returned. */
    private fun <T> onAnotherThread(body: () -> T): T {
        var result: Result<T>? = null
        thread {
            try {
                result = runCatching(body)
            } finally {
                Profiler.release()
            }
        }.join()
        return result!!.getOrThrow()
    }

    @Test
    fun `the current execution of a thread inside nothing is null`() {
        assertNull(Profiler.currentExecution(), "a thread inside no execution captured something")
    }

    @Test
    fun `mount puts the strand on and unmount puts back what was there`() {
        val outer = Profiler.registerCoarse("mount-outer")
        val other = Profiler.registerCoarse("mount-other")
        op(outer) {
            val a = assertNotNull(current())
            val parent = Execution(other.id, null, System.nanoTime())
            strand(parent).mount {
                assertSame(parent, current(), "the strand was not put on")
            }
            // Put back to what this thread was inside, not cleared: clearing would bill the rest of
            // the outer execution to nothing at all.
            assertSame(a, current(), "unmount did not put back the thread's own work")
        }
        assertNull(current())
    }

    @Test
    fun `a mount block puts back even when the body throws`() {
        val t = Profiler.registerCoarse("mount-throwing")
        op(t) {
            val a = assertNotNull(current())
            runCatching { strand(null).mount<Unit> { throw IllegalStateException("boom") } }
            assertSame(a, current(), "the finally did not put the thread's strand back")
        }
    }

    @Test
    fun `a strand made under nothing runs under no execution`() {
        val t = Profiler.registerCoarse("mount-under-nothing")
        op(t) {
            assertNotNull(current())
            strand(null).mount {
                assertNull(current(), "a strand under nothing showed an execution")
            }
            assertNotNull(current())
        }
    }

    /** The whole point of a strand, in a few lines: made on one thread, worked in on another. */
    @Test
    fun `a strand made inside an op carries it to another thread`() {
        val t = Profiler.registerCoarse("mount-carry")
        val seen = op(t) {
            val s = strand()
            onAnotherThread { s.mount { current() } }
        }
        assertEquals(t.id, assertNotNull(seen, "the execution did not cross").type)
    }

    @Test
    fun `a strand's open leaves the thread in its own work`() {
        val outer = Profiler.registerCoarse("mount-enter-outer")
        val query = Profiler.registerCoarse("mount-enter-query")
        op(outer) {
            val a = current()
            val s = strand()
            s.open(query)
            assertSame(a, current(), "s.open left the strand on the thread")
            val opened = assertNotNull(Strand.INNERMOST.getOpaque(s) as Execution?)
            assertEquals(query.id, opened.type)
            onAnotherThread { s.close(query) }
            assertTrue(opened.isClosed(), "s.close on another thread did not close it")
            assertSame(a, current())
        }
    }

    @Test
    fun `a strand's open inside a fine op fails the run, as mount does`() {
        val fine = Profiler.registerFine("mount-enter-fine")
        val query = Profiler.registerCoarse("mount-enter-in-fine")
        Profiler.start()
        val s = strand(null)
        op(fine) { s.open(query) }
        s.close(query)
        val failure = Profiler.stop().failure
        assertTrue(failure?.contains("came onto its thread") == true, "an open inside a fine op passed: $failure")
    }

    @Test
    fun `mount refuses a thread's own work, which is not a strand`() {
        Profiler.start()
        val own = Profiler.slot().own
        onAnotherThread { own.mount { } }
        val failure = Profiler.stop().failure
        assertTrue(failure?.contains("was put on") == true, "another thread mounted a thread's own work: $failure")
    }

    // --- an execution that outlives its span ------------------------------------------

    @Test
    fun `an execution is not closed while its owner is inside it`() {
        val t = Profiler.registerCoarse("mount-open")
        op(t) {
            val e = assertNotNull(current())
            assertTrue(!e.isClosed(), "the execution reported itself finished while it was running")
        }
    }

    @Test
    fun `an execution is closed once its owner leaves it`() {
        // What the sampler reads to tell "a thread is working on this request" from "a thread is
        // working on a request that ended". Nothing else can tell those apart: the owner's slot is
        // clean either way, so the balance check sees nothing wrong.
        val t = Profiler.registerCoarse("mount-closed")
        var captured: Execution? = null
        op(t) { captured = current() }
        assertTrue(assertNotNull(captured).isClosed(), "a finished execution did not mark itself closed")
    }

    @Test
    fun `an execution is closed by the non-lexical form too`() {
        val t = Profiler.registerCoarse("mount-closed-nonlexical")
        Profiler.enter(t)
        val e = assertNotNull(current())
        Profiler.exit(t)
        assertTrue(e.isClosed(), "exitCoarse did not mark the execution closed")
    }

    @Test
    fun `a strand working after the op it was made under ended sees it closed`() {
        // The whole failure mode in one test: the strand is made inside the request, the request
        // ends, and only then does the strand work. It still names the right operation, which is
        // why this is the dangerous direction: everything looks plausible. The flag says otherwise.
        val t = Profiler.registerCoarse("mount-outlives")
        val s = op(t) { strand() }
        val seen = assertNotNull(onAnotherThread { s.mount { current() } }, "the execution did not cross")
        assertEquals(t.id, seen.type)
        assertTrue(seen.isClosed(), "work outliving its span did not look stale")
    }
}
