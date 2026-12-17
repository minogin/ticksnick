package com.ticksnick

import java.nio.file.Path
import java.util.Locale
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Student's t for a two-sided 95% interval, by degrees of freedom: index 1 to 30. Past 30, the
 * Cornish-Fisher expansion around [Z95] (see [t95]); 1.96 itself was 4% too narrow at 31. Three runs,
 * two degrees of freedom, read 4.30: so few runs know their own spread badly, and the interval pays for it.
 */
private val T95 = doubleArrayOf(
    Double.NaN, 12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228,
    2.201, 2.179, 2.160, 2.145, 2.131, 2.120, 2.110, 2.101, 2.093, 2.086,
    2.080, 2.074, 2.069, 2.064, 2.060, 2.056, 2.052, 2.048, 2.045, 2.042,
)
/** The normal distribution's two-sided 95% point: where t goes as the degrees of freedom grow. */
private const val Z95 = 1.959964

/**
 * How far apart the runs' mean clocks may be, as a fraction of the slowest, before the report says
 * the interval includes a clock change: 205% against 159% of base is 29%, and a run's time follows
 * its clock.
 */
internal const val RUNS_CLOCK_SPREAD = 0.10

/**
 * The fewest runs a report asks for: two give an interval of 12.7 times their spread over the root of two,
 * which leaves nearly every figure unknown; three give 4.30 over the root of three.
 */
internal const val RUNS_TO_ASK = 3

/** How many warnings the `WARNINGS` section prints before it counts the rest instead of listing them. */
internal const val MAX_WARNINGS = 10

/** The heading of the warnings section, once, in capitals like the tables' headings. */
internal const val WARNINGS_HEADING = "WARNINGS"

/** How far a warning starts in; its further lines three times as far. */
internal const val WARNING_INDENT = "  "

/** The width of the failure banner over a profile with no runs left, which has no table to take it from. */
internal const val FAILED_WIDTH = 100

/** Over the block of operations under more than one parent, each over all of its rows, right under the tree. */
internal val SHARED_HEADING: String get() = "Under multiple parents${sym.dash}each op here is summed over all its parent ops"

/** The head of a table's name column. */
internal const val OP_HEAD = "Op"

/**
 * The tables' names: in the line above each table, and again in its top-left corner, over [OP_HEAD], so a reader looking
 * at the columns sees which table they are in. A report and a diff alike.
 */
internal const val WALL_TITLE = "NESTED WALL TIME"
internal const val OWN_TITLE = "OWN THREAD-TIME"

/** What the wall table times, right after its title, in a report and in a diff. */
internal const val WALL_TIMED = "Each execution is timed from its start to its end, with the child ops that ran in it"

/** What the own table shows, right after its title, in a report and in a diff. */
internal const val OWN_TIMED = "Each op's own time, in thread-time"

/** The name column's narrowest width, in the wall and in the own table. */
internal const val WALL_NAME_WIDTH = 30
internal const val OWN_NAME_WIDTH = 26

/**
 * **Every warning of every report, as a `WARNINGS` section right under its first line**: before any
 * number, because a reader stops at the first one, and a blank line either side, because a
 * warning among the figures goes unseen: a diff that reads -56% at clocks of 99% and 197% must say
 * so before the -56%.
 *
 * The heading once; each warning two spaces in and its further lines six, so one ends where the next
 * begins. Capped at [MAX_WARNINGS], the rest counted: a section that runs to fifty is one a reader
 * learns to skip. The caller orders them, worst first. [Warnings.always] come after the cap and are
 * not cut.
 */
internal fun StringBuilder.warningsSection(warnings: Warnings) {
    if (warnings.ranked.isEmpty() && warnings.always.isEmpty()) return
    fun print(w: String) {
        val lines = w.lines()
        appendLine(WARNING_INDENT + lines.first().trim())
        for (line in lines.drop(1)) appendLine(WARNING_INDENT + WARNING_INDENT + WARNING_INDENT + line.trim())
    }
    appendLine()
    appendLine(WARNINGS_HEADING)
    warnings.ranked.take(MAX_WARNINGS).forEach(::print)
    if (warnings.ranked.size > MAX_WARNINGS) appendLine("$WARNING_INDENT${sym.ellipsis} and ${warnings.ranked.size - MAX_WARNINGS} more")
    warnings.always.forEach(::print)
    appendLine()
}

/**
 * What a `WARNINGS` section prints: [ranked] worst first, up to its cap, and [always] after them.
 * A profile whose runs are mixed is one line in [always]: last, so a mix that was meant pushes out
 * nothing, and past the cap, so a long section cannot hide that a profile is not one.
 */
internal class Warnings(val ranked: List<String> = emptyList(), val always: List<String> = emptyList()) {
    operator fun plus(other: Warnings) = Warnings(ranked + other.ranked, always + other.always)
}

/** Student's t for a 95% interval with [df] degrees of freedom. */
internal fun t95(df: Int): Double {
    if (df < T95.size) return T95[df]
    // Cornish-Fisher, three terms: within 0.0001 of the table's value at 30, and closer after.
    val z = Z95
    val n = df.toDouble()
    return z + (z * z * z + z) / (4 * n) +
            (5 * z.pow(5) + 16 * z * z * z + 3 * z) / (96 * n * n) +
            (3 * z.pow(7) + 19 * z.pow(5) + 17 * z * z * z - 15 * z) / (384 * n * n * n)
}

/**
 * One figure over several runs: their mean, and the half-width of its 95% interval.
 *
 * **Each run is one sample**, never each batch or each execution: the batches inside one JVM share
 * its compiled code, its heap and the moment's CPU clock, so they are not independent tries. Three
 * runs of three batches each can give +-8.9% counting the nine batches and +-20.5% counting the
 * three runs, and the narrower one claims knowledge the runs do not have.
 */
internal class Estimate(val values: List<Double>) {
    val n: Int get() = values.size
    val mean: Double = if (values.isEmpty()) Double.NaN else values.average()

    /** The runs' sample variance, NaN with fewer than two. */
    val variance: Double = if (values.size < 2) Double.NaN else {
        val m = mean
        values.sumOf { (it - m) * (it - m) } / (values.size - 1)
    }

    /** The 95% half-width, NaN with fewer than two runs: one run says nothing about how runs differ. */
    val half: Double = if (values.size < 2) Double.NaN else t95(values.size - 1) * sqrt(variance) / sqrt(values.size.toDouble())

    /** [half] as a fraction of [mean]. */
    val relative: Double get() = if (mean == 0.0) Double.NaN else half / mean
}

/**
 * A duration with its interval, as a line outside the tables quotes it, by [sureness]: `6.34s ±5.0%`, `6.02..6.66s`,
 * `?`. The brief [view] leaves out a certain one's interval, as it does every figure's in the report: `6.34s`. Every
 * duration with an interval outside the tables goes through here - the header lines of a report and a diff, the own
 * table's active time - so the rule holds everywhere.
 */
internal fun durationWithInterval(e: Estimate, view: View = View.FULL): String = when (if (e.n < 2) Sure.PLAIN else sureness(e.mean, e.half)) {
    Sure.PLAIN -> duration(e.mean)
    Sure.CERTAIN -> if (view == View.BRIEF) duration(e.mean) else durationCertain(e.mean, e.half)
    Sure.UNKNOWN -> UNKNOWN
    Sure.LOOSE -> durationRange(maxOf(0.0, e.mean - e.half), e.mean + e.half)
}

/**
 * **The keys to a brief table's forms**, the first of its notes: to its figures, and in a diff to its
 * changes. None in the full view, which writes every interval, nor where the one-run line is shown: there plain does not
 * mean certain, and a change has no interval. [changes] for a diff's tables.
 */
internal fun briefKeys(view: View, runs: Int, changes: Boolean = false): List<String> {
    if (view != View.BRIEF || runs < 2) return emptyList()
    val certain = "${Math.round(CERTAIN * 100)}%"
    val figures = "  A plain figure (3.4) has its 95% interval within $certain of it. Otherwise a range (2.2..7.0) shows the " +
            "two ends of the interval. $UNKNOWN is unknown and needs more runs"
    if (!changes) return listOf(figures)
    return listOf(
        figures,
        "  A change written as one value (-40%) is certain, its interval within $certain of it, or small, within " +
                "${Math.round(SMALL_CHANGE * 100)}% of before. A range shows the two ends of the change's interval. = means it did not move. " +
                "$UNKNOWN means it is unknown: the change is within the noise between runs, and more runs would show it",
    )
}

/**
 * **The line right under a table's heading when a side has too few runs**, none otherwise. A figure of one run has
 * no interval and prints plain, as a certain one does; this says it is not known to be. Two runs have an interval, but
 * at 12.7 times their spread over the root of two it leaves nearly every figure unknown, and this says why. In a report
 * [after] is null; in a diff the line names its side. One line at most: with a side of one run no change has an
 * interval, which says more than the other side's two, and the advice is the same.
 */
internal fun fewRunsLines(before: Int, after: Int? = null): List<String> {
    fun side(n: Int): String? = when {
        after == null -> if (before == n) "" else null
        before == n && after == n -> " on each side"
        before == n -> " before"
        after == n -> " after"
        else -> null
    }
    val what = if (after == null) "figures" else "changes"
    val where = if (after == null) "" else " on each side"
    return listOfNotNull(
        side(1)?.let { "1 run$it: the $what below have no interval, so any of them may be loose or unknown${sym.dash}run at least $RUNS_TO_ASK times$where to find out" },
        side(2)?.let { "2 runs$it: the intervals from two runs are too wide to say much${sym.dash}run at least $RUNS_TO_ASK times$where" },
    ).take(1)
}

/**
 * **How a program behaves: same code, same workload, same setup.** Every run in a folder (see
 * [Run.save]), each figure their mean with a 95% interval from how much the runs differ.
 *
 * One run is one JVM, and one JVM cannot say how far its own numbers would move in the next one:
 * the clock, the heat, the heap layout, the JIT's choices. That is what a number for a report needs,
 * and the same program can move by a fifth or more from one JVM to the next. A profile of one run renders with a
 * warning, and a line over each table, saying its figures have no interval.
 *
 * Coarse rows are matched by path and fine rows by name, as in [diff]. A row missing from
 * some runs says in how many it was, and its figures are over those.
 */
class Profile internal constructor(internal val name: String, allFiles: List<Path>, allRuns: List<Run>) {
    init {
        require(allRuns.isNotEmpty()) { "no runs" }
        require(allFiles.size == allRuns.size)
    }

    /**
     * The runs that failed, each by its file and its failure. Not part of the profile: a failed run was
     * cut short and its numbers are no result. Named in the banner, see [failedBanner].
     */
    internal val failed: List<Pair<Path, String>> = allFiles.zip(allRuns).mapNotNull { (file, run) -> run.failure?.let { file to it } }

    /** The runs the profile is made of: every run that did not fail. Empty when they all failed. */
    internal val runs: List<Run> = allRuns.filter { it.ok }

    /** The files of [runs], in their order. */
    internal val files: List<Path> = allFiles.filterIndexed { i, _ -> allRuns[i].ok }

    private val walls = runs.map { it.wallsOf() }

    /**
     * A profile of one run has a warning on its times: a run can be faster or slower as a whole by
     * a fifth or more from one JVM to the next, while each row's share of its parent holds within a couple of
     * points. So the shares of one run can be worked from, and its times cannot - which is what the
     * line says, every time, rather than refusing the first look.
     *
     * In ASCII by default, which every console and pipe prints. [unicode] asks for `±`, `µs`, `→`,
     * `—`, `…` and `×` in their place: pass it only where the text will be read as Unicode, since
     * the library cannot tell where it goes.
     *
     * [view] is what the tables show: [View.BRIEF] by default, the basis and the [lenses] opened; [View.FULL]
     * every lens and every interval. [filter] is which rows: every op by default, see [Filter].
     */
    @JvmOverloads
    fun render(unicode: Boolean = false, view: View = View.BRIEF, lenses: Set<Lens> = emptySet(), filter: Filter = Filter.NONE): String =
        withSymbols(unicode) {
            Logo.once()
            if (runs.isEmpty()) failedBanner()
            else report(warnings(), view, lenses, filter)
        }

    /**
     * The banner over a profile whose runs failed, in part or all: how many, and each one's file and
     * failure. Empty when none did. [named] says the profile's name, as a diff does for each side.
     */
    internal fun failedBanner(named: Boolean = false, width: Int = if (runs.isEmpty()) FAILED_WIDTH else pageWidth): String {
        if (failed.isEmpty()) return ""
        val where = if (named) " in '$name'" else ""
        val total = failed.size + runs.size
        return buildString {
            appendLine("!".repeat(width))
            appendLine(
                when {
                    runs.isNotEmpty() -> "FAILED: ${failed.size} of $total runs$where failed and " +
                            (if (failed.size == 1) "is" else "are") + " left out of the profile"
                    total == 1 -> "FAILED: the run$where failed, so there is no profile"
                    else -> "FAILED: every run$where failed, so there is no profile"
                }
            )
            for ((file, failure) in failed) appendLine("  ${file.fileName}: $failure")
            appendLine("!".repeat(width))
        }
    }

    /** One coarse row over the runs: the node at this path in each, null where a run has none. A fork is a path apart. */
    internal class Matched(val name: String, val nodes: List<CoarseNode?>, val forked: Boolean = false) {
        val present: List<Int> get() = nodes.indices.filter { nodes[it] != null && nodes[it]!!.count > 0 }
    }

    private fun wallOf(i: Int, n: CoarseNode): Double = walls[i][n] ?: n.spanSumNanos.toDouble()

    /** [wall] of run [i] as a share of its roots' Wall, in percent: `% root` in the block under the wall table. */
    private fun rootShare(i: Int, wall: Double): Double =
        runs[i].coarseTree.sumOf { wallOf(i, it) }.let { root -> if (root > 0) wall * 100 / root else Double.NaN }

    private fun estimateOf(m: Matched, f: (Int, CoarseNode) -> Double): Estimate =
        Estimate(m.present.map { f(it, m.nodes[it]!!) }.filter { !it.isNaN() })

    /** The row [name] among [level], one list of sibling nodes per run. */
    internal fun matched(level: List<List<CoarseNode>>, name: String, forked: Boolean = false): Matched =
        Matched(name, level.map { nodes -> nodes.firstOrNull { it.name == name && it.forked == forked } }, forked)

    internal fun childrenOf(level: List<List<CoarseNode>>): List<Matched> =
        level.flatten().map { it.name to it.forked }.distinct().map { (name, forked) -> matched(level, name, forked) }
            .sortedWith(
                compareByDescending<Matched> { m -> wall(m).mean.let { if (it.isNaN()) 0.0 else it } }
                    .thenByDescending { m -> m.nodes.sumOf { it?.inclusiveHits ?: 0L } }
            )

    internal fun wall(m: Matched): Estimate = estimateOf(m) { i, node -> wallOf(i, node) }

    internal fun meanSpan(m: Matched): Estimate = estimateOf(m) { _, node -> node.meanSpanNanos }

    /** Whether any run here counted allocated bytes. */
    internal val allocations: Boolean get() = runs.any { it.allocations }

    /**
     * Bytes allocated under [m], [f] of each run that counted them. See [Run.allocatedTotal]. A row of runs none of
     * which counted them has no figure, and prints [UNKNOWN]: the op allocated, and how much is not known. A report
     * of such runs has no `Allocated` column at all; a diff whose other side counted has it, and this side reads `?`.
     */
    private fun allocated(m: Matched, f: (Run, CoarseNode) -> Double): Estimate =
        Estimate(m.present.filter { runs[it].allocations }.map { f(runs[it], m.nodes[it]!!) }.filter { !it.isNaN() })

    /** One figure of each run. */
    private fun over(f: (Run) -> Double) = Estimate(runs.map(f))

    /** Who had the cores, the mean of the runs that read it. */
    internal fun coresText(): String? = coresLine(runs.mapNotNull { it.duty.cores() })

    /** How often the sampler sampled, at the mean step of the runs. */
    internal fun samplingText(): String? = runs[0].samplingLine(runs.map { it.stepNanos }.average())

    /** How much evidence there is, which is the precision of everything in the tables. See [Run]. */
    internal fun sampledText(): String {
        val per = if (runs.size > 1) " a run" else ""
        val about = if (runs.size > 1) "about " else ""
        return fixed(runs.map { it.samplesOf(it.allHits) }.average(), 0, grouped = true) + " samples$per: one sample of each thread at each tick, from " +
            fixed(runs.map { it.ticks }.average(), 0, grouped = true) + " ticks " + fixed(runs.map { it.stepNanos }.average() / 1e6, 3) +
            "ms apart on average (the interval is jittered) and $about" + Run.plural(Math.round(runs.map { it.threads }.average()), "thread")
    }

    /**
     * **The report: the same lines for one run or several.** Only the data differs: a `+-` needs two runs,
     * and the run list has as many lines as there are runs.
     *
     * One long rule at the top and one at the end: the report lands in a console full of the program's
     * own output, and its first and last lines should say so. No rules between sections - the headings
     * and the tables' own rules do that. The logo is not here: it is printed once per JVM by the first
     * TickSnick call, see [Logo].
     *
     * @param warnings the warnings, in the `WARNINGS` section: before any number, see [warningsSection].
     * @param view what the tables show, with the [lenses] opened; every other line is the same in every view.
     */
    internal fun report(warnings: Warnings, view: View = View.FULL, lenses: Set<Lens> = emptySet(), filter: Filter = Filter.NONE): String = buildString {
        if (runs.isEmpty()) {
            append(failedBanner(width = FAILED_WIDTH))
            return@buildString
        }
        val wallFiltered = filterRows(filter, wallTable.columns, wallTable.rows, wallTable.shared)
        val ownFiltered = filterRows(filter, ownTable.columns, ownTable.rows, emptyList())
        val wall = wallTextOf(view, lenses, wallFiltered)
        val own = ownTextOf(view, lenses, ownFiltered)
        val pageWidth = maxOf(wall.width, own.width)
        append(failedBanner(width = pageWidth))
        val n = runs.size
        appendLine("=".repeat(pageWidth))
        appendLine(
            row(
                "Runs", if (n == 1) "1 run of '$name'. A single run gives no figure an interval"
                else "$n runs of '$name', each in its own JVM. Every figure below is the mean of the $n runs, " +
                        "with a 95% interval that comes from how much the runs differ (Student's t, ${Run.plural((n - 1).toLong(), "degree")} of freedom)"
            )
        )
        warningsSection(warnings)
        factLines(tagMaps, setupMaps)
        runList()
        appendLine(
            row(
                "Wall time", wallLine(
                    over { it.samplingSpanNanos.toDouble() }, over { it.activeNanos.toDouble() }, over { it.pause.confirmedPausedIn(it.samplingSpanNanos).toDouble() },
                    Math.round(runs.map { it.pause.pauses }.average()), runs.maxOf { it.pause.longestNanos }, view,
                )
            )
        )
        // Always, under the wall time: who had the cores, the program's threads being only some of it.
        coresText()?.let { appendLine(row("Cores", it)) }
        // The one mechanism shown: whether the sampler held a processor, which the reader can change.
        samplingText()?.let { appendLine(row("Sampling", it)) }
        // The tree first: the overview - what ran inside what, how often, what part of its parent - and
        // the own-time table after it for the detail. The tree is what a reader reads; the table is
        // what they look up.
        if (runs.any { r -> r.coarse.any { it.count > 0 || it.inclusiveHits > 0 } }) wallSection(view, wall, lenses, wallFiltered)
        appendLine()
        ownSection(view, own, lenses, ownFiltered)
        // After the tables: how much evidence there is says nothing a reader acts on before the numbers,
        // and something after them, when a share looks too close to call. "mean (jittered)": the interval
        // is drawn +/-25% around the step so the sampler cannot lock onto a workload with a rhythm of its
        // own, and over a short run the mean of a handful of draws is visibly off the step.
        appendLine()
        appendLine(row("Sampled", sampledText()))
        appendLine("-".repeat(pageWidth))
        // Said in the output rather than only in a document: the gap between a share and what removing
        // the operation would save can be a factor of 275, and nothing else on the screen hints at it.
        with(runs[0]) { renderLegend() }
        appendLine("=".repeat(pageWidth))
    }

    /** One run's fine rows in the coarse row [n]'s own time. */
    private fun ownOf(i: Int, n: CoarseNode): List<Run.OwnRow> = runs[i].ownRowsOf(n) ?: runs[i].splitRowsOf(n)

    /** The coarse row [m], and under it its children and the fine labels in its own time. [counted] collects every own row. */
    private fun coarseRow(m: Matched, parents: List<CoarseNode?>, counted: MutableList<Row>): Row {
        val nodes = m.nodes.indices.filter { m.nodes[it] != null }
        fun overAll(f: (Int, CoarseNode) -> Double) = Estimate(nodes.map { f(it, m.nodes[it]!!) }.filter { !it.isNaN() })
        fun timed(f: (CoarseNode) -> Double) = estimateOf(m) { _, n -> f(n) }
        val children = childrenOf(m.nodes.map { it?.children ?: emptyList() }).map { coarseRow(it, m.nodes, counted) }
        val drawn = ownRows(m, nodes, counted).let { if (children.isEmpty() && aloneUnlabelled(it)) emptyList() else it }
        return Row(
            m.name,
            mapOf(
                EXECUTIONS to overAll { _, n -> n.count.toDouble() },
                PER_PARENT to overAll { i, n -> parents[i]?.takeIf { it.count > 0 }?.let { n.count.toDouble() / it.count } ?: Double.NaN },
                WORKING to overAll { _, n -> n.working * 100 },
                WAITING to overAll { _, n -> (1 - n.working) * 100 },
                SEQUENTIAL to overAll { _, n -> n.sequential * 100 },
                IN_FLIGHT to overAll { _, n -> parallelFigure(n.parallel) },
                THREADS to overAll { _, n -> n.threads },
                RUNNING to overAll { i, n -> if (runs[i].stateSampled) n.running else Double.NaN },
                BLOCKED to overAll { i, n -> if (runs[i].stateSampled) n.threads - n.running else Double.NaN },
                WALL to wall(m),
                PARENT_SHARE to estimateOf(m) { i, n ->
                    val parent = parents[i]
                    if (parent == null || parent.spanSumNanos == 0L) Double.NaN else wallOf(i, n) * 100 / wallOf(i, parent)
                },
                PAUSED to overAll { _, n -> n.pausedNanos.toDouble() },
                MEAN to meanSpan(m),
                ALLOCATED to allocated(m) { r, n -> r.allocatedTotal(n).toDouble() },
                ALLOCATED_PER_EXECUTION to allocated(m) { r, n -> r.allocatedPerExecution(n) },
                P50 to timed { it.percentileNanos(0.50) },
                P90 to timed { it.percentileNanos(0.90) },
                P99 to timed { it.percentileNanos(0.99) },
                MAX to timed { it.spanMaxNanos.toDouble() },
            ).filterKeys { it != PARENT_SHARE && it != PER_PARENT || parents.any { p -> p != null } }  // a root has no parent op
                // A fork runs beside its parent op, and no part of its time is the parent's: the share does not apply.
                .filterKeys { it != PARENT_SHARE || !m.forked }
                // Sequential applies to a row whose forks waited; on any other it is blank, and `?` only in a run saved without it.
                .filterKeys { it != SEQUENTIAL || nodes.any { i -> m.nodes[i]!!.forkWaitTicks != 0L } },
            nodes.size,
            children = (children + drawn).sortedByDescending { r -> r.figures[WALL]?.mean?.takeIf { !it.isNaN() } ?: 0.0 },
            slowest = m.nodes.flatMap { it?.slowest.orEmpty() }.sortedByDescending { it.nanos }.take(m.nodes.maxOf { it?.slowest?.size ?: 0 }),
            forked = m.forked,
        )
    }

    /** Whether [r] or a row under it is a `- off thread` row. */
    private fun anyOffThreadRow(r: Row): Boolean = (r.own && r.name == OFF_THREAD_ROW) || r.children.any { anyOffThreadRow(it) }

    /**
     * Whether the own rows [rows] are `- unlabelled` alone. Under a row with no child ops it is the row's own time
     * again, all of it, and says nothing the row does not, so it is not drawn; beside a fine op, `- off thread` or a
     * child op it says how much of the row was its own code. Beside a fork it stays too: the row's Threads, Running
     * and Blocked count the fork's threads, and only this row says what the row's own strand did - a batch blocked
     * in its joins.
     */
    private fun aloneUnlabelled(rows: List<Row>): Boolean = rows.size == 1 && rows[0].name == UNLABELLED_ROW

    /**
     * The fine labels in the own time of the row [m], in the runs [nodes]: every one any run has, none left out. A
     * run with the coarse row and not the label counts at 0.
     */
    private fun ownRows(m: Matched, nodes: List<Int>, counted: MutableList<Row>): List<Row> {
        val rows = nodes.associateWith { ownOf(it, m.nodes[it]!!) }
        return nodes.flatMap { i -> rows[i]!!.map { it.name } }.distinct().map { name ->
            val of = nodes.associateWith { i -> rows[i]!!.firstOrNull { it.name == name } }
            fun anyOver0(v: List<Double>) = Estimate(v.takeIf { it.any { x -> x > 0 } } ?: emptyList())
            val calls = nodes.mapNotNull { i ->
                val c = of[i]?.calls ?: if (name != UNLABELLED_ROW && name != OFF_THREAD_ROW && m.nodes[i]!!.calls.isNotEmpty()) 0L else -1L
                c.takeIf { it >= 0 }?.let { i to it }
            }
            val ofTimed = m.present
            val row = Row(
                name,
                mapOf(
                    EXECUTIONS to Estimate(calls.map { it.second.toDouble() }),
                    PER_PARENT to Estimate(
                        calls.takeIf { it.size == nodes.size }.orEmpty().filter { m.nodes[it.first]!!.count > 0 }
                            .map { (i, c) -> c.toDouble() / m.nodes[i]!!.count }
                    ),
                    THREADS to Estimate(nodes.mapNotNull { of[it]?.threads }.filter { !it.isNaN() }),
                    RUNNING to Estimate(nodes.mapNotNull { of[it]?.running }.filter { !it.isNaN() }),
                    BLOCKED to Estimate(nodes.mapNotNull { i -> of[i]?.let { it.threads - it.running } }.filter { !it.isNaN() }),
                    WALL to anyOver0(ofTimed.map { of[it]?.wallNanos ?: 0.0 }),
                    PARENT_SHARE to anyOver0(ofTimed.map { i -> of[i]?.share?.takeIf { !it.isNaN() }?.times(100) ?: 0.0 }),
                    // A run where the label was called and never sampled counts at 0, as in Wall; never
                    // sampled in any run, it is unknown, as Wall is and as the key under the table says.
                    MEAN to anyOver0(nodes.mapNotNull { i ->
                        of[i]?.perCallNanos?.takeIf { !it.isNaN() } ?: calls.firstOrNull { it.first == i }?.second?.takeIf { it > 0 }?.let { 0.0 }
                    }),
                ).let {
                    when (name) {
                        UNLABELLED_ROW -> it - listOf(EXECUTIONS, PER_PARENT, MEAN)  // no label: nothing called
                        OFF_THREAD_ROW -> it.filterKeys { c -> c == WALL || c == PARENT_SHARE }  // no label and no thread
                        else -> it
                    }
                },
                nodes.count { of[it] != null },
                own = true,
            )
            if (name != UNLABELLED_ROW && name != OFF_THREAD_ROW && nodes.any { runs[it].ownRowsOf(m.nodes[it]!!) != null }) counted += row
            row
        }
    }

    /** Each node under [roots] with no ancestor of its own name: a recursive operation's whole, once. */
    private fun outermost(roots: List<CoarseNode>): List<CoarseNode> {
        val out = ArrayList<CoarseNode>()
        fun walk(n: CoarseNode, above: Set<String>) {
            if (n.name !in above) out += n
            n.children.forEach { walk(it, above + n.name) }
        }
        roots.forEach { walk(it, emptySet()) }
        return out
    }

    /**
     * Per run, the nodes forked from their parent or under such a node: their time is no part of the root's, so a
     * `% root` taken over any of them does not apply.
     */
    private val pastFork: List<Set<CoarseNode>> by lazy {
        runs.map { r ->
            val out = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<CoarseNode, Boolean>())
            fun walk(n: CoarseNode, past: Boolean) {
                val p = past || n.forked
                if (p) out += n
                n.children.forEach { walk(it, p) }
            }
            r.coarseTree.forEach { walk(it, false) }
            out
        }
    }

    /** The coarse operations under more than one caller in any run: their figures over all callers. */
    private fun sharedCoarseRows(): List<Row> {
        // The outermost node of each name only: a recursive operation's nested nodes are inside it already.
        val nodes = runs.map { r -> outermost(r.coarseTree).groupBy { it.name } }
        val names = nodes.flatMap { n -> n.filterValues { it.size > 1 }.keys }.distinct()
        return names.map { name ->
            val with = runs.indices.filter { nodes[it][name] != null }
            fun of(f: (Int, CoarseStat, List<CoarseNode>) -> Double) =
                Estimate(with.map { i -> f(i, runs[i].coarse.first { it.name == name }, nodes[i][name]!!) }.filter { !it.isNaN() })
            Row(
                name,
                mapOf(
                    EXECUTIONS to of { _, c, _ -> c.count.toDouble() },
                    WALL to of { i, _, n -> n.sumOf { wallOf(i, it) } },
                    PARENT_SHARE to of { i, _, n -> rootShare(i, n.sumOf { wallOf(i, it) }) },
                    PAUSED to of { _, _, n -> n.sumOf { it.pausedNanos }.toDouble() },
                    MEAN to of { _, c, _ -> c.meanSpanNanos },
                    ALLOCATED to Estimate(with.filter { runs[it].allocations }.map { i -> nodes[i][name]!!.sumOf { runs[i].allocatedTotal(it) }.toDouble() }),
                    ALLOCATED_PER_EXECUTION to Estimate(
                        with.filter { runs[it].allocations }.map { i ->
                            nodes[i][name]!!.sumOf { runs[i].allocatedTotal(it) }.toDouble() / runs[i].coarse.first { it.name == name }.count
                        }
                    ),
                    P50 to of { _, c, _ -> c.percentileNanos(0.50) },
                    P90 to of { _, c, _ -> c.percentileNanos(0.90) },
                    P99 to of { _, c, _ -> c.percentileNanos(0.99) },
                    MAX to of { _, c, _ -> c.spanMaxNanos.toDouble() },
                    // Over every parent op: the threads inside it, against the time any parent had one open.
                    THREADS to of { _, _, n -> perCovered(n) { it.inclusiveHits } },
                    RUNNING to of { i, _, n -> if (runs[i].stateSampled) perCovered(n) { it.runningInclusiveHits } else Double.NaN },
                    BLOCKED to of { i, _, n -> if (runs[i].stateSampled) perCovered(n) { it.inclusiveHits - it.runningInclusiveHits } else Double.NaN },
                ).filterKeys { it != PARENT_SHARE || with.none { i -> nodes[i][name]!!.any { it in pastFork[i] } } },  // past a fork: no part of the root
                with.size,
            )
        }
    }

    /** [f] summed over [nodes], at once: over the ticks a parent execution had one of them open. NaN if none did. */
    private fun perCovered(nodes: List<CoarseNode>, f: (CoarseNode) -> Long): Double {
        val covered = nodes.sumOf { it.coveredTicks }
        return if (covered == 0L) Double.NaN else nodes.sumOf(f).toDouble() / covered
    }

    /**
     * The fine labels [names], each over every coarse row it is in the own time of, per run: its calls
     * there, the walls of those rows added, and its own thread-time per call.
     */
    private fun sharedFineRows(names: Collection<String>): List<Row> = names.map { name ->
        val rows = runs.map { r -> r.coarseTree.flatMap { it.flatten() }.mapNotNull { n -> r.ownRowsOf(n)?.firstOrNull { it.name == name } } }
        val with = runs.indices.filter { rows[it].isNotEmpty() }
        // In the own time of a row past a fork: no part of the root's time.
        val pastAFork = runs.indices.any { i ->
            runs[i].coarseTree.flatMap { it.flatten() }.any { n -> n in pastFork[i] && runs[i].ownRowsOf(n)?.any { it.name == name } == true }
        }
        fun of(f: (List<Run.OwnRow>) -> Double) = Estimate(with.map { f(rows[it]) }.filter { !it.isNaN() })
        Row(
            name,
            mapOf(
                EXECUTIONS to of { r -> if (r.any { it.calls < 0 }) Double.NaN else r.sumOf { it.calls }.toDouble() },
                // A label called on a path and never sampled there counts at 0, in Wall and in Mean.
                WALL to of { r -> r.sumOf { it.wallNanos }.takeIf { it > 0 || r.any { o -> o.calls > 0 } } ?: Double.NaN },
                PARENT_SHARE to Estimate(with.map { i -> rootShare(i, rows[i].sumOf { it.wallNanos }) }.filter { !it.isNaN() }),
                MEAN to of { r ->
                    val called = r.filter { it.calls > 0 }
                    if (called.isEmpty()) Double.NaN
                    else called.sumOf { if (it.perCallNanos.isNaN()) 0.0 else it.perCallNanos * it.calls } / called.sumOf { it.calls }
                },
            ).filterKeys { it != PARENT_SHARE || !pastAFork },
            with.size,
            own = true,
        )
    }

    /** **The wall table**: one row per path, over the runs. */
    internal val wallTable: Table by lazy {
        val own = ArrayList<Row>()
        val rows = childrenOf(runs.map { it.coarseTree }).map { coarseRow(it, runs.map { null }, own) }
        // An operation under more than one parent: each row is its part under that parent alone, so the
        // tree never shows its whole, and a label spread over three walks reads smaller than one that
        // leads a single walk. Every row of it says how many parents it has, and its whole is a row of the
        // block under the table, sorted with the rest by Wall. With calls counted, every row the label
        // was called under counts, sampled or not, so the number of parents is exact.
        val wallRows = buildList {
            fun walk(r: Row) {
                if (!r.own) add(r)
                r.children.forEach { walk(it) }
            }
            rows.forEach { walk(it) }
        }
        val spread = (wallRows.groupBy { it.name }.values + own.groupBy { it.name }.values).filter { it.size > 1 }
        for (under in spread) under.forEach { it.parents = under.size }
        val shared = (sharedCoarseRows() + sharedFineRows(own.groupBy { it.name }.filterValues { it.size > 1 }.keys))
            .sortedByDescending { r -> r.figures[WALL]?.mean?.takeIf { !it.isNaN() } ?: 0.0 }
        val split = runs.any { r -> r.coarseTree.any { t -> t.flatten().any { r.ownRowsOf(it) == null && r.splitRowsOf(it).isNotEmpty() } } }
        Table(WALL_COLUMNS.filter { it !in ALLOCATION_COLUMNS || allocations }, rows, runs.size, WALL, shared, splitLeaves = split)
    }

    /** **The own table**: fine and coarse operations together, each by its own time, heaviest first. */
    internal val ownTable: Table by lazy {
        val rows = runs.map { r -> r.tableRows().associateBy { it.label } }
        val labels = rows.flatMap { it.keys }.distinct()
        fun inRuns(label: String) = rows.mapNotNull { it[label] }
        // A coarse operation with no own time is not a row: three rows of zeros at the bottom are not
        // digits. It is one line under the table, worded for what happened - all of its time was inside
        // other operations, which is the ordinary state of a span around labelled work.
        val contained = labels.filter { l -> inRuns(l).let { r -> r.all { it.coarse && it.hits == 0L && it.offOwnTicks <= 0L } && r.any { it.inclusiveHits > 0 } } }
        // Operations the sampler never caught are folded away rather than printed as a screen of
        // zeroes. Folded, not dropped: a *called* operation with no samples is a real finding, since it
        // means the label is on something too small to see.
        // An op that only waited on no thread has own time all the same, off thread: a row, with no thread-time.
        val (seen, unseen) = labels.filter { it !in contained }.partition { l -> inRuns(l).any { it.hits > 0 || it.offOwnTicks > 0 } }
        val table = seen.map { label ->
            // A label called but never sampled in a run is in it, at 0: a draw of a sampled count like
            // any other. Left out, only the runs it was lucky in remain, and the mean reads high.
            val present = runs.indices.filter { i -> rows[i][label]?.let { it.hits > 0 || it.calls > 0 } == true }
            fun of(f: (Run, Run.OperationRow) -> Double) = Estimate(present.map { f(runs[it], rows[it][label]!!) }.filter { !it.isNaN() })
            // A run whose long calls are within the noise does not know them, and is left out of the mean.
            fun long(f: (Run, Run.OperationRow) -> Double) = of { p, r -> if (r.longKnown) f(p, r) else Double.NaN }
            Row(
                rows[present.first()][label]!!.name,
                mapOf(
                    THREAD_SHARE to of { _, r -> r.shareOf() * 100 },
                    THREAD_TIME to of { p, r -> r.hits * p.sampleNanos },
                    CALLS to of { _, r -> r.calls.toDouble() },
                    PER_CALL to of { _, r -> r.perCallNanos() },
                    OWN_OFF_THREAD to of { p, r -> if (r.offOwnTicks < 0) Double.NaN else r.offOwnTicks * p.sampleNanos },
                    LONG_CALLS to long { _, r -> r.stuckInstances.toDouble() },
                    LONG_TIME to long { p, r -> r.stuckHits * p.sampleNanos },
                    LONGEST to long { p, r -> r.longestStuckTicks * p.sampleNanos },
                    WALL_TIME to of { p, r -> if (r.activeTicks < 0) Double.NaN else r.activeTicks * p.sampleNanos },
                    OWN_THREADS to of { _, r -> r.concurrency },
                    OWN_RUNNING to of { p, r -> if (p.stateSampled) r.running else Double.NaN },
                    OWN_BLOCKED to of { p, r -> if (p.stateSampled) r.concurrency - r.running else Double.NaN },
                    PEAK_THREADS to of { _, r -> r.peakThreads },
                    POOL to of { _, r -> r.pool },
                    // Time outside every operation was not called and has no peak or pool: its time, its clock time, and
                    // how many threads were in it at once while any was, running or blocked. A coarse op's executions are
                    // timed in the wall table, so the long calls of a fine op do not apply to it.
                ).let {
                    val row = rows[present.first()][label]!!
                    when {
                        row.name == Run.NO_OPERATION ->
                            it.filterKeys { c -> c == THREAD_SHARE || c == THREAD_TIME || c == WALL_TIME || c == OWN_THREADS || c == OWN_RUNNING || c == OWN_BLOCKED }
                        // Never on a thread: threads at once do not apply.
                        row.coarse && present.all { i -> rows[i][label]!!.hits == 0L } ->
                            it - setOf(LONG_CALLS, LONG_TIME, LONGEST, OWN_THREADS, OWN_RUNNING, OWN_BLOCKED, PEAK_THREADS)
                        row.coarse -> it - setOf(LONG_CALLS, LONG_TIME, LONGEST)
                        // A fine op never leaves its thread.
                        else -> it - OWN_OFF_THREAD
                    }
                },
                present.size,
                coarse = rows[present.first()][label]!!.coarse,
            )
        }
        Table(
            OWN_COLUMNS, table.sortedByDescending { it.figures[THREAD_TIME]!!.mean }, runs.size, THREAD_TIME,
            contained = contained.sortedByDescending { l -> inRuns(l).sumOf { it.inclusiveHits } }.map { inRuns(it).first().name },
            folded = unseen.map { l -> inRuns(l).let { r -> Unsampled(r.first().name, r.first().coarse, r.maxOf { it.calls }) } },
        )
    }

    /**
     * The full view's tables, made for each use and never kept: a column is as wide as its widest cell, and a cell's
     * width depends on the symbols of the render it is in - `+-` is two characters, `±` one.
     */
    internal val wallText: TableText get() = TableText(wallTable, WALL_TITLE, OP_HEAD, WALL_NAME_WIDTH)
    internal val ownText: TableText get() = TableText(ownTable, OWN_TITLE, OP_HEAD, OWN_NAME_WIDTH)

    /** The wall table as [view] writes it, with [lenses]. */
    private fun wallTextOf(view: View, lenses: Set<Lens>, f: Filtered<Row>): TableText =
        TableText(wallTable.with(f), WALL_TITLE, OP_HEAD, WALL_NAME_WIDTH, view, lenses, f.notShown, f.sharedNotShown)

    private fun ownTextOf(view: View, lenses: Set<Lens>, f: Filtered<Row>): TableText =
        TableText(ownTable.with(f), OWN_TITLE, OP_HEAD, OWN_NAME_WIDTH, view, lenses, f.notShown, f.sharedNotShown)

    /** This table with the rows [f] leaves it. */
    private fun Table.with(f: Filtered<Row>): Table = Table(columns, f.rows, runs, sortedBy, f.shared, splitLeaves, contained, folded)

    /** The widest table, for the rules around a report. */
    internal val pageWidth: Int get() = maxOf(wallText.width, ownText.width)

    private val overRuns: String get() = if (runs.size > 1) ". Each figure is the mean of the runs, with its 95% interval" else ""

    /**
     * The wall table with its keys, each once and next to the rows that need it.
     *
     * Wall time, not active: a span is two timestamps, and a request that sat through a 2.6 s
     * collection took 2.6 s longer. The pauses stay in - the caller waited for them - and the
     * `Paused` column says how much of each row they were. Taking them out would make a 9.07 s level
     * look like an 8.5 s one, and where they fell is itself a lead: the span that collects is the span
     * that allocated, or the one after it.
     *
     * The table is the tree, with no separate flat ranking. Inclusive time is monotone up a path, so
     * the heaviest operation anywhere is at the end of the first branch - the ranking holds.
     */
    internal fun StringBuilder.wallSection(
        view: View = View.FULL, text: TableText = wallText, lenses: Set<Lens> = emptySet(), filtered: Filtered<Row>? = null,
    ) {
        val paused = runs.any { it.pause.confirmedPausedIn(it.samplingSpanNanos) > 0 }
        appendLine()
        appendLine(
            // Wall time, so each row says what part of its parent it took: `branch` 88% of the request,
            // and the rest the request's own merge. Summed durations would read 988% of the parent
            // once a fork runs ten at a time. See Run.wallsOf.
            "$WALL_TITLE${sym.dash}$WALL_TIMED. An op is placed under its parent op" +
                    (if (paused) ". A pause counts in every op it interrupted" else "") + overRuns
        )
        fewRunsLines(runs.size).forEach { appendLine(it) }
        appendLine(lensesLine(view, wallTable.columns, lenses, offThread = wallTable.rows.any { anyOffThreadRow(it) }))
        filtered?.let { filterLine(it, diff = false) }?.let { appendLine(it) }
        with(text) { rows() }
        // An operation with more than one caller is a row under each, and those rows are its figures
        // under that caller alone. Its percentiles over everything are a different question - "how long
        // does a parse take" - and they are answered here, once, only when the question exists: right
        // under the tree, before the keys, so the whole sits next to its parts.
        if (wallTable.shared.isNotEmpty()) {
            appendLine(SHARED_HEADING)
            with(text) { shared() }
        }
        briefKeys(view, runs.size).forEach { appendLine(it) }
        if (filtered?.context == true) appendLine(FILTER_CONTEXT_NOTE)
        coarseKeys(view, lenses).forEach { appendLine(it) }
    }

    /**
     * What the wall table's rows need explained, each once and next to them. The brief view keeps only the keys to
     * what it shows: a closed lens's not, nor a `±` it does not print.
     */
    internal fun coarseKeys(view: View = View.FULL, lenses: Set<Lens> = emptySet()): List<String> = buildList {
        val full = view == View.FULL
        val latency = view.shows(Lens.LATENCY, lenses)
        val all = buildList {
            fun walk(r: Row) {
                add(r)
                r.children.forEach { walk(it) }
            }
            wallTable.rows.forEach { walk(it) }
        }
        val anyOwn = all.any { it.own }
        val parallelism = view.shows(Lens.PARALLELISM, lenses)
        val concurrency = view.shows(Lens.CONCURRENCY, lenses)
        if (concurrency) add(
            "  Working is the share of an op's time when something under it ran on a thread; Waiting is the rest, when nothing did." +
                    " Sequential is how much shorter its forks' waiting on no thread could be, at most, had they all waited together"
        )
        // A sum across the two kinds holds only on a row with no child ops, so the line comes with the first parent.
        if (all.any { r -> !r.own && r.children.any { !it.own } }) add(
            "  ${if (concurrency) "Concurrent, Executions" else "Executions"} and Per parent count the row's own executions;" +
                    " every other column includes its child ops" + (if (all.any { it.forked }) " and forks" else "") +
                    // A row's figures are its whole work; what the op did itself is in its rows marked -, the place a
                    // reader puzzled by a parent's figures looks for, so the line says where it is.
                    if (anyOwn) ", and the rows marked $SPLIT_MARK under it show its own part" else ""
        )
        if (wallTable.splitLeaves && anyOwn) add(
            "  Rows marked $SPLIT_MARK split their parent op's time by the innermost fine op. Each sample counts once, so they add up" +
                    " to 100%. A fine op with child ops shows only its own time"
        )
        if (!wallTable.splitLeaves && anyOwn) {
            // Each kind of - row this table has, and only those: a run with no fine op is told of none.
            val fine = all.any { it.own && it.name != UNLABELLED_ROW && it.name != OFF_THREAD_ROW }
            val kinds = listOfNotNull(
                "a fine op".takeIf { fine },
                "$SPLIT_MARK $UNLABELLED_ROW (on a thread, in no fine op)".takeIf { all.any { it.own && it.name == UNLABELLED_ROW } },
                "$SPLIT_MARK $OFF_THREAD_ROW (on no thread)".takeIf { all.any { it.own && it.name == OFF_THREAD_ROW } },
            )
            add(
                "  A row marked $SPLIT_MARK is part of its parent op's own time, outside the parent op's coarse child ops: " +
                        (if (kinds.size == 1) kinds[0] else kinds.dropLast(1).joinToString() + " or " + kinds.last()) +
                        (if (parallelism) ". Its Threads counts the threads that ran it at once in one execution of the parent op" else "") +
                        (if (fine) ". A fine op with child ops shows only its own time" else "")
            )
        }
        if (all.any { it.forked }) add(
            "  A row marked $FORK_MARK is a fork: an op that runs beside the op it sits under, its origin, not inside it: the first" +
                    " op of a strand made under the origin. No part of its time is the origin's, so it has no ${PARENT_SHARE.name}"
        )
        if (all.any { it.own && it.name == OFF_THREAD_ROW }) add(
            "  $SPLIT_MARK $OFF_THREAD_ROW is the parent op's own time on no thread: an execution waiting for a reply or for a free" +
                    " thread. Its forks do not change it, since they run beside it"
        )
        if (all.any { it.own && (it.figures[EXECUTIONS]?.n ?: 0) != 0 }) add(
            "  On a row marked $SPLIT_MARK, Executions is the op's calls at that place in the tree, and Per parent is its calls per" +
                    " execution of its parent op; both are counted. Mean is its thread-time per call, which is sampled. $UNKNOWN means" +
                    " the op was called there but never sampled"
        )
        if (allocations && view.shows(Lens.MEMORY, lenses)) add(
            "  Allocated is the bytes an op allocated, with its coarse child ops and every thread that worked under it, in all and" +
                    " per execution. The bytes are counted, not sampled. They are what the collector has to clear, not memory held" +
                    if (runs.size > 1) ". Over several runs, each figure is the mean of the runs that counted them" else ""
        )
        if (all.any { it.parents > 1 }) add(
            "  (N parents): the op has N parent ops and a row under each, with its part there. Its whole is in \"Under multiple parents\""
        )
        // Only where the block shows the column: past a fork no op has a share of its root op.
        if (wallTable.shared.any { it.figures[PARENT_SHARE] != null }) add(
            "  $ROOT_SHARE in \"Under multiple parents\" is the op's share of the Wall of " +
                    (wallTable.rows.map { it.name }.distinct().singleOrNull()?.let { "its root op, $it" } ?: "all root ops together") +
                    ", taken in each run" + if (runs.size > 1 && full) "; its interval is in percentage points" else ""
        )
        if (runs.size > 1) {
            add(
                "  % parent is the op's share of its parent op's Wall, taken in each run, so the speed of a run cancels out" +
                        if (full) "; its interval is in percentage points" else ""
            )
            if (latency) add("  Max is the mean of each run's longest execution, and a percentile is the mean of that percentile over the runs")
        }
        if (latency && all.any { r -> listOf(P50, P90, P99).any { r.figures[it]?.n == 0 } }) add("  ${percentilesNeedText()}")
    }

    /**
     * The own table with what is under it. Its heading names its time against the wall table's: a
     * coarse operation appears in both tables with different numbers - `request` at 5.03% of its own work
     * here and 99.6% including everything it contains above - and the headings say they are two questions.
     * It also says the clock the table is over: a thread-time is a sum over threads and `active` is the
     * span it was summed in, and on one thread the two figures match.
     */
    internal fun StringBuilder.ownSection(
        view: View = View.FULL, text: TableText = ownText, lenses: Set<Lens> = emptySet(), filtered: Filtered<Row>? = null,
    ) {
        val fine = ownTable
        // The active time is the header's `Active`, a figure with an interval: written by its rule, as everywhere.
        appendLine(
            "$OWN_TITLE${sym.dash}$OWN_TIMED, out of ${durationWithInterval(over { it.allHits * it.sampleNanos }, view)} of thread-time," +
                " summed over all known threads in ${durationWithInterval(over { it.activeNanos.toDouble() }, view)} of active time$overRuns"
        )
        if (fine.rows.isNotEmpty()) {
            fewRunsLines(runs.size).forEach { appendLine(it) }
            appendLine(lensesLine(view, fine.columns, lenses, offThread = fine.rows.any { (it.figures[OWN_OFF_THREAD]?.mean ?: 0.0) > 0.0 }))
            filtered?.let { filterLine(it, diff = false) }?.let { appendLine(it) }
            with(text) { rows() }
        }
        // A table with no rows is two rules around nothing. Say what happened instead: an empty
        // table is nearly always a run too short for the sampler to catch, and that is worth
        // naming rather than leaving the reader to infer from a blank.
        // It says "run for longer" and not "or lower tickMillis": below
        // MIN_TICKS_FOR_A_TABLE there is no step that rescues the run. Two ticks would need a step
        // of 0.04 ms to reach fifty, which measures the sampler rather than the program, and fifty
        // samples still says nothing. Lowering the step is real advice for an operation that is
        // called but never caught in a run long enough to be real - that case is the fold below.
        if (fine.rows.isEmpty()) {
            val ticks = runs.maxOf { it.ticks }
            appendLine(
                if (runs.all { it.labelledHits == 0L } && ticks < Run.MIN_TICKS_FOR_A_TABLE)
                    "  Nothing was sampled${sym.dash}$ticks ticks are too few for the sampler to catch anything; run for longer"
                else "  Nothing was sampled"
            )
        }
        if (fine.rows.isNotEmpty()) briefKeys(view, runs.size).forEach { appendLine(it) }
        fineNotes(view, lenses).forEach { appendLine(it) }
    }

    /** What is under the own table: the line on the Latency columns' threshold only where they are shown. */
    internal fun fineNotes(view: View = View.FULL, lenses: Set<Lens> = emptySet()): List<String> = buildList {
        val fine = ownTable
        if (fine.contained.isNotEmpty()) add(
            "  " + fine.contained.joinToString { it + STAR } +
                    (if (fine.contained.size == 1) ": a coarse op with no own time${sym.dash}every sample taken inside it fell in one of its child ops"
                    else ": coarse ops with no own time${sym.dash}every sample taken inside them fell in one of their child ops")
        )
        if (fine.folded.isNotEmpty()) {
            val called = fine.folded.filter { it.calls > 0 }
            // Named, in both branches: "1 operation never sampled" leaves the reader to work out
            // which of their labels it was, and on a short run — where this line fires most — the
            // answer is usually the whole point. Capped at four, since a run can fold twenty-five.
            fun names(ops: List<Unsampled>) = ops.take(4).joinToString { it.name + if (it.coarse) STAR else "" } + if (ops.size > 4) ", ${sym.ellipsis}" else ""
            // In the reader's words: what happened to them, not what the table did with them.
            val uncalled = fine.folded.filter { it.calls <= 0 }
            val parts = buildList {
                fun were(n: Int) = if (n == 1) "was" else "were"
                if (called.isNotEmpty()) add(
                    "${Run.plural(called.size.toLong(), "op")} ${were(called.size)} called but never sampled: " + names(called.sortedByDescending { it.calls })
                )
                if (uncalled.isNotEmpty()) add(
                    (if (called.isEmpty()) Run.plural(uncalled.size.toLong(), "op") else "${uncalled.size}") + " ${were(uncalled.size)} never called: " + names(uncalled)
                )
            }
            add("  " + parts.joinToString("; "))
        }
        // The marker, explained once and next to the rows that carry it. Not in the legend
        // alone: a star with no key is the reader's problem, and the key is one line.
        if (fine.rows.any { it.coarse } || fine.contained.isNotEmpty()) {
            add("  * marks a coarse op. Here it shows only its own time; its whole time is in the wall table above")
        }
        // A note and not a warning: it is the threshold `Long calls`, `Long time` and `Longest` are printed
        // against, so it belongs under the table that has those columns rather than in the warning section. The
        // floor stays over wall time on purpose: a pause inside a call stretches it past a tick, so GC
        // is a cause of a long call even though it is out of active time.
        if (view.shows(Lens.LATENCY, lenses)) add(
            String.format(
                Locale.ROOT,
                "  Long calls are calls longer than a tick. They hold %s of all thread-time in this run. Preemption and GC pauses alone" +
                        " could make that %s, so where an op's share is %s or less its long calls show $UNKNOWN: they cannot be told from the noise",
                percent(runs.map { it.stuckBaseline }.average() * 100), percent(runs.map { it.machineFloor }.average() * 100),
                percent(runs.map { it.machineFloor }.average() * 100)
            )
        )
    }

    /** Each run's tags, one map per run. */
    internal val tagMaps: List<Map<String, String>> get() = runs.map { it.tags }

    /** Each run's facts, one map per run that has any: a run saved without a setup does not say. */
    internal val setupMaps: List<Map<String, String>> get() = runs.filter { it.setup.facts.isNotEmpty() }.map { it.facts }

    /**
     * **Every warning about this profile**, worst first. The one place they come from: a report prints
     * them, and a diff prints them for each of its sides, because a diff is only as good as the two
     * profiles in it. Each run's own come up from [Run.warnings], one line for those that read the same.
     * [named] says whose they are, for a diff.
     *
     * What makes the interval mean something other than chance comes first, since every figure below
     * rests on it, and the runs' own after it. The line that the runs differ is one line however many
     * names it lists, and is in [Warnings.always].
     */
    internal fun warnings(named: Boolean = false): Warnings {
        // A profile whose runs all failed has none: its banner says so, and nothing else is printed.
        if (runs.isEmpty()) return Warnings()
        val where = if (named) " in '$name'" else ""
        val mixed = mixedNames(tagMaps) + mixedNames(setupMaps)
        return Warnings(
            intervalWarnings(where).map { it.text() } + mergeWarnings(runs.map { it.warnings() }, where).map { it.second },
            if (mixed.isEmpty()) emptyList() else listOf(Warning(Kind.RUNS_MIXED, words(where), words(mixed.joinToString(", "))).text()),
        )
    }

    /**
     * What makes the interval mean something other than chance, about the runs together: one run,
     * which has none; a clock that was not the same in all of them; runs of one JVM, which are not
     * independent. Before the runs' own warnings, since every figure rests on it.
     */
    private fun intervalWarnings(where: String): List<Warning> = buildList {
        if (runs.size == 1) add(Warning(Kind.ONE_RUN, words(name)))
        val clocks = runs.map { it.clock.mean }
        if (clocks.all { !it.isNaN() } && runs.all { it.clock.ofBase == runs[0].clock.ofBase }) {
            val lo = clocks.min()
            val hi = clocks.max()
            if (lo > 0 && (hi - lo) / lo > RUNS_CLOCK_SPREAD)
                add(Warning(Kind.CLOCK_MOVED, words(where), Gap.Range(lo, hi, runs[0].clock::format), words("across the runs")))
        }
        val shared = runs.mapNotNull { it.setup.jvm }.groupingBy { it }.eachCount().values.filter { it > 1 }.sum()
        if (shared > 0) add(
            Warning(Kind.RUNS_ONE_JVM, words(where), figure(shared.toDouble(), ::countText), figure(runs.size.toDouble(), ::countText))
        )
    }

    /**
     * The runs one by one: file, wall time, clock. The table a reader checks first: a run that stands
     * out, and whether its clock says why.
     */
    internal fun StringBuilder.runList(side: String = "", header: Boolean = true) {
        // A diff lists both sides' runs in one table, each line saying whose run it is.
        val indent = "              " + if (side.isEmpty()) "" else String.format(Locale.ROOT, "%-7s", side)
        if (header) appendLine(
            String.format(
                Locale.ROOT, "              %s%-4s %-28s %10s %11s", if (side.isEmpty()) "" else " ".repeat(7),
                "run", "file", "wall time", "CPU clock"
            ).trimEnd()
        )
        runs.forEachIndexed { i, p ->
            appendLine(
                String.format(
                    Locale.ROOT, "%s%-4d %-28s %10s %11s", indent, i + 1, files[i].fileName.toString(),
                    duration(p.samplingSpanNanos.toDouble()), p.clock.format(p.clock.mean)
                ).trimEnd()
            )
        }
    }

    /**
     * Reading what [Run.save] wrote: [load] a folder of runs and render it, or [diff] two.
     *
     * **A folder is the only thing read**, as it is the only thing written: one folder per profile,
     * every file in it one run. Choosing which runs count is done on the folder - a run not to count is
     * moved out - and not in the tool. One run renders too, with a warning saying its times have
     * no interval.
     */
    companion object {
        /**
         * The profile in [folder]: every `.tsr` file in it, a run each, oldest first. A missing folder, one with
         * no run, or a run it cannot read throws [IllegalArgumentException].
         */
        @JvmStatic
        fun load(folder: Path): Profile {
            Logo.once()
            require(java.nio.file.Files.isDirectory(folder)) {
                if (java.nio.file.Files.exists(folder)) "'$folder' is not a profile: a profile is a folder" else "no profile at '$folder': no such folder"
            }
            val files = RunStore.runs(folder)
            require(files.isNotEmpty()) { "no run in '$folder'" }
            // The folder's own name, also for `.` or a drive root, which have none as given.
            val name = folder.toAbsolutePath().normalize().let { (it.fileName ?: it).toString() }
            return Profile(name, files, files.map { Run.load(it) })
        }

        /**
         * [before] -> [after]: each side the mean of its runs, each change judged on its 95% interval once both have two.
         * [unicode], [view], [lenses] and [filter] as in [render]: brief by default, one line a row, every op shown.
         * A row passes [filter] when either side may, or its change may: `Filter.of("change(wall) <= -5%")`.
         */
        @JvmStatic
        @JvmOverloads
        fun diff(
            before: Profile, after: Profile, unicode: Boolean = false, view: View = View.BRIEF, lenses: Set<Lens> = emptySet(),
            filter: Filter = Filter.NONE,
        ): String = withSymbols(unicode) { diffText(before, after, view, lenses, filter) }.also { Logo.once() }
    }
}
