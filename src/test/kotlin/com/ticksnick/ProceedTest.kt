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
 * A strand on a thread and off it: `proceed` puts it on and puts back what was there; a strand's own
 * `enter` and `exit` leave the thread in its own strand.
 *
 * These check the mechanism rather than the measurement: that the right execution is what the thread
 * is inside, and that it is put back afterwards.
 */
class ProceedTest {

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
    fun `proceed puts the strand on and puts back what was there`() {
        val outer = Profiler.registerCoarse("proceed-outer")
        val other = Profiler.registerCoarse("proceed-other")
        op(outer) {
            val a = assertNotNull(current())
            val parent = Execution(other.id, null, System.nanoTime())
            strand(parent).proceed {
                assertSame(parent, current(), "the strand was not put on")
            }
            // Put back to what this thread was inside, not cleared: clearing would bill the rest of
            // the outer execution to nothing at all.
            assertSame(a, current(), "proceed did not put back the thread's own strand")
        }
        assertNull(current())
    }

    @Test
    fun `proceed puts back even when the body throws`() {
        val t = Profiler.registerCoarse("proceed-throwing")
        op(t) {
            val a = assertNotNull(current())
            runCatching { strand(null).proceed<Unit> { throw IllegalStateException("boom") } }
            assertSame(a, current(), "the finally did not put the thread's strand back")
        }
    }

    @Test
    fun `a strand made under nothing runs under no execution`() {
        val t = Profiler.registerCoarse("proceed-under-nothing")
        op(t) {
            assertNotNull(current())
            strand(null).proceed {
                assertNull(current(), "a strand under nothing showed an execution")
            }
            assertNotNull(current())
        }
    }

    /** The whole point of a strand, in a few lines: made on one thread, worked in on another. */
    @Test
    fun `a strand made inside an op carries it to another thread`() {
        val t = Profiler.registerCoarse("proceed-carry")
        val seen = op(t) {
            val s = strand()
            onAnotherThread { s.proceed { current() } }
        }
        assertEquals(t.id, assertNotNull(seen, "the execution did not cross").type)
    }

    @Test
    fun `a strand's enter leaves the thread in its own strand`() {
        val outer = Profiler.registerCoarse("proceed-enter-outer")
        val query = Profiler.registerCoarse("proceed-enter-query")
        op(outer) {
            val a = current()
            val s = strand()
            s.enter(query)
            assertSame(a, current(), "s.enter put the strand on the thread")
            val opened = assertNotNull(Strand.INNERMOST.getOpaque(s) as Execution?)
            assertEquals(query.id, opened.type)
            onAnotherThread { s.exit(query) }
            assertTrue(opened.isClosed(), "s.exit on another thread did not close it")
            assertSame(a, current())
        }
    }

    @Test
    fun `a strand's enter inside a fine op passes`() {
        val fine = Profiler.registerFine("proceed-enter-fine")
        val query = Profiler.registerCoarse("proceed-enter-in-fine")
        Profiler.start()
        val s = strand(null)
        op(fine) { s.enter(query) }
        s.exit(query)
        val text = Profile("p", listOf(java.nio.file.Path.of("0.tsr")), listOf(Profiler.stop())).render()
        assertTrue("FAILED" !in text, text)
    }

    // --- an execution that outlives its span ------------------------------------------

    @Test
    fun `an execution is not closed while its owner is inside it`() {
        val t = Profiler.registerCoarse("proceed-open")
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
        val t = Profiler.registerCoarse("proceed-closed")
        var captured: Execution? = null
        op(t) { captured = current() }
        assertTrue(assertNotNull(captured).isClosed(), "a finished execution did not mark itself closed")
    }

    @Test
    fun `an execution is closed by the non-lexical form too`() {
        val t = Profiler.registerCoarse("proceed-closed-nonlexical")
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
        val t = Profiler.registerCoarse("proceed-outlives")
        val s = op(t) { strand() }
        val seen = assertNotNull(onAnotherThread { s.proceed { current() } }, "the execution did not cross")
        assertEquals(t.id, seen.type)
        assertTrue(seen.isClosed(), "work outliving its span did not look stale")
    }
}
