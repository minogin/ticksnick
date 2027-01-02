package com.ticksnick

import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.sqrt

/** The header lines' columns at their narrowest: before, after, the change in time, in percent. Wider sides widen them all. */
private const val HEADER_SIDE = 7
private const val HEADER_ABSOLUTE = 22
private const val HEADER_RELATIVE = 16

/** A change from [before] to [after] as a fraction of [before]: the one rule for it. NaN from 0, which no fraction describes. */
internal fun relativeChange(before: Double, after: Double): Double = if (before == 0.0) Double.NaN else (after - before) / before

/**
 * The change of one figure between two profiles: after's mean of its runs minus before's, and the
 * half-width of its 95% interval by Welch's t, which does not assume the two sides spread alike. A
 * side with one run has no spread, so the change has no interval. A side is small by [smallAgainst] its own whole.
 */
internal class Change(val before: Estimate, val after: Estimate, private val beforeSmall: Boolean = false, private val afterSmall: Boolean = false) {
    val delta: Double = after.mean - before.mean

    private val a = before.variance / before.n
    private val b = after.variance / after.n

    /** Welch-Satterthwaite, rounded down: fewer degrees of freedom, a wider interval. */
    private val degrees: Int = if (a + b == 0.0) 0 else floor((a + b) * (a + b) / (a * a / (before.n - 1) + b * b / (after.n - 1))).toInt().coerceAtLeast(1)

    val half: Double = when {
        before.n < 2 || after.n < 2 -> Double.NaN
        a + b == 0.0 -> 0.0
        else -> t95(degrees) * sqrt(a + b)
    }

    /**
     * Whether a side is not known, and so neither is the change. A small side is: size comes before certainty, and a figure of
     * practically 0 says enough to tell that seconds of waiting are gone. Two small ones that are not known say nothing.
     */
    val unknownSide: Boolean get() =
        before.unknown() && (!beforeSmall || afterSmall) || after.unknown() && (!afterSmall || beforeSmall)

    /** Whether before is about 0 and not known closer, so that no percentage of it means anything. */
    val fromAboutZero: Boolean get() = beforeSmall && before.unknown()

    val relative: Double get() = relativeChange(before.mean, after.mean)
    val relativeHalf: Double get() = if (before.mean == 0.0) Double.NaN else half / before.mean
}

/** A fraction as a signed percentage, `-21%`, `+2.4%`: a change with no interval ([unjudgedChange]). */
internal fun signedPercent(f: Double): String = if (f.isNaN()) "" else unjudgedChange(f * 100, "%")

/**
 * [before] -> [after] as text. The banner of each side's failed runs leads; a side whose runs all failed
 * has no profile, so the diff is the banners and nothing else.
 */
internal fun diffText(
    before: Profile, after: Profile, view: View = View.FULL, lenses: Set<Lens> = emptySet(), filter: Filter = Filter.NONE,
    sort: Sort = Sort.NONE, wallFlat: Boolean = false,
): String =
    if (before.runs.isEmpty() || after.runs.isEmpty()) before.failedBanner(named = true) + after.failedBanner(named = true)
    else ProfileDiff(before, after, view, lenses, filter, sort, wallFlat).render()

/**
 * **Two profiles compared**: each side a folder of runs (see [Profile]), each figure the mean of its
 * side's runs, and the change, with its 95% interval once both sides have two. Operations are matched
 * by name and coarse rows by path.
 *
 * **Calls are the check.** An operation that got faster at the same call count is faster; one with
 * fewer calls did less work, which is a different finding, and the column says `=` when the two agree
 * so that the exception stands out.
 *
 * [view] is what the two tables show, with the [lenses] opened, as in [Profile.render]; every other line is the same
 * in every view. [filter] is which rows, as in [Profile.render]: a row passes when either side may, or its change may.
 * [sort] is their order, and [wallFlat] the wall table's form, as in [Profile.diff].
 */
internal class ProfileDiff(
    val before: Profile, val after: Profile, private val view: View = View.FULL, private val lenses: Set<Lens> = emptySet(),
    filter: Filter = Filter.NONE, private val sort: Sort = Sort.NONE, private val wallFlat: Boolean = false,
) {
    private val wallBefore = before.wallTableOf(wallFlat)
    private val wallAfter = after.wallTableOf(wallFlat)
    private val wallColumns = (wallBefore.columns + wallAfter.columns).distinct()
    private val ownColumns = (before.ownTable.columns + after.ownTable.columns).distinct()
    private val wallSort = sort.applied(TableName.WALL_TABLE, wallColumns, diff = true)
    private val ownSort = sort.applied(TableName.OWN_TABLE, ownColumns, diff = true)

    private fun List<DiffRow>.by(key: SortKey?): List<DiffRow> = if (key == null) this else sortedDiffRows(this, key)

    private val wallFiltered = filterDiffRows(
        filter, TableName.WALL_TABLE, wallColumns, paired(wallBefore.rows, wallAfter.rows).by(wallSort), paired(wallBefore.shared, wallAfter.shared).by(wallSort),
    )

    /** What moved most on top, whether it went up or down, unless a sort says otherwise. */
    private val ownFiltered = filterDiffRows(
        filter, TableName.OWN_TABLE, ownColumns,
        paired(before.ownTable.rows, after.ownTable.rows).sortedByDescending { r ->
            fun time(row: Row?) = row?.figures?.get(THREAD_TIME)?.mean?.takeIf { !it.isNaN() } ?: 0.0
            abs(time(r.after) - time(r.before))
        }.by(ownSort),
        emptyList(),
    )

    private val wallText = DiffText(
        wallBefore, wallAfter, wallFiltered.rows, wallFiltered.shared, wallTitle(wallFlat), OP_HEAD, WALL_NAME_WIDTH, wallSort?.column ?: WALL, view, lenses,
        wallFiltered.notShown, wallFiltered.sharedNotShown, asked(wallSort, wallFiltered),
    )
    private val ownText = DiffText(
        before.ownTable, after.ownTable, ownFiltered.rows, emptyList(), OWN_TITLE, OP_HEAD, OWN_NAME_WIDTH, ownSort?.column ?: THREAD_TIME, view, lenses,
        ownFiltered.notShown, asked = asked(ownSort, ownFiltered),
    )
    private val width = maxOf(wallText.width, ownText.width)

    /** The columns a sort and a filter are by: shown in every view. */
    private fun asked(key: SortKey?, f: Filtered<DiffRow>): Set<Column> = (listOfNotNull(key?.column) + f.applied.map { it.column }).toSet()

    /** What the rows are sorted by, as a table's heading says it. */
    private fun sortedText(key: SortKey): String = if (key.change) "the change of ${key.column.name}" else "${key.column.name} after"

    // Only with both sides over runs: a side of one run leaves the change no interval, and fewRunsLines says so instead.
    private val overRuns = if (before.runs.size > 1 && after.runs.size > 1) ". Each side is the mean of its runs, and each change has its 95% interval" else ""
    private val fewRuns = fewRunsLines(before.runs.size, after.runs.size)

    /** What each side's long calls are told from, and how much they are in all: the end of `Long time`'s line. */
    private fun longCallsNoise(): String =
        ", ${before.longCallsShare()} of all thread-time before and ${after.longCallsShare()} after. $UNKNOWN where they hold ${before.longCallsFloor()} of the op's" +
                " or less before, ${after.longCallsFloor()} after: $LONG_CALLS_NOISE"

    private fun Profile.wallTime() = Estimate(runs.map { it.samplingSpanNanos.toDouble() })
    private fun Profile.active() = Estimate(runs.map { it.activeNanos.toDouble() })
    private fun Profile.paused() = Estimate(runs.map { it.pause.confirmedPausedIn(it.samplingSpanNanos).toDouble() })
    private fun Profile.tree() = runs.map { it.coarseTree }
    private fun Profile.described() = if (runs.size == 1) "1 run" else "${runs.size} runs"

    /** A header line's side, by its rule in either view, as every figure with an interval is ([durationWithInterval]). */
    private fun side(e: Estimate, whole: Double): String = durationWithInterval(e, view, whole)

    /** A header line's parts, laid out together by [headerLines] so the lines' columns agree whatever a side's form. */
    private class HeaderLine(val key: String, val before: String, val after: String, val absolute: String, val relative: String, val suffix: String)

    /**
     * A header line, before -> after and the change in time and in percent: `?` from or to an unknown side, `=` when
     * equal, signed values with no interval; else judged once, on its percentage of before - the time over before, so
     * the two always agree - and written in both by [Judged.text]. From a before of 0 no percentage: judged on the time.
     */
    private fun header(key: String, b: Estimate, a: Estimate, suffix: String = "", wholes: Pair<Double, Double> = Double.NaN to Double.NaN): HeaderLine {
        val c = Change(b, a, b.smallAgainst(wholes.first), a.smallAgainst(wholes.second))
        fun line(absolute: String, relative: String) = HeaderLine(key, side(b, wholes.first), side(a, wholes.second), absolute, relative, suffix)
        // Not knowing a side is not knowing the change.
        if (c.unknownSide) return line(UNKNOWN, UNKNOWN)
        if (b.mean == a.mean) return line("=", "=")
        if (c.half.isNaN()) return line(unjudgedDuration(c.delta), signedPercent(c.relative))
        val r = c.relative * 100
        val h = c.relativeHalf * 100
        val percent = b.mean > 0 && !c.fromAboutZero
        val judged = if (percent) Judged(r, h, 100.0) else Judged(c.delta, c.half, 0.0)
        // Runs that agree on each side give an interval of 0: known exactly, one value with its arrow in either view.
        val exact = c.half == 0.0
        return line(
            judged.text(view, { durationChangeValue(c.delta) }, { if (exact) durationChangeValue(c.delta) else durationChangeRange(c.delta - c.half, c.delta + c.half) }),
            if (percent) judged.text(view, { percentChangeValue(r, "%") }, { if (exact) percentChangeValue(r, "%") else percentChangeRange(maxOf(-100.0, r - h), r + h, "%") }) else "",
        )
    }

    /** The header lines, each column as wide as its widest cell: a side may be `6.34s ±5.0%` or `0.75..2.1s`. */
    private fun StringBuilder.headerLines(lines: List<HeaderLine>) {
        val before = maxOf(HEADER_SIDE, lines.maxOf { it.before.length })
        val after = maxOf(HEADER_SIDE, lines.maxOf { it.after.length })
        val absolute = maxOf(HEADER_ABSOLUTE, lines.maxOf { it.absolute.length })
        val relative = maxOf(HEADER_RELATIVE, lines.maxOf { it.relative.length })
        for (l in lines) appendLine(
            row(
                l.key, (l.before.padStart(before) + " ${sym.arrow} " + l.after.padEnd(after) + "  " + l.absolute.padEnd(absolute) +
                        " " + l.relative.padEnd(relative) + " " + l.suffix).trimEnd()
            )
        )
    }

    fun render(): String = if (view == View.AI) renderAi() else buildString {
        append(before.failedBanner(named = true, width = width))
        append(after.failedBanner(named = true, width = width))
        appendLine("=".repeat(width))
        appendLine(row("Diff", "${before.name} (${before.described()}) ${sym.arrow} ${after.name} (${after.described()})"))
        warningsSection(warnings())
        factDiffLines(before.tagMaps, after.tagMaps, before.setupMaps, after.setupMaps)
        if (overRuns.isNotEmpty()) appendLine(row("", "Each side is the mean of its runs, each run in its own JVM. Each change is judged by its 95% interval (Welch's t)"))
        with(before) { runList("before") }
        with(after) { runList("after", header = false) }
        headerLines(buildList {
            add(header("Wall time", before.wallTime(), after.wallTime()))
            add(header("  Active", before.active(), after.active()))
            // No line without a pause on either side: `Paused 0.00ns -> 0.00ns +0.00ns` says nothing.
            if (before.paused().mean > 0 || after.paused().mean > 0) add(
                header("  Paused", before.paused(), after.paused(), wholes = before.wallTime().mean to after.wallTime().mean)
            )
        })
        clock()
        bothSides("Cores", before.coresText(), after.coresText())
        bothSides("Sampling", before.samplingText(), after.samplingText())
        // The tree first, as in the report: the shape, then the own-time detail.
        if (before.runs.any { it.coarseTree.isNotEmpty() } || after.runs.any { it.coarseTree.isNotEmpty() }) {
            appendLine()
            appendLine(
                "${wallTitle(wallFlat)}${sym.dash}$WALL_TIMED. " +
                        (if (wallFlat) "$FLAT_ROWS. An op is matched between the sides by its name"
                        else "An op is matched between the sides by its place in the tree: its parent op, that op's parent op, up to the root op") +
                        (wallSort?.let { ", and " + (if (wallFlat) "the rows" else "the ops under one parent op") + " are sorted by ${sortedText(it)}" } ?: "") + overRuns
            )
            fewRuns.forEach { appendLine(it) }
            appendLine(lensesLine(view, wallText.allColumns, lenses))
            filterLine(wallFiltered, diff = true, tree = !wallFlat)?.let { appendLine(it) }
            sortLine(sort, TableName.WALL_TABLE, wallColumns, diff = true)?.let { appendLine(it) }
            with(wallText) { rows() }
            if (wallFiltered.shared.isNotEmpty() || wallFiltered.sharedNotShown.isNotEmpty()) {
                appendLine(SHARED_HEADING)
                with(wallText) { shared() }
            }
            if (wallFiltered.context) appendLine(FILTER_CONTEXT_NOTE)
            wallKeys(wallText, view, lenses).forEach { appendLine(it) }
        }
        appendLine()
        appendLine("$OWN_TITLE${sym.dash}$OWN_TIMED. An op is matched between the sides by its name, and the rows are sorted by ${ownSort?.let { sortedText(it) } ?: "the change"}$overRuns")
        fewRuns.forEach { appendLine(it) }
        appendLine(lensesLine(view, ownText.allColumns, lenses))
        filterLine(ownFiltered, diff = true, tree = false)?.let { appendLine(it) }
        sortLine(sort, TableName.OWN_TABLE, ownColumns, diff = true)?.let { appendLine(it) }
        with(ownText) { rows() }
        if (ownFiltered.context) appendLine(FILTER_CONTEXT_NOTE)
        ownKeys(ownText, view, lenses, longCallsNoise()).forEach { appendLine(it) }
        appendLine()
        bothSides("Sampled", before.sampledText(), after.sampledText())
        appendLine("-".repeat(width))
        with(after.runs[0]) { renderLegend() }
        appendLine("=".repeat(width))
    }

    /** The diff as [View.AI] writes it: what moved and the ops around it, the others named. */
    private fun renderAi(): String = buildString {
        append(before.failedBanner(named = true, width = FAILED_WIDTH))
        append(after.failedBanner(named = true, width = FAILED_WIDTH))
        appendLine("diff: ${before.name} (${before.described()}) ${sym.arrow} ${after.name} (${after.described()})")
        factsDiffLine(before.tagMaps, after.tagMaps, all = true).takeIf { it.isNotEmpty() }?.let { appendLine("tags: $it") }
        if (before.setupMaps.isNotEmpty() && after.setupMaps.isNotEmpty())
            factsDiffLine(before.setupMaps, after.setupMaps, all = false, SETUP_WHEN_ABSENT).takeIf { it.isNotEmpty() }?.let { appendLine("setup: $it") }
        fun header(name: String, l: HeaderLine) =
            appendLine("$name: ${l.before} ${sym.arrow} ${l.after}" + listOf(l.absolute, l.relative).filter { it.isNotEmpty() }.distinct().joinToString(", ", " (", ")"))
        header("wall time", header("", before.wallTime(), after.wallTime()))
        header("active", header("", before.active(), after.active()))
        if (before.paused().mean > 0 || after.paused().mean > 0)
            header("paused", header("", before.paused(), after.paused(), wholes = before.wallTime().mean to after.wallTime().mean))
        val clocks = clockMean(before) to clockMean(after)
        if (!clocks.first.isNaN() || !clocks.second.isNaN())
            appendLine("CPU clock: ${before.runs[0].clock.format(clocks.first)} ${sym.arrow} ${after.runs[0].clock.format(clocks.second)}")
        before.coresText()?.let { appendLine("cores before: $it") }
        after.coresText()?.let { appendLine("cores after: $it") }
        aiWarnings(warnings(ofBefore = false))
        before.warnings(named = true).let { it.ranked.size + it.always.size }.takeIf { it > 0 }
            ?.let { appendLine("(${Run.plural(it.toLong(), "warning")} about before: see its own report)") }
        fewRuns.forEach { appendLine(it) }
        val ai = AiText(ownColumns + wallColumns)
        val own = buildString { with(ai) { ownDiffRows(ownFiltered.rows) } }
        var left = 0
        val wall = buildString { left = with(ai) { wallDiffRows(wallFiltered.rows) } }
        // A fine op's total is in the own table; an op timed by its executions has its whole only here.
        val shared = buildString { left += with(ai) { wallDiffRows(wallFiltered.shared.filter { !it.own }, 1, shared = true) } }
        appendLine()
        (AiText.DIFF_LEFT_OUT + ai.meanings()).forEach { appendLine(it) }
        appendLine()
        appendLine("OPS: own thread-time, sorted by ${ownSort?.let { sortedText(it) } ?: "the change"}")
        filterLine(ownFiltered, diff = true, tree = false)?.let { appendLine(it) }
        sortLine(sort, TableName.OWN_TABLE, ownColumns, diff = true)?.let { appendLine(it) }
        appendLine("op  time  calls  each")
        append(own)
        with(ai) { notShown(0, ownFiltered.notShown) }
        if (wall.isEmpty() && shared.isEmpty() && left == 0) return@buildString
        appendLine()
        appendLine((if (wallFlat) "WALL" else "TREE") + ": wall time with child ops, only what moved and the ops around it")
        filterLine(wallFiltered, diff = true, tree = !wallFlat)?.let { appendLine(it) }
        sortLine(sort, TableName.WALL_TABLE, wallColumns, diff = true)?.let { appendLine(it) }
        appendLine("op  time  executions  mean")
        append(wall)
        with(ai) { notShown(0, wallFiltered.notShown) }
        if (shared.isNotEmpty()) append("$SHARED_HEADING\n$shared")
        if (left > 0) appendLine("${Run.plural(left.toLong(), "more row")}: not seen to move, not known, or under 1% of the parent op")
    }

    /** A line of the report that is about the run, not the program: one line per side. */
    private fun StringBuilder.bothSides(key: String, b: String?, a: String?) {
        if (b == null && a == null) return
        appendLine(row(key, "before  ${b ?: UNKNOWN}"))
        appendLine(row("", "after   ${a ?: UNKNOWN}"))
    }

    private fun clockMean(r: Profile) = r.runs.map { it.clock.mean }.filter { !it.isNaN() }.let { if (it.isEmpty()) Double.NaN else it.average() }

    private fun StringBuilder.clock() {
        val b = clockMean(before)
        val a = clockMean(after)
        if (b.isNaN() && a.isNaN()) return
        appendLine(row("CPU clock", "${before.runs[0].clock.format(b)} ${sym.arrow} ${after.runs[0].clock.format(a)} (the mean of each side's runs)"))
    }

    /**
     * What makes the change mean something other than the code's: printed on top, see [warningsSection].
     * The diff's own first, then each side's, which name their side: one run on a side is one of them. Without [ofBefore] those of
     * before alone are left out.
     */
    private fun warnings(ofBefore: Boolean = true): Warnings {
        val own = mutableListOf<Warning>()
        val b = clockMean(before)
        val a = clockMean(after)
        val ofBase = (if (!a.isNaN()) after else before).runs[0].clock.ofBase
        if (!a.isNaN() && !b.isNaN() && (before.runs + after.runs).all { it.clock.ofBase == ofBase } && maxOf(a, b) > minOf(a, b) * (1 + CLOCK_MOVED))
            own += Warning(
                Kind.CLOCK_BETWEEN_SIDES, words(before.runs[0].clock.format(b)), words(after.runs[0].clock.format(a)),
                figure(maxOf(a, b) / minOf(a, b) - 1, ::shareText),
            )
        own += allocationsWarnings(before.runs, after.runs)
        val sides = (if (ofBefore) before.warnings(named = true) else Warnings()) + after.warnings(named = true)
        return Warnings(own.map { it.text() } + sides.ranked, sides.always)
    }
}
