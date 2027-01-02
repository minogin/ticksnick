package com.ticksnick

import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The view for an AI agent: what a row says, what it leaves out and by which rule, and a diff of what moved only. */
class AiViewTest {

    private val ms = 1e6
    private val s = 1e9

    private fun e(vararg runs: Double) = Estimate(runs.toList())

    private fun text(block: StringBuilder.(AiText) -> Unit): List<String> =
        buildString { block(AiText(OWN_COLUMNS + WALL_COLUMNS)) }.trimEnd().lines()

    private fun own(name: String, time: Double, vararg more: Pair<Column, Estimate>, calls: Double = 1000.0, children: List<Row> = emptyList()) = Row(
        name, mapOf(THREAD_TIME to e(time), THREAD_SHARE to e(time / (10 * s) * 100), CALLS to e(calls), PER_CALL to e(time / calls)) + more, 1,
        children = children, wholes = mapOf(THREAD_TIME to 10 * s, BLOCKED_TIME to 10 * s, LONG_TIME to 10 * s),
    )

    private fun wall(
        name: String, time: Double, share: Double?, vararg more: Pair<Column, Estimate>, executions: Double = 1000.0, children: List<Row> = emptyList(),
        own: Boolean = false, forked: Boolean = false,
    ) = Row(
        name,
        mapOf(WALL to e(time), EXECUTIONS to e(executions), MEAN to e(time / executions)) + (share?.let { mapOf(PARENT_SHARE to e(it)) } ?: emptyMap()) + more,
        1, own = own, forked = forked, children = children,
    )

    private fun ownLines(vararg rows: Row) = text { with(it) { ownRows(rows.toList(), 1) } }
    private fun wallLines(vararg rows: Row) = text { with(it) { wallRows(rows.toList(), 1) } }

    @Test
    fun `an op is one line, its main figures and then its facts by name`() {
        val put = own("put", 2 * s, BLOCKED_TIME to e(1.5 * s), OWN_THREADS to e(1.84))
        assertEquals(listOf("put  2.00s  20.0%  1,000  2.00ms   blocked time 1.50s  thread load 1.84"), ownLines(put))
    }

    @Test
    fun `a part of an op's time is left out under one percent of that op, not of the program`() {
        assertEquals("put  2.00s  20.0%  1,000  2.00ms", ownLines(own("put", 2 * s, BLOCKED_TIME to e(19 * ms))).single())
        // 30 ms is little for the program and most of this op.
        assertEquals("queue  120ms  1.20%  1,000  120us   blocked time <100ms", ownLines(own("queue", 120 * ms, BLOCKED_TIME to e(30 * ms))).single())
        assertEquals("put  2.00s  20.0%  1,000  2.00ms", ownLines(own("put", 2 * s, BLOCKED_TIME to e(0.0))).single())
    }

    @Test
    fun `a percentile is written when far from the mean, above it or below`() {
        val even = wall("even", 42 * s, null, P50 to e(42 * ms), P90 to e(55 * ms), P99 to e(68 * ms), MAX to e(72 * ms))
        assertEquals("even  42.0s  -  1,000  42.0ms", wallLines(even).single())
        // 15 ms is within twice the mean of 8 ms, so p90 is not there.
        val uneven = wall("uneven", 8 * s, null, P50 to e(0.25 * ms), P90 to e(15 * ms), P99 to e(130 * ms), MAX to e(900 * ms))
        assertEquals("uneven  8.00s  -  1,000  8.00ms   p50 250us  p99 130ms  max 900ms", wallLines(uneven).single())
    }

    @Test
    fun `a percentile an op ran too few times for is not unknown, any other missing one is`() {
        val none = arrayOf(P90 to Estimate(emptyList()), P99 to Estimate(emptyList()))
        assertEquals("op  2.00s  -  2  1.00s", wallLines(wall("op", 2 * s, null, *none, executions = 2.0)).single())
        assertEquals("op  2.00s  -  50  40.0ms   p90 ?", wallLines(wall("op", 2 * s, null, *none, executions = 50.0)).single())
    }

    @Test
    fun `small rows are one line with their names, and a fork is never one of them`() {
        val lines = wallLines(
            wall("request", 10 * s, null, children = listOf(
                wall("parse", 5 * s, 50.0),
                wall("log", 20 * ms, 0.2, children = listOf(wall("write", 10 * ms, 50.0))),
                wall("close", 10 * ms, 0.1, executions = 3.0),
                wall("audit", 10 * ms, null, forked = true),
            ))
        )
        assertEquals(
            listOf(
                "request  10.0s  -  1,000  10.0ms", " parse  5.00s  50%  1,000  5.00ms", " > audit  10.0ms  -  1,000  10.0us",
                " 2 more, each under 1%: log 1,000 (with 1 inside), close 3",
            ), lines,
        )
        assertEquals(
            listOf("work  2.00s  20.0%  1,000  2.00ms", "1 more, each <100ms: tiny 1,000", "never called: unused"),
            ownLines(own("work", 2 * s), own("tiny", 1 * ms), own("unused", 0.0, calls = 0.0)),
        )
    }

    @Test
    fun `only the words that were used are explained, by their columns`() {
        val ai = AiText(OWN_COLUMNS + WALL_COLUMNS)
        buildString { with(ai) { ownRows(listOf(own("put", 2 * s, BLOCKED_TIME to e(1 * s))), 1) } }
        assertEquals(listOf("blocked time: ${BLOCKED_TIME.meaning}"), ai.meanings())
    }

    // --- a diff ---

    private fun figures(time: Estimate, blocked: Estimate) = Row(
        "put", mapOf(THREAD_TIME to time, CALLS to e(1e6, 1e6, 1e6), BLOCKED_TIME to blocked), 3, wholes = mapOf(THREAD_TIME to 10 * s, BLOCKED_TIME to 10 * s),
    )

    /** Practically 0 and not known closer: 9 ms of 10 s, give or take 22. */
    private val aboutZero = e(1 * ms, 2 * ms, 3 * ms, 30 * ms)
    private val waited = e(6.5 * s, 6.7 * s, 6.9 * s)

    @Test
    fun `a waiting that is gone has moved, though how little is left is not known`() {
        assertTrue(aboutZero.unknown() && aboutZero.smallAgainst(10 * s), "the figure this is about")
        val gone = DiffRow(figures(e(10 * s, 10.1 * s, 10.2 * s), waited), figures(e(2 * s, 2.1 * s, 2.2 * s), aboutZero), emptyList())
        for (view in listOf(View.BRIEF, View.FULL)) changeText(BLOCKED_TIME, gone, view).let { assertTrue(it == "-100%" || it.startsWith("-9"), it) }
        val line = text { with(it) { ownDiffRows(listOf(gone)) } }.single()
        assertTrue("blocked time 6.70s -> <100ms (-9" in line, line)
    }

    @Test
    fun `a waiting that appeared has no percentage, and two small ones are not known`() {
        val small = figures(e(2 * s, 2.1 * s, 2.2 * s), aboutZero)
        val came = DiffRow(small, figures(e(10 * s, 10.1 * s, 10.2 * s), waited), emptyList())
        assertEquals("", changeText(BLOCKED_TIME, came, View.BRIEF))
        val line = text { with(it) { ownDiffRows(listOf(came)) } }.single()
        assertTrue(line.endsWith("blocked time <100ms -> 6.70s"), line)
        assertEquals("?", changeText(BLOCKED_TIME, DiffRow(small, figures(e(2 * s, 2.1 * s, 2.2 * s), e(2 * ms, 3 * ms, 4 * ms, 40 * ms)), emptyList()), View.BRIEF))
    }

    @Test
    fun `a figure not known that is not small leaves its change unknown, as before`() {
        val wide = e(1 * s, 2 * s, 9 * s)
        assertTrue(wide.unknown() && !wide.smallAgainst(10 * s))
        val r = DiffRow(figures(e(9 * s, 9.1 * s, 9.2 * s), waited), figures(e(9 * s, 9.1 * s, 9.2 * s), wide), emptyList())
        assertEquals("?", changeText(BLOCKED_TIME, r, View.BRIEF))
    }

    @Test
    fun `a diff writes what moved and the ops around it, and names the rest`() {
        fun three(t: Double) = e(t * 0.99, t, t * 1.01)
        fun row(name: String, t: Double, share: Double?, vararg children: Row) =
            Row(name, mapOf(WALL to three(t), EXECUTIONS to e(10.0, 10.0, 10.0), MEAN to three(t / 10)) + (share?.let { mapOf(PARENT_SHARE to three(it)) } ?: emptyMap()), 3, children = children.toList())
        val before = listOf(row("request", 10 * s, null, row("parse", 5 * s, 50.0), row("load", 4 * s, 40.0, row("read", 3 * s, 75.0), row("old", 1 * s, 25.0, row("deep", 1 * s, 100.0)))))
        val after = listOf(row("request", 10 * s, null, row("parse", 5 * s, 50.0), row("load", 4 * s, 40.0, row("read", 1 * s, 25.0), row("fresh", 2 * s, 50.0))))
        var left = 0
        val lines = text { left = with(it) { wallDiffRows(paired(before, after)) } }
        assertEquals(listOf("request  10.0s  10  1.00s", " load  4.00s  10  400ms"), lines.take(2))
        assertTrue(lines[2].startsWith("  read  3.00s -> 1.00s (-6"), lines[2])
        assertEquals(listOf("  fresh  new, 2.00s  10  200ms", "  old  gone, was 1.00s  10  100ms (with 1 inside)"), lines.drop(3))
        assertEquals(1, left, "parse did not move")
    }

    // --- whole reports ---

    private fun <T> folders(block: (Path, Path) -> T): T {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            fun runs(name: String, scale: Long) = dir.resolve(name).also { folder ->
                Files.createDirectories(folder)
                listOf(100L, 101L, 102L).forEachIndexed { i, t ->
                    val nanos = t * scale * 1_000_000
                    val tree = listOf(node("batch", nanos, listOf(node("child", nanos / 2))))
                    RunStore.save(run(tree), folder.resolve("2026-10-25T16-1$i-00$RUN_EXTENSION"))
                }
            }
            return block(runs("before", 10), runs("after", 5))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun node(name: String, t: Long, children: List<CoarseNode> = emptyList()) =
        CoarseNode(0, name, 1, t, t, t, Spans.of(listOf(t)), 10, 10, LongArray(MAX_OPERATIONS + 1), 0, children)

    private fun run(tree: List<CoarseNode>) = Run(
        operations = listOf(OperationStat(0, "work", 500, 1_000, 0, 0, 0, 0, 500)), idleHits = 0, ticks = 1_001,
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

    @Test
    fun `a report has both tables with no drawn columns, and a filter and a sort work on it`() = folders { before, _ ->
        val report = Profile.load(before).render(view = View.AI)
        val lines = report.lines()
        assertTrue(lines.first().startsWith("runs: 3 runs of 'before'"), report)
        assertTrue(lines.any { it.startsWith("OPS: ") } && lines.any { it.startsWith("TREE: ") }, report)
        assertTrue(lines.any { it.startsWith("batch  ") } && lines.any { it.startsWith(" child  ") }, report)
        assertFalse("|" in report || "---" in report || "===" in report || "Lenses" in report, report)
        assertEquals(report, Profile.load(before).render(view = View.AI, lenses = setOf(Lens.LATENCY)), "the lenses do not apply")
        val filtered = Profile.load(before).render(view = View.AI, filter = Filter.of("wall.time >= 800ms"), sort = Sort.by("wall.mean"))
        assertTrue(filtered.lines().any { it.trim() == "not shown: child" } && "Filter: wall.time >= 800ms" in filtered, filtered)
        assertTrue("WALL: " in Profile.load(before).render(view = View.AI, wallFlat = true))
    }

    @Test
    fun `a diff has the change of the whole and of each op that moved`() = folders { before, after ->
        val diff = Profile.diff(Profile.load(before), Profile.load(after), view = View.AI)
        assertTrue(diff.startsWith("diff: before (3 runs) -> after (3 runs)"), diff)
        assertTrue(diff.lines().any { it.startsWith("batch  1.01s -> 505ms (-4") }, diff)
        assertTrue(diff.lines().any { it.startsWith("1 more, no change seen: work ") }, diff)
        assertFalse("|" in diff, diff)
    }

    @Test
    fun `the command writes it`() = folders { before, after ->
        val out = System.out
        val bytes = ByteArrayOutputStream()
        System.setOut(PrintStream(bytes, true))
        try {
            assertEquals(0, Cli.run(arrayOf("--view", "ai", "render", before.toString())))
            assertEquals(0, Cli.run(arrayOf("--view", "ai", "diff", before.toString(), after.toString())))
        } finally {
            System.setOut(out)
        }
        val text = bytes.toString()
        assertTrue("runs: 3 runs of 'before'" in text && "diff: before" in text, text)
    }
}
