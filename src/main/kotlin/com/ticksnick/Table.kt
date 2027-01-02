package com.ticksnick

import java.util.Locale
import kotlin.math.abs

/** What marks an own table's row as a coarse operation's own work. */
internal const val STAR = " *"

/**
 * What marks a coarse row forked from its parent row, before its name as `-` marks an own row: `> nbQuery`. Its work
 * runs beside the parent's, so it has no `% parent`.
 */
internal const val FORK_MARK = ">"

/**
 * Between two columns of a group: as wide as the bar between two groups, so that a figure never reads as the next
 * column's - `-18%   10.8ms`, not `-18% 10.8ms`.
 */
internal const val GAP = "   "

/**
 * A figure that exists but TickSnick does not know: it could not measure it, or measured too little of it to
 * say. Never 0, which is a figure that is zero for certain, and never blank, which is a column that does not
 * apply to the row ([figureText]).
 */
internal const val UNKNOWN = "?"

/**
 * The share of its figure an interval may be with the figure still written `±`: past it, a range. The same 20% judges a
 * change ([Judged]): its direction, by how much of its interval lies across zero, and how precisely it is known.
 */
internal const val CERTAIN = 0.20

/**
 * How far from before a change's whole interval may reach and the change still be small ([Judged]): small, it is known
 * whatever its direction - with none, it did not move. A change of up to 3% is not worth acting on, and one that may
 * reach 8% cannot be called no change.
 */
internal const val SMALL_CHANGE = 0.05

/**
 * The share of the whole it is a part of under which a figure is small, all of its interval ([smallAgainst]): it can be
 * read as practically 0. A judgement, not an error: a part this size could make its whole at most this much faster.
 */
internal const val SMALL_FIGURE = 0.01

/**
 * `% parent`'s name in the block under the wall table and in the flat one: an operation there is over all its parents, so
 * its share is of the root's Wall, which the tree's Wall is already a part of.
 */
internal const val ROOT_SHARE = "% root"

/** What the full view shows, said in every table's notice, whichever view it is in ([lensesLine]). */
internal const val FULL_VIEW = "every lens and every interval"

/**
 * **The measures that answer one question, and lead to one kind of work**: what a column's measure is used
 * for, not where it is drawn. The basis groups, with no [lens], are in every view; the others are lenses, which
 * the brief view shows when opened and names when not ([lensesLine]).
 */
internal enum class MeasureGroup(val title: String, val lens: Lens? = null) {
    TIME("Time"), SHARE("Share"), WORK("Work"), COST("Cost"),
    CONCURRENCY("Concurrency", Lens.CONCURRENCY), PARALLELISM("Parallelism", Lens.PARALLELISM), MEMORY("Memory", Lens.MEMORY),
    LATENCY("Latency", Lens.LATENCY);

    /** In every view, with no opt-out: Time, Share, Work and Cost. */
    val basis: Boolean get() = lens == null
}

/**
 * **Whose work a column's figure on a row holds**, in the order the list under the wall table names them. A fork runs
 * beside its op, so it is in none of the op's times, only in the figures that ask what worked or waited for the op.
 */
internal enum class Covers(val title: String) {
    OWN("the op's own executions"),
    CHILDREN("with its child ops"),
    FORKS("with its child ops and forks"),
    FORKS_ONLY("its forks alone, for one execution"),
}

/** How a column's figures read. Text only: a [Row] holds raw values, so that another writer can take them. */
internal enum class Form(val percentage: Boolean = false) {
    COUNT, PER_PARENT, WHOLE, ONE_DECIMAL, TWO_DECIMALS, TIME, BYTES, PARENT_SHARE(true), SHARE(true)
}

/** A column's name as a key: `Off thread` is `offThread`. */
private fun keyWord(name: String): String =
    name.split(' ', '-').joinToString("") { it.lowercase(Locale.ROOT).replaceFirstChar { c -> c.uppercase(Locale.ROOT) } }.replaceFirstChar { it.lowercase(Locale.ROOT) }

/**
 * **One column of a table, for every report and every diff.** A figure added here is in all of them,
 * so nothing has to remember to add it twice. Every figure is the mean of the runs that have it, with its 95%
 * interval over them, written by [sureness]: a count too, which runs may differ in as in any figure, and `Max`,
 * the mean of the runs' largest - the largest of all runs would grow with how many there are.
 *
 * A cell of it shows one of three marks ([figureText]): its figure, a 0 too, and a small one as its limit ([smallText]);
 * [UNKNOWN] where the figure exists and no run could give it; or blank where the column does not apply to the row.
 *
 * @param measures the group its measure belongs to, by use: the band over the heads names it, a table keeps a
 * group's columns together, and the brief view shows the basis and the lenses opened.
 * @param head the column's head, its [name] unless it carries a bracket, which is around the parts of another column:
 * `[Running` and `Blocked]` of `Thread load`, `[Running time` and `Blocked time]` of `Thread-time`.
 * @param covers whose work its figure holds.
 * @param key what a [Filter] and a [Sort] call it, after its table's name and a dot: its [name] as one word, letters and
 * digits only, but `time` and `share` for a table's main ones.
 * @param meaning what it says, one line of the list under a table ([keysUnder]).
 */
internal class Column(
    val name: String,
    val form: Form,
    val measures: MeasureGroup,
    val head: String = name,
    val covers: Covers,
    val meaning: String,
    val key: String = keyWord(name),
)

internal val EXECUTIONS = Column(
    "Executions", Form.COUNT, measures = MeasureGroup.WORK, covers = Covers.OWN,
    meaning = "how many times the op ran at this place",
)
internal val PER_PARENT = Column(
    "Per parent", Form.PER_PARENT, measures = MeasureGroup.WORK, covers = Covers.OWN,
    meaning = "executions per execution of the parent op",
)
internal val WAITING = Column(
    "Waiting", Form.PARENT_SHARE, measures = MeasureGroup.CONCURRENCY, covers = Covers.FORKS,
    meaning = "share of the op's time when nothing under it ran: it, its child ops and its forks all waited",
)
internal val WAIT_EFFICIENCY = Column(
    "Wait efficiency", Form.PARENT_SHARE, measures = MeasureGroup.CONCURRENCY, covers = Covers.FORKS,
    meaning = "100%: its forks all waited together; less: some waited in turn, perhaps because one needed another's result",
)
internal val IN_FLIGHT = Column(
    "Concurrent", Form.ONE_DECIMAL, measures = MeasureGroup.CONCURRENCY, covers = Covers.OWN,
    meaning = "executions open at once under one execution of the parent op, on average, on a thread or not",
)
internal val THREADS = Column(
    "Thread load", Form.ONE_DECIMAL, measures = MeasureGroup.PARALLELISM, covers = Covers.FORKS,
    meaning = "threads inside the op at once, on average: Running + Blocked. It is NOT a speedup",
)
internal val RUNNING = Column(
    "Running", Form.ONE_DECIMAL, measures = MeasureGroup.PARALLELISM, head = "[Running", covers = Covers.FORKS,
    meaning = "of those threads, the ones that ran or were ready to",
)
internal val BLOCKED = Column(
    "Blocked", Form.ONE_DECIMAL, measures = MeasureGroup.PARALLELISM, head = "Blocked]", covers = Covers.FORKS,
    meaning = "of those threads, the ones that waited or were blocked",
)
internal val FORK_WORK = Column(
    "Fork work", Form.TIME, measures = MeasureGroup.PARALLELISM, covers = Covers.FORKS_ONLY,
    meaning = "how long threads worked in the ops of its forks, added up over the threads, on average; not its own work",
)
internal val BUSIEST_THREAD = Column(
    "Busiest thread", Form.TIME, measures = MeasureGroup.PARALLELISM, covers = Covers.FORKS_ONLY,
    meaning = "of Fork work, the part of the thread that did the most in that execution, on average",
)
internal val WALL = Column(
    "Wall", Form.TIME, measures = MeasureGroup.TIME, covers = Covers.CHILDREN,
    meaning = "the op's part of its root op's wall time; executions at the same time share that time", key = "time",
)
internal val PARENT_SHARE = Column(
    "% parent", Form.PARENT_SHARE, measures = MeasureGroup.SHARE, covers = Covers.CHILDREN,
    meaning = "the op's share of its parent op's Wall", key = "share",
)
internal val PAUSED = Column(
    "Paused", Form.TIME, measures = MeasureGroup.MEMORY, covers = Covers.CHILDREN,
    meaning = "how long every thread was stopped during the op, as by GC",
)
internal val MEAN = Column(
    "Mean", Form.TIME, measures = MeasureGroup.COST, covers = Covers.CHILDREN,
    meaning = "length of one execution, on average",
)
internal val ALLOCATED = Column(
    "Allocated", Form.BYTES, measures = MeasureGroup.MEMORY, covers = Covers.FORKS,
    meaning = "bytes the op allocated, counted and not sampled; not memory held",
)
internal val ALLOCATED_PER_EXECUTION = Column(
    "Per execution", Form.BYTES, measures = MeasureGroup.MEMORY, covers = Covers.FORKS,
    meaning = "those bytes for one execution, on average",
)
internal val P50 = Column(
    "p50", Form.TIME, measures = MeasureGroup.LATENCY, covers = Covers.CHILDREN,
    meaning = "half of the executions were no longer than this; needs ${executionsNeeded(0.50)} executions in a run",
)
internal val P90 = Column(
    "p90", Form.TIME, measures = MeasureGroup.LATENCY, covers = Covers.CHILDREN,
    meaning = "90% of the executions were no longer than this; needs ${executionsNeeded(0.90)} executions in a run",
)
internal val P99 = Column(
    "p99", Form.TIME, measures = MeasureGroup.LATENCY, covers = Covers.CHILDREN,
    meaning = "99% of the executions were no longer than this; needs ${executionsNeeded(0.99)} executions in a run",
)
internal val MAX = Column(
    "Max", Form.TIME, measures = MeasureGroup.LATENCY, covers = Covers.CHILDREN,
    meaning = "the longest execution of a run",
)

/**
 * The wall table's columns, a group's together and the groups in [MeasureGroup]'s order: Time, Share, Work, Cost,
 * then the lenses Parallelism, Memory, Latency.
 */
internal val WALL_COLUMNS = listOf(
    WALL, PARENT_SHARE, EXECUTIONS, PER_PARENT, MEAN, IN_FLIGHT, WAITING, WAIT_EFFICIENCY, THREADS, RUNNING, BLOCKED, FORK_WORK, BUSIEST_THREAD,
    PAUSED, ALLOCATED, ALLOCATED_PER_EXECUTION, P50, P90, P99, MAX,
)

/** The columns only a run that counted its allocations has. */
internal val ALLOCATION_COLUMNS = setOf(ALLOCATED, ALLOCATED_PER_EXECUTION)

internal val THREAD_SHARE = Column(
    "Thread-time%", Form.SHARE, measures = MeasureGroup.SHARE, covers = Covers.OWN,
    meaning = "the op's share of all thread-time", key = "share",
)
internal val THREAD_TIME = Column(
    "Thread-time", Form.TIME, measures = MeasureGroup.TIME, covers = Covers.OWN,
    meaning = "time threads spent in the op, running or blocked, summed over them, pauses left out; it is NOT CPU time", key = "time",
)
internal val CALLS = Column(
    "Calls", Form.COUNT, measures = MeasureGroup.WORK, covers = Covers.OWN,
    meaning = "how many times the op was called",
)
internal val PER_CALL = Column(
    "Thread-time per call", Form.TIME, measures = MeasureGroup.COST, covers = Covers.OWN,
    meaning = "thread-time of one call, on average", key = "perCall",
)
internal val LONG_CALLS = Column(
    "Long calls", Form.COUNT, measures = MeasureGroup.LATENCY, covers = Covers.OWN,
    meaning = "how many calls were longer than a tick",
)
internal val LONG_TIME = Column(
    "Long time", Form.TIME, measures = MeasureGroup.LATENCY, covers = Covers.OWN,
    meaning = "thread-time in those calls",
)
internal val LONGEST = Column(
    "Longest", Form.TIME, measures = MeasureGroup.LATENCY, covers = Covers.OWN,
    meaning = "the longest of those calls",
)
internal val OWN_OFF_THREAD = Column(
    "Off thread", Form.TIME, measures = MeasureGroup.CONCURRENCY, covers = Covers.OWN,
    meaning = "time the op's executions spent on no thread, summed over them",
)
internal val WALL_TIME = Column(
    "Wall-time", Form.TIME, measures = MeasureGroup.PARALLELISM, covers = Covers.OWN,
    meaning = "how long at least one thread was in the op",
)
internal val OWN_THREADS = Column(
    "Thread load", Form.TWO_DECIMALS, measures = MeasureGroup.PARALLELISM, covers = Covers.OWN,
    meaning = "threads in the op at once, on average over its Wall-time: Running + Blocked. It is NOT a speedup",
)
internal val OWN_RUNNING = Column(
    "Running", Form.TWO_DECIMALS, measures = MeasureGroup.PARALLELISM, head = "[Running", covers = Covers.OWN,
    meaning = "of those threads, the ones that ran or were ready to",
)
internal val OWN_BLOCKED = Column(
    "Blocked", Form.TWO_DECIMALS, measures = MeasureGroup.PARALLELISM, head = "Blocked]", covers = Covers.OWN,
    meaning = "of those threads, the ones that waited or were blocked",
)
internal val PEAK_THREADS = Column(
    "Peak threads", Form.WHOLE, measures = MeasureGroup.PARALLELISM, covers = Covers.OWN,
    meaning = "the most threads seen in the op at once",
)
internal val RUNNING_TIME = Column(
    "Running time", Form.TIME, measures = MeasureGroup.PARALLELISM, head = "[Running time", covers = Covers.OWN,
    meaning = "the part of Thread-time in which the threads ran or were ready to, spinning in a loop too",
)
internal val BLOCKED_TIME = Column(
    "Blocked time", Form.TIME, measures = MeasureGroup.PARALLELISM, head = "Blocked time]", covers = Covers.OWN,
    meaning = "the rest of Thread-time: the threads waited or were blocked",
)
/** The own table's columns a sample is needed for: unknown on an operation called and never sampled. */
internal val SAMPLED_COLUMNS = setOf(
    THREAD_SHARE, THREAD_TIME, PER_CALL, OWN_OFF_THREAD, WALL_TIME, OWN_THREADS, OWN_RUNNING, OWN_BLOCKED, PEAK_THREADS, RUNNING_TIME, BLOCKED_TIME,
)

/** Each sum the tables bracket, before its parts. */
private val SUMS = listOf(
    listOf(THREADS, RUNNING, BLOCKED), listOf(OWN_THREADS, OWN_RUNNING, OWN_BLOCKED), listOf(THREAD_TIME, RUNNING_TIME, BLOCKED_TIME),
)

/** The flat wall table's columns: those that do not ask about one parent op. */
internal val FLAT_COLUMNS = WALL_COLUMNS - setOf(PER_PARENT, IN_FLIGHT)

/** Whether [this] view shows [lens]: the full one every lens, the brief one those in [lenses]. */
internal fun View.shows(lens: Lens, lenses: Set<Lens>): Boolean = this == View.FULL || lens in lenses

/**
 * The columns [view] shows of [columns]: all of them in the full view; in the brief one the basis, the [lenses] opened, and
 * those [asked] for by a sort or a filter, whose work could not be seen without them.
 */
internal fun shownIn(view: View, columns: List<Column>, lenses: Set<Lens> = emptySet(), asked: Set<Column> = emptySet()): List<Column> {
    // A sum and its bracket, `Thread load = Running + Blocked`, are read together: a part of it brings the rest.
    val whole = asked + SUMS.filter { sum -> sum.drop(1).any { it in asked } }.flatten()
    return columns.filter { it in whole || it.measures.lens.let { lens -> lens == null || view.shows(lens, lenses) } }
}

/**
 * **A table's notice of what its view leaves out**, right after its heading and the run lines, and in every view what
 * the full view is: in the brief one each lens of [columns], the table's full columns, not among [lenses], by name,
 * and how to open one; in the full one, how to go back. The CLI's flags; the API's names are the same.
 */
internal fun lensesLine(view: View, columns: List<Column>, lenses: Set<Lens> = emptySet(), offThread: Boolean = false): String {
    if (view == View.FULL) return "The full view shows $FULL_VIEW; --view brief shows the basis, and --lens adds a lens to it"
    val closed = MeasureGroup.entries.filter { g -> g.lens != null && g.lens !in lenses && columns.any { it.measures == g } }
    if (closed.isEmpty()) return "All lenses shown; --view full also shows every interval"
    // With ops waiting on no thread, the Concurrency lens says whether those waits overlapped: a hint to open it.
    val names = closed.joinToString {
        if (it == MeasureGroup.CONCURRENCY && offThread) "${it.title} (ops waited on no thread; it shows whether those waits overlapped)" else it.title
    }
    return "Lenses not shown: $names${sym.dash}open one with --lens; --view full shows $FULL_VIEW"
}

/** The own table's columns, in the same order of groups as [WALL_COLUMNS]. */
internal val OWN_COLUMNS = listOf(
    THREAD_TIME, THREAD_SHARE, CALLS, PER_CALL, OWN_OFF_THREAD, WALL_TIME, OWN_THREADS, OWN_RUNNING, OWN_BLOCKED, PEAK_THREADS,
    RUNNING_TIME, BLOCKED_TIME, LONG_CALLS, LONG_TIME, LONGEST,
)

/**
 * **One row of a table**: raw values, nanos and bytes and shares in percent, each with every run's
 * value behind it, never text. A run with no figure for a column has none in its [Estimate], and a
 * row with none at all prints [UNKNOWN]. A column that does not apply to the row is not in [figures], and
 * prints blank.
 *
 * @param present how many runs have the row.
 * @param own a fine label in a coarse row's own time, or, with [forked], in a fork of it; or a part of it under no label.
 * @param coarse in the own table, a coarse operation's own work: the rest of it is in the wall table.
 * @param outer in the own table, a fine operation with others inside it: its own work only, as with [coarse].
 * @param children the rows under it, heaviest first, coarse and [own] sorted together.
 * @param notShown the rows under it a [Filter] left out, by name, each with how many went with it.
 * @param wholes what a figure is a part of, for the columns whose whole is not on the row itself. See [wholeOf].
 */
internal class Row(
    val name: String,
    val figures: Map<Column, Estimate>,
    val present: Int,
    val own: Boolean = false,
    val coarse: Boolean = false,
    val children: List<Row> = emptyList(),
    val slowest: List<SlowExecution> = emptyList(),
    val notShown: List<String> = emptyList(),
    /** A coarse row forked from its parent row, not nested in it: no share of it. See `CoarseNode.forked`. */
    val forked: Boolean = false,
    val wholes: Map<Column, Double> = emptyMap(),
    val outer: Boolean = false,
) {
    /** Whether the row's name has the star: its time is only its own, and its whole time is in the wall table. */
    val starred: Boolean get() = coarse || outer

    /** This row with [children] in place of its own and [notShown] under them, its [parents] kept. */
    fun with(children: List<Row>, notShown: List<String>): Row =
        Row(name, figures, present, own, coarse, children, slowest, notShown, forked, wholes, outer).also { it.parents = parents }

    /**
     * How many rows of the tree the operation is on, each its part under that parent: over 1 for one
     * under several parents, whose whole is in [Table.shared].
     */
    var parents: Int = 0
}

/**
 * **One table of a profile**, built once from its runs, one run being a folder of one. See [TableText],
 * which writes it; a writer of another form takes the same rows.
 *
 * @param runs how many runs are behind it.
 * @param sortedBy the column the rows are sorted by, for the mark in its heading.
 * @param shared the operations under more than one parent, coarse and fine, each over all of its rows.
 * @param splitLeaves own rows are a leaf's samples split by label, from a run saved without own time.
 * @param flatRoots in the flat wall table, a row an op, the root ops' names; null in any other.
 * @param asked the columns shown whatever the view, as a sort or a filter is by them ([shownIn]).
 */
internal class Table(
    val columns: List<Column>,
    val rows: List<Row>,
    val runs: Int,
    val sortedBy: Column?,
    val shared: List<Row> = emptyList(),
    val splitLeaves: Boolean = false,
    val flatRoots: List<String>? = null,
    val asked: Set<Column> = emptySet(),
) {
    val flat: Boolean get() = flatRoots != null

    /** This table with other rows, in the order of [sortedBy], and with [asked] columns besides its own. */
    fun with(rows: List<Row>, shared: List<Row>, sortedBy: Column? = this.sortedBy, asked: Set<Column> = emptySet()): Table =
        Table(columns, rows, runs, sortedBy, shared, splitLeaves, flatRoots, this.asked + asked)

    /** This table by [sort], when it names [table] and can be done: every level of it, and the block under it. */
    fun sorted(sort: Sort, table: TableName): Table {
        val by = sort.applied(table, columns, diff = false)?.column ?: return this
        return with(sortedRows(rows, by), sortedRows(shared, by), by, setOf(by))
    }
}

/** [c]'s head, in a [flat] table `% root` for `% parent`. */
private fun headOf(c: Column, flat: Boolean): String = if (flat && c === PARENT_SHARE) ROOT_SHARE else c.head

/** Whether every run has the same figure: a whole number prints as one then, and the mean in tenths when not. */
private fun Estimate.agreed(): Boolean = values.distinct().size == 1

/**
 * **What a cell shows: a figure, [UNKNOWN] or blank**, the one rule for every table of every report and diff.
 * No figure on the row: the column does not apply to it, blank - `Per parent` on a root op. A figure that exists
 * and no run could give: [UNKNOWN]. Every figure a run gave prints, a 0 too - `Paused` 0, `Blocked` 0.0 - and the
 * usual one: `Per parent` 1, `Concurrent` 1.0. A time of 0 is `0`, not `0.00ns`.
 */
internal fun figureText(c: Column, f: Estimate?): String {
    if (f == null) return ""
    if (f.n == 0) return UNKNOWN
    val v = f.mean
    return when (c.form) {
        Form.COUNT -> fixed(v, 0, grouped = true)
        Form.PER_PARENT -> perParentText(v)
        Form.WHOLE -> if (f.agreed()) v.toLong().toString() else fixed(v, 1)
        Form.ONE_DECIMAL -> fixed(v, oneDecimalPlaces(v))
        Form.TWO_DECIMALS -> fixed(v, 2)
        Form.TIME -> if (v == 0.0) "0" else duration(v)
        Form.BYTES -> bytes(v)
        Form.PARENT_SHARE -> parentShareText(v)
        Form.SHARE -> percent(v)
    }
}

/** The places of a [Form.ONE_DECIMAL] figure: a second one under 0.1, since threads are small only under 0.01. */
private fun oneDecimalPlaces(v: Double): Int = if (v > 0 && v < 0.095) 2 else 1

/**
 * **Whether a figure is small: the one rule**, for every figure of a report and of a diff's sides: all of its interval
 * under [SMALL_FIGURE] of the [whole] it is a part of. Size comes before [sureness]: a small figure is small however well it
 * is known. A figure is never negative, so only the interval's top counts; one that is, is a fault and not small, and 0
 * is 0. A NaN [whole] is a figure that is a part of nothing.
 */
internal fun Estimate.smallAgainst(whole: Double): Boolean =
    mean > 0 && values.all { it >= 0 } && mean + (if (half.isNaN()) 0.0 else half) < SMALL_FIGURE * whole

/**
 * **What [c]'s figure on [r] is a part of**, in the figure's own unit; NaN for one that is a part of nothing - a root op's or a
 * fork's Wall, a mean, a percentile, a count. Time, a share and threads at once are one quantity in three units, so their
 * whole is one too, clock time: never a sum over threads, which grows with every idle one.
 */
internal fun wholeOf(c: Column, r: Row): Double {
    fun mean(of: Column) = r.figures[of]?.mean ?: Double.NaN
    return r.wholes[c] ?: when {
        c.form == Form.PARENT_SHARE -> 100.0
        c === THREADS || c === RUNNING || c === BLOCKED || c === OWN_THREADS || c === OWN_RUNNING || c === OWN_BLOCKED -> 1.0
        // The parent op's Wall, by the row's share of it: none on a root op and on a fork, which have no share.
        c === WALL -> mean(WALL) * 100 / mean(PARENT_SHARE)
        c === PAUSED -> mean(WALL)
        else -> Double.NaN
    }
}

/** A small figure as every table writes it, its limit: `<1%`, `<0.01`, `<13ms`; null for any other. */
internal fun smallText(c: Column, r: Row?): String? {
    val f = r?.figures?.get(c) ?: return null
    val whole = wholeOf(c, r)
    return if (f.smallAgainst(whole)) sym.less + smallLimitText(c.form, SMALL_FIGURE * whole) else null
}

/** How sure a figure is, which decides how it is written. See [sureness]; a change is judged by [Judged]. */
internal enum class Sure {
    /** No interval: one run, or runs that agree exactly. The figure alone. */
    PLAIN,
    /** The interval at most [CERTAIN] of the figure: `6.34s ±5.0%`, a share `63% ±9.2pp`. */
    CERTAIN,
    /** Loose, wider: the interval's own ends, `374..558ms`. */
    LOOSE,
    /** As wide as the figure or more, so it would reach 0: [UNKNOWN], measured too little to say. */
    UNKNOWN,
}

/**
 * **How sure a figure is: the one rule** for every figure with an interval, in a report and in a diff. [mean] and
 * [half], the 95% interval's half-width, in its unit, sign aside.
 */
internal fun sureness(mean: Double, half: Double): Sure = when {
    half.isNaN() || half == 0.0 -> Sure.PLAIN
    mean != 0.0 && half / abs(mean) <= CERTAIN -> Sure.CERTAIN
    half >= abs(mean) -> Sure.UNKNOWN
    else -> Sure.LOOSE
}

/** What a change with an interval says ([Judged]): it moved, it did not move (`=`), or it is not known (`?`). */
internal enum class Verdict { MOVED, STILL, UNKNOWN }

/**
 * **A change judged on its own interval: the one rule** for every change with an interval a diff writes, in its tables
 * and its header (docs/report.md, "The diff"). [middle] is the change, [half] its 95% interval's half-width,
 * [before] the figure it is against - all in one unit, and on the real interval, before any cut at -100%:
 * - its **direction** is certain when at most [CERTAIN] of its interval lies on the other side of zero, so zero is not
 *   a sharp line: `0.1..1.7pp` and `-0.1..1.5pp` are the same measurement, both up;
 * - it is **small** when its whole interval stays within [SMALL_CHANGE] of [before]; a [before] of 0 is never small;
 * - it is **certain** when [half] is at most [CERTAIN] of [middle]: how precisely it is known how much it moved.
 *
 * With a certain direction it moved; without one it did not move when small, and is not known when not.
 */
internal class Judged(val middle: Double, val half: Double, before: Double) {
    val low: Double = middle - half
    val high: Double = middle + half
    val direction: Boolean = !(low < 0 && high > 0) || minOf(-low, high) / (high - low) <= CERTAIN
    val small: Boolean = before > 0 && maxOf(abs(low), abs(high)) <= SMALL_CHANGE * before
    val certain: Boolean = half <= CERTAIN * abs(middle)
    val verdict: Verdict = when {
        direction -> Verdict.MOVED
        small -> Verdict.STILL
        else -> Verdict.UNKNOWN
    }

    /** Whether the brief view writes a change that moved as one value, its middle: certain, or small. */
    val oneValue: Boolean get() = certain || small

    /**
     * **This change as [view] writes it**: `?` not known, `=` did not move; one that moved as a range ([range]), or in
     * the brief view, when certain or small, as one value ([value]): how much exactly does not change a decision about
     * something under [SMALL_CHANGE] of before.
     */
    fun text(view: View, value: () -> String, range: () -> String): String = when (verdict) {
        Verdict.UNKNOWN -> UNKNOWN
        Verdict.STILL -> "="
        Verdict.MOVED -> if (view == View.BRIEF && oneValue) value() else range()
    }
}

/** Whether this figure is [Sure.UNKNOWN] by [sureness]: and so is any change from or to it, unless it is small ([Change.unknownSide]). */
internal fun Estimate.unknown(): Boolean = n >= 2 && sureness(mean, half) == Sure.UNKNOWN

/** A share as the rule writes it, without an interval: `63%`, `5.80%`. */
private fun shareText(c: Column, v: Double): String = if (c.form == Form.PARENT_SHARE) parentShareText(v) else percent(v)

/** `+-9.2pp`, `+-12pp`. */
private fun pointsText(p: Double): String =
    sym.plusMinus + fixed(p, if (p < 9.95) 1 else 0) + "pp"

/** `59..67%`, `0.84..1.1%`: by [intervalEnd]; a share of the parent in whole percents from 10% up, as its one value is. */
private fun shareRange(c: Column, lo: Double, hi: Double): String {
    val places = if (c.form == Form.PARENT_SHARE && hi >= 10) 0 else Int.MAX_VALUE
    return intervalRange(intervalEnd(lo, places), intervalEnd(hi, places), "%")
}

/**
 * **[c]'s figure on [r] and its interval as a cell writes them**, value text and interval text: a small one by
 * [smallText], any other by [sureness]. A figure alone is as [figureText] gives it; a share's range stops at 100%, and no range goes below 0.
 */
internal fun ruledText(c: Column, r: Row?): Pair<String, String> {
    smallText(c, r)?.let { return it to "" }
    val f = r?.figures?.get(c)
    val plain = cellText(c, r)
    if (f == null || f.n < 2 || plain.isEmpty() || plain == UNKNOWN) return plain to ""
    val mean = f.mean
    val half = f.half
    val share = c.form.percentage
    return when (sureness(mean, half)) {
        Sure.PLAIN -> (if (share) shareText(c, mean) else plain) to ""
        Sure.CERTAIN -> if (share) shareText(c, mean) to pointsText(half) else plain to relativeText(half / abs(mean) * 100)
        Sure.UNKNOWN -> UNKNOWN to ""
        Sure.LOOSE -> {
            val lo = maxOf(0.0, mean - half)
            val hi = if (share) minOf(100.0, mean + half) else mean + half
            (if (share) shareRange(c, lo, hi) else figureRange(c.form, lo, hi)) to ""
        }
    }
}

/**
 * A loose figure's range in its column's form, by [intervalEnd]: `1.3..6.7ms`, `1.2..2.4 MB`, `2.3..4.1`; a count
 * from a thousand up grouped as its one value is, `5,100..5,400`; never more places than the column writes - none
 * for a count, `1..5`, one for a mean of whole numbers, as their figure is written.
 */
private fun figureRange(form: Form, lo: Double, hi: Double): String {
    fun end(v: Double, places: Int = Int.MAX_VALUE): String {
        val text = intervalEnd(v, places)
        return if (v >= 1000 && '.' !in text) String.format(Locale.ROOT, "%,d", text.toLong()) else text
    }
    return when (form) {
        Form.TIME -> durationRange(lo, hi)
        Form.BYTES -> bytesRange(lo, hi)
        Form.ONE_DECIMAL -> intervalRange(end(lo, oneDecimalPlaces(lo)), end(hi, oneDecimalPlaces(hi)), "")
        Form.TWO_DECIMALS -> intervalRange(end(lo, 2), end(hi, 2), "")
        Form.COUNT -> intervalRange(end(lo, 0), end(hi, 0), "")
        Form.WHOLE -> intervalRange(end(lo, 1), end(hi, 1), "")
        else -> intervalRange(end(lo), end(hi), "")
    }
}

/** A share of the parent as the tables print it, in percent. */
internal fun parentShareText(share: Double): String = fixed(share, 0) + "%"

private fun StringBuilder.slowestLines(indent: String, label: String, slowest: List<SlowExecution>) {
    slowest.forEachIndexed { i, slow ->
        appendLine(indent + "  " + (if (i == 0) label else " ".repeat(label.length)) + String.format(Locale.ROOT, "%9s  %s", duration(slow.nanos.toDouble()), slow.key))
    }
}

/** One figure and its `+-` as a cell, `6.34s ±5.0%`, `422..490ms`: right-aligned to its column's one edge by [Layout.line]. */
private fun cell(value: String, interval: String): String = if (interval.isEmpty()) value else "$value $interval"

/** The text of [c] on [r]. */
private fun cellText(c: Column, r: Row?): String = figureText(c, r?.figures?.get(c))

/**
 * Where a table's columns fall in text, shared by a report and a diff so that they read the same. Each cell
 * right-aligned in its column, its figure and interval together, the name column sized to the longest name: a name
 * is what the reader searches the code for, so it is never cut.
 *
 * @param fit each column's widest text, heading included: a column is as wide as what it holds, in either view, so a
 * column whose figures have no interval takes no room for one.
 */
private class Layout(
    private val columns: List<Column>, private val title: String, private val heading: String, minName: Int, names: List<String>,
    private val sortedBy: Column?, fit: Map<Column, Int> = emptyMap(), private val flat: Boolean = false,
) {
    /**
     * The name column, then each column as wide as its widest cell or heading. A group narrower than its name in the band
     * widens its first column to fit it: `Memory` over the one `Paused`.
     */
    private val widths: IntArray = (intArrayOf(maxOf(title.length, heading.length, minName, names.maxOfOrNull { it.length } ?: 0)) +
            columns.map { fit[it] ?: headOf(it, flat).length }.toIntArray()).also { w ->
        for (at in groups().values) {
            val span = at.sumOf { w[it + 1] } + (at.size - 1) * GAP.length
            val title = columns[at.first()].measures.title
            if (span < title.length) w[at.first() + 1] += title.length - span
        }
    }

    /** Each group's columns, by their index in [columns]: next to each other, as the column lists keep them. */
    private fun groups(): Map<MeasureGroup, List<Int>> = columns.indices.groupBy { columns[it].measures }

    /** The columns a bar follows: the name, and the last of each group. */
    private val breaks: Set<Int> = buildSet {
        add(0)
        for (i in 1 until columns.size) if (columns[i].measures != columns[i - 1].measures) add(i)
    }

    private val starts = IntArray(widths.size)
    private val bars = ArrayList<Int>()

    init {
        var pos = 0
        for (i in widths.indices) {
            starts[i] = pos
            pos += widths[i]
            if (i == widths.size - 1) break
            if (i in breaks) {
                bars += pos + 1
                pos += 3
            } else pos += GAP.length
        }
    }

    /** The full width of the table. */
    val width: Int = starts.last() + widths.last()

    private val headings: List<String> = listOf(heading) + columns.map { headOf(it, flat) + if (it === sortedBy) " v" else "" }

    /**
     * One line of the table, every bar drawn, an empty cell's too, so a row reads in the same columns as the heading;
     * nothing after the last bar but the last group's figures.
     */
    fun line(cells: List<String>): String = buildString {
        for (i in cells.indices) {
            if (i == 0) append(cells[0].padEnd(widths[0]))
            else {
                append(if (i - 1 in breaks) " | " else GAP)
                append(cells[i].padStart(widths[i]))
            }
        }
    }.trimEnd()

    /** The rule under a heading: dashes, with a cross where each bar comes down. */
    fun rule(): String {
        val out = CharArray(width) { '-' }
        for (b in bars) out[b] = '+'
        return String(out)
    }

    /**
     * The band of group names over a table's column heads, centred and unruled because the bars below
     * them already say where each group starts and stops: the measure groups, Time to Latency, the reading order.
     * The table's [title] in the corner over the name column: the two tables share their groups, and a reader looking at
     * the columns sees which table they are in.
     */
    private fun band(): String {
        val out = CharArray(width) { ' ' }
        for (i in title.indices) out[i] = title[i]
        for ((group, at) in groups()) {
            val title = group.title
            val from = starts[at.first() + 1]
            val span = starts[at.last() + 1] + widths[at.last() + 1] - from
            val pad = (span - title.length) / 2
            for (i in title.indices) out[from + pad + i] = title[i]
        }
        for (b in bars) out[b] = '|'
        return String(out).trimEnd()
    }

    /**
     * A rule, the band, the column heads and the rule under them: the rule above sets the table off from the lines
     * over it, its notice, so the header reads as the table's.
     */
    fun StringBuilder.heading() {
        appendLine(rule())
        appendLine(band())
        appendLine(line(headings))
        appendLine(rule())
    }

    /**
     * The heading of the block under the table, in the same places: a column is named only where the block shows
     * something in it, and `% parent` is [ROOT_SHARE].
     */
    fun sharedHeading(shown: Set<Column>): String = line(listOf(heading) + columns.map { c ->
        val name = if (c === PARENT_SHARE) ROOT_SHARE else c.head
        if (c in shown) name + if (c === sortedBy) " v" else "" else ""
    })
}

/**
 * **A table as text**, for a report.
 *
 * @param title the table's name, in the corner over the name column's [heading].
 * @param minName the name column's narrowest width.
 * @param view the full view, every column with every interval; or the brief one, the basis columns and the [lenses]
 * opened, a certain figure without its interval, and the `slowest:` list only with Latency open.
 */
internal class TableText(
    private val table: Table, title: String, heading: String, minName: Int, private val view: View = View.FULL, private val lenses: Set<Lens> = emptySet(),
    private val notShown: List<String> = emptyList(), private val sharedNotShown: List<String> = emptyList(),
) {
    private val brief = view == View.BRIEF

    /** The columns the view shows. */
    private val columns = shownIn(view, table.columns, lenses, table.asked)

    /** [c]'s figure on [r] and its interval: none in the brief view on a certain figure, which is usable alone. */
    private fun ruled(c: Column, r: Row): Pair<String, String> =
        ruledText(c, r).let { if (brief) it.first to "" else it }

    /**
     * The name as drawn in the first column, indent and mark included, and every fact about the row in
     * one parenthesis: `onCentral (3 parents, 2 of 3 runs)`; a fork marked before it, `> query`. In the block of [Table.shared] the
     * parents go unsaid, since its heading says them.
     */
    private fun nameOf(r: Row, depth: Int, shared: Boolean = false): String {
        val indent = "  ".repeat(depth) + markOf(r.own, r.forked)
        val facts = listOfNotNull(
            "${r.parents} parents".takeIf { !shared && r.parents > 1 },
            "${r.present} of ${table.runs} runs".takeIf { r.present < table.runs },
        )
        return indent + r.name + (if (r.starred) STAR else "") + if (facts.isEmpty()) "" else " (${facts.joinToString()})"
    }

    /** Every name the table draws. */
    private val names: List<String> = buildList {
        fun walk(r: Row, depth: Int) {
            add(nameOf(r, depth))
            r.children.forEach { walk(it, depth + 1) }
        }
        table.rows.forEach { walk(it, 0) }
        table.shared.forEach { add(nameOf(it, 1, shared = true)) }
    }

    /** The columns sized to their widest figure, with its interval in the full view, or heading. */
    private val fit: Map<Column, Int> = run {
        val all = buildList {
            fun walk(r: Row) {
                add(r)
                r.children.forEach { walk(it) }
            }
            table.rows.forEach { walk(it) }
            addAll(table.shared)
        }
        columns.associateWith { c ->
            maxOf(headOf(c, table.flat).length + if (c === table.sortedBy) 2 else 0, all.maxOfOrNull { r -> ruled(c, r).let { (v, i) -> cell(v, i).length } } ?: 0)
        }
    }

    private val layout = Layout(columns, title, heading, minName, names, table.sortedBy, fit, table.flat)

    /** The full width of the table. */
    val width: Int get() = layout.width

    /** The heading, the rule under it, and every row with what is attached to it. */
    fun StringBuilder.rows() {
        with(layout) { heading() }
        for (r in table.rows) row(r, 0)
        if (notShown.isNotEmpty()) appendLine(notShownLine(0, notShown))
        appendLine(layout.rule())
    }

    /** [r], what is attached to it, the rows under it, and what a filter left out under it. */
    private fun StringBuilder.row(r: Row, depth: Int) {
        appendLine(layout.line(cells(nameOf(r, depth), r)))
        if (view.shows(Lens.LATENCY, lenses)) slowestLines("  ".repeat(depth), "slowest: ", r.slowest)
        r.children.forEach { row(it, depth + 1) }
        if (r.notShown.isNotEmpty()) appendLine(notShownLine(depth + 1, r.notShown))
    }

    private fun cells(name: String, r: Row): List<String> =
        listOf(name) + columns.map { c -> ruled(c, r).let { (v, i) -> cell(v, i) } }

    /** The rows under more than one caller, after the rule, under a heading of their own. */
    fun StringBuilder.shared() {
        appendLine(layout.sharedHeading(columns.filter { c -> table.shared.any { cellText(c, it).isNotEmpty() } }.toSet()))
        for (r in table.shared) appendLine(layout.line(cells(nameOf(r, 1, shared = true), r)))
        if (sharedNotShown.isNotEmpty()) appendLine(notShownLine(1, sharedNotShown))
        appendLine(layout.rule())
    }
}

/** One row of a diff: the row on each side, null on a side without it, the rows under it, and what a filter left out there. */
internal class DiffRow(val before: Row?, val after: Row?, val children: List<DiffRow>, val notShown: List<String> = emptyList()) {
    val name: String get() = (after ?: before)!!.name
    val own: Boolean get() = (after ?: before)!!.own
    /** On either side: a fine op may have others inside it on one only. */
    val starred: Boolean get() = before?.starred == true || after?.starred == true
    val forked: Boolean get() = (after ?: before)!!.forked

    /** [c] on both sides, when both sides have it. */
    fun change(c: Column): Change? {
        val b = before?.figures?.get(c)?.takeIf { it.n > 0 } ?: return null
        val a = after?.figures?.get(c)?.takeIf { it.n > 0 } ?: return null
        return Change(b, a, smallText(c, before) != null, smallText(c, after) != null)
    }
}

/**
 * [c]'s change on its real interval, against before: a percentage of it, or for a share its points. Null when there is
 * nothing to judge: no interval, the same on both sides, or no percentage, from 0.
 */
internal fun Change.judged(c: Column): Judged? {
    val share = c.form.percentage
    val middle = if (share) delta else relative * 100
    val half = if (share) half else relativeHalf * 100
    return if (delta == 0.0 || middle.isNaN() || half.isNaN()) null else Judged(middle, half, if (share) before.mean else 100.0)
}

/** Whether [c]'s change prints `?`: a side is not known, or its interval does not say. */
internal fun Change.unknown(c: Column): Boolean = unknownSide || judged(c)?.verdict == Verdict.UNKNOWN

/**
 * [c]'s change on [r] as text: blank with nothing to compare, `=` before equal to after, `?` from or to an unknown
 * figure that is not small, one signed value with no interval; else as [Judged] says, against before: a percentage of it, or for a
 * share its points against the share before.
 */
internal fun changeText(c: Column, r: DiffRow, view: View): String {
    // A side that is `?` - no run could give it - leaves the change unknown too; with no figure on a side, nothing.
    val change = r.change(c) ?: return if (r.before != null && r.after != null &&
        (cellText(c, r.before) == UNKNOWN || cellText(c, r.after) == UNKNOWN)) UNKNOWN else ""
    val b = change.before.mean
    val a = change.after.mean
    val share = c.form == Form.PARENT_SHARE || c.form == Form.SHARE
    // Not knowing a side is not knowing the change: a - b of an unknown a is unknown.
    if (change.unknownSide) return UNKNOWN
    if (a == b) return "="
    // From about 0, how much not known: that it moved can be known, by how many percent cannot. Blank as from 0.
    if (!share && change.fromAboutZero) return if (change.half.isNaN() || Judged(change.delta, change.half, 0.0).direction) "" else UNKNOWN
    // From 0 no fraction describes the change: blank, as for a row with nothing to compare.
    if (!share && relativeChange(b, a).isNaN()) return ""
    val value = if (share) unjudgedChange(a - b, "pp") else signedPercent(relativeChange(b, a))
    val judged = change.judged(c) ?: return value
    val half = judged.half
    val v = judged.middle
    val unit = if (share) "pp" else "%"
    // Judged on the real interval; a decrease is written stopping at -100%, a share's points never are. Runs that
    // agree on each side give an interval of 0: known exactly, one value in either view.
    return judged.text(
        view, { percentChangeValue(v, unit) },
        { if (half == 0.0) percentChangeValue(v, unit) else percentChangeRange(if (share) v - half else maxOf(-100.0, v - half), v + half, unit) },
    )
}

/** What stands before a row's name: `>` a fork's, coarse or fine, `-` a part of its parent op's own time. */
internal fun markOf(own: Boolean, forked: Boolean): String = if (forked) "$FORK_MARK " else if (own) "$SPLIT_MARK " else ""

/** The rows of two tables paired by name: after's order, then the rows only before had, so a removed row is not silently gone. */
internal fun paired(before: List<Row>, after: List<Row>): List<DiffRow> {
    fun key(r: Row) = listOf(r.name, r.own, r.coarse, r.forked)
    val before1 = before.associateBy { key(it) }
    val seen = after.map { key(it) }.toSet()
    return after.map { a -> before1[key(a)].let { b -> DiffRow(b, a, paired(b?.children.orEmpty(), a.children)) } } +
            before.filter { key(it) !in seen }.map { DiffRow(it, null, paired(it.children, emptyList())) }
}

/**
 * **Two tables as text**, for a diff: the report's columns, names and forms. In the full view each row is
 * three lines, so a diff is as wide as a report and every number sits above the one it compares with.
 * Before, after, and the change: a percentage, `pp` for what is itself a percentage, `=` for no change.
 *
 * In the brief view a row is one line, of the basis columns and the [lenses] opened: Time and Share, and an open
 * lens's, as `before -> after` and the change, the sides aligned on the arrow; Work and Cost the change only. A
 * certain figure is written without its interval, and a change that moved as one value when it is certain or
 * small ([Judged.text]).
 */
internal class DiffText(
    private val before: Table, private val after: Table, private val rows: List<DiffRow>, private val shared: List<DiffRow>,
    title: String, heading: String, minName: Int, private val sortedBy: Column?, private val view: View = View.FULL,
    private val lenses: Set<Lens> = emptySet(),
    private val notShown: List<String> = emptyList(), private val sharedNotShown: List<String> = emptyList(),
    val asked: Set<Column> = emptySet(),
) {
    private val brief = view == View.BRIEF
    private val flat = before.flat

    /** Every column either side has, in the report's order: what the full view shows. */
    val allColumns: List<Column> = (before.columns + after.columns).distinct().sortedBy { c -> (WALL_COLUMNS + OWN_COLUMNS).indexOf(c) }

    private val columns = shownIn(view, allColumns, lenses, asked)

    /** As in a report, `->` where the sides differ: `onCentral (3 parents, 3 -> 0 runs)`. */
    private fun nameOf(r: DiffRow, depth: Int, shared: Boolean = false): String {
        val indent = "  ".repeat(depth) + markOf(r.own, r.forked)
        val facts = listOfNotNull(
            if (shared) null else parentsText(r),
            runsText(r),
        )
        return indent + r.name + (if (r.starred) STAR else "") + if (facts.isEmpty()) "" else " (${facts.joinToString()})"
    }

    private fun parentsText(r: DiffRow): String? {
        val pb = r.before?.parents?.coerceAtLeast(1)
        val pa = r.after?.parents?.coerceAtLeast(1)
        return when {
            (pb ?: 1) <= 1 && (pa ?: 1) <= 1 -> null
            pb == null || pa == null || pb == pa -> "${pa ?: pb} parents"
            else -> "$pb ${sym.arrow} $pa parents"
        }
    }

    private fun runsText(r: DiffRow): String? {
        val inB = r.before?.present ?: 0
        val inA = r.after?.present ?: 0
        return "$inB ${sym.arrow} $inA runs".takeIf { inB < before.runs || inA < after.runs }
    }

    // What the list under the table explains ([wallKeys], [ownKeys]): what is printed, and nothing else.

    /** The two sides of what the table draws, a filter's rows left out. */
    fun sides(): List<Table> {
        fun side(r: DiffRow, of: (DiffRow) -> Row?): Row? = of(r)?.with(r.children.mapNotNull { side(it, of) }, emptyList())
        fun table(t: Table, of: (DiffRow) -> Row?) =
            t.with(rows.mapNotNull { side(it, of) }, shared.mapNotNull { side(it, of) })
        return listOf(table(before) { it.before }, table(after) { it.after })
    }

    /** Whether [c]'s cells show the sides' figures, not the change alone. */
    fun showsSides(c: Column): Boolean = !brief || twoSided(c)

    /** Every change the table prints. */
    fun changes(): List<String> = allRows.flatMap { r -> columns.map { changeText(it, r, view) } }.filter { it.isNotEmpty() }

    /** `(3 -> 0 runs)`, `3 parents`: as the first row with one is marked, null with none. */
    fun runsShown(): String? = allRows.firstNotNullOfOrNull { runsText(it) }?.let { "($it)" }
    fun parentsShown(): String? = rows.firstNotNullOfOrNull { firstParents(it) }
    private fun firstParents(r: DiffRow): String? = parentsText(r) ?: r.children.firstNotNullOfOrNull { firstParents(it) }

    /** Every row the table draws, the tree's and the block's under it. */
    private val allRows: List<DiffRow> = buildList {
        fun walk(r: DiffRow) {
            add(r)
            r.children.forEach { walk(it) }
        }
        rows.forEach { walk(it) }
        addAll(shared)
    }

    /**
     * In the brief view, a column written `before -> after` and the change: Time and Share, and an open lens's, whose
     * measures are levels - `Peak threads 2 -> 4`, where `+2` alone would not say from where. Work and Cost the change only.
     */
    private fun twoSided(c: Column) = brief && c.measures != MeasureGroup.WORK && c.measures != MeasureGroup.COST

    /** The brief view's widest before, after and change of each column, so the sides line up on the arrow. */
    private val beforeWidth = HashMap<Column, Int>()
    private val afterWidth = HashMap<Column, Int>()
    private val changeWidth = HashMap<Column, Int>()

    /** Between the sides of a brief cell: the arrow, or as many spaces where neither side has anything. */
    private val arrow: String get() = " ${sym.arrow} "

    /** A side's cell in the full view: as in a report, with its interval by [ruledText]. */
    private fun fullSide(c: Column, row: Row?): String =
        ruledText(c, row).let { (v, i) -> cell(v, i) }

    /** The columns sized to their widest cell or heading: in the full view a side with its interval, or the change. */
    private val fit: Map<Column, Int> = if (!brief) columns.associateWith { c ->
        maxOf(
            headOf(c, flat).length + if (c === sortedBy) 2 else 0,
            allRows.maxOfOrNull { r -> maxOf(fullSide(c, r.before).length, fullSide(c, r.after).length, changeText(c, r, view).length) } ?: 0,
        )
    } else {
        for (c in columns) {
            beforeWidth[c] = allRows.maxOfOrNull { briefSide(c, it.before).length } ?: 0
            afterWidth[c] = allRows.maxOfOrNull { briefSide(c, it.after).length } ?: 0
            changeWidth[c] = allRows.maxOfOrNull { changeText(c, it, view).length } ?: 0
        }
        columns.associateWith { c ->
            val cell = if (twoSided(c)) beforeWidth[c]!! + arrow.length + afterWidth[c]!! + 2 + changeWidth[c]!! else changeWidth[c]!!
            maxOf(headOf(c, flat).length + if (c === sortedBy) 2 else 0, cell)
        }
    }

    private val layout = Layout(
        columns, title, heading, minName,
        buildList {
            fun walk(r: DiffRow, depth: Int) {
                add(nameOf(r, depth))
                r.children.forEach { walk(it, depth + 1) }
            }
            rows.forEach { walk(it, 0) }
            shared.forEach { add(nameOf(it, 1, shared = true)) }
        },
        sortedBy, fit, flat,
    )

    /** The full width of the table. */
    val width: Int get() = layout.width

    fun StringBuilder.rows() {
        with(layout) { heading() }
        for (r in rows) row(r, 0)
        if (notShown.isNotEmpty()) appendLine(notShownLine(0, notShown))
        appendLine(layout.rule())
    }

    /** The rows under more than one caller, after the rule, under a heading of their own. */
    fun StringBuilder.shared() {
        appendLine(layout.sharedHeading(columns.filter { c -> shared.any { r -> listOf(r.before, r.after).any { cellText(c, it).isNotEmpty() } } }.toSet()))
        for (r in shared) row(r, 1, shared = true)
        if (sharedNotShown.isNotEmpty()) appendLine(notShownLine(1, sharedNotShown))
        appendLine(layout.rule())
    }

    /** A side's figure in the brief view: as in a report, and by [ruledText] without a certain figure's interval. */
    private fun briefSide(c: Column, row: Row?): String = ruledText(c, row).first

    /**
     * A brief cell: Time, Share and an open lens's `before -> after  change`, aligned on the arrow; Work and Cost the
     * change alone. A row on one side only has no arrow - its name says `1 -> 0 runs` - but its side in its place, and
     * nor has a side left blank, where the column does not apply to it; a side that is `?` or 0 keeps it.
     */
    private fun briefCell(c: Column, r: DiffRow): String {
        val change = changeText(c, r, view)
        if (!twoSided(c)) return change
        val b = briefSide(c, r.before)
        val a = briefSide(c, r.after)
        val between = if (r.before == null || r.after == null || b.isEmpty() || a.isEmpty()) " ".repeat(arrow.length) else arrow
        return b.padStart(beforeWidth[c]!!) + between + a.padEnd(afterWidth[c]!!) + "  " + change.padStart(changeWidth[c]!!)
    }

    /**
     * Before, after, the change, what is attached to the row on each side, and the rows under it. In the brief view
     * one line, and the slowest executions attached only with Latency open.
     */
    private fun StringBuilder.row(r: DiffRow, depth: Int, shared: Boolean = false) {
        if (brief) {
            appendLine(layout.line(listOf(nameOf(r, depth, shared)) + columns.map { c -> briefCell(c, r) }))
            if (view.shows(Lens.LATENCY, lenses)) {
                slowestLines("  ".repeat(depth), "slowest before: ", r.before?.slowest.orEmpty())
                slowestLines("  ".repeat(depth), "slowest after:  ", r.after?.slowest.orEmpty())
            }
            r.children.forEach { row(it, depth + 1) }
            if (r.notShown.isNotEmpty()) appendLine(notShownLine(depth + 1, r.notShown))
            return
        }
        fun side(name: String, row: Row?) = layout.line(listOf(name) + columns.map { c -> fullSide(c, row) })
        appendLine(side(nameOf(r, depth, shared), r.before))
        appendLine(side("", r.after))
        appendLine(layout.line(listOf("") + columns.map { c -> changeText(c, r, view) }))
        val indent = "  ".repeat(depth)
        slowestLines(indent, "slowest before: ", r.before?.slowest.orEmpty())
        slowestLines(indent, "slowest after:  ", r.after?.slowest.orEmpty())
        r.children.forEach { row(it, depth + 1) }
        if (r.notShown.isNotEmpty()) appendLine(notShownLine(depth + 1, r.notShown))
    }

}
