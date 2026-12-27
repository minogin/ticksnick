package com.ticksnick

import java.util.concurrent.atomic.AtomicReference
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** How a mistake's thread is made: what it opens goes to its own work, or to a strand mounted on it. */
private enum class On(val virtual: Boolean, val mounted: Boolean) {
    THREAD(false, false), STRAND(false, true), VIRTUAL(true, false), VIRTUAL_STRAND(true, true)
}

/**
 * **A mistake gets the same verdict on every kind of thread**: a run that fails says the same, one that does not fail does so nowhere;
 * the mistake never throws into the program; and the session after it is clean.
 */
class MistakesTest {

    private val a = Profiler.registerCoarse("mistake-a")
    private val b = Profiler.registerCoarse("mistake-b")
    private val f = Profiler.registerFine("mistake-f")
    private val g = Profiler.registerFine("mistake-g")

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
        }
    }

    private fun session(on: On, body: () -> Unit): Run {
        val thrown = AtomicReference<Throwable?>()
        Profiler.start()
        op(b) {
            val strand = if (on.mounted) strand() else null
            val task = Runnable {
                try {
                    if (strand == null) body() else strand.mount { body() }
                } catch (e: Throwable) {
                    thrown.set(e)
                }
            }
            (if (on.virtual) Thread.ofVirtual().name("line").start(task) else Thread(task, "line").also { it.start() }).join()
        }
        val run = Profiler.stop()
        assertNull(thrown.get(), "$on: the mistake threw into the program")
        return run
    }

    /** The verdict as it reads whatever the thread: what names the thread or its strand is left out. */
    private fun verdict(run: Run): String? = run.failure
        ?.replace("virtual thread", "thread")
        ?.replace(Regex("thread [`'][^`']*[`']"), "the line")
        ?.replace("the strand made by `strand()`", "the line")

    private fun check(expected: String?, on: List<On> = On.values().toList(), body: () -> Unit) {
        val ways = on.filter { !it.virtual || Runtime.version().feature() >= 21 }
        val verdicts = ways.associateWith { verdict(session(it, body)) }
        for ((on, v) in verdicts) {
            assertEquals(verdicts.values.first(), v, "$on")
            if (expected == null) assertNull(v, "$on") else assertTrue(expected in assertNotNull(v, "$on failed nothing"), "$on: $v")
        }
        for (on in ways) {
            val after = session(on) { op(a) { op(f) { } } }
            assertNull(after.failure, "$on, the session after")
            assertEquals(1L, after.coarse.first { it.name == "mistake-a" }.count, "$on, the session after")
        }
    }

    @Test
    fun `nothing wrong`() = check(null) { enter(a); enterFine(f); exitFine(f); exit(a) }

    @Test
    fun `a coarse op never exited, checked`() = check("mistake-a") { enter(a); Profiler.expectBalanced() }

    @Test
    fun `a fine op never exited, checked`() = check("mistake-f") { enterFine(f); Profiler.expectBalanced() }

    @Test
    fun `coarse ops crossed`() = check("mistake-a") { enter(a); enter(b); exit(a); exit(b) }

    @Test
    fun `fine ops crossed`() = check("mistake-f") { enterFine(f); enterFine(g); exitFine(f); exitFine(g) }

    @Test
    fun `an exit of nothing`() = check(null) { exit(a); exitFine(f) }

    @Test
    fun `an enter left open inside a block`() = check("mistake-b") { op(a) { enter(b) } }

    @Test
    fun `an exit inside the block of its own op`() = check("mistake-a") { op(a) { exit(a) } }

    @Test
    fun `a fine op left open under a strand`() = check("mistake-f") { val s = strand(); s.mount(); enterFine(f); s.unmount(); exitFine(f) }

    @Test
    fun `a strand mounted inside a fine op`() = check("mistake-f") { op(f) { strand().mount { } } }

    /** The op it was started in is another's to close. A platform thread with no strand was started in none. */
    @Test
    fun `an exit of the op it was started in`() = check("mistake-b", On.values().toList() - On.THREAD) { exit(b) }
}
