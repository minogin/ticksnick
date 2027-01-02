package com.ticksnick

import java.util.Locale
import kotlin.math.abs

/** How far from its op's mean a percentile or the largest must be to be written: this many times more, or less. */
internal const val AI_SPREAD = 2.0

/** Between two cells of a line, and before the facts after them. A name has single spaces only, so the cells can be told apart. */
private const val CELL = "  "
private const val FACTS = "   "

/** One thread, one execution at a time: what is assumed when nothing is said. */
private val USUAL_ONE = setOf("1.0", "1.00")

private val OWN_CELLS = listOf(THREAD_TIME, THREAD_SHARE, CALLS, PER_CALL)
private val WALL_CELLS = listOf(WALL, PARENT_SHARE, EXECUTIONS, MEAN)
private val SPREAD = listOf(P50, P90, P99, MAX)

/** The columns this view does not have, by where they are. */
private const val AI_LEFT_OUT = "Not in this view: Per parent, Wall-time, Peak threads (--view full)"

/**
 * **A report and a diff for an AI agent** ([View.AI]): every lens at once, as text with no columns to fill. An op is one line,
 * its main figures in the same order on each, and after them the facts that are not usual, each by its name. What is left out
 * is left out by a rule, said on top, so that a fact that is not there is an answer too:
 * - a row whose time is small ([smallAgainst]): its name stays, in a line with the others;
 * - a part of an op's time - blocked, off thread, paused, waiting - under [SMALL_FIGURE] of that op's time;
 * - a percentile or the largest within [AI_SPREAD] times of the mean: the executions are alike;
 * - one thread, and one execution at a time.
 *
 * Every figure is written as in the other views ([ruledText]). The [words] used are explained once, by their columns' meanings.
 *
 * @param columns the columns of both tables, of either side: what no run counted, as allocations, is not in them.
 */
internal class AiText(columns: List<Column>) {
    private val ownFacts = OWN_FACTS.filter { it in columns }
    private val wallFacts = WALL_FACTS.filter { it in columns }
    private val words = LinkedHashSet<Column>()

    private fun word(c: Column): String = c.name.lowercase(Locale.ROOT).also { words += c }

    /** What the words used mean, a line each, in the tables' order: for after the rows are written. */
    fun meanings(): List<String> = (OWN_COLUMNS + WALL_COLUMNS).filter { it in words }.distinctBy { it.name }
        .map { "${it.name.lowercase(Locale.ROOT)}: ${it.meaning}" }

    // --- one profile ---

    /** [c] on [r] with its interval, `-` where the column does not apply. */
    private fun full(c: Column, r: Row?): String =
        ruledText(c, r).let { (v, i) -> if (v.isEmpty()) "-" else if (i.isEmpty()) v else "$v $i" }

    /** [c] on [r] without the interval of a certain figure; null where the column does not apply. */
    private fun short(c: Column, r: Row?): String? = ruledText(c, r).first.ifEmpty { null }

    /** The main figures: a time with its interval, which a change is later judged against; a share goes with its time. */
    private fun cells(columns: List<Column>, r: Row): List<String> = columns.map { c -> if (c.form.percentage) short(c, r) ?: "-" else full(c, r) }

    /** [c], a part of the time [whole] of [r], or null when it is 0, does not apply, or is under [SMALL_FIGURE] of it. */
    private fun part(c: Column, whole: Column, r: Row?): String? {
        val f = r?.figures?.get(c) ?: return null
        if (f.n == 0) return UNKNOWN
        if (f.mean == 0.0) return null
        val of = r.figures[whole]?.takeIf { it.n > 0 }?.mean ?: Double.NaN
        return if (f.smallAgainst(of)) null else short(c, r)
    }

    /** [c] on [r], a percentile or the largest, or null when it is near the mean or the op has too few executions for it. */
    private fun spread(c: Column, r: Row?): String? {
        val f = r?.figures?.get(c) ?: return null
        val mean = r.figures[MEAN]?.takeIf { it.n > 0 }?.mean ?: return null
        if (f.n == 0 || f.unknown()) {
            val needed = when (c) { P50 -> executionsNeeded(0.50); P90 -> executionsNeeded(0.90); P99 -> executionsNeeded(0.99); else -> 1L }
            return UNKNOWN.takeIf { (r.figures[EXECUTIONS]?.mean ?: 0.0) >= needed }
        }
        val half = if (f.half.isNaN()) 0.0 else f.half
        return if (f.mean - half > mean / AI_SPREAD && f.mean + half < mean * AI_SPREAD) null else short(c, r)
    }

    /** A figure whose usual value is one: null when it is. */
    private fun notOne(c: Column, r: Row?): String? = short(c, r)?.takeIf { it !in USUAL_ONE }

    /** A figure that is left out at 0 and when small. */
    private fun notSmall(c: Column, r: Row?): String? {
        val f = r?.figures?.get(c) ?: return null
        return if (f.n > 0 && f.mean == 0.0 || smallText(c, r) != null) null else short(c, r)
    }

    /** What [r] says of [c] besides its cells, by the rules of this view; null when it says nothing. */
    private fun fact(c: Column, r: Row?): String? = when (c) {
        BLOCKED_TIME, OWN_OFF_THREAD -> part(c, THREAD_TIME, r)
        // Unknown where preemption alone could make it, which is most ops: written only when it is not.
        LONG_CALLS, LONG_TIME, LONGEST -> if (part(LONG_TIME, THREAD_TIME, r).let { it == null || it == UNKNOWN }) null else short(c, r)
        PAUSED -> part(c, WALL, r)
        P50, P90, P99, MAX -> spread(c, r)
        OWN_THREADS, THREADS, IN_FLIGHT -> notOne(c, r)
        RUNNING -> short(c, r)?.takeIf { it != UNKNOWN && it != short(THREADS, r) }
        FORK_WORK, BUSIEST_THREAD -> short(c, r)
        else -> notSmall(c, r)
    }

    private fun facts(columns: List<Column>, r: Row): List<String> = buildList {
        val unknown = ArrayList<Column>()
        for (c in columns) {
            val text = fact(c, r) ?: continue
            if (text == UNKNOWN) unknown += c else add("${word(c)} $text")
        }
        // All that is not known in one place, so that a row does not repeat the mark.
        if (unknown.isNotEmpty()) add(unknown.joinToString(", ") { word(it) } + " $UNKNOWN")
        if (r.slowest.isNotEmpty()) add("slowest: " + r.slowest.joinToString(", ") { "${duration(it.nanos.toDouble())} ${it.key}" })
    }

    private fun nameOf(r: Row, runs: Int, shared: Boolean = false): String {
        val said = listOfNotNull("${r.parents} parents".takeIf { !shared && r.parents > 1 }, "${r.present} of $runs runs".takeIf { r.present < runs })
        return markOf(r.own, r.forked) + r.name + if (said.isEmpty()) "" else " (${said.joinToString()})"
    }

    private fun line(depth: Int, name: String, cells: List<String>, facts: List<String>): String =
        " ".repeat(depth) + name + CELL + cells.dropLastWhile { it == "-" }.joinToString(CELL) + if (facts.isEmpty()) "" else FACTS + facts.joinToString(CELL)

    /** The own table's rows, and those under `(no op)`. */
    fun StringBuilder.ownRows(rows: List<Row>, runs: Int, depth: Int = 0) {
        val never = rows.filter { it.figures[CALLS]?.let { c -> c.n > 0 && c.mean == 0.0 } == true }
        val small = (rows - never.toSet()).filter { ownSmall(it) }
        for (r in rows - never.toSet() - small.toSet()) {
            appendLine(line(depth, nameOf(r, runs), cells(OWN_CELLS, r), facts(ownFacts, r)))
            ownRows(r.children, runs, depth + 1)
            notShown(depth + 1, r.notShown)
        }
        if (small.isNotEmpty()) {
            val limit = small.firstNotNullOfOrNull { smallText(THREAD_TIME, it) }
            appendLine(" ".repeat(depth) + "${small.size} more" + (limit?.let { ", each $it" } ?: "") + ": " + small.joinToString(", ") { it.name + counted(CALLS, it) })
        }
        if (never.isNotEmpty()) appendLine(" ".repeat(depth) + "never called: " + never.joinToString(", ") { it.name })
    }

    private fun ownSmall(r: Row?): Boolean = r != null && (smallText(THREAD_TIME, r) != null || r.figures[THREAD_TIME]?.let { it.n > 0 && it.mean == 0.0 } == true)

    /** Whether [r] is small in its parent op: a fork runs beside it and is no part of it, and nor is what such a row holds. */
    private fun wallSmall(r: Row?): Boolean =
        r != null && !holdsFork(r) && (smallText(PARENT_SHARE, r) != null || r.figures[PARENT_SHARE]?.let { it.n > 0 && it.mean == 0.0 } == true)

    /** Whether a row on one side only is no news: small, or a part of its parent op that is not known. */
    private fun littleToSay(r: Row?): Boolean =
        wallSmall(r) || r != null && r.own && !holdsFork(r) && (smallText(WALL, r) != null || short(WALL, r) == UNKNOWN)

    private fun holdsFork(r: Row): Boolean = r.forked || r.children.any { holdsFork(it) }

    private fun below(r: Row): Int = r.children.sumOf { 1 + below(it) }

    /** ` 419,159` after a folded row's name, or nothing when it has no count. */
    private fun counted(c: Column, r: Row): String = short(c, r)?.takeIf { it != UNKNOWN }?.let { " $it" } ?: ""

    /** The wall table's rows, each under its parent op one space further in, or with [shared] those of the block under the tree. */
    fun StringBuilder.wallRows(rows: List<Row>, runs: Int, depth: Int = 0, shared: Boolean = false) {
        val small = rows.filter { wallSmall(it) }
        for (r in rows - small.toSet()) {
            appendLine(line(depth, nameOf(r, runs, shared), cells(WALL_CELLS, r), facts(wallFacts, r)))
            wallRows(r.children, runs, depth + 1)
            notShown(depth + 1, r.notShown)
        }
        if (small.isNotEmpty()) appendLine(
            " ".repeat(depth) + "${small.size} more, each under 1%: " +
                    small.joinToString(", ") { it.name + counted(EXECUTIONS, it) + below(it).let { n -> if (n > 0) " (with $n inside)" else "" } }
        )
    }

    fun StringBuilder.notShown(depth: Int, names: List<String>) {
        if (names.isNotEmpty()) appendLine(" ".repeat(depth) + "not shown: " + names.joinToString(", "))
    }

    // --- a diff ---

    /** Whether [c] is known to have moved on [r]. With one run on a side nothing is known, and a change over [SMALL_CHANGE] counts. */
    private fun moved(c: Column, r: DiffRow): Boolean {
        val change = r.change(c) ?: return false
        if (change.unknownSide || change.delta == 0.0) return false
        change.judged(c)?.let { return it.verdict == Verdict.MOVED }
        if (change.half.isNaN()) return change.relative.isNaN() || abs(change.relative) > SMALL_CHANGE
        // From 0, or from about 0: no percentage, so judged on the figures.
        return Judged(change.delta, change.half, 0.0).direction
    }

    /** `10.9s -> 2.47s (-67..-88%)`; one value when nothing in it differs. */
    private fun arrow(c: Column, r: DiffRow): String {
        val b = short(c, r.before) ?: "-"
        val a = short(c, r.after) ?: "-"
        val change = changeText(c, r, View.FULL)
        if (b == a && (change == "=" || change.isEmpty())) return b
        return "$b ${sym.arrow} $a" + if (change.isEmpty()) "" else " ($change)"
    }

    /**
     * The facts that moved, where either side would say them in a report. Of how many threads or executions were inside at once not a
     * small change ([Judged.small]): it is known to the last percent, and would bring nearly every op into the diff.
     */
    private fun changes(columns: List<Column>, r: DiffRow): List<String> =
        columns.filter { c -> moved(c, r) && !(c in AT_ONCE && r.change(c)?.judged(c)?.small == true) && (fact(c, r.before).known() || fact(c, r.after).known()) }.map { "${word(it)} ${arrow(it, r)}" }

    private fun String?.known(): Boolean = this != null && this != UNKNOWN

    private fun oneSided(r: DiffRow, cells: List<Column>): String {
        val side = (r.before ?: r.after)!!
        val inside = if (r.before != null) below(side) else 0
        return (if (r.before != null) "gone, was " else "new, ") + cells.map { short(it, side) ?: "-" }.dropLastWhile { it == "-" }.joinToString(CELL) +
                if (inside > 0) " (with $inside inside)" else ""
    }

    private fun diffName(r: DiffRow, shared: Boolean = false): String {
        val parents = maxOf(r.before?.parents ?: 0, r.after?.parents ?: 0)
        return markOf(r.own, r.forked) + r.name + if (!shared && parents > 1) " ($parents parents)" else ""
    }

    /** The own table's rows: those that moved, and the others named with both sides. */
    fun StringBuilder.ownDiffRows(rows: List<DiffRow>) {
        val small = rows.filter { (it.before == null || ownSmall(it.before)) && (it.after == null || ownSmall(it.after)) }
        val still = ArrayList<DiffRow>()
        for (r in rows - small.toSet()) {
            if (r.before == null || r.after == null) {
                appendLine(r.name + CELL + oneSided(r, OWN_DIFF_CELLS))
                continue
            }
            val facts = changes(ownFacts, r)
            if (facts.isEmpty() && OWN_DIFF_CELLS.none { moved(it, r) }) still += r
            else appendLine(line(0, r.name, OWN_DIFF_CELLS.map { arrow(it, r) }, facts))
        }
        if (still.isNotEmpty()) appendLine("${still.size} more, no change seen: " + still.joinToString(", ") { "${it.name} ${arrow(THREAD_TIME, it)}" })
        if (small.isNotEmpty()) appendLine(
            "${small.size} more, small on both sides: " + small.joinToString(", ") { it.name + if (it.before == null) " (new)" else if (it.after == null) " (gone)" else "" }
        )
    }

    /**
     * The wall table's rows that moved, and the ops around them: of an op that is gone one line, whatever was inside it. Returns how
     * many rows are not written.
     */
    fun StringBuilder.wallDiffRows(rows: List<DiffRow>, depth: Int = 0, shared: Boolean = false): Int {
        var left = 0
        for (r in rows) {
            if (r.before == null || r.after == null) {
                if (littleToSay(r.before ?: r.after)) { left += 1 + below((r.before ?: r.after)!!); continue }
                appendLine(" ".repeat(depth) + diffName(r, shared) + CELL + oneSided(r, WALL_DIFF_CELLS))
                if (r.before == null) left += wallDiffRows(r.children, depth + 1)
                continue
            }
            val facts = changes(wallFacts, r)
            val own = !(wallSmall(r.before) && wallSmall(r.after)) && (facts.isNotEmpty() || WALL_DIFF_CELLS.any { moved(it, r) })
            val inside = StringBuilder()
            val hidden = inside.wallDiffRows(r.children, depth + 1)
            left += hidden
            if (own || inside.isNotEmpty()) {
                appendLine(line(depth, diffName(r, shared), WALL_DIFF_CELLS.map { arrow(it, r) }, facts))
                append(inside)
            } else left++
            notShown(depth + 1, r.notShown)
        }
        return left
    }

    companion object {
        private val OWN_FACTS = listOf(BLOCKED_TIME, OWN_OFF_THREAD, OWN_THREADS, LONG_CALLS, LONG_TIME, LONGEST)
        private val WALL_FACTS = SPREAD + listOf(
            IN_FLIGHT, WAITING, WAIT_EFFICIENCY, PAUSED, THREADS, RUNNING, FORK_WORK, BUSIEST_THREAD, ALLOCATED, ALLOCATED_PER_EXECUTION,
        )
        private val AT_ONCE = setOf(OWN_THREADS, THREADS, RUNNING, IN_FLIGHT)
        private val OWN_DIFF_CELLS = OWN_CELLS - THREAD_SHARE
        private val WALL_DIFF_CELLS = WALL_CELLS - PARENT_SHARE

        /** What silence means, on top of a report. */
        val LEFT_OUT = listOf(
            "What a row does not say: blocked time, off thread, paused, waiting are under 1% of the op's time; p50, p90, p99, max are within " +
                    "${fixed(AI_SPREAD, 0)}x of its mean, or it ran too few times for one; thread load and concurrent are 1; long calls could be preemption.",
            "x +-5%: 95% interval. x alone: known within 20%. a..b: loose, between the two. ?: unknown, measured too little. " +
                    "Marks: - a fine op or a part of the op's own time, > a fork. $AI_LEFT_OUT",
        )

        /** The same of a diff. */
        val DIFF_LEFT_OUT = listOf(
            "before -> after (change). -20..-36%: it moved, the 95% interval of the change. =: within 5%. ?: unknown, within the noise. a..b: a loose figure.",
            "What a row does not say did not move, or its change is not known, or it is small on both sides: blocked time, off thread, paused, waiting under 1% of the op's time. $AI_LEFT_OUT",
        )
    }
}

/** The warnings as this view writes them: a line each, marked, its further lines under it; capped as in the other views. */
internal fun StringBuilder.aiWarnings(warnings: Warnings) {
    fun print(w: String) = w.lines().forEachIndexed { i, l -> appendLine((if (i == 0) "! " else "  ") + l.trim()) }
    warnings.ranked.take(MAX_WARNINGS).forEach(::print)
    if (warnings.ranked.size > MAX_WARNINGS) appendLine("! ${sym.ellipsis} and ${warnings.ranked.size - MAX_WARNINGS} more")
    warnings.always.forEach(::print)
}
