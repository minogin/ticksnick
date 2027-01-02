package com.ticksnick

/** The comparisons a condition may make, longest first so that `>=` is not read as `>`. */
private val OPERATORS = listOf(">=", "<=", ">", "<")

/** A condition as written: a key or `change(key)`, a comparison, a number and its unit. */
private val CONDITION = Regex("""^\s*(?:change\(\s*($KEY_PATTERN)\s*\)|($KEY_PATTERN))\s*(>=|<=|>|<)\s*(-?[0-9]+(?:\.[0-9]+)?)\s*([A-Za-z%]*)\s*$""")

/** The units of a time, in nanoseconds. */
private val TIME_UNITS = mapOf("ns" to 1.0, "us" to 1e3, "ms" to 1e6, "s" to 1e9)

/** The units of an amount of memory, in bytes, as the report writes them ([bytes]). */
private val BYTE_UNITS = mapOf("B" to 1.0, "KB" to 1024.0, "MB" to 1048576.0, "GB" to 1073741824.0, "TB" to 1099511627776.0)

/**
 * **Which rows a report shows**: conditions you write, each naming a measure by its key and comparing it with a
 * bound. Off by default, [NONE]: every op is shown. Every condition must hold.
 *
 * `Filter.of("wall.time >= 100ms")` shows the ops whose Wall is 100 ms or more; `Filter.of("change(wall.time) <= -5%")`,
 * in a diff, those whose Wall fell by 5% or more. A row is shown when it may pass: when either end of its 95% interval
 * passes, and in a diff when either side does. A parent op stays while a child op of it is shown, and every row
 * left out is named where it would have been, so nothing goes unseen.
 *
 * A key is a table, `wall` or `own`, and its column: `wall.time` is `Wall`, `own.time` is `Thread-time`, `wall.share` and
 * `own.share` are `% parent` and `Thread-time%`, `own.perCall` is `Thread-time per call`, and any other is the column's heading in
 * one word, such as `wall.waitEfficiency`. A condition is for the table it names; the other one keeps its rows. The
 * bound is in the figure's unit: a time (`ns`, `us`, `ms`, `s`), bytes (`B`, `KB`, `MB`, `GB`, `TB`), `%` for a share, none
 * for a count. A change's is in `%` of before, and a share's in points, `pp`.
 */
class Filter private constructor(internal val conditions: List<Condition>) {

    /** The conditions as written, joined with `and`. */
    override fun toString(): String = conditions.joinToString(" and ") { it.text }

    companion object {
        /** No filter: every op is shown. */
        @JvmField
        val NONE: Filter = Filter(emptyList())

        /**
         * A filter of [conditions], every one of which must hold. Throws [IllegalArgumentException] on a condition it
         * cannot read, with what it expected.
         */
        @JvmStatic
        fun of(vararg conditions: String): Filter = Filter(conditions.map { parseCondition(it) })
    }
}

/**
 * One condition of a [Filter]: the figure of [table]'s [column], or with [change] its change in a diff, compared by [op]
 * with [bound] - nanoseconds for a time, percent for a change, points for a share's.
 */
internal class Condition(val text: String, val table: TableName, val column: Column, val change: Boolean, val op: String, val bound: Double) {

    /** Whether an interval `low..high` may pass: `>=` and `>` on its upper end, `<=` and `<` on its lower one. */
    fun mayPass(low: Double, high: Double): Boolean = when (op) {
        ">=" -> high >= bound
        ">" -> high > bound
        "<=" -> low <= bound
        else -> low < bound
    }

    /** Whether [e] may pass; a figure that is not there does not. One run is the interval of its one value. */
    fun passes(e: Estimate?): Boolean {
        if (e == null || e.n == 0 || e.mean.isNaN()) return false
        val half = if (e.half.isNaN()) 0.0 else e.half
        return mayPass(e.mean - half, e.mean + half)
    }

    /** Whether the change [c] may pass, in percent of before, a share's in points; none, or one from 0 in percent, does not. */
    fun passes(c: Change?): Boolean {
        if (c == null) return false
        val points = column.form.percentage
        val middle = if (points) c.delta else c.relative * 100
        if (middle.isNaN()) return false
        val half = (if (points) c.half else c.relativeHalf * 100).let { if (it.isNaN()) 0.0 else it }
        return mayPass(middle - half, middle + half)
    }
}

/** [text] as a [Condition], or why it is not one. */
internal fun parseCondition(text: String): Condition {
    val m = CONDITION.matchEntire(text) ?: throw IllegalArgumentException(
        "'$text' is not a filter condition: write a key, a comparison and a bound, such as `wall.time >= 100ms` or `change(wall.time) <= -5%`"
    )
    val changeKey = m.groupValues[1]
    val key = changeKey.ifEmpty { m.groupValues[2] }
    val named = tableKey(key)
    val form = named.column.form
    val op = m.groupValues[3]
    check(op in OPERATORS)
    val number = m.groupValues[4].toDouble()
    val unit = m.groupValues[5]
    fun wrong(what: String): Nothing = throw IllegalArgumentException(what)
    val bound = when {
        changeKey.isNotEmpty() && form.percentage ->
            if (unit == "pp") number else wrong("`change($key)` is in percentage points: give its bound in pp, such as `change($key) <= -5pp`")
        changeKey.isNotEmpty() -> if (unit == "%") number else wrong("`change($key)` is in % of before: give its bound in %, such as `change($key) <= -5%`")
        form == Form.TIME -> number * (TIME_UNITS[unit] ?: wrong("`$key` is a time: give its bound in ns, us, ms or s, such as `$key >= 100ms`"))
        form == Form.BYTES -> number * (BYTE_UNITS[unit] ?: wrong("`$key` is in bytes: give its bound in B, KB, MB, GB or TB, such as `$key >= 10MB`"))
        form.percentage -> if (unit == "%") number else wrong("`$key` is a share: give its bound in %, such as `$key >= 5%`")
        else -> if (unit.isEmpty()) number else wrong("`$key` is a number: give its bound without a unit, such as `$key >= 2`")
    }
    return Condition(text.trim(), named.table, named.column, changeKey.isNotEmpty(), op, bound)
}

/** A row's name as a list of what is not shown gives it: a coarse op with its mark, and how many rows went with it. */
private fun hiddenName(name: String, starred: Boolean, below: Int): String =
    name + (if (starred) STAR else "") + if (below > 0) " (with ${Run.plural(below.toLong(), "row")} below it)" else ""

/** How many rows are under [r], at every depth. */
private fun below(r: Row): Int = r.children.sumOf { 1 + below(it) }

private fun below(r: DiffRow): Int = r.children.sumOf { 1 + below(it) }

/**
 * **A filter's work on one table**: the conditions that apply to it, the rows it shows, and what it left out. A
 * condition applies to the [table] it names, when that has its measure, and a change only in a diff.
 */
internal class Filtered<R>(
    val table: TableName,
    val applied: List<Condition>,
    val notApplied: List<Condition>,
    val rows: List<R>,
    val notShown: List<String>,
    val shared: List<R>,
    val sharedNotShown: List<String>,
    val hidden: Int,
    val context: Boolean,
)

/** [rows] and [shared] of a report's table with [columns], as [filter] leaves them. */
internal fun filterRows(filter: Filter, table: TableName, columns: List<Column>, rows: List<Row>, shared: List<Row>): Filtered<Row> {
    val applied = filter.conditions.filter { it.table == table && !it.change && it.column in columns }
    val notApplied = filter.conditions - applied.toSet()
    if (applied.isEmpty()) return Filtered(table, applied, notApplied, rows, emptyList(), shared, emptyList(), 0, false)
    var hidden = 0
    var context = false
    fun passes(r: Row) = applied.all { it.passes(r.figures[it.column]) }
    fun names(dropped: List<Row>) = dropped.map { hiddenName(it.name, it.starred, below(it)) }.also { hidden += it.size }
    fun prune(r: Row): Row? {
        val kept = r.children.associateWith { prune(it) }
        val shown = kept.values.filterNotNull()
        val pass = passes(r)
        if (!pass && shown.isEmpty()) return null
        if (!pass) context = true
        return r.with(shown, names(r.children.filter { kept[it] == null }))
    }
    val top = rows.associateWith { prune(it) }
    val topNotShown = names(rows.filter { top[it] == null })
    val sharedShown = shared.filter { passes(it) }
    return Filtered(table, applied, notApplied, top.values.filterNotNull(), topNotShown, sharedShown, names(shared - sharedShown.toSet()), hidden, context)
}

/** [rows] and [shared] of a diff's table with [columns], as [filter] leaves them: a row passes when either side may. */
internal fun filterDiffRows(filter: Filter, table: TableName, columns: List<Column>, rows: List<DiffRow>, shared: List<DiffRow>): Filtered<DiffRow> {
    val applied = filter.conditions.filter { it.table == table && it.column in columns }
    val notApplied = filter.conditions - applied.toSet()
    if (applied.isEmpty()) return Filtered(table, applied, notApplied, rows, emptyList(), shared, emptyList(), 0, false)
    var hidden = 0
    var context = false
    fun passes(r: DiffRow) = applied.all { c ->
        if (c.change) c.passes(r.change(c.column))
        else c.passes(r.before?.figures?.get(c.column)) || c.passes(r.after?.figures?.get(c.column))
    }
    fun names(dropped: List<DiffRow>) = dropped.map { hiddenName(it.name, it.starred, below(it)) }.also { hidden += it.size }
    fun prune(r: DiffRow): DiffRow? {
        val kept = r.children.associateWith { prune(it) }
        val shown = kept.values.filterNotNull()
        val pass = passes(r)
        if (!pass && shown.isEmpty()) return null
        if (!pass) context = true
        return DiffRow(r.before, r.after, shown, names(r.children.filter { kept[it] == null }))
    }
    val top = rows.associateWith { prune(it) }
    val topNotShown = names(rows.filter { top[it] == null })
    val sharedShown = shared.filter { passes(it) }
    return Filtered(table, applied, notApplied, top.values.filterNotNull(), topNotShown, sharedShown, names(shared - sharedShown.toSet()), hidden, context)
}

/**
 * **The filter's line under a table's heading**, none without a filter: the conditions applied as written and how
 * many rows they left out, each named under its parent op in the [tree] and at its end in any other table; and those that
 * do not apply here, with why.
 */
internal fun filterLine(f: Filtered<*>, diff: Boolean, tree: Boolean): String? {
    if (f.applied.isEmpty() && f.notApplied.isEmpty()) return null
    val where = if (tree) "under its parent op" else "at the end of the table"
    val parts = buildList {
        if (f.applied.isNotEmpty()) {
            val conditions = f.applied.joinToString(" and ") { it.text }
            add(
                if (f.hidden == 0) "Filter: $conditions. Every row passes"
                else if (f.hidden == 1) "Filter: $conditions. 1 row is not shown; it is named $where"
                else "Filter: $conditions. ${Run.plural(f.hidden.toLong(), "row")} are not shown; each is named $where"
            )
        }
        for (c in f.notApplied) add(
            "Filter: ${c.text} is not applied here: " +
                    if (c.table != f.table) "it is about ${c.table.title}" else if (c.change && !diff) "a profile has no change" else "this table has no ${c.column.name}"
        )
    }
    return parts.joinToString("; ")
}

/** The note under a filtered table when it keeps a parent op that does not pass. */
internal const val FILTER_CONTEXT_NOTE = "  A parent op that does not pass the filter is shown while one of its child ops does"

/** The line naming what a filter left out under one parent op, at [depth]: the rows of the next depth. */
internal fun notShownLine(depth: Int, names: List<String>): String = "  ".repeat(depth) + "not shown: " + names.joinToString(", ")
