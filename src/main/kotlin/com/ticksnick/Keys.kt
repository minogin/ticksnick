package com.ticksnick

/** The gap between a key and what it means, in the list under a table. */
private const val KEY_GAP = "   "

/** One line of the list under a table: a form, a mark or a column as the table writes it, and what it means. */
private class Key(val sign: String, val meaning: String)

/**
 * **The list under a table, a report's or a diff's: the one rule for what it explains.** Every form of a figure, every mark of a row and
 * every column that the table shows has one line, and nothing it does not show has any. A column carries its line
 * ([Column.meaning]), so none can be added without one.
 *
 * @param tables the table as printed, a filter's rows left out; a diff's two sides, before and after.
 * @param rowKeys the lines on its rows.
 * @param grouped whether its columns differ in whose work they hold ([Covers]), as the wall table's do.
 * @param more what a column's line ends with, where that comes from the runs.
 * @param diff the diff's table, for the lines on its changes; null in a report.
 */
private fun keysUnder(
    tables: List<Table>, view: View, lenses: Set<Lens>, rowKeys: List<Key>, grouped: Boolean, more: Map<Column, String>,
    diff: DiffText?,
): List<String> {
    val columns = shownIn(view, diff?.allColumns ?: tables.single().columns, lenses, diff?.asked ?: tables.single().asked)
    val flat = tables.any { it.flat }
    val blocks = buildList {
        add("Figures" to figureKeys(tables, columns.filter { diff == null || diff.showsSides(it) }, view))
        if (diff != null) add("Changes" to changeKeys(diff.changes(), view, tables.all { it.runs > 1 }))
        add("Rows" to rowKeys + (if (diff == null) presentKeys(tables.single()) else listOfNotNull(diff.runsShown()?.let { Key(it, "how many runs of each side have the row; its figures come from them") })))
        fun keys(of: List<Column>) = of.flatMap { c ->
            if (flat && c === PARENT_SHARE) listOfNotNull(rootShareKey(tables))
            else listOfNotNull(
                Key(c.name, (if (flat && c === EXECUTIONS) "how many times the op ran" else c.meaning) + more[c].orEmpty()),
                rootShareKey(tables).takeIf { c === PARENT_SHARE },
            )
        }
        if (grouped) for (covers in Covers.entries) add("Columns, ${covers.title}" to keys(columns.filter { it.covers == covers }))
        else add("Columns" to keys(columns))
    }.filter { it.second.isNotEmpty() }
    val width = blocks.maxOf { (_, keys) -> keys.maxOf { it.sign.length } }
    return blocks.flatMap { (title, keys) -> listOf("  $title") + keys.map { "    " + it.sign.padEnd(width) + KEY_GAP + it.meaning } }
}

/** Every row of the table, the block under it included. */
private fun Table.allRows(): List<Row> = buildList {
    fun walk(r: Row) {
        add(r)
        r.children.forEach { walk(it) }
    }
    rows.forEach { walk(it) }
    addAll(shared)
}

/**
 * The forms the figures of [columns] are written in ([ruledText]). A plain figure has no line with one run: there it does
 * not mean certain, and the line over the table says so ([fewRunsLines]).
 */
private fun figureKeys(tables: List<Table>, columns: List<Column>, view: View): List<Key> {
    val certain = "${Math.round(CERTAIN * 100)}%"
    val cells = tables.flatMap { it.allRows() }.flatMap { r -> columns.map { c -> Triple(c, r, ruledText(c, r)) } }.filter { (_, _, text) -> text.first.isNotEmpty() }
    val small = cells.any { (c, r, _) -> smallText(c, r) != null }
    val rest = cells.filter { (c, r, _) -> smallText(c, r) == null }.map { it.third }
    val range = rest.any { ".." in it.first }
    val plain = rest.filter { it.first != UNKNOWN && ".." !in it.first }
    return buildList {
        if (tables.all { it.runs > 1 }) {
            if (view == View.BRIEF) {
                if (plain.isNotEmpty()) add(Key("3.4", "certain: its 95% interval is within $certain of it"))
            } else {
                if (plain.any { it.second.isEmpty() }) add(Key("3.4", "the same in every run"))
                if (plain.any { it.second.isNotEmpty() }) add(Key("3.4 ${sym.plusMinus}5.0%", "certain: the figure and its 95% interval, within $certain of it"))
            }
            if (range) add(Key("2.2..7.0", "loose: the two ends of its 95% interval"))
        }
        if (small) add(Key("${sym.less}1%", "small, practically 0: under ${Math.round(SMALL_FIGURE * 100)}% of what it is a part of"))
        if (rest.any { it.first == UNKNOWN }) add(Key(UNKNOWN, "unknown: measured too little; more runs or more executions would give it"))
    }
}

/**
 * The forms a diff's changes are written in ([Judged.text]), [texts] every one it prints. With a side of one run
 * ([overRuns] false) a change has no interval, and the line over the table says so: only its unit has a line.
 */
private fun changeKeys(texts: List<String>, view: View, overRuns: Boolean): List<Key> = buildList {
    val moved = texts.filter { it != "=" && it != UNKNOWN }
    if (overRuns) {
        if (moved.any { ".." !in it }) add(
            if (view == View.BRIEF) Key("-40%", "certain: its 95% interval is within ${Math.round(CERTAIN * 100)}% of it; or small: under ${Math.round(SMALL_CHANGE * 100)}% of before")
            else Key("-40%", "exact: the runs of each side agree")
        )
        if (moved.any { ".." in it }) add(Key("-20..-36%", "it moved: the two ends of its 95% interval, the least first"))
    }
    if ("=" in texts) add(Key("=", if (overRuns) "it did not move: the same, or within ${Math.round(SMALL_CHANGE * 100)}% of before" else "the same"))
    if (UNKNOWN in texts) add(Key(UNKNOWN, if (overRuns) "unknown: within the noise between runs; more runs would show it" else "unknown: a side's figure is unknown"))
    if (moved.any { it.endsWith("pp") }) add(Key("pp", "percentage points, for a share: from 14% to 20% is 6pp"))
}

/** A row only some runs have, written as the table's first one is. */
private fun presentKeys(table: Table): List<Key> =
    listOfNotNull(table.allRows().firstOrNull { it.present < table.runs }?.let {
        Key("(${it.present} of ${table.runs} runs)", "only these runs have the row, and its figures come from them")
    })

/** `% root`, where the block under the wall table or the flat one shows it: past a fork no op has a share of its root op. */
private fun rootShareKey(tables: List<Table>): Key? {
    if (tables.none { t -> (if (t.flat) t.rows else t.shared).any { it.figures[PARENT_SHARE] != null } }) return null
    val root = tables.flatMap { t -> t.flatRoots ?: t.rows.map { it.name } }.distinct().singleOrNull()
    return Key(ROOT_SHARE, (if (tables.any { it.flat }) "" else "under \"Under multiple parents\": ") + "the op's share of the Wall of " + (root?.let { "its root op, $it" } ?: "all root ops together"))
}

/** The list under a report's wall table. */
internal fun wallKeys(table: Table, view: View, lenses: Set<Lens>): List<String> = wallKeys(listOf(table), view, lenses, null)

/** The list under a diff's wall table. */
internal fun wallKeys(diff: DiffText, view: View, lenses: Set<Lens>): List<String> = wallKeys(diff.sides(), view, lenses, diff)

private fun wallKeys(tables: List<Table>, view: View, lenses: Set<Lens>, diff: DiffText?): List<String> {
    val all = tables.flatMap { it.allRows() }
    if (tables.any { it.flat }) {
        val rows = buildList {
            if (all.any { !it.own }) add(Key("op", "a coarse op"))
            if (all.any { it.own }) add(Key("$SPLIT_MARK op", "a fine op: Executions counts its calls, and its times are sampled"))
        }
        return keysUnder(tables, view, lenses, rows, grouped = true, more = emptyMap(), diff)
    }
    // A run saved without own time: its - rows are the op's samples split by label, and nothing else.
    val split = tables.filter { it.splitLeaves }.flatMap { it.allRows() }
    val measured = tables.filter { !it.splitLeaves }.flatMap { it.allRows() }
    fun part(name: String) = measured.any { it.own && !it.forked && it.name == name }
    val rows = buildList {
        if (all.any { r -> r.children.any { !it.own && !it.forked } }) add(Key("op", "a child coarse op: it runs inside the op above it"))
        if (split.any { it.own && !it.forked }) add(Key("$SPLIT_MARK op", "the time of the op above it, split by the innermost fine op"))
        else if (measured.any { it.own && !it.forked && it.name !in SAMPLED_ROWS })
            add(Key("$SPLIT_MARK op", "a child fine op: Executions counts its calls, and its times are sampled" +
                    if (measured.any { r -> r.own && r.children.isNotEmpty() }) ". Inside another fine op its calls are not counted apart" else ""))
        if (all.any { it.forked && !(it.own && it.name == UNLABELLED_ROW) }) add(Key("$FORK_MARK op", "a fork: it runs beside the op above it, so it has no ${PARENT_SHARE.name}"))
        if (all.any { it.forked && it.own && it.name == UNLABELLED_ROW })
            add(Key("$FORK_MARK $UNLABELLED_ROW", "a fork's work in no op: your code you can label, or a library's"))
        if (part(UNLABELLED_ROW)) add(Key("$SPLIT_MARK $UNLABELLED_ROW", "the op's own time on a thread, in no child op, coarse or fine"))
        if (part(OFF_THREAD_ROW)) add(Key("$SPLIT_MARK $OFF_THREAD_ROW", "the op's own time on no thread: it waited for a reply or for a free thread, or its thread was in another strand"))
        if (part(PAUSED_ROW)) add(Key("$SPLIT_MARK $PAUSED_ROW", "the op's own time when every thread was stopped, as by GC"))
        (if (diff == null) all.firstOrNull { it.parents > 1 }?.let { "${it.parents} parents" } else diff.parentsShown())?.let {
            add(Key("($it)", "the op has a row under each of them; its whole is in \"Under multiple parents\""))
        }
    }
    val load = if (all.any { it.own && !it.forked }) ". On a row marked $SPLIT_MARK, during that part only" else ""
    return keysUnder(tables, view, lenses, rows, grouped = true, more = mapOf(THREADS to load), diff)
}

/** The list under a report's own table; [noise] is what its long calls are told from. */
internal fun ownKeys(table: Table, view: View, lenses: Set<Lens>, noise: String): List<String> = ownKeys(listOf(table), view, lenses, noise, null)

/** The list under a diff's own table; [noise] is what each side's long calls are told from. */
internal fun ownKeys(diff: DiffText, view: View, lenses: Set<Lens>, noise: String): List<String> = ownKeys(diff.sides(), view, lenses, noise, diff)

private fun ownKeys(tables: List<Table>, view: View, lenses: Set<Lens>, noise: String, diff: DiffText?): List<String> {
    val all = tables.flatMap { it.rows }
    if (all.isEmpty()) return emptyList()
    val rows = buildList {
        if (all.any { it.starred }) add(
            Key(
                "op$STAR", when {
                    all.none { it.outer } -> "a coarse op"
                    all.none { it.coarse } -> "a fine op with others inside it"
                    else -> "a coarse op, or a fine op with others inside it"
                } + ": only its own time; its whole time is in the wall table above"
            )
        )
        if (all.any { it.name == Run.NO_OPERATION }) add(Key(Run.NO_OPERATION, "the time of known threads in no op"))
        if (all.any { r -> r.name == Run.NO_OPERATION && r.children.isNotEmpty() })
            add(Key("$SPLIT_MARK after `op`", "the part of it on threads whose last coarse op was this one, until their next: look in the code after it"))
    }
    return keysUnder(tables, view, lenses, rows, grouped = false, more = mapOf(LONG_TIME to noise), diff)
}
