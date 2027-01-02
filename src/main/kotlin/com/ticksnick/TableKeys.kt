package com.ticksnick

/** A key's form in the pattern of a [Filter]'s condition and of a [Sort]'s key: `wall.time`, `own.perCall`. */
internal const val KEY_PATTERN = "[A-Za-z0-9.]+"

/** A [Sort]'s key as written: a key or `change(key)`. */
private val SORT_KEY = Regex("""^\s*(?:change\(\s*($KEY_PATTERN)\s*\)|($KEY_PATTERN))\s*$""")

/** **The two tables, as a key names them**: `wall` the wall table, as a tree or flat, `own` the own table. */
internal enum class TableName(val key: String, val title: String, val columns: List<Column>) {
    WALL_TABLE("wall", "the wall table", WALL_COLUMNS),
    OWN_TABLE("own", "the own table", OWN_COLUMNS);

    /** [c]'s key in this table. */
    fun keyOf(c: Column): String = "$key.${c.key}"
}

/** A key read: [column] of [table]. */
internal class TableKey(val table: TableName, val column: Column)

/**
 * **[key] as a column of a table**, the one rule for a [Filter] and a [Sort]: the table's name, a dot, the column's
 * [Column.key]. A key always names its table, since the two share columns. One it does not know throws, with what to write.
 */
internal fun tableKey(key: String): TableKey {
    val name = key.substringBefore('.')
    val table = TableName.entries.firstOrNull { it.key == name }
    if ('.' !in key) {
        if (table != null) throw IllegalArgumentException("'$key' is a table: name its column too, such as `$key.time`")
        val written = TableName.entries.flatMap { t -> t.columns.filter { it.key == key }.map { "`${t.keyOf(it)}`" } }
        if (written.isNotEmpty()) throw IllegalArgumentException("'$key' does not say which table: write ${written.joinToString(" or ")}")
    }
    if (table == null) throw IllegalArgumentException("'$key' is not a key: write a table, `wall` or `own`, and its column, such as `wall.time` or `own.calls`")
    val column = table.columns.firstOrNull { it.key == key.substringAfter('.') }
        ?: throw IllegalArgumentException("'$key' is not a key: ${table.title}'s are ${table.columns.joinToString { table.keyOf(it) }}")
    return TableKey(table, column)
}

/**
 * **What a report's rows are sorted by**, largest first. Off by default, [NONE]: the wall table by its `Wall`, the own
 * table by its `Thread-time`, and in a diff by how much that changed.
 *
 * `Sort.by("wall.mean")` sorts the wall table by its `Mean`, `Sort.by("wall.p99", "own.calls")` both tables; in a diff
 * `Sort.by("change(wall.mean)")` puts what changed most first, up or down. A key is the table, `wall` or `own`, and its column, as
 * in a [Filter]; each table takes one, and a table with none keeps its order. In the tree the ops under one parent op are
 * sorted; the flat wall table ranks all of them. An unknown figure, `?`, comes after the known ones, and an empty cell last.
 */
class Sort private constructor(internal val keys: List<SortKey>) {

    /** The keys as written, joined with `and`. */
    override fun toString(): String = keys.joinToString(" and ") { it.text }

    /** What sorts [table], null for its own order. */
    internal fun of(table: TableName): SortKey? = keys.firstOrNull { it.table == table }

    companion object {
        /** No sort asked for: each table in its own order. */
        @JvmField
        val NONE: Sort = Sort(emptyList())

        /**
         * A sort by [keys], one for each table at most. Throws [IllegalArgumentException] on a key it does not know, or on two
         * for one table.
         */
        @JvmStatic
        fun by(vararg keys: String): Sort {
            val read = keys.map { parseSortKey(it) }
            for ((table, of) in read.groupBy { it.table })
                if (of.size > 1) throw IllegalArgumentException("${table.title} can be sorted by one key, not by ${of.joinToString(" and ") { "`${it.text}`" }}")
            return Sort(read)
        }
    }
}

/** One key of a [Sort]: [column] of [table], or with [change] its change in a diff. */
internal class SortKey(val text: String, val table: TableName, val column: Column, val change: Boolean)

private fun parseSortKey(text: String): SortKey {
    val m = SORT_KEY.matchEntire(text) ?: throw IllegalArgumentException("'$text' is not a sort key: write one such as `wall.mean`, or `change(wall.mean)` in a diff")
    val change = m.groupValues[1]
    val key = tableKey(change.ifEmpty { m.groupValues[2] })
    return SortKey(text.trim(), key.table, key.column, change.isNotEmpty())
}

/** What sorts [table] with [columns], when it can: a change only in a diff, and a column only where the table has it. */
internal fun Sort.applied(table: TableName, columns: List<Column>, diff: Boolean): SortKey? =
    of(table)?.takeIf { it.column in columns && (diff || !it.change) }

/** The line under a table's heading when the sort asked for cannot be done, with why; null when it can, or none was. */
internal fun sortLine(sort: Sort, table: TableName, columns: List<Column>, diff: Boolean): String? {
    val asked = sort.of(table) ?: return null
    if (sort.applied(table, columns, diff) != null) return null
    return "Sort: ${asked.text} is not applied here: " + if (asked.change && !diff) "a profile has no change" else "this table has no ${asked.column.name}"
}

/** Where a figure stands that is not known, and one that is not there: after every known one, none of which is negative. */
private const val RANK_UNKNOWN = -1.0
private const val RANK_BLANK = -2.0

/** [r]'s place by [c]: its figure, or where one stands that prints `?` or blank. */
private fun rank(r: Row, c: Column): Double {
    val f = r.figures[c] ?: return RANK_BLANK
    return if (ruledText(c, r).first == UNKNOWN) RANK_UNKNOWN else f.mean
}

/** [r]'s place by [key]: after's figure, before's where after has no row; or how much it changed, an op on one side only by all of its figure. */
private fun rank(r: DiffRow, key: SortKey): Double {
    val c = key.column
    if (!key.change) return rank((r.after ?: r.before)!!, c)
    val sides = listOfNotNull(r.before, r.after).map { rank(it, c) }
    if (sides.any { it < 0 }) return sides.min()
    if (sides.size == 1) return sides[0]
    return if (r.change(c)!!.unknown(c)) RANK_UNKNOWN else kotlin.math.abs(sides[1] - sides[0])
}

/** [rows] by [c], largest first, and the rows under each of them; rows that do not differ keep their order. */
internal fun sortedRows(rows: List<Row>, c: Column): List<Row> =
    rows.map { it.with(sortedRows(it.children, c), it.notShown) }.sortedByDescending { rank(it, c) }

internal fun sortedDiffRows(rows: List<DiffRow>, key: SortKey): List<DiffRow> =
    rows.map { DiffRow(it.before, it.after, sortedDiffRows(it.children, key), it.notShown) }.sortedByDescending { rank(it, key) }
