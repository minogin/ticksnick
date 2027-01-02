package com.ticksnick

import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A coarse name other tests register too: the registry holds 64 for the life of the test JVM. */
private const val JOB = "sampler-outer"

/**
 * Fine ops inside fine ops, through a real sampler: the outer op's row is its whole time, with the ops inside it and
 * its own time under it. Every part is a timed spin, so each row is checked against its true share.
 */
class NestedFineTest {

    private val job = Profiler.registerCoarse(JOB)
    private val outer = Profiler.registerFine("nest.outer")
    private val a = Profiler.registerFine("nest.a")
    private val b = Profiler.registerFine("nest.b")
    private val leaf = Profiler.registerFine("nest.leaf")

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
            // Not sampling: the test stopped it itself.
        }
        Profiler.reclaimDeadSlots()
    }

    @Volatile
    private var sink: Long = 0

    private fun spin(ms: Long) {
        val until = System.nanoTime() + ms * 1_000_000
        var s = sink or 1L
        while (System.nanoTime() < until) for (i in 0 until 256) s = s * 31 + i
        sink = s
    }

    private fun near(expected: Double, actual: Double, tolerance: Double, what: String) =
        assertTrue(abs(actual - expected) <= tolerance, "$what: expected $expected +/- $tolerance, was $actual")

    private fun profile(vararg runs: Run) = Profile("p", runs.indices.map { Path.of("$it.tsr") }, runs.toList())

    private fun jobRow(p: Profile): Row = p.wallTable.rows.single { it.name == JOB }
    private fun Row.child(name: String): Row = children.single { it.name == name }
    private fun Row.share(): Double = figures.getValue(PARENT_SHARE).mean
    private fun Row.wall(): Double = figures.getValue(WALL).mean

    /** 10 ms a job: `outer` 6, with `a` 3 and `b` 2 inside it and 1 of its own; `leaf` 2; and 2 in no fine op. */
    private fun phases(jobs: Int): Run {
        Profiler.start()
        repeat(jobs) {
            op(job) {
                op(outer) {
                    op(a) { spin(3) }
                    op(b) { spin(2) }
                    spin(1)
                }
                op(leaf) { spin(2) }
                spin(2)
            }
        }
        return Profiler.stop()
    }

    @Test
    fun `an outer fine op's row is its whole time, and the parts under it add up to it`() {
        val p = profile(phases(60))
        val row = jobRow(p)
        val whole = row.child("nest.outer")
        near(60.0, whole.share(), 8.0, "outer's share of the job")
        near(50.0, whole.child("nest.a").share(), 8.0, "a's share of outer")
        near(33.3, whole.child("nest.b").share(), 8.0, "b's share of outer")
        near(16.7, whole.child(UNLABELLED_ROW).share(), 8.0, "outer's own share of it")
        near(1.0, whole.children.sumOf { it.wall() } / whole.wall(), 0.01, "outer's parts over outer")
        near(1.0, row.children.sumOf { it.wall() } / row.wall(), 0.05, "the job's parts over the job")
        assertTrue(row.child("nest.leaf").children.isEmpty(), "leaf has nothing inside it")
        assertTrue(row.children.none { it.name == "nest.a" || it.name == "nest.b" }, "a part of outer is a row of the job too")

        // The outer op's calls and its length are known; those of its parts are not counted apart.
        assertEquals(60.0, whole.figures.getValue(EXECUTIONS).mean)
        near(6e6, whole.figures.getValue(MEAN).mean, 1e6, "outer's Mean")
        assertNull(whole.child("nest.a").figures[EXECUTIONS])
        assertNull(whole.child("nest.a").figures[MEAN])
    }

    @Test
    fun `the own table counts every op's own time once and stars the outer one`() {
        val p = profile(phases(60))
        val own = p.ownTable.rows.associateBy { it.name to it.starred }
        val outerRow = assertNotNull(own["nest.outer" to true], "outer has no star: ${own.keys}")
        near(60e6, outerRow.figures.getValue(THREAD_TIME).mean, 25e6, "outer's own time")
        near(180e6, own.getValue("nest.a" to false).figures.getValue(THREAD_TIME).mean, 40e6, "a's own time")
        near(100.0, p.ownTable.rows.sumOf { it.figures.getValue(THREAD_SHARE).mean }, 0.1, "the shares together")
        val text = p.render()
        assertTrue("nest.outer *" in text, text)
        assertTrue("or a fine op with others inside it: only its own time" in text, text)
        assertTrue("Inside another fine op its calls are not counted apart" in text, text)
    }

    @Test
    fun `an op both inside another and by itself has a row at each, its whole below, and no calls at either`() {
        Profiler.start()
        repeat(60) {
            op(job) {
                op(outer) { op(a) { spin(3) }; spin(1) }
                op(a) { spin(2) }
            }
        }
        val p = profile(Profiler.stop())
        val row = jobRow(p)
        val alone = row.child("nest.a")
        val inside = row.child("nest.outer").child("nest.a")
        near(33.3, alone.share(), 8.0, "a by itself")
        near(75.0, inside.share(), 8.0, "a in outer")
        assertEquals(UNKNOWN, figureText(EXECUTIONS, alone.figures[EXECUTIONS]))
        assertEquals(UNKNOWN, figureText(MEAN, alone.figures[MEAN]))
        assertEquals(listOf(2, 2), listOf(alone.parents, inside.parents))
        val both = p.wallTable.shared.single { it.name == "nest.a" }
        assertEquals(120.0, both.figures.getValue(EXECUTIONS).mean)
        near(1.0, both.wall() / (alone.wall() + inside.wall()), 0.01, "its whole over its two rows")
        near(2.5e6, both.figures.getValue(MEAN).mean, 0.5e6, "its Mean over both")
    }

    /** Its calls are known over every place, though at neither one. */
    @Test
    fun `the flat table has one row an op with its calls and its mean, wherever it ran`() {
        Profiler.start()
        repeat(60) {
            op(job) {
                op(outer) { op(a) { spin(3) }; spin(1) }
                op(a) { spin(2) }
            }
        }
        val p = profile(Profiler.stop())
        val flat = p.flatTable
        assertEquals(listOf(JOB, "nest.a", "nest.outer"), flat.rows.map { it.name }, "by Wall: 6, 5 and 4 ms a job")
        val row = flat.rows.single { it.name == "nest.a" }
        assertEquals(120.0, row.figures.getValue(EXECUTIONS).mean)
        near(2.5e6, row.figures.getValue(MEAN).mean, 0.5e6, "a's Mean")
        near(83.3, row.share(), 8.0, "a's share of the root op")
        assertNull(flat.rows[0].figures[PARENT_SHARE], "a root op is a share of nothing")

        val text = p.render(sort = Sort.by("wall.executions"), wallFlat = true)
        val rows = text.lines().dropWhile { !it.startsWith("Op ") }.drop(2).takeWhile { !it.startsWith("---") }.map { it.substringBefore("|").trim() }
        assertEquals("- nest.a", rows.first(), text)
        assertTrue("WALL TIME - " in text && WALL_TITLE !in text && SHARED_HEADING !in text && UNLABELLED_ROW !in rows, text)
        val head = text.lines().first { it.startsWith("Op ") }
        assertTrue("% root" in head && "% parent" !in head && "Per parent" !in head && "Executions v" in head, head)
        assertTrue("the op's share of the Wall of its root op, $JOB" in text && "how many times the op ran at this place" !in text, text)
    }

    @Test
    fun `ops nest several deep, and a recursive one is one op`() {
        fun down(n: Int) {
            op(b) { if (n == 0) spin(3) else down(n - 1) }
        }
        Profiler.start()
        repeat(60) { op(job) { op(outer) { op(a) { down(3); op(leaf) { spin(2) } } } } }
        val run = Profiler.stop()
        val inA = jobRow(profile(run)).child("nest.outer").child("nest.a")
        near(60.0, inA.child("nest.b").share(), 10.0, "b in a")
        near(40.0, inA.child("nest.leaf").share(), 10.0, "leaf in a")
        assertTrue(inA.child("nest.b").children.isEmpty(), "a recursive op under itself")
        assertTrue(run.warnings().none { it.kind == Kind.FINE_TOO_DEEP }, "$PATH_OPS deep or less, and warned")
    }

    @Test
    fun `a recursive op alone is one row however deep, with no warning`() {
        fun down(n: Int) {
            op(b) { if (n == 0) spin(3) else down(n - 1) }
        }
        Profiler.start()
        repeat(30) { op(job) { down(4 * PATH_OPS) } }
        val run = Profiler.stop()
        val row = jobRow(profile(run)).child("nest.b")
        near(100.0, row.share(), 3.0, "b in the job")
        assertTrue(row.children.isEmpty())
        assertTrue(run.warnings().none { it.kind == Kind.FINE_TOO_DEEP })
    }

    @Test
    fun `nesting deeper than a slot holds is said, and the innermost op is still right`() {
        val deep = List(PATH_OPS + 2) { Profiler.registerFine("nest.deep$it") }
        fun down(n: Int) {
            op(deep[n]) { spin(1); if (n < deep.lastIndex) down(n + 1) }
        }
        Profiler.start()
        repeat(40) { op(job) { down(0) } }
        val run = Profiler.stop()
        assertTrue(run.warnings().any { it.kind == Kind.FINE_TOO_DEEP }, run.render())
        near(40e6, run.operations.single { it.name == "nest.deep${deep.lastIndex}" }.hits * run.sampleNanos, 15e6, "the deepest op's own time")
        assertEquals(NO_PATH, Profiler.slot().pathOpaque())
    }

    @Test
    fun `every form of the fine label nests, and a mount puts the path back`() {
        val s = Profiler.slot()
        fun path(vararg ops: Int) = ops.fold(NO_PATH) { p, id -> finePath(p, id) }
        op(outer) {
            enterFine(a)
            Profiler.fine(b).use {
                assertEquals(path(outer.id, a.id, b.id), s.pathOpaque())
                op(leaf) { assertEquals(path(outer.id, a.id, b.id, leaf.id), s.pathOpaque()) }
            }
            assertEquals(path(outer.id, a.id), s.pathOpaque())
            exitFine(a)
            assertEquals(path(outer.id), s.pathOpaque())
        }
        assertEquals(NO_PATH, s.pathOpaque())
    }

    @Test
    fun `an outer fine op on a fork has its parts there`() {
        val pool = Executors.newFixedThreadPool(2)
        Profiler.start()
        repeat(60) {
            op(job) {
                List(2) { val s = strand(); pool.submit(Callable { s.mount { op(outer) { op(a) { spin(3) }; spin(1) } } }) }.forEach { it.get() }
            }
        }
        val run = Profiler.stop()
        pool.shutdown()
        pool.awaitTermination(10, TimeUnit.SECONDS)
        val fork = jobRow(profile(run)).children.single { it.name == "nest.outer" && it.forked }
        assertNull(fork.figures[PARENT_SHARE])
        near(2.0, fork.figures.getValue(THREADS).mean, 0.4, "threads in outer at once")
        near(75.0, fork.child("nest.a").share(), 12.0, "a's share of outer, side by side on two forks")
    }

    @Test
    fun `a saved run has the same rows, and a diff pairs them`() {
        val dir = Files.createTempDirectory("nested-fine")
        try {
            val one = phases(30)
            val two = phases(30)
            one.save(dir.resolve("before"))
            two.save(dir.resolve("after"))
            val loaded = Profile.load(dir.resolve("before")).runs.single()
            assertEquals(profile(one).wallText.let { t -> buildString { with(t) { rows() } } }, profile(loaded).wallText.let { t -> buildString { with(t) { rows() } } })
            assertEquals(one.operations.map { it.outerHits }, loaded.operations.map { it.outerHits })
            val pair = paired(profile(one).wallTable.rows, profile(two).wallTable.rows).single { it.name == JOB }.children.single { it.name == "nest.outer" }
            assertTrue(pair.children.all { it.before != null && it.after != null } && pair.children.size == 3)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `an outer op is short by its whole time, not by its own`() {
        // 2 us a call, next to none of it its own.
        fun run(outerHits: Long) = OperationStat(0, "o", 0, 1_000_000, 0, 0, 0, 0, 0, outerHits = outerHits)
        assertTrue(isTooSmall(run(0).hits, 1_000_000, 1e6))
        assertFalse(isTooSmall(run(2_000).let { it.hits + it.outerHits }, 1_000_000, 1e6))
    }

    @Test
    fun `with no fine op inside another a run keeps nothing more`() {
        Profiler.start()
        repeat(10) { op(job) { op(a) { spin(2) } } }
        val run = Profiler.stop()
        assertEquals(0, run.finePaths.size)
        assertTrue(run.coarseTree.all { it.nested.isEmpty() })
        assertTrue(jobRow(profile(run)).child("nest.a").children.isEmpty())
    }
}
