package com.ticksnick

import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Runs [JavaCaller]. That file compiling is most of the test; the counts check that each Java form
 * entered the operation it named, and that `times` reached the counter.
 */
class JavaCallerTest {

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
            // Not sampling, which is the normal case.
        }
    }

    @Test
    fun `every Java form counts what it entered`() {
        val profile = JavaCaller.run(3)
        fun calls(name: String) = profile.operations.single { it.name == name }.calls
        fun count(name: String) = profile.coarse.single { it.name == name }.count

        assertEquals(6, calls("java:rule"))
        assertEquals(45, calls("java:lookup"))
        assertEquals(3, calls("java:slot[0]"))
        assertEquals(3, calls("java:step[CHECK]"))
        assertEquals(3, count("java:plan"))
        assertEquals(3, count("java:level[1]"))
        assertEquals(3, count("java:phase[CHECK]"))
        assertEquals(0, profile.imbalances)
        assertEquals("3", profile.tags["plans"])
    }

    @Test
    fun `a Java block names its execution by a key`() {
        val profile = JavaCaller.keyed()
        assertNull(profile.failure, profile.failure)
        val plan = profile.coarseTree.single { it.name == "java:plan" }
        assertEquals(3, plan.count)
        assertEquals(setOf("request-0", "request-1", "request-2"), plan.slowest.map { it.key }.toSet())
        assertTrue(profile.coarseTree.single { it.name == "java:level[0]" }.slowest.isEmpty(), "a null key was kept")
    }

    @Test
    fun `allocations can be asked for from Java`() {
        JavaCaller.allocating(1)
        val profile = JavaCaller.allocating(5)
        val plan = profile.coarseTree.single { it.name == "java:plan" }
        val mb = (1 shl 20).toDouble()
        assertTrue(profile.allocatedPerExecution(plan) in 3 * mb..3 * mb + 4096, "${profile.allocatedPerExecution(plan)}")
    }

    @Test
    fun `Java hands work to other threads by hand`() {
        val profile = JavaCaller.handOff()
        assertNull(profile.failure, profile.failure)
        val level = profile.coarseTree.single { it.name == "java:plan" }.children.single { it.name == "java:level[0]" }
        assertEquals(1, level.count, "the task's op was not placed under the plan")
        assertEquals(1, profile.coarse.single { it.name == "java:phase[PARSE]" }.count, "the request entered and exited across threads was not recorded")
        assertEquals(1, profile.coarse.single { it.name == "java:phase[CHECK]" }.count, "the call timed by opAsync was not recorded")
    }

    @Test
    fun `Java mounts, opens and closes by hand, and names an end by a key`() {
        val run = JavaCaller.primitives()
        assertNull(run.failure, run.failure)
        fun root(name: String) = run.coarseTree.single { it.name == name }
        assertEquals(listOf("by exit"), root("java:level[0]").slowest.map { it.key })
        assertEquals(listOf("by close"), root("java:level[1]").slowest.map { it.key })
        assertEquals(1, root("java:plan").count, "the op of a thread that released its place was lost")
    }

    @Test
    fun `Java gives a report and a diff their arguments`() {
        val text = JavaCaller.reportWithArguments(JavaCaller.run(1), Files.createTempDirectory("java-caller"))
        val heads = text.lines().filter { it.startsWith("Op ") }
        assertEquals(4, heads.size, text)
        assertTrue("p50" in heads[0] && "p50" in heads[2], text)
    }

    @Test
    fun `Java saves, loads and diffs a folder`() {
        val folder = Files.createTempDirectory("java-caller")
        val report = JavaCaller.report(JavaCaller.run(1), folder)
        assertTrue("java:rule" in report)
    }
}
