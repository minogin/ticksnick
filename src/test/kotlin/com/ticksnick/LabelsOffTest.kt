package com.ticksnick

import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * **With `-Dticksnick=off` every call does nothing but run the body it is given.** The property is read as the program starts, so these
 * run in a JVM of their own that has it (the task `labelsOffTest`), and one test checks that they do.
 */
class LabelsOffTest {
    private val fine = Profiler.registerFine("off:fine")
    private val coarse = Profiler.registerCoarse("off:coarse")

    /** No thread was registered, by any test here: what a label's first step is when it does anything. */
    private fun assertUntouched() = assertEquals(0, Profiler.slotCeiling(), "a thread was registered")

    @Test
    fun `the property reached this JVM`() = assertTrue(Labels.OFF)

    @Test
    fun `a block runs its body once, gives its result and lets its throw through`() {
        var runs = 0
        assertEquals(1, op(coarse) { ++runs })
        assertEquals(2, op(fine) { ++runs })
        assertEquals(3, op(fine, times = 5) { ++runs })
        assertEquals(4, op(coarse, key = { error("a key is asked for only when it is kept") }) { ++runs })
        assertFailsWith<IllegalArgumentException> { op(coarse) { op(fine) { throw IllegalArgumentException() } } }
        fun early(): Int { op(coarse) { return 7 } }
        assertEquals(7, early())
        assertUntouched()
    }

    @Test
    fun `a strand does nothing, mounted or opened, and its async call is the call itself`() {
        val s = strand()
        assertEquals(5, s.mount { op(coarse) { 5 } })
        s.mount().close()
        s.open(coarse)
        s.close(coarse)
        val reply = CompletableFuture<String>()
        assertTrue(s.opAsync(coarse) { reply } === reply)
        assertNull(currentStrand())
        assertNull(currentExecution())
        assertUntouched()
    }

    /** Each of these fails a run with the labels on. */
    @Test
    fun `calls that do not match are not noticed`() {
        exit(coarse)
        exitFine(fine)
        enter(coarse)
        enterFine(fine, 3)
        assertTrue(Profiler.expectBalanced())
        Profiler.release()
        assertUntouched()
    }

    @Test
    fun `every Java form runs, and a session measures and writes nothing`() {
        val before = Thread.getAllStackTraces().keys.map { it.name }.toSet()
        Profiler.start(allocations = true)
        Profiler.start()
        Profiler.tag("a", 1)
        assertEquals(emptySet(), Thread.getAllStackTraces().keys.map { it.name }.filter { "ticksnick" in it.lowercase() }.toSet() - before)
        assertEquals(0, JavaCaller.run(3).operations.size)
        val folder = Files.createTempDirectory("labels-off").resolve("profile")
        assertEquals(folder, Profiler.stop().save(folder))
        assertFalse(Files.exists(folder))
        assertUntouched()
    }
}
