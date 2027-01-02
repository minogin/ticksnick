package com.ticksnick

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The sort and the flat wall table: one key a table, largest first, the ops under one parent op in the tree and every op in the
 * flat table; unknown figures after the known ones and empty cells last; in a diff by after's figures or by the change.
 */
class SortTest {

    private val ms = 1_000_000L

    /** The names of a table's rows as printed, their indents kept: the wall table's, or with [own] the own table's. */
    private fun names(text: String, own: Boolean = false): List<String> =
        text.lines().dropWhile { !it.startsWith(if (own) "$OWN_TITLE -" else "Op ") }.dropWhile { !it.startsWith("Op ") }.drop(2)
            .takeWhile { !it.startsWith("---") }.map { it.substringBefore("|").trimEnd() }

    private fun head(text: String): String = text.lines().first { it.startsWith("Op ") }

    /** root, with `long` 40 ms once, `often` 5 x 6 ms and `mid` 2 x 10 ms, which holds `tiny` 9 x 1 ms. */
    private val tree = listOf(
        node(
            "root", listOf(100 * ms), listOf(
                node("long", listOf(40 * ms)), node("often", List(5) { 6 * ms }),
                node("mid", List(2) { 10 * ms }, listOf(node("tiny", List(9) { ms }))),
            )
        )
    )

    @Test
    fun `a key says its table, and each table takes one`() {
        fun message(vararg keys: String) = assertFailsWith<IllegalArgumentException> { Sort.by(*keys) }.message!!
        assertTrue("'running' does not say which table: write `wall.running` or `own.running`" in message("running"))
        assertTrue("the wall table can be sorted by one key, not by `wall.mean` and `change(wall.time)`" in message("wall.mean", "change(wall.time)"))
        assertTrue("is not a sort key" in message("wall.mean >= 5ms"))
        assertEquals("wall.mean and own.calls", Sort.by("wall.mean", "own.calls").toString())
    }

    @Test
    fun `the tree sorts the ops under one parent op and marks the column`() = inTemp { dir ->
        save(dir, 0, tree)
        val profile = Profile.load(dir)
        assertEquals(listOf("root", "  long", "  often", "  mid", "    tiny"), names(profile.render()))
        val text = profile.render(sort = Sort.by("wall.executions"))
        assertEquals(listOf("root", "  often", "  mid", "    tiny", "  long"), names(text), text)
        assertTrue("Executions v" in head(text) && "Wall v" !in head(text), text)
        assertEquals(names(profile.render(), own = true), names(text, own = true), "the own table keeps its order")
    }

    @Test
    fun `the flat table ranks every op`() = inTemp { dir ->
        save(dir, 0, tree)
        val text = Profile.load(dir).render(sort = Sort.by("wall.executions"), wallFlat = true)
        assertEquals(listOf("tiny", "often", "mid", "root", "long"), names(text), text)
        assertTrue(text.lines().any { it.startsWith("$FLAT_TITLE - ") && "The rows do not add up" in it }, text)
        val filtered = Profile.load(dir).render(filter = Filter.of("wall.executions >= 5"), wallFlat = true)
        assertTrue("3 rows are not shown; each is named at the end of the table" in filtered && "not shown: root, long, mid" in filtered, filtered)
        assertTrue(FILTER_CONTEXT_NOTE !in filtered, filtered)
    }

    @Test
    fun `an unknown figure comes after the known ones, and an empty cell last`() {
        fun row(name: String, vararg of: Pair<Column, Estimate>) = Row(name, mapOf(*of), 1)
        val rows = listOf(
            row("blank"), row("unknown", MEAN to Estimate(emptyList())), row("loose", MEAN to Estimate(listOf(1.0, 900.0))),
            row("zero", MEAN to Estimate(listOf(0.0))), row("big", MEAN to Estimate(listOf(5.0))),
        )
        assertEquals(listOf("big", "zero", "unknown", "loose", "blank"), sortedRows(rows, MEAN).map { it.name })
    }

    @Test
    fun `a sort shows its column in a closed lens, and the whole of a sum`() = inTemp { dir ->
        save(dir, 0, tree)
        val profile = Profile.load(dir)
        val longest = head(profile.render(sort = Sort.by("wall.max")))
        assertTrue("Max v" in longest && "p99" !in longest, longest)
        val running = head(profile.render(sort = Sort.by("wall.running")))
        assertTrue("Thread load" in running && "[Running v" in running && "Blocked]" in running, running)
    }

    @Test
    fun `a sort a table cannot do leaves its order, and says why`() = inTemp { dir ->
        save(dir, 0, tree)
        val profile = Profile.load(dir)
        val change = profile.render(sort = Sort.by("change(wall.time)"))
        assertTrue("Sort: change(wall.time) is not applied here: a profile has no change" in change && "Wall v" in head(change), change)
        val flat = profile.render(sort = Sort.by("wall.perParent"), wallFlat = true)
        assertTrue("Sort: wall.perParent is not applied here: this table has no Per parent" in flat, flat)
    }

    /** up 10 -> 12, down 10 -> 5, new 0 -> 4, same: by how much, whichever way, an op on one side by all of its time. */
    @Test
    fun `a diff sorts by after or by the change`() = inTemp { dir ->
        val before = dir.resolve("before").also { Files.createDirectories(it) }
        val after = dir.resolve("after").also { Files.createDirectories(it) }
        save(before, 0, listOf(node("root", listOf(100 * ms), listOf(node("same", listOf(20 * ms)), node("up", listOf(10 * ms)), node("down", listOf(10 * ms))))))
        save(
            after, 0,
            listOf(node("root", listOf(100 * ms), listOf(node("same", List(2) { 10 * ms }), node("up", listOf(12 * ms)), node("down", listOf(5 * ms)), node("new", listOf(4 * ms)))))
        )
        fun diff(sort: Sort, flat: Boolean = false) = Profile.diff(Profile.load(before), Profile.load(after), sort = sort, wallFlat = flat)
        fun order(text: String) = names(text).map { it.trim().substringBefore(" ") }
        val change = diff(Sort.by("change(wall.time)"))
        assertEquals(listOf("root", "down", "new", "up", "same"), order(change), change)
        assertTrue("the ops under one parent op are sorted by the change of Wall" in change, change)
        val mean = diff(Sort.by("wall.mean"), flat = true)
        assertEquals(listOf("root", "up", "same", "down", "new"), order(mean), mean)
        assertTrue("the rows are sorted by Mean after" in mean && "% root" in head(mean), mean)
        assertTrue("and the rows are sorted by the change" in diff(Sort.NONE))
        assertTrue("and the rows are sorted by Calls after" in diff(Sort.by("own.calls")))
    }

    @Test
    fun `the command takes a sort for each table and the flat table`() = inTemp { dir ->
        save(dir, 0, tree)
        val out = System.out
        val err = System.err
        val printed = java.io.ByteArrayOutputStream()
        val errors = java.io.ByteArrayOutputStream()
        try {
            System.setOut(java.io.PrintStream(printed, true, "UTF-8"))
            System.setErr(java.io.PrintStream(errors, true, "UTF-8"))
            assertEquals(0, Cli.run(arrayOf("--wall-flat", "--sort", "wall.executions", "--sort", "own.calls", "render", dir.toString())))
            assertEquals(0, Cli.run(arrayOf("--sort", "change(wall.time)", "--wall-flat", "diff", dir.toString(), dir.toString())))
            assertEquals(2, Cli.run(arrayOf("--sort", "mean", "render", dir.toString())))
            assertEquals(2, Cli.run(arrayOf("--sort")))
        } finally {
            System.setOut(out)
            System.setErr(err)
        }
        val text = printed.toString("UTF-8")
        assertEquals("tiny", names(text).first(), text)
        assertTrue("write `wall.mean`" in errors.toString("UTF-8"), errors.toString("UTF-8"))
    }

    private fun inTemp(body: (Path) -> Unit) {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            body(dir)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun save(dir: Path, i: Int, tree: List<CoarseNode>) =
        RunStore.save(profile(tree), dir.resolve("2026-10-25T16-1$i-00$RUN_EXTENSION"))

    private fun node(name: String, durations: List<Long>, children: List<CoarseNode> = emptyList()) = CoarseNode(
        0, name, durations.size.toLong(), durations.sum(), durations.min(), durations.max(), Spans.of(durations),
        10, 10, LongArray(MAX_OPERATIONS + 1), 0, children,
    )

    private fun profile(tree: List<CoarseNode>) = Run(
        operations = listOf(OperationStat(0, "work", 10, 10, 0, 0, 0, 0, 10)), idleHits = 0, ticks = 1_001,
        samplingSpanNanos = 1_000_000_000, durationNanos = 1_000_000_000, threads = 1,
        coarseSampleHits = 10,
        duty = Duty(
            labelledDuty = 0.999, invisibleOffCpu = 0.0, labelledFraction = 1.0, reason = null,
            resolutionNanos = 15_625_000, windowNanos = 1_000_000_000, windows = 1, threads = 1,
            cpuNanos = 999_000_000, wallNanos = 1_000_000_000, minWindowDuty = 0.999, maxWindowDuty = 0.999,
            anomalies = 0, maxSampleNanos = 200_000,
        ),
        coarse = listOf(
            CoarseStat(0, "runBatch", 3, 3_000_000_000, 1_000_000_000, 1_000_000_000, Spans(), 10, 10, 10, 10, 10, 10, LongArray(MAX_OPERATIONS + 1))
        ),
        coarseTree = tree,
    )
}
