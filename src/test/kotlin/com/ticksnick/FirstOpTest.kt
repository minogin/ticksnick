package com.ticksnick

import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The first op of a program, on a virtual thread, in a JVM of its own: TickSnick's classes are loaded there, and the JDK starts a
 * platform thread meanwhile. On Java 21 what runs at a thread's start once loaded a class inside its own loading, and the op threw
 * in the program's thread.
 */
class FirstOpTest {

    private val request = Profiler.registerCoarse("first-request")

    @Test
    fun `the first op of a program may run on a virtual thread`() {
        needsVirtualThreads()
        var thrown: Throwable? = null
        var ran = false
        Thread.ofVirtual().uncaughtExceptionHandler { _, e -> thrown = e }.start { op(request) { ran = true } }.join()
        assertEquals(null, thrown)
        assertEquals(true, ran)
    }
}
