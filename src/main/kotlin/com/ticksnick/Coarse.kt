package com.ticksnick

import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle

/**
 * Ceiling on distinct coarse types. Same reasoning as [MAX_OPERATIONS] and a much smaller number:
 * coarse labels go on logical operations — serving a query, expanding a frontier — and fifty is
 * already a large application's worth. The sampler indexes flat arrays by this.
 */
internal const val MAX_COARSE_TYPES = 64

/**
 * How far up the parent chain the sampler walks when crediting inclusive occupancy.
 *
 * A bound and not a limit on nesting: executions nest as deeply as the caller likes, and past this
 * depth only the *inclusive* credit for the outermost ancestors is given up. Sixteen is far past
 * any sane nesting of logical operations, and the walk happens once per occupied slot per tick.
 */
internal const val MAX_COARSE_DEPTH = 16

/**
 * How many of its slowest executions a coarse operation opened with a key keeps, per path. They
 * are printed under its row, longest first, and saved with the run.
 */
internal const val SLOWEST_KEPT = 5

/**
 * How many executions a node keeps exactly before [Spans] switches to the histogram: as many as the
 * histogram has buckets, so the exact durations never take more memory than the histogram would.
 */
internal const val EXACT_SPANS = SpanHistogram.BUCKETS

/** Durations of a node's first exact array: a node that runs a handful of times stays this small. */
private const val FIRST_EXACT = 4

/**
 * One execution of a coarse operation: one time it happens, from its open to its close.
 *
 * Allocated on entry, published into the calling thread's slot, and read from the sampling thread
 * with no lock and no fence. That is safe for exactly one reason: every identity field is `val`, so
 * the end of the constructor carries a freeze, and a thread that sees the reference is guaranteed to
 * see the fields. It is the same bargain the fine slot makes — a read may be a few nanoseconds
 * stale, and never torn.
 *
 * **Never recycled.** A pool would break that freeze and, worse, would let the sampler credit a
 * sample to an execution that had since become a different one. Silent misattribution is the
 * failure mode this whole design guards against first, and an allocation here costs a
 * fraction of what the coarse tier already spends.
 *
 * [Profiler.currentExecution] gives the one a thread is inside: the parent of a strand made for work
 * that starts there, `strand(parent)`.
 */
class Execution @PublishedApi internal constructor(
    /** Which coarse operation this is an execution of. */
    @JvmField @field:JvmSynthetic @PublishedApi internal val type: Int,
    /** The execution this one is nested inside, or null. The stack, as a chain of few long-lived objects. */
    @JvmField @field:JvmSynthetic @PublishedApi internal val parent: Execution?,
    /** `System.nanoTime()` at entry. Half of the only exactly-measured quantity in the report. */
    @JvmField @field:JvmSynthetic @PublishedApi internal val startNanos: Long,
    /**
     * Where this execution sits in the opening thread's calling-context tree, or null for an
     * execution made outside the hook. Set at entry so that the sampler credits the node with one
     * read and exit records the span into it with none. See [CoarsePath].
     */
    @JvmField @field:JvmSynthetic internal val path: CoarsePath? = null,
    /**
     * The context that opened it, and so the only one that may close it: a label closes as the last
     * one open in its own context. Null for an execution made outside the hook.
     */
    @JvmField @field:JvmSynthetic @PublishedApi internal val context: Strand? = null,
    /**
     * Whether `enter` opened it rather than an `op` block. Only `exit` closes it then, and only it can
     * be left open; and something an `op` block opened, still open on top of a closing label, says a
     * coroutine suspended in between.
     */
    @JvmField @field:JvmSynthetic @PublishedApi internal val byEnter: Boolean = false,
) {
    /** How many ancestors this execution has. Kept so the sampler's walk is bounded without counting. */
    @JvmField @field:JvmSynthetic
    internal val depth: Int = if (parent == null) 0 else parent.depth + 1

    /**
     * Whether work done on [strand] is this execution's own: only work on its own strand. A strand forked under it
     * with no execution of its own open works beside it, not in it, so none of that strand's fine ops - their time,
     * their calls - are this execution's. The one rule for the sampler's own time and the calls handed over at a
     * coarse boundary.
     */
    @JvmSynthetic
    internal fun ownsWorkOn(strand: Strand?): Boolean = context === strand

    /**
     * The tick at which the sampler last counted this instance, so an instance occupied by three
     * threads at one tick counts once and not three times.
     *
     * Written and read **only by the sampling thread**, so it needs no ordering of any kind. It is
     * the one field the sampler touches, and touching it dirties a cache line the owning thread
     * will want again at exit — one miss per instance per tick, against an object that already cost
     * an allocation. See [Sampler].
     */
    @JvmField @field:JvmSynthetic
    internal var tickStamp: Long = -1L

    /**
     * As [tickStamp], for the count per path rather than per type: [tickStamp] is set only for the
     * first execution of a type in a chain, so a type nested in itself would be counted once.
     */
    @JvmField @field:JvmSynthetic
    internal var nodeStamp: Long = -1L

    /** The tick at which the sampler last found a running thread under this execution, its forks' included. */
    @JvmField @field:JvmSynthetic
    internal var runStamp: Long = -1L

    /**
     * What the sampler keeps about this execution while it, or a child of it, waits on no thread: the
     * session's mark when its tables count this one open and nothing more, an [OffMark] when children of it
     * are counted too, null for every execution that never waits. One field and not two, since it fits in
     * the padding the object has anyway. Written and read only by the sampling thread; a value left by an
     * earlier session's sampler reads as nothing.
     */
    @JvmField @field:JvmSynthetic
    internal var off: Any? = null

    /**
     * Whether the thread that opened this execution has closed it.
     *
     * **The one thing a borrowed execution cannot tell you by looking at it.** An execution that has been
     * handed to a pool outlives the slot it came from: the owner closes its span and moves on, and
     * any thread still mounted on it goes on being sampled into an execution that has finished. That
     * is not attribution lost, which the report can already name — it is attribution *invented*, and
     * without this flag nothing in the output would say so.
     *
     * Written once by the owning thread the moment it restores its slot, read by the sampler for
     * every occupied execution it visits. Opaque on both sides for the reason [OpSlot.current] is: a
     * plain write here is a dead store from the writer's point of view and the JIT would be within
     * its rights to drop it, while a volatile one buys ordering nothing here needs and costs a fence
     * per coarse execution. A read a few nanoseconds stale is the same bargain every other field in
     * this design makes.
     */
    @JvmField @field:JvmSynthetic
    internal var closed: Boolean = false

    /**
     * Whether this execution, the first of a fork, was not all the time on one thread with its strand on top: it waited on
     * no thread, changed threads, or had another strand mounted over it. Its length is then not the work of one thread.
     * See [ForkWork].
     */
    @JvmField @field:JvmSynthetic
    internal var split: Boolean = false

    /** The work of this execution's forks that have closed, one for each thread that did any; null for none. */
    @JvmField @field:JvmSynthetic
    internal var forkWork: ForkWork? = null

    internal companion object {
        @JvmStatic
        val FORK_WORK: VarHandle = MethodHandles.lookup()
            .findVarHandle(Execution::class.java, "forkWork", ForkWork::class.java)

        @JvmStatic
        val CLOSED: VarHandle = MethodHandles.lookup()
            .findVarHandle(Execution::class.java, "closed", Boolean::class.javaPrimitiveType)
    }
}

/**
 * What one thread did of the forks of one execution, for `Fork work` and `Busiest thread`: the lengths of those it ran from
 * start to end, added up. Made by that thread, [thread], at its first, and written by it alone; read as the execution
 * closes, which comes after its forks' closes if it waited for them.
 */
internal class ForkWork(@JvmField val thread: OpSlot, @JvmField val next: ForkWork?) {
    @JvmField var nanos = 0L
}

/** Adds [nanos] of work on [slot]'s thread to the forks of this execution. True if that made a [ForkWork]. */
internal fun Execution.addForkWork(slot: OpSlot, nanos: Long): Boolean {
    var w = Execution.FORK_WORK.getAcquire(this) as ForkWork?
    while (w != null) {
        if (w.thread === slot) {
            w.nanos += nanos
            return false
        }
        w = w.next
    }
    while (true) {
        val first = Execution.FORK_WORK.getAcquire(this) as ForkWork?
        val mine = ForkWork(slot, first)
        mine.nanos = nanos
        if (Execution.FORK_WORK.compareAndSet(this, first, mine)) return true
    }
}

/** Marks the fork whose strand this is, if it has an execution open, as not done by one thread in one go. See [Execution.split]. */
internal fun Strand.splitFork() {
    val from = bottom ?: return
    var e = Strand.INNERMOST.getOpaque(this) as Execution? ?: return
    if (e === from) return
    while (true) {
        val p = e.parent ?: return
        if (p === from) break
        e = p
    }
    e.split = true
}

/**
 * **Whether an execution opened in [context] under [parent] is a fork of it** rather than nested in it: the first
 * execution of a strand made under [parent] - by `strand()`, or a coroutine - which runs beside
 * [parent] and is no part of its time. Nested, it is a stretch of [parent]'s own strand, and its time is part of
 * [parent]'s. The one rule: the tree's path and the report's shares follow it.
 */
internal fun forks(parent: Execution?, context: Strand?): Boolean = parent != null && parent.context !== context

/**
 * Marks this execution finished, so a thread still mounted on it can be detected.
 *
 * `@PublishedApi` because [op] is inline and closes the execution, through [closeCoarse], in a
 * `finally` the compiler writes — the same reason [OpSlot.recordSpan] carries it.
 */
@PublishedApi
internal fun Execution.markClosed() = Execution.CLOSED.setOpaque(this, true)

/** Whether the owner has closed this execution. Read by the sampler, once per occupied execution. */
internal fun Execution.isClosed(): Boolean = Execution.CLOSED.getOpaque(this) as Boolean

/**
 * The sampler's record of an execution with children waiting on no thread: whether it counts open itself
 * ([held]), and how many of its children of each type do. Made by the sampler of one session ([by]) and
 * read as nothing by any other, so a session never inherits the last one's counts. Written and read only
 * by the sampling thread. See [Execution.off].
 */
internal class OffMark(@JvmField val by: Any) {
    /** Counted open by the sampler's tables, as part of a context waiting on no thread. */
    @JvmField var held = false

    /**
     * The child types with an execution held, [kidCounts] of each, [kidNodes] the node credited for it. Empty until
     * the first child is held, since a fork waiting carries a mark of its own for `Wait efficiency` and has no child.
     */
    @JvmField var kidTypes = NO_INTS
    @JvmField var kidCounts = NO_INTS
    @JvmField var kidNodes = NO_NODES

    /**
     * As a fork waiting on no thread, for its parent's `Wait efficiency`: the tick it started to wait, the ticks it waited
     * in all, and its place in the sampler's list of forks waiting now, -1 when it is not.
     */
    @JvmField var waitSince = 0L
    @JvmField var waited = 0L
    @JvmField var waitIndex = -1

    /**
     * As a parent, for `Wait efficiency`: its forks waiting on no thread now, the tick the first of them started, the ticks
     * any of them waited, the most one of them waited, and the ticks their waiting all together would have removed, as
     * last credited to its path.
     */
    @JvmField var forksWaiting = 0
    @JvmField var waitingSince = 0L
    @JvmField var anyWaited = 0L
    @JvmField var mostWaited = 0L
    @JvmField var removable = 0L

    private companion object {
        val NO_INTS = IntArray(0)
        val NO_NODES = arrayOfNulls<CoarsePath>(0)
    }
}

/**
 * A log-bucket histogram of span durations: fixed memory, any percentile to a known precision.
 * Only for a node past [EXACT_SPANS] executions; below that [Spans] keeps every duration.
 *
 * 64 sub-buckets per octave, over a range of 1 ns to about 19 hours: 2,624 buckets, 21 KB.
 *
 * A percentile is reported at the **middle** of the bucket that contains it, so it can be off by
 * [PRECISION] either way: under 0.8%, below the noise between runs. Not the top of a coarser
 * bucket: that is never below the truth but can be 12.5% above it with 8 sub-buckets, the same
 * order as the differences an optimisation step is after.
 *
 * Forty lines rather than a dependency, which is the whole of the argument for writing it.
 *
 * To check the profiler against timings of your own, put them through [Spans] the way the
 * profiler does, so that both sides are rounded alike and what remains is the profiler.
 */
internal object SpanHistogram {
    /** Sub-buckets per octave, as a power of two. */
    const val SUB_BITS = 6
    const val SUB = 1 shl SUB_BITS
    const val OCTAVES = 40
    const val BUCKETS = (OCTAVES + 1) * SUB

    /**
     * The most a reported percentile can be off the true one, either way, as a fraction: half the
     * widest bucket in an octave, which runs from `64x` to `65x`.
     */
    const val PRECISION = 1.0 / (2 * SUB)

    /** Which bucket a duration falls in. Linear below [SUB], logarithmic above it. */
    fun bucketOf(v: Long): Int {
        if (v < SUB) return if (v < 0) 0 else v.toInt()
        val hb = 63 - java.lang.Long.numberOfLeadingZeros(v)
        val shift = hb - SUB_BITS
        if (shift >= OCTAVES) return BUCKETS - 1
        val sub = ((v ushr shift) and (SUB - 1).toLong()).toInt()
        return ((shift + 1) shl SUB_BITS) + sub
    }

    /** The smallest duration that lands in bucket [i]. */
    fun lowerBound(i: Int): Long =
        if (i < SUB) i.toLong() else (SUB.toLong() + (i and (SUB - 1))) shl ((i shr SUB_BITS) - 1)

    /** The largest duration that lands in bucket [i]. */
    fun upperBound(i: Int): Long = if (i >= BUCKETS - 1) Long.MAX_VALUE else lowerBound(i + 1) - 1

    /** The middle of bucket [i], where a percentile that falls in it is reported. */
    fun middle(i: Int): Double = (lowerBound(i).toDouble() + upperBound(i).toDouble()) / 2

    /**
     * The rank of the [p]-th percentile, `p` in 0..1, among [n] values: `ceil(p x n)` and at least 1,
     * the nearest-rank convention. The one rule for this and for [Spans] on exact durations, so the
     * two agree up to the rounding.
     */
    fun nearestRank(p: Double, n: Long): Long = maxOf(1L, Math.ceil(p * n).toLong())

    /** The [p]-th percentile of [counts], reported at the middle of its bucket. `p` in 0..1. */
    fun percentile(counts: LongArray, total: Long, p: Double): Double {
        if (total <= 0L) return Double.NaN
        val rank = nearestRank(p, total)
        var seen = 0L
        for (i in counts.indices) {
            seen += counts[i]
            if (seen >= rank) return middle(i)
        }
        return middle(counts.size - 1)
    }
}

/**
 * The durations of one node's executions, for its percentiles: **every one, exactly, until there
 * are [EXACT_SPANS] of them**, and a [SpanHistogram] from then on.
 *
 * Exact first because the executions that are few are the ones a reader reads one by one: the
 * batches of a benchmark, the requests of a short test. Three batches of about 30 s can fall in one
 * bucket, and a histogram would print the same p50, p90 and p99 for them. Past [EXACT_SPANS] a percentile
 * is a figure about a distribution, and the histogram's [SpanHistogram.PRECISION] is below what a
 * run can tell apart anyway.
 *
 * **Memory follows the executions.** The exact array grows by doubling and is never larger than
 * the histogram that replaces it, so a node executed three times holds a few longs rather than a
 * 21 KB histogram.
 *
 * Written by the owning thread only, or the one that has claimed a shared tree, read when the report is taken, with no fence - the bargain
 * every span field here makes. A merge into a report's tree reads the array and its length once
 * each, so a read racing a write can miss the newest execution and never read past the array.
 */
internal class Spans internal constructor() {
    /** The durations while there are at most [EXACT_SPANS], unordered; null before the first and after the switch. */
    private var exact: LongArray? = null
    private var kept = 0
    private var hist: LongArray? = null

    /** How many durations are here. */
    val count: Long
        get() {
            // The exact side before the histogram, the other order from [toHistogram]'s writes: see there.
            val k = kept
            return hist?.sum() ?: k.toLong()
        }

    /** Whether the durations are still kept one by one. */
    val isExact: Boolean get() = hist == null

    fun record(nanos: Long) {
        val h = hist
        if (h != null) {
            h[SpanHistogram.bucketOf(nanos)]++
            return
        }
        var e = exact
        if (e == null) {
            e = LongArray(FIRST_EXACT)
            exact = e
        } else if (kept == e.size) {
            if (kept == EXACT_SPANS) {
                toHistogram()[SpanHistogram.bucketOf(nanos)]++
                return
            }
            e = e.copyOf(minOf(2 * e.size, EXACT_SPANS))
            exact = e
        }
        // The duration before the count, so a report never reads a slot not written yet.
        e[kept] = nanos
        kept++
    }

    /** Adds every duration of [o] here. */
    fun addAll(o: Spans) {
        val oe = o.exact
        val ok = o.kept
        val oh = o.hist
        if (oh != null) {
            val h = hist ?: toHistogram()
            for (i in h.indices) h[i] += oh[i]
            return
        }
        if (oe == null) return
        for (i in 0 until minOf(ok, oe.size)) record(oe[i])
    }

    /** Drops every duration, and the memory with them. */
    fun clear() {
        exact = null
        kept = 0
        hist = null
    }

    /**
     * The [p]-th percentile, `p` in 0..1, by nearest rank: exact while [isExact], within
     * [SpanHistogram.PRECISION] after. NaN with nothing recorded.
     */
    fun percentile(p: Double): Double {
        val e = exact
        val k = kept
        val h = hist
        if (h != null) return SpanHistogram.percentile(h, h.sum(), p)
        if (e == null) return Double.NaN
        val sorted = e.copyOf(minOf(k, e.size)).also { it.sort() }
        if (sorted.isEmpty()) return Double.NaN
        val rank = SpanHistogram.nearestRank(p, sorted.size.toLong()).toInt()
        return sorted[minOf(rank, sorted.size) - 1].toDouble()
    }

    /** For [RunStore]: the exact durations, or null once they are a histogram. */
    internal fun exactDurations(): LongArray? {
        val e = exact
        val k = kept
        return if (hist != null) null else e?.copyOf(minOf(k, e.size)) ?: LongArray(0)
    }

    /** For [RunStore]: the histogram, or null while the durations are exact. */
    internal fun histogram(): LongArray? = hist

    /** Moves the exact durations into a new histogram, and frees them. */
    private fun toHistogram(): LongArray {
        val h = LongArray(SpanHistogram.BUCKETS)
        val e = exact
        if (e != null) for (i in 0 until kept) h[SpanHistogram.bucketOf(e[i])]++
        // Published before the exact array goes, so a report that reads the exact side first and the
        // histogram last finds one of them; read the other way, it can find neither and lose every duration.
        hist = h
        exact = null
        kept = 0
        return h
    }

    companion object {
        /** A node's durations from a list, for tests and for putting timings of your own through the same rounding. */
        fun of(values: Iterable<Long>): Spans = Spans().also { s -> values.forEach { s.record(it) } }

        /** A node's durations as a saved histogram. See [RunStore]. */
        internal fun ofHistogram(counts: LongArray): Spans = Spans().also { it.hist = counts }
    }
}

/**
 * One node of a calling-context tree: a coarse type at a path of coarse types.
 *
 * A node is a whole path, not a type under its parent. A table keyed by parent would know that
 * `tokenize` ran under `parse`, and not whether it was the `parse` under `query` or the one under
 * `load`: with a shared operation the figures under each of its callers would be one slot, printed
 * twice. Here every row the report draws is a stat of its own.
 *
 * **One tree per platform thread, single writer, merged by path when the report is taken**; the virtual threads share a
 * few, each written by the one that has claimed it. Entry steps to a child, creating it the first time; exit
 * records the span into the node the execution carries. An execution borrowed from another thread
 * carries a node of that thread's tree, so the borrowing thread resolves the path in its own tree
 * instead - the rare case, and a walk of at most [MAX_COARSE_DEPTH].
 *
 * The sampler writes its own fields on a node - hits, the fine cross-tabulation, the pauses - and
 * nothing else does. The owning thread writes the span fields and nothing else does. Two writers,
 * disjoint fields, no fence: a read a few nanoseconds stale is the bargain everything here makes.
 */
@PublishedApi
internal class CoarsePath(
    /** The coarse type at this node, [ROOT] for the root of a tree. */
    @JvmField val type: Int,
    @JvmField val parent: CoarsePath?,
    /** The tree this node is in, or null for a merged one. */
    @JvmField internal val owner: CoarseTree?,
    /**
     * Whether this is a type's overflow node: where its executions past [MAX_COARSE_DEPTH] are
     * recorded, one per type under the root, so the per-type totals stay exact and the row can
     * say whose executions they were. Nothing is nested under it.
     */
    @JvmField val past: Boolean = false,
    /**
     * Whether this node's executions are forks of the parent's: each the first execution of a strand started under
     * one of the parent's, running beside it, not nested in it (see [forks]). Part of the path, so an op nested in a
     * row and forked from it is two rows: only the nested one is a share of the parent.
     */
    @JvmField val forked: Boolean = false,
) {
    @JvmField val depth: Int = if (parent == null) 0 else parent.depth + 1

    /** This node's path, the same id in every thread's tree. See [PathIds]. */
    @JvmField val pathId: Int = if (parent == null) PathIds.ROOT else PathIds.of(parent.pathId, type, past, forked)

    /** Children nested in this node, by type. Allocated on the first child. */
    @JvmField var children: Array<CoarsePath?>? = null

    /** Children forked from this node, by type, see [forked]. Allocated on the first one. */
    @JvmField var forks: Array<CoarsePath?>? = null

    /** On a root only: the overflow node per type, allocated on the first execution past the bound. */
    @JvmField var overflow: Array<CoarsePath?>? = null

    // The span half: written by the owning thread.
    @JvmField var count: Long = 0
    @JvmField var sumNanos: Long = 0
    @JvmField var minNanos: Long = Long.MAX_VALUE
    @JvmField var maxNanos: Long = 0
    @JvmField val spans = Spans()
    /**
     * Of the closed executions here: the work of their forks, and of that the part of the thread that did the most, taken
     * in each execution and added up. [forksLeftOut]: forks here whose work is in neither. See [ForkWork].
     */
    @JvmField var forkWorkNanos: Long = 0
    @JvmField var busiestNanos: Long = 0
    @JvmField var forksLeftOut: Long = 0

    // The sampled half: written by the sampling thread.
    @JvmField var inclusiveHits: Long = 0
    @JvmField var runningInclusiveHits: Long = 0
    /** Ticks with an execution on this path open, one per execution per tick. See `CoarseNode.parallel`. */
    @JvmField var instanceTicks: Long = 0
    /** Ticks with a parent execution holding at least one execution on this path open, one per parent per tick. */
    @JvmField var coveredTicks: Long = 0
    /**
     * The sampler's tables for this path, kept by the session in [offBy]: its executions open on no thread
     * now, and the parent executions with one of them. Added to [instanceTicks] and [coveredTicks] every
     * tick. A parent is credited on the node of the child that made it one, so a path's [offParents] can
     * sit on another thread's tree than its [offExecs]; the report merges trees by path.
     */
    @JvmField var offExecs: Int = 0
    @JvmField var offParents: Int = 0
    /**
     * Also the tables', and added every tick: [offOwn] contexts waiting on no thread with their innermost execution
     * here, into [offOwnTicks].
     */
    @JvmField var offOwn: Int = 0
    @JvmField var offBy: Any? = null
    /**
     * Ticks an execution on this path waited on no thread as the innermost of its strand, one per execution per
     * tick: its own time off thread, the `- off thread` row. A fork of it waiting or working meanwhile changes
     * nothing: the fork runs beside it.
     */
    @JvmField var offOwnTicks: Long = 0
    /**
     * Ticks something under an execution on this path ran on a thread, one per execution per tick.
     * Against [instanceTicks]; the rest is `Waiting`.
     */
    @JvmField var workingTicks: Long = 0
    /**
     * Ticks any fork of an execution on this path waited on no thread, and of those, the ticks its forks waiting all
     * together would have removed: that time less the most one fork waited. `Wait efficiency` is 1 less the second over the first.
     */
    @JvmField var forkWaitTicks: Long = 0
    @JvmField var forkWaitRemovableTicks: Long = 0
    /** Inclusive hits by the fine operation they caught, last entry no fine label. Allocated on the first hit. */
    @JvmField var fine: LongArray? = null
    /** Fine calls made directly under this path, by fine id. Written by the owner at coarse boundaries. */
    @JvmField var calls: LongArray? = null
    /** Bytes allocated directly under this path, outside its coarse children. Written as [calls] is. */
    @JvmField var allocated: Long = 0

    /**
     * Whether an execution under this path ran where the JVM could not count allocated bytes, a
     * virtual thread, whose reading is -1: [allocated] is then short by an unknown amount, and reads `?`.
     */
    @JvmField var allocatedUnknown: Boolean = false
    /**
     * Samples whose innermost execution was one on this path, by fine label, last entry no
     * label: this path's own time, outside its coarse children, on its own strand. A thread parked in a join counts
     * here, waiting: that is its own time. A fork's thread with no execution of its own open does not: it runs
     * beside this one. See `Run.ownRowsOf`.
     */
    @JvmField var ownFine: LongArray? = null
    /** Of those, one per execution per tick: the executions on this path with that label running. */
    @JvmField var ownFineCovered: LongArray? = null
    /** Of [ownFine], the samples whose thread was runnable. */
    @JvmField var ownFineRunning: LongArray? = null
    /**
     * Time an execution on this path waited off thread with a fine op open, by fine label: only a virtual thread can, and
     * that wait is in [offOwnTicks], none of it the fine op's. Null where there was none. See `Kind.FINE_WAITED`.
     */
    @JvmField var fineOff: LongArray? = null
    /**
     * Fine ops, and last work in no op, of forks of an execution on this path that have no coarse op of their own open: their samples, one per
     * execution per tick of those, the runnable ones, and their calls. They run beside the execution, not in it, so
     * none of it is in [ownFine]. See `Run.forkRowsOf`.
     */
    @JvmField var forkFine: LongArray? = null
    @JvmField var forkFineCovered: LongArray? = null
    @JvmField var forkFineRunning: LongArray? = null
    @JvmField var forkCalls: LongArray? = null
    /**
     * The samples of [ownFine] and of [forkFine] again, by the whole path of fine ops they were in and not its innermost
     * op alone: [NEST_FIELDS] a path, by its id in [FinePaths]. An op's time with the fine ops inside it is only here.
     */
    @JvmField var nested: LongArray? = null
    @JvmField var forkNested: LongArray? = null
    /**
     * Pause time in this path's own time, its executions' summed: every pause, on each execution that was the
     * innermost of its strand then, on a thread or on none. [pausedNanos] has its child ops' pauses too, and counts a
     * pause once however many executions it stopped.
     */
    @JvmField var ownPausedNanos: Long = 0
    /**
     * Pause time charged to this node: every pause the sampler saw, charged once to every path
     * open at the tick that followed it, on the node of one of the threads that had it open. See
     * `Sampler.chargePause`.
     */
    @JvmField var pausedNanos: Long = 0

    // The slowest executions of an operation opened with a key: written by the owning thread,
    // unordered. Allocated on the first keyed execution.
    @JvmField var slowNanos: LongArray? = null
    @JvmField var slowKeys: Array<String?>? = null
    @JvmField var slowCount: Int = 0
    /**
     * What an execution has to beat to be among the slowest: -1 until [SLOWEST_KEPT] are kept, then
     * the shortest of them. The one compare a keyed execution pays when it is not slow.
     */
    @PublishedApi @JvmField internal var slowFloor: Long = -1

    fun child(type: Int): CoarsePath {
        val cs = children ?: arrayOfNulls<CoarsePath>(MAX_COARSE_TYPES).also { children = it }
        return cs[type] ?: CoarsePath(type, this, owner).also { cs[type] = it }
    }

    /** The child of [type] forked from this node. See [forked]. */
    fun fork(type: Int): CoarsePath {
        val fs = forks ?: arrayOfNulls<CoarsePath>(MAX_COARSE_TYPES).also { forks = it }
        return fs[type] ?: CoarsePath(type, this, owner, forked = true).also { fs[type] = it }
    }

    /** The child of [type], forked from this node when [forked], nested in it otherwise. */
    fun child(type: Int, forked: Boolean): CoarsePath = if (forked) fork(type) else child(type)

    /** The overflow node for [type] under this root. See [past]. */
    fun deeper(type: Int): CoarsePath {
        val os = overflow ?: arrayOfNulls<CoarsePath>(MAX_COARSE_TYPES).also { overflow = it }
        return os[type] ?: CoarsePath(type, this, owner, past = true).also { os[type] = it }
    }

    fun record(nanos: Long) {
        count++
        sumNanos += nanos
        if (nanos < minNanos) minNanos = nanos
        if (nanos > maxNanos) maxNanos = nanos
        spans.record(nanos)
    }

    /** Keeps one execution of [nanos] opened with [key] if it is among the slowest, in a shared tree once it is claimed. */
    @PublishedApi
    internal fun recordSlow(nanos: Long, key: String) {
        val t = owner
        if (t == null || !t.shared) return keepSlow(nanos, key)
        t.whole { keepSlow(nanos, key) }
    }

    private fun keepSlow(nanos: Long, key: String) {
        val ns = slowNanos ?: LongArray(SLOWEST_KEPT).also { slowNanos = it }
        val ks = slowKeys ?: arrayOfNulls<String>(SLOWEST_KEPT).also { slowKeys = it }
        if (slowCount < SLOWEST_KEPT) {
            ns[slowCount] = nanos
            ks[slowCount] = key
            slowCount++
            if (slowCount < SLOWEST_KEPT) return
        } else {
            var shortest = 0
            for (i in 1 until SLOWEST_KEPT) if (ns[i] < ns[shortest]) shortest = i
            if (nanos <= ns[shortest]) return
            ns[shortest] = nanos
            ks[shortest] = key
        }
        slowFloor = ns.min()
    }

    /** The slowest executions kept here, longest first. */
    fun slowest(): List<SlowExecution> =
        (0 until minOf(slowCount, SLOWEST_KEPT)).mapNotNull { i ->
            val k = slowKeys?.get(i) ?: return@mapNotNull null
            SlowExecution(k, slowNanos?.get(i) ?: return@mapNotNull null)
        }.sortedByDescending { it.nanos }

    /** Adds [o] and everything under it into this node and the matching nodes under it. */
    fun mergeFrom(o: CoarsePath) {
        count += o.count
        sumNanos += o.sumNanos
        if (o.minNanos < minNanos) minNanos = o.minNanos
        if (o.maxNanos > maxNanos) maxNanos = o.maxNanos
        spans.addAll(o.spans)
        forkWorkNanos += o.forkWorkNanos
        busiestNanos += o.busiestNanos
        forksLeftOut += o.forksLeftOut
        allocated += o.allocated
        if (o.allocatedUnknown) allocatedUnknown = true
        inclusiveHits += o.inclusiveHits
        runningInclusiveHits += o.runningInclusiveHits
        instanceTicks += o.instanceTicks
        coveredTicks += o.coveredTicks
        offOwnTicks += o.offOwnTicks
        workingTicks += o.workingTicks
        forkWaitTicks += o.forkWaitTicks
        forkWaitRemovableTicks += o.forkWaitRemovableTicks
        pausedNanos += o.pausedNanos
        val of = o.fine
        if (of != null) {
            val f = fine ?: LongArray(MAX_OPERATIONS + 1).also { fine = it }
            for (i in f.indices) f[i] += of[i]
        }
        val oo = o.ownFine
        if (oo != null) {
            val f = ownFine ?: LongArray(MAX_OPERATIONS + 1).also { ownFine = it }
            for (i in f.indices) f[i] += oo[i]
        }
        val oc = o.ownFineCovered
        if (oc != null) {
            val f = ownFineCovered ?: LongArray(MAX_OPERATIONS + 1).also { ownFineCovered = it }
            for (i in f.indices) f[i] += oc[i]
        }
        val or = o.ownFineRunning
        if (or != null) {
            val f = ownFineRunning ?: LongArray(MAX_OPERATIONS + 1).also { ownFineRunning = it }
            for (i in f.indices) f[i] += or[i]
        }
        ownPausedNanos += o.ownPausedNanos
        fineOff = added(fineOff, o.fineOff)
        forkFine = added(forkFine, o.forkFine)
        forkFineCovered = added(forkFineCovered, o.forkFineCovered)
        forkFineRunning = added(forkFineRunning, o.forkFineRunning)
        forkCalls = added(forkCalls, o.forkCalls)
        nested = addedLonger(nested, o.nested)
        forkNested = addedLonger(forkNested, o.forkNested)
        val ocalls = o.calls
        if (ocalls != null) {
            val f = calls ?: LongArray(MAX_OPERATIONS).also { calls = it }
            for (i in f.indices) f[i] += ocalls[i]
        }
        // Read from a live thread, which may have counted an execution before its arrays or key are
        // seen here: one not yet visible is skipped, never a NullPointerException out of stop().
        val ons = o.slowNanos
        val oks = o.slowKeys
        if (ons != null && oks != null) for (i in 0 until minOf(o.slowCount, SLOWEST_KEPT)) keepSlow(ons[i], oks[i] ?: continue)
        o.children?.let { ocs -> for (t in ocs.indices) ocs[t]?.let { child(t).mergeFrom(it) } }
        o.forks?.let { ofs -> for (t in ofs.indices) ofs[t]?.let { fork(t).mergeFrom(it) } }
        o.overflow?.let { oos -> for (t in oos.indices) oos[t]?.let { deeper(t).mergeFrom(it) } }
    }

    /** [mine] with [other]'s counts added, made if there is something to add. */
    private fun added(mine: LongArray?, other: LongArray?): LongArray? {
        if (other == null) return mine
        val f = mine ?: LongArray(other.size)
        for (i in f.indices) f[i] += other[i]
        return f
    }

    /** As [added], for arrays that grew apart: the longer one's length. */
    private fun addedLonger(mine: LongArray?, other: LongArray?): LongArray? {
        if (other == null) return mine
        val f = if (mine == null) LongArray(other.size) else if (mine.size < other.size) mine.copyOf(other.size) else mine
        for (i in other.indices) f[i] += other[i]
        return f
    }

    /** Clears every figure here and below, keeping the shape. See `Profiler.resetCoarse`. */
    fun reset() {
        count = 0
        sumNanos = 0
        minNanos = Long.MAX_VALUE
        maxNanos = 0
        spans.clear()
        forkWorkNanos = 0
        busiestNanos = 0
        forksLeftOut = 0
        allocated = 0
        allocatedUnknown = false
        inclusiveHits = 0
        runningInclusiveHits = 0
        instanceTicks = 0
        coveredTicks = 0
        offOwnTicks = 0
        workingTicks = 0
        forkWaitTicks = 0
        forkWaitRemovableTicks = 0
        fine?.fill(0L)
        ownFine?.fill(0L)
        ownFineCovered?.fill(0L)
        ownFineRunning?.fill(0L)
        fineOff?.fill(0L)
        calls?.fill(0L)
        forkFine?.fill(0L)
        forkFineCovered?.fill(0L)
        forkFineRunning?.fill(0L)
        forkCalls?.fill(0L)
        // Dropped, not cleared: a path's id is the session's.
        nested = null
        forkNested = null
        ownPausedNanos = 0
        pausedNanos = 0
        slowNanos?.fill(0L)
        slowKeys?.fill(null)
        slowCount = 0
        slowFloor = -1
        children?.forEach { it?.reset() }
        forks?.forEach { it?.reset() }
        overflow?.forEach { it?.reset() }
    }

    /** Whether any span or sample was recorded here or below. */
    fun isEmpty(): Boolean {
        if (count > 0 || inclusiveHits > 0) return false
        children?.forEach { if (it != null && !it.isEmpty()) return false }
        forks?.forEach { if (it != null && !it.isEmpty()) return false }
        overflow?.forEach { if (it != null && !it.isEmpty()) return false }
        return true
    }

    /**
     * Every node under this one, children, forks and overflow nodes, for a walk that wants them all. One list
     * filled by hand: the sampler calls this, and the collection functions would load classes of their own in
     * the middle of a session (see loadAhead).
     */
    fun below(): List<CoarsePath> {
        val out = ArrayList<CoarsePath>()
        children?.forEach { if (it != null) out.add(it) }
        forks?.forEach { if (it != null) out.add(it) }
        overflow?.forEach { if (it != null) out.add(it) }
        return out
    }

    companion object {
        const val ROOT = -1
    }
}

/**
 * A calling-context tree and the way into it: a platform thread's own, or one of [Profiler.trees], which the virtual
 * threads share ([shared]), each claiming it for a record and letting it go.
 */
internal class CoarseTree(
    /** Its place in [Profiler.trees], or -1 for a platform thread's own. */
    @JvmField val number: Int,
) {
    val shared: Boolean get() = number >= 0

    @JvmField val root = CoarsePath(CoarsePath.ROOT, null, this)

    /** 1 while a virtual thread has a shared one claimed. */
    @JvmField var busy: Int = 0

    /**
     * [resolve]'s scratch, one per tree: made on every call, it would be billed to the execution's
     * `Allocated` as if the user's code had allocated it.
     */
    private val types = IntArray(MAX_COARSE_DEPTH)

    /**
     * Takes a shared tree for this thread alone, false if another has it. Everything written before [free] is then seen.
     * The first look is an opaque read, since a plain one in a loop may be made only once.
     */
    fun claim(): Boolean = BUSY.getOpaque(this) as Int == 0 && BUSY.compareAndSet(this, 0, 1)

    fun free() = BUSY.setRelease(this, 0)

    /** [claim], once it is let go. */
    fun await() {
        var tries = 0
        while (!claim()) pause(++tries)
    }

    /** Runs [action] on the tree of a shared one, claimed. For what is rare: it waits for this tree and takes no other. */
    inline fun whole(action: (CoarsePath) -> Unit) {
        await()
        try {
            action(root)
        } finally {
            free()
        }
    }

    /** The node of a new execution of [type] under [parent], opened in [context]. See [OpSlot.pathFor]. */
    fun pathFor(parent: Execution?, type: Int, context: Strand?): CoarsePath {
        val under = if (parent == null) root else nodeOf(parent)
        // Past the depth bound everything goes to one overflow node under the root, so recursion
        // cannot grow the tree without limit - and stays there: an execution opened under the
        // overflow node is still past the bound, not the start of a new tree beneath it. The
        // sampler's inclusive walk stops at the same depth.
        return if (under.depth >= MAX_COARSE_DEPTH || under.past) root.deeper(type) else under.child(type, forks(parent, context))
    }

    /**
     * What [pathFor] would return, if it is there already, else null; it makes nothing, so a shared tree need not be
     * claimed for it. A node is seen whole by whoever sees it at all: what is read of it here is final. Null past the
     * depth bound too.
     */
    fun find(parent: Execution?, type: Int, forked: Boolean): CoarsePath? {
        val under = if (parent == null) root else {
            val p = parent.path
            when {
                p != null && p.owner === this -> p
                parent.depth >= MAX_COARSE_DEPTH -> return null
                else -> find(parent.parent, parent.type, forks(parent.parent, parent.context)) ?: return null
            }
        }
        if (under.depth >= MAX_COARSE_DEPTH || under.past) return null
        return (if (forked) under.forks else under.children)?.get(type)
    }

    /** This tree's node for [ctx]'s path. */
    fun nodeOf(ctx: Execution): CoarsePath {
        val p = ctx.path
        return if (p != null && p.owner === this) p else resolve(ctx)
    }

    /**
     * The node for [ctx]'s path in this tree, when the execution was opened in another: one borrowed from a
     * pool's caller, or closed by a thread that did not open it.
     * Walks the chain and creates the path, bounded by [MAX_COARSE_DEPTH]: on every execution directly
     * under a borrowed one, about 2 ns, allocating nothing.
     */
    private fun resolve(ctx: Execution): CoarsePath {
        val types = types
        var n = 0
        var c: Execution? = ctx
        // Each type with whether it forks from the one above, in its lowest bit: the path [pathFor] made.
        while (c != null && n < MAX_COARSE_DEPTH) {
            types[n++] = c.type * 2 + if (forks(c.parent, c.context)) 1 else 0
            c = c.parent
        }
        if (c != null) return root.deeper(ctx.type)
        var node = root
        while (n > 0) {
            val t = types[--n]
            node = node.child(t / 2, t % 2 == 1)
        }
        return node
    }

    companion object {
        /**
         * Between a thread's looks for a free tree, [tries] of them so far: a few in a row, and then it lets another thread have
         * its core. A virtual thread that has a tree may have lost its platform thread, in a lock of the JDK's as it makes a
         * node, and never gets one again if those that wait for the tree keep them all.
         */
        fun pause(tries: Int) = if (tries < SPINS) Thread.onSpinWait() else Thread.yield()

        private const val SPINS = 16

        @JvmStatic
        private val BUSY: VarHandle = MethodHandles.lookup().findVarHandle(CoarseTree::class.java, "busy", Int::class.javaPrimitiveType)
    }
}

/**
 * One coarse type's totals over every path and every thread: what the per-type statistics are
 * taken from. Built from the tree when the report is taken, never written on the hot path.
 */
internal class CoarseAgg(@JvmField val type: Int) {
    @JvmField var count: Long = 0
    @JvmField var sumNanos: Long = 0
    @JvmField var minNanos: Long = Long.MAX_VALUE
    @JvmField var maxNanos: Long = 0
    @JvmField val spans = Spans()

    fun mergeFrom(o: CoarsePath) {
        count += o.count
        sumNanos += o.sumNanos
        if (o.minNanos < minNanos) minNanos = o.minNanos
        if (o.maxNanos > maxNanos) maxNanos = o.maxNanos
        spans.addAll(o.spans)
    }
}

/**
 * One id per path of coarse types, shared by every thread's tree: `request > parse` is the same id
 * in all of them. The trees are per thread and merged by path when the report is taken, so anything
 * that must count once per path - a pause, which stops every thread at once - needs a name for the
 * path that is not one thread's node. Assigned when a node is first created, which is once per
 * thread per path, never on the hot path.
 */
internal object PathIds {
    const val ROOT = 0
    private val ids = java.util.concurrent.ConcurrentHashMap<Long, Int>()
    private val next = java.util.concurrent.atomic.AtomicInteger(ROOT + 1)

    /**
     * The id of the path [type] under [parent], an overflow node apart when [past], a fork apart when [forked].
     * No computeIfAbsent: its lambda's class is made at the first new path, in the middle of a session (see
     * loadAhead). Two threads seeing a new path at once each take an id, and the one put first stays.
     */
    fun of(parent: Int, type: Int, past: Boolean, forked: Boolean = false): Int {
        val key = (parent.toLong() shl 32) or ((type + 1).toLong() shl 2) or (if (forked) 2L else 0L) or (if (past) 1L else 0L)
        ids[key]?.let { return it }
        val id = next.getAndIncrement()
        return ids.putIfAbsent(key, id) ?: id
    }
}

/**
 * Opens an execution of coarse type [type] on this thread and returns it: the one way an execution
 * opens, for `op` and `enter` alike. The calls made so far go to the execution being left.
 *
 * Inline, so `op` compiles to what it would hold written out; the tree walk stays behind
 * [OpSlot.pathFor], which is not.
 */
@PublishedApi
internal inline fun OpSlot.openCoarse(type: Int, byEnter: Boolean = false): Execution {
    if (context.kind == MADE) holdTop(type, opened = true)
    val parent = executionOpaque()
    if (parent == null && onCoroutinePool && context === own) Profiler.noteUnfollowedRoot(type)
    flushCounts(parent)
    val ctx = Execution(type, parent, System.nanoTime(), pathFor(parent, type, context), context, byEnter)
    setExecutionOpaque(ctx)
    return ctx
}

/**
 * Closes [ctx] at the end of its `op` block, on the slot of the thread the block ends on: the slot it
 * opened on, unless the block moved to another thread, which only a coroutine does. It closes there
 * only as the last one open in that thread's context, the context that opened it; otherwise the run
 * fails, and no other thread's slot is written.
 *
 * About a nanosecond: the thread's id against the slot's, and two compares.
 */
@PublishedApi
internal inline fun OpSlot.closeOp(ctx: Execution, recorded: (CoarsePath?, Long) -> Unit = { _, _ -> }) {
    val s = if (currentThreadId() == threadId) this else Profiler.slot()
    if (s.context.kind == MADE) s.holdTop(ctx.type, opened = false)
    if (s.executionOpaque() === ctx && ctx.context === s.context) s.closeCoarse(ctx, recorded)
    else Profiler.opClosedWrong(s, ctx, moved = s !== this)
}

/**
 * Closes [ctx], the innermost execution on this thread, and records its time: the one way an
 * execution closes, for `op` and `exit` alike, once they have checked it may. [recorded]
 * gets the node and the time before the calls are flushed, for the keyed form to keep the slowest in.
 */
@PublishedApi
internal inline fun OpSlot.closeCoarse(ctx: Execution, recorded: (CoarsePath?, Long) -> Unit = { _, _ -> }) {
    lastOp = ctx.type
    // Restored before the span is recorded, so the recording itself is never billed to the
    // execution it is closing.
    setExecutionOpaque(ctx.parent)
    // Marked the moment this thread leaves it, and before the span is recorded: from here on,
    // any thread still working within it is working under an execution that is over.
    //
    // After the slot is restored, deliberately. The sampler treats a closed execution as stale
    // only if the slot still holds it, so marking first would leave a window — one opaque store
    // wide — in which this thread's own exit looks like an escape. **No test covers this**: the
    // window is a nanosecond or two against a 1 ms sampling step, so swapping these two lines
    // leaves the suite green.
    ctx.markClosed()
    val end = System.nanoTime()
    val nanos = end - ctx.startNanos
    // Past the moment the next tick was due: the sampler is behind, and that tick needs to know this one closed.
    if (end > Profiler.dueOpaque()) closedLate(ctx, end, onThread = true)
    recorded(recordSpan(ctx, nanos), nanos)
    flushCounts(ctx)
}

/**
 * Closes the innermost execution of this thread's strand as an `exit(op)` does, the strand being the one on
 * this thread: the one `enter` opened, the last one still open in that strand. Checked against [type];
 * anything else fails the run, and is never thrown. With nothing open in the strand it is ignored and
 * counted, as the fine `exit` is.
 */
internal fun OpSlot.exitEntered(type: Int) {
    holdTop(type, opened = false)
    val e = executionOpaque()
    if (e != null && e.type == type && e.byEnter && e.context === context) closeCoarse(e)
    else Profiler.exitClosedWrong(this, type)
}

/** [exitEntered] with a [key] kept when the execution is among the slowest of its op, as `exit(op, key)` does. */
internal fun OpSlot.exitEntered(type: Int, key: Any?) {
    holdTop(type, opened = false)
    val e = executionOpaque()
    if (e != null && e.type == type && e.byEnter && e.context === context) closeCoarse(e) { node, nanos ->
        if (key != null && node != null && nanos > node.slowFloor) keyOf { key }?.let { node.recordSlow(nanos, it) }
    }
    else Profiler.exitClosedWrong(this, type)
}

/**
 * Opens an execution of coarse type [type] in [c], a strand not on top of this thread, as `s.open` does: under
 * [c]'s innermost, this thread's context left as it is. The calls and bytes so far go to what this thread is
 * inside, as at any boundary; the execution's own bytes go to it, as an `op`'s do. Written by compare-and-set,
 * tried again when another thread changed [c] meanwhile: what is recorded depends on the order of the steps,
 * never on two of them landing at the same moment. [c] is then listed for the sampler, as [takeOff] does, since
 * it may wait on no thread.
 */
internal fun OpSlot.openInStrand(c: Strand, type: Int) {
    flushCounts(callsIn())
    var e: Execution
    do {
        val parent = Strand.INNERMOST.getAcquire(c) as Execution?
        e = Execution(type, parent, System.nanoTime(), pathFor(parent, type, c), c, byEnter = true)
        // Opened with its strand on no thread, or on another's.
        e.split = true
    } while (!Strand.INNERMOST.compareAndSet(c, parent, e))
    flushCounts(e)
    tellSampler(c)
}

/**
 * Closes [c]'s innermost execution, of coarse type [type], [c] a strand not on top of this thread, as `s.close`
 * does, and records its time, with [key] when it is among the slowest. Checked as [exitEntered] checks, and
 * written by compare-and-set as [openInStrand] is, checked again when tried again. Nothing of this thread's goes
 * to it.
 */
internal fun OpSlot.closeInStrand(c: Strand, type: Int, key: Any?) {
    var e: Execution?
    do {
        e = Strand.INNERMOST.getAcquire(c) as Execution?
        if (e == null || e.type != type || !e.byEnter || e.context !== c) return Profiler.exitClosedWrong(this, type, c, byClose = true)
    } while (!Strand.INNERMOST.compareAndSet(c, e, e.parent))
    // After the strand lets it go, as in [closeCoarse].
    e.markClosed()
    val end = System.nanoTime()
    val nanos = end - e.startNanos
    if (end > Profiler.dueOpaque()) closedLate(e, end, onThread = false)
    val node = recordSpan(e, nanos)
    if (key != null && node != null && nanos > node.slowFloor) keyOf { key }?.let { node.recordSlow(nanos, it) }
    tellSampler(c)
}

/** A key as kept: null keeps none, and a key that throws is named rather than allowed to replace whatever the body threw. */
@PublishedApi
internal inline fun keyOf(key: () -> Any?): String? =
    try {
        key()?.toString()
    } catch (e: Exception) {
        "(the key threw ${e.javaClass.simpleName})"
    }
