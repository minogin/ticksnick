package com.ticksnick

import java.lang.invoke.VarHandle
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.locks.LockSupport
import kotlin.math.min

/**
 * How many times the sampler reads a thread's fine label and coarse execution before it gives up on
 * the thread for this tick, when its coarse execution changed during every read. See
 * [OpSlot.executionChanges].
 */
internal const val PAIR_READ_TRIES = 3

/**
 * For tests: how long to hold tick k back past its time, in nanoseconds, given k; null in every real session.
 * Called on the sampler's thread once tick k - 1 is taken, so a test can act between the two ticks. A tick held
 * back is late as one the scheduler kept off a core: no pause, its time the tick's.
 */
internal var holdTick: ((Long) -> Long)? = null

/**
 * How the sampler waits for its next tick.
 *
 * PARK and SLEEP depend on the scheduler: on a busy machine they overshoot the step, and skip the
 * ticks they missed, so there are fewer samples, and they do not measure pauses. SPIN holds the step, at the
 * price of a core.
 *
 * SPIN is the default from 4 processors, PARK below that, where a spinning sampler would hold a large
 * share of the machine.
 */
enum class WaitStrategy {
    /** LockSupport.parkNanos — free, but only as punctual as the scheduler is willing to be. */
    PARK,

    /** Thread.sleep(1) in a loop: as punctual as the scheduler, as PARK is. */
    SLEEP,

    /** Busy-spin on nanoTime - punctual, at the price of a whole core. */
    SPIN,
}

/**
 * Log-2 buckets for the length of a long execution in ticks: 24 of them reach 16 million ticks,
 * which is four and a half hours at a 1 ms step.
 */
internal const val STUCK_BUCKETS = 24

/**
 * Slots in the table of (execution, key) pairs counted in one tick - see `Sampler.widen`. A power of
 * two, and far more than a tick holds: an entry per open coarse execution, per (execution, fine
 * label) running, and per execution with a thread under it.
 */
private const val PAIR_TABLE = 8192

/** How far one lookup probes before it gives up and answers "first": a full table reads parallelism low, never wrong-way. */
private const val PAIR_PROBES = 64

/** Where fine labels start among the table's keys: a fine label `f` is `FINE_KEY + f`. */
private const val FINE_KEY = MAX_COARSE_TYPES

/** Where the fine labels of forks start among them: see [Sampler.countFork]. */
private const val FORK_FINE_KEY = FINE_KEY + MAX_OPERATIONS + 1

/** Where the paths of fine ops of forks start among them, two keys a path: at it or deeper, and at it alone. See [Sampler.countPath]. */
private const val FORK_PATH_KEY = FORK_FINE_KEY + MAX_OPERATIONS + 1

/** The parent key of a root execution in that table: roots share it, so they count against each other. */
private val ROOT = Any()

/**
 * Entries of the threads' lists of waiting contexts the safety net reads each tick, to find any its
 * tables count wrong: a fixed cost a tick, so a round of the lists takes longer the more wait.
 */
private const val NET_PER_TICK = 64

/**
 * The sampling thread. Wakes on a fixed step, reads every slot, adds to the counters for whatever
 * id it found. Reads other threads' slots with opaque reads and no further synchronisation,
 * deliberately: a sample is one instant's reading and needs no ordering with anything else.
 *
 * **A sample adds the time its tick stands for, not 1:** the time since the previous tick, less any
 * of it every thread was stopped for. So a counter of samples holds nanoseconds, and a run of ticks
 * adds up to the time it covered, however unevenly the ticks fell, where ticks counted 1 each and
 * turned into time by the mean step would read a stretch long wherever they fell closer together
 * than the mean. Counts that are not samples stay counts: ticks, executions, threads.
 *
 * Counters are plain longs: this thread is their only writer.
 */
internal class Sampler(
    internal val stepNanos: Long,
    internal val wait: WaitStrategy = WaitStrategy.SPIN,
    jitterFraction: Double = 0.5,
    dutyWindowNanos: Long = DutyCycle.DEFAULT_WINDOW_NANOS,
    /**
     * Whether each hit also records whether the owning thread was runnable.
     *
     * A switch and not a constant, because
     * the cost of this has to be measurable against its own absence, and a thing that is always on
     * can only be priced by argument.
     */
    val sampleState: Boolean = true,
) : Thread("sampler") {

    /**
     * Why the session stopped early, or null if it did not. Set the moment the leak is noticed, on
     * the thread that noticed it, so a run that cannot be right ends there rather than at the end.
     */
    @Volatile
    var failure: String? = null
        private set

    /**
     * The duty cycle rides on this thread's tick loop, but at its own far lower rate — it costs one
     * native call per thread and it is measuring something that moves in scheduler ticks. Carried
     * here rather than on a thread of its own because this thread already walks the slot list, and
     * because the two must cover exactly the same span if the bound is to apply to these shares.
     */
    private val duty = DutyCycle(dutyWindowNanos)

    /** Time this thread was itself stopped, which is time every thread was. See [PauseTracker]. */
    // A sampler that parks or sleeps is late on every tick by the scheduler's doing, so its lateness
    // is no pause: nothing is counted, charged or subtracted, and the report says pauses were not measured.
    private val pause = PauseTracker(if (wait == WaitStrategy.SPIN) stepNanos else Long.MAX_VALUE, GcPauseClock.pauseNanos())

    /** When to next look for slots whose thread died without releasing. See Profiler.reclaimDeadSlots. */
    private var nextReclaim = Long.MIN_VALUE

    /** When each tick is due. See [TickSchedule]. */
    private val schedule = TickSchedule(stepNanos, jitterFraction)

    /** Hits per operation; the last entry counts slots that held no operation. */
    internal val counters = LongArray(MAX_OPERATIONS + 1)

    /**
     * Of those hits, the ones that caught an execution which had already been running at the
     * previous tick — see [stuckHits] and the arrays below.
     */
    internal val stuckHits = LongArray(MAX_OPERATIONS)

    /** How many distinct executions lasted across a tick: one per unbroken run of stuck samples. */
    internal val stuckInstances = LongArray(MAX_OPERATIONS)

    /**
     * Of those hits, the ones where the owning thread was **not** runnable — parked, blocked, or
     * waiting. Zero everywhere when [sampleState] is off.
     *
     * `RUNNABLE` is not the same as *on a core*: it also covers a thread the scheduler has
     * preempted — a sizeable share of wall time on a busy machine, even for code that never blocks — and a
     * thread sitting in a blocking socket read, which the JVM cannot see into. So this counts
     * waiting that some *other thread* caused, which is the kind that does not add up across
     * threads. Separating on-a-core from preempted needs the per-thread duty cycle.
     */
    internal val waitingHits = LongArray(MAX_OPERATIONS)

    /** The paths of fine ops the samples were in. */
    internal val paths = FinePaths()

    /** Samples inside an operation that caught another one inside it, once each: with its own, its whole time. */
    internal val outerHits = LongArray(MAX_OPERATIONS)

    /** Samples of a path as deep as a slot holds, by the outermost op in it: an op around that one may be missing. */
    internal val cutHits = LongArray(MAX_OPERATIONS)

    /**
     * Hits that were both stuck and waiting — a long execution caught with its thread parked.
     *
     * The pairing is the point. An operation that waits *somewhere* is not the same as one whose
     * *long* executions are where the waiting happens, and it is the second that decides whether a
     * flagged operation is honest-but-coarse or is occupancy masquerading as CPU. Without it the
     * verdict would have to charge the whole run's off-CPU budget against every operation
     * separately and could only ever say "cannot say which".
     */
    internal val stuckWaitingHits = LongArray(MAX_OPERATIONS)

    /**
     * The longest unbroken run of stuck ticks one execution produced, per operation, as the time
     * those ticks stand for: from the first tick that saw the execution open to the last, so a
     * lower bound on its length. It is what tells two dozen resizes of ten milliseconds from one
     * lock held for two seconds, which a share cannot.
     */
    internal val longestStuckTicks = LongArray(MAX_OPERATIONS)

    /**
     * Runs of stuck ticks by length, [STUCK_BUCKETS] log-2 buckets per operation, recorded when a
     * run ends. Kept for a reader who wants the distribution; the report prints the longest.
     */
    internal val stuckRunHist = LongArray(MAX_OPERATIONS * STUCK_BUCKETS)

    /**
     * Of the samples that caught a thread inside no label at all, the ones where it was not
     * runnable.
     *
     * The unlabelled column is the one place a reader has no other instrument for. A large
     * unlabelled share reads as "the labels miss most of the run", which is alarming, and this says
     * whether that time was work nobody labelled or a thread doing nothing at all — two findings
     * with nothing in common.
     */
    var idleWaitingHits: Long = 0; private set

    /** Ticks at which at least one thread was in no op: outside every label, fine and coarse. */
    var noOpActiveTicks: Long = 0; private set

    /** As `seenAt`, for [noOpActiveTicks]. */
    private var noOpSeenAt = -1L

    /**
     * Ticks at which at least one thread was inside the operation — its wall-clock footprint,
     * counted once however many threads were in it.
     *
     * This is the divisor that turns summed occupancy back into elapsed time. Occupancy alone
     * cannot distinguish a hundred threads waiting one second from one thread waiting a hundred
     * seconds; both are a hundred thread-seconds and their real costs are a hundredfold apart.
     * `activeTicks` is the first, `hits / activeTicks` is the mean concurrency that
     * separates them, and on a contended lock that is the difference between *break up the convoy*
     * and *design the contention out*.
     */
    internal val activeTicks = LongArray(MAX_OPERATIONS)

    /**
     * The most threads ever seen inside an operation at one tick.
     *
     * The mean concurrency beside it - `hits / activeTicks` - cannot say whether three threads sat
     * inside throughout or six were there half the time, and those are different programs. A peak
     * is a lower bound by construction, since a burst between two ticks is a burst nobody saw, and
     * it inherits the same noise floor as every other sampled number here.
     */
    internal val peakInside = IntArray(MAX_OPERATIONS)

    /** How many threads this tick has found inside each operation so far. See [peakInside]. */
    private val insideThisTick = IntArray(MAX_OPERATIONS)

    /**
     * The tick at which each operation was last seen, so [activeTicks] counts ticks and not slots.
     * A stamp rather than a flag array cleared each tick: one write when an operation first appears
     * in a tick, and nothing at all for the operations that did not.
     */
    private val seenAt = LongArray(MAX_OPERATIONS) { -1L }

    /** Samples that caught a thread inside an execution of this coarse type, innermost only. */
    internal val coarseHits = LongArray(MAX_COARSE_TYPES)

    /** Of those, the ones whose thread was runnable. `hits - running` is the waiting, sampled. */
    internal val coarseRunningHits = LongArray(MAX_COARSE_TYPES)

    /**
     * Samples inside this coarse type, innermost, with **no fine label open**: the span's own work.
     *
     * The quantity that lets both tiers share one table. A fine operation's hits are self time by
     * construction - the hook keeps only the innermost id - so fine hits partition the labelled
     * samples between fine operations. These are the samples left over inside a span: work the
     * coarse operation did itself rather than delegated to something also labelled. Fine hits and
     * these are disjoint and together cover every labelled sample, so one share column can rank
     * both tiers without double counting a parent and its children.
     */
    internal val coarseSelfHits = LongArray(MAX_COARSE_TYPES)

    /** Of [coarseSelfHits], the ones whose thread was runnable. */
    internal val coarseSelfRunningHits = LongArray(MAX_COARSE_TYPES)

    /** Ticks at which at least one thread was doing this type's own work. */
    internal val coarseSelfActiveTicks = LongArray(MAX_COARSE_TYPES)

    /** The most threads seen doing this type's own work at one tick: its row's `Peak threads`. */
    internal val coarseSelfPeak = IntArray(MAX_COARSE_TYPES)

    /** As `seenAt`, for [coarseSelfActiveTicks]. */
    private val coarseSelfSeenAt = LongArray(MAX_COARSE_TYPES) { -1L }

    /** How many threads this tick has found doing each type's own work. See [coarseSelfPeak]. */
    private val coarseSelfInsideThisTick = IntArray(MAX_COARSE_TYPES)

    /**
     * Samples caught anywhere **under** this coarse type, itself included.
     *
     * The self/inclusive distinction the fine tier never needed: a fine operation is atomic, so its
     * self time is its inclusive time, while a coarse operation exists precisely to contain others.
     * Counted by walking the parent chain, deduplicated by type so that a type nested inside itself
     * is credited once for a sample rather than once per level.
     */
    internal val coarseInclusiveHits = LongArray(MAX_COARSE_TYPES)

    /** Of [coarseInclusiveHits], the ones whose thread was runnable. `span - this` is the waiting. */
    internal val coarseRunningInclusiveHits = LongArray(MAX_COARSE_TYPES)

    /**
     * Distinct executions of this type occupied at each tick, summed over ticks.
     *
     * The denominator of the second factor. `inclusiveHits / instanceTicks` is threads per
     * execution — **parallelism** — and `inclusiveHits / activeTicks` is threads per tick, so the
     * two divided give executions in flight. Counted by stamping the execution rather than a
     * table, because the thing being counted is an instance and only the instance can identify
     * itself; three threads inside one execution stamp it once.
     */
    internal val coarseInstanceTicks = LongArray(MAX_COARSE_TYPES)

    /** Ticks at which at least one thread was anywhere under this coarse type. */
    internal val coarseActiveTicks = LongArray(MAX_COARSE_TYPES)

    /** As [seenAt], for coarse types, so [coarseActiveTicks] counts ticks and not slots. */
    private val coarseSeenAt = LongArray(MAX_COARSE_TYPES) { -1L }

    /**
     * The cross-tabulation: `[coarse type][fine operation]`, the last column being *no fine label*.
     *
     * Every sample records the pair, which is the one thing neither tier can produce alone — fine
     * sampling says what is hot but not what it was for, coarse spans say where the time went but
     * not why. 131 KB, flat and indexed rather than nested so the tick loop does one bounds check.
     */
    internal val pairHits = LongArray(MAX_COARSE_TYPES * (MAX_OPERATIONS + 1))

    /**
     * The (execution, key) pairs counted this tick, open-addressed and stamped with the tick, so
     * nothing is cleared between ticks. See [widen].
     */
    private val pairParent = arrayOfNulls<Any>(PAIR_TABLE)
    private val pairType = IntArray(PAIR_TABLE)
    private val pairStamp = LongArray(PAIR_TABLE) { -1L }
    private val pairCount = IntArray(PAIR_TABLE)
    private val pairMax = LongArray(PAIR_TABLE)

    private fun slotOf(parent: Any, key: Int): Int =
        (((System.identityHashCode(parent) * 31 + key) * -0x61c88647) ushr 16) and (PAIR_TABLE - 1)

    /**
     * Counts one more (execution, key) this tick, a count that weighs: the most any of them stood for, [q] for each. Returns
     * what [q] adds to it, all of it the first time; a full table answers [q]. On a tick on time every [q] is the
     * tick's time, so the first one counts and the rest add nothing, as a count of firsts would.
     */
    private fun widen(parent: Any, key: Int, q: Long): Long {
        var i = slotOf(parent, key)
        repeat(PAIR_PROBES) {
            if (pairStamp[i] != ticks) {
                pairStamp[i] = ticks
                pairParent[i] = parent
                pairType[i] = key
                pairCount[i] = 1
                pairMax[i] = q
                return q
            }
            if (pairParent[i] === parent && pairType[i] == key) {
                pairCount[i]++
                val m = pairMax[i]
                if (q <= m) return 0
                pairMax[i] = q
                return q - m
            }
            i = (i + 1) and (PAIR_TABLE - 1)
        }
        return q
    }

    // A late tick: the moments it stands for.
    //
    // A tick's samples stand for the time since the tick before, and are credited to whatever is open when the walk
    // reads it. On time, that is a step, and an execution opened or closed in it gains or loses part of one, at
    // random, so it evens out. A late tick is a long gap, and the work that opens executions is often what made it
    // late: a burst opens a hundred at once, and each would read the whole gap as its own. So a late tick stands for
    // the moments that were due in its gap, and for the walk: each execution is credited the moments it was open
    // at, from its start, which it keeps; one that closed in the gap is noted at its close ([OpSlot.closedLate]),
    // with its end, and credited the moments before it. A tick on time is not touched.

    /** How many moments this tick stands for, 0 for a tick on time; [mom] the moments, the walk last; [cum] their time summed. */
    private var momN = 0
    private var mom = LongArray(64)
    private var cum = LongArray(65)

    /** The time this tick's samples stand for: `w` in [loop]. */
    private var tickW = 0L

    /** When this tick was: `now` in [loop]. */
    private var tickAt = 0L

    /**
     * Makes a late tick stand for [due], the moment it waited for, the grid points the schedule skips after it, and
     * [now], the walk. Each moment weighs the time since the one before, the first since [prev]; a pause comes off
     * the last ones, since it ended as the walk began.
     */
    private fun moments(due: Long, skipped: LongArray, prev: Long, now: Long, paused: Long) {
        val most = skipped.size + 2
        if (mom.size < most) {
            mom = LongArray(most)
            cum = LongArray(most + 1)
        }
        var n = 0
        if (due > prev && due < now) mom[n++] = due
        for (g in skipped) if (g > prev && g < now && (n == 0 || g > mom[n - 1])) mom[n++] = g
        mom[n++] = now
        var last = prev
        for (j in 0 until n) {
            cum[j + 1] = mom[j] - last
            last = mom[j]
        }
        var p = paused
        var j = n
        while (p > 0 && j > 0) {
            val cut = min(p, cum[j])
            cum[j] -= cut
            p -= cut
            j--
        }
        cum[0] = 0
        for (k in 1..n) cum[k] += cum[k - 1]
        momN = n
    }

    /** The first of the moments before the walk at or after [x]; the walk's index if none is. */
    private fun firstAt(x: Long): Int {
        var lo = 0
        var hi = momN - 1
        while (lo < hi) {
            val m = (lo + hi) ushr 1
            if (mom[m] < x) lo = m + 1 else hi = m
        }
        return lo
    }

    /** The part of [w] an execution opened at [start] and open at the walk stands for: the moments from its start on. */
    private fun covOpen(start: Long, w: Long): Long = if (momN == 0 || start <= mom[0]) w else cum[momN] - cum[firstAt(start)]

    /** The part of a late tick an execution open from [start] to [end] stands for: the moments before the walk it was open at. */
    private fun covClosed(start: Long, end: Long): Long =
        if (momN == 0) 0L else (cum[firstAt(end)] - cum[firstAt(start)]).coerceAtLeast(0L)

    /**
     * Counts [q] of [p]'s time as its own, [p] the innermost execution on this thread then: by type, and on its
     * path by fine label [fine] and [path] of fine ops, -1 for none, if its work is its own, on [strand]. Returns [q] if it was its own work under no
     * fine label, the time it takes out of no op; else 0.
     */
    private fun ownTime(p: Execution, strand: Strand?, fine: Int, path: Int, waiting: Boolean, q: Long): Long {
        val t = p.type
        coarseHits[t] += q
        if (!waiting) coarseRunningHits[t] += q
        val mine = p.ownsWorkOn(strand)
        val node = p.path
        if (node != null) {
            if (mine) countOwn(p, node, fine, path, !waiting, q) else countFork(p, node, fine, path, !waiting, q)
        }
        if (path >= 0 || !mine) return 0
        coarseSelfHits[t] += q
        if (!waiting) coarseSelfRunningHits[t] += q
        if (coarseSelfSeenAt[t] != ticks) {
            coarseSelfSeenAt[t] = ticks
            coarseSelfMax[t] = q
            coarseSelfActiveTicks[t] += q
            coarseSelfInsideThisTick[t] = 1
        } else {
            if (q > coarseSelfMax[t]) {
                coarseSelfActiveTicks[t] += q - coarseSelfMax[t]
                coarseSelfMax[t] = q
            }
            // One more thread, not one more execution: a thread credits several in one late tick, in turn.
            if (coarseSelfVisitAt[t] != visit) coarseSelfInsideThisTick[t]++
        }
        coarseSelfVisitAt[t] = visit
        if (coarseSelfInsideThisTick[t] > coarseSelfPeak[t]) coarseSelfPeak[t] = coarseSelfInsideThisTick[t]
        return q
    }

    /**
     * Counts [add] of type [pt]'s time, [p] the outermost execution of it in a chain, open [wp] of this tick: the
     * per-type counts, once per type per sample, with the most one execution of it stood for this tick.
     */
    private fun typeInclusive(p: Execution, pt: Int, fine: Int, waiting: Boolean, add: Long, wp: Long, first: Boolean) {
        coarseInclusiveHits[pt] += add
        if (!waiting) coarseRunningInclusiveHits[pt] += add
        pairHits[pt * (MAX_OPERATIONS + 1) + fine] += add
        if (coarseSeenAt[pt] != ticks) {
            coarseSeenAt[pt] = ticks
            coarseActiveMax[pt] = wp
            coarseActiveTicks[pt] += wp
        } else if (wp > coarseActiveMax[pt]) {
            coarseActiveTicks[pt] += wp - coarseActiveMax[pt]
            coarseActiveMax[pt] = wp
        }
        if (first && p.tickStamp != ticks) {
            p.tickStamp = ticks
            coarseInstanceTicks[pt] += wp
        }
    }

    /** [q] of a thread's time in no op this tick: once per tick, the most any thread was. */
    private fun noOpFor(q: Long) {
        if (noOpSeenAt != ticks) {
            noOpSeenAt = ticks
            noOpMax = q
            noOpActiveTicks += q
        } else if (q > noOpMax) {
            noOpActiveTicks += q - noOpMax
            noOpMax = q
        }
    }

    /**
     * The time in no op by the coarse op its thread closed last ([OpSlot.lastOp]): the type's at `type + 1`, at 0 that of threads that
     * closed none. All of it, the part with the thread running, and once per tick.
     */
    val afterHits = LongArray(MAX_COARSE_TYPES + 1)
    val afterRunningHits = LongArray(MAX_COARSE_TYPES + 1)
    val afterActiveTicks = LongArray(MAX_COARSE_TYPES + 1)
    private val afterSeenAt = LongArray(MAX_COARSE_TYPES + 1) { -1L }
    private val afterMax = LongArray(MAX_COARSE_TYPES + 1)

    /** [q] of a thread's time in no op this tick, its last coarse op being of type [last]. */
    private fun noOpAfter(last: Int, q: Long, waiting: Boolean) {
        val i = if (last in 0 until MAX_COARSE_TYPES) last + 1 else 0
        afterHits[i] += q
        if (!waiting) afterRunningHits[i] += q
        if (afterSeenAt[i] != ticks) {
            afterSeenAt[i] = ticks
            afterMax[i] = q
            afterActiveTicks[i] += q
        } else if (q > afterMax[i]) {
            afterActiveTicks[i] += q - afterMax[i]
            afterMax[i] = q
        }
    }

    /** The most a type, its own work, and no op stood for this tick, for the counts once per tick. */
    private val coarseActiveMax = LongArray(MAX_COARSE_TYPES)
    private val coarseSelfMax = LongArray(MAX_COARSE_TYPES)

    /** Which thread's visit last did each type's own work, so [coarseSelfPeak] counts threads: see [visit]. */
    private val coarseSelfVisitAt = LongArray(MAX_COARSE_TYPES) { -1L }

    /** A number for each thread's visit in each tick's walk. */
    private var visit = 0L
    private var noOpMax = 0L

    /** Closes this visit keeps from a thread's late list: the execution, the part of the tick it stands for, on a thread or not. */
    private var clX = arrayOfNulls<Execution>(64)
    private var clW = LongArray(64)
    private var clOn = BooleanArray(64)

    /** Each close's end, and the start of the part of the tick it stands for on its thread: see [clipTurns]. */
    private var clE = LongArray(64)
    private var clS = LongArray(64)

    /** The part of the tick each was open at, on its thread or not. */
    private var clO = LongArray(64)

    /** The end of the wait this visit's virtual thread woke from in the gap, and closed the op it waited in: see [wake]. */
    private var wokeAt = Long.MIN_VALUE

    /**
     * Reads the executions [s]'s thread closed while this sampler was behind ([OpSlot.closedLate]) and keeps those
     * this tick credits: open at one of its moments before the walk, and closed before the walk read the slot, at
     * the count of changes [before], so the chain it read does not show them. One closed after it is in that chain.
     * [offOnly] keeps only those in strands on no thread. Returns how many it kept: none on a tick on time.
     */
    private fun drainLate(s: OpSlot, before: Int, offOnly: Boolean): Int {
        val wr = OpSlot.LATE_WRITTEN.getAcquire(s) as Long
        var r = s.lateRead
        if (r >= wr) return 0
        val a = OpSlot.LATE.getAcquire(s) as Array<Execution?>
        val info = OpSlot.LATE_INFO.getAcquire(s) as LongArray
        val m = (a.size - 1).toLong()
        var k = 0
        while (r < wr) {
            val i = (r and m).toInt()
            val x = a[i]
            // Before the read count moves past it: until then the thread writes nothing here.
            a[i] = null
            r++
            if (x == null || momN == 0) continue
            val how = info[2 * i + 1]
            val on = how and 1L == 1L
            if (on && (offOnly || (how shr 1).toInt() - before > 0)) continue
            val cx = covClosed(x.startNanos, info[2 * i])
            if (cx <= 0) continue
            if (k == clX.size) {
                clX = clX.copyOf(k * 2)
                clW = clW.copyOf(k * 2)
                clOn = clOn.copyOf(k * 2)
                clE = clE.copyOf(k * 2)
                clS = clS.copyOf(k * 2)
                clO = clO.copyOf(k * 2)
            }
            clX[k] = x
            clW[k] = cx
            clOn[k] = on
            clE[k] = info[2 * i]
            clS[k] = x.startNanos
            clO[k] = cx
            k++
        }
        OpSlot.LATE_READ.setRelease(s, r)
        return k
    }

    /**
     * The time the [k] closes kept held [p]'s place as the innermost: its children among them, on a thread if [on],
     * else on none, each from [from] on, where [p]'s part of the tick on this thread begins.
     */
    private fun closedUnder(p: Execution, k: Int, on: Boolean, from: Long = Long.MIN_VALUE): Long {
        var t = 0L
        for (i in 0 until k) {
            if (clOn[i] != on || clX[i]!!.parent !== p) continue
            t += if (from <= clS[i]) clW[i] else covClosed(from, clE[i])
        }
        return t
    }

    // A thread takes up strands in turn: a late tick's gap can hold the end of one strand's turn and the start of
    // another's, as a pool thread runs one coroutine and then the next. An execution is credited the moments it was
    // open at, but this thread was in it only since the last close, on this thread, of an execution not under it:
    // before that close the thread was in that other execution. Without this, a thread that closed one coroutine's
    // op and took up another's, open since before the gap, would count the gap's first part twice.

    /** Whether [x] is [p] or under it. */
    private fun under(x: Execution, p: Execution): Boolean {
        var e: Execution? = x
        var d = 0
        while (e != null && d < MAX_COARSE_DEPTH) {
            if (e === p) return true
            e = e.parent
            d++
        }
        return false
    }

    /** Where [p]'s part of this tick on the thread begins: the last of the first [k] closes on it not under [p]. */
    private fun turnFrom(p: Execution, k: Int): Long {
        var from = Long.MIN_VALUE
        for (i in 0 until k) if (clOn[i] && clE[i] > from && !under(clX[i]!!, p)) from = clE[i]
        return from
    }

    /** Each of the [k] closes on the thread stands for the part of the tick from its start or its turn's, whichever is later. */
    private fun clipTurns(k: Int) {
        for (i in 1 until k) {
            if (!clOn[i]) continue
            val x = clX[i]!!
            val from = turnFrom(x, i)
            if (from <= clS[i]) continue
            clS[i] = from
            clW[i] = covClosed(from, clE[i])
        }
    }

    /**
     * The first of the [k] closes kept is the execution this virtual thread waited in at the last tick, [was]: it waited
     * on, and closed it once it woke. When it woke is not known, and an op that waits ends as its wait does, so its part of
     * the tick is off thread, and the thread was in the others, and in the chain, only since. Else as many threads as
     * woke in one gap, thousands, would each count as running all of it.
     */
    private fun wake(was: Execution?, k: Int) {
        wokeAt = Long.MIN_VALUE
        if (was == null || k == 0 || clX[0] !== was || !clOn[0]) return
        clOn[0] = false
        wokeAt = clE[0]
        for (i in 1 until k) if (clOn[i] && clS[i] < wokeAt) {
            clS[i] = wokeAt
            clW[i] = covClosed(wokeAt, clE[i])
        }
    }

    /** Whether [e] is among the [k] closes kept, or in the chain from [ctx] up. */
    private fun knownOpen(e: Execution, ctx: Execution?, k: Int): Boolean {
        for (i in 0 until k) if (clX[i] === e) return true
        var p = ctx
        var d = 0
        while (p != null && d++ < MAX_COARSE_DEPTH) {
            if (p === e) return true
            p = p.parent
        }
        return false
    }

    /** Whether an execution above [x] is of its type: then the per-type counts have its time already. */
    private fun typeAbove(x: Execution): Boolean {
        var p = x.parent
        var d = 0
        while (p != null && d++ < MAX_COARSE_DEPTH) {
            if (p.type == x.type) return true
            p = p.parent
        }
        return false
    }

    /** What [creditClosed] adds to the thread's time in a coarse execution, and to its own work under no fine label. */
    private var closedInCoarse = 0L
    private var closedMine = 0L

    /**
     * Credits the [k] closes kept this visit the part of the tick each stands for: one on this thread as the walk
     * credits an execution of the chain, its own time less its children's among them; one in a strand on no
     * thread as the tables credit one, its parent, if they count it the strand's innermost now, the less by it.
     * [ctx] is the chain the walk read, [waiting] what it read with it. The fine label the walk read is not one a
     * closed execution ran: its time goes under no fine label, so that no label is charged to an execution it
     * did not run under.
     */
    private fun creditClosed(s: OpSlot, k: Int, ctx: Execution?, waiting: Boolean) {
        val fine = NO_OP_INDEX
        closedInCoarse = 0
        closedMine = 0
        for (i in 0 until k) {
            val x = clX[i]!!
            val cx = clW[i]
            val open = if (wokeAt == Long.MIN_VALUE) cx else clO[i]
            val node = x.path
            if (clOn[i]) {
                val own = cx - closedUnder(x, k, true, clS[i])
                if (own > 0) closedMine += ownTime(x, x.context, fine, -1, waiting, own)
                if (node != null) {
                    node.inclusiveHits += cx
                    if (!waiting) node.runningInclusiveHits += cx
                    if (!waiting && x.runStamp != ticks) {
                        x.runStamp = ticks
                        node.workingTicks += cx
                    }
                    if (x.nodeStamp != ticks) {
                        x.nodeStamp = ticks
                        node.instanceTicks += open
                        val more = widen(x.parent ?: ROOT, x.type, open)
                        if (more > 0 && !kidsHeld(x.parent, x.type)) node.coveredTicks += more
                    }
                    val f = node.fine ?: LongArray(MAX_OPERATIONS + 1).also { node.fine = it }
                    f[fine] += cx
                }
                if (!typeAbove(x)) typeInclusive(x, x.type, fine, waiting, cx, open, first = true)
                val p = x.parent
                if (p == null || !knownOpen(p, ctx, k)) closedInCoarse += cx
            } else if (node != null) {
                if (x.nodeStamp != ticks) {
                    x.nodeStamp = ticks
                    node.instanceTicks += cx
                    val more = widen(x.parent ?: ROOT, x.type, cx)
                    if (more > 0 && !kidsHeld(x.parent, x.type)) node.coveredTicks += more
                }
                node.offOwnTicks += cx - closedUnder(x, k, false)
                val p = x.parent
                val st = x.context
                if (p != null && st != null && counted(st) === p) p.path?.let { it.offOwnTicks -= cx }
            }
        }
        for (i in 0 until k) clX[i] = null
    }

    /**
     * One sample of fine label [f] in [ctx]'s own time, on its path [node], its thread [running] or not. See
     * `CoarsePath.ownFine`.
     */
    private fun countOwn(ctx: Execution, node: CoarsePath, f: Int, path: Int, running: Boolean, w: Long) {
        val own = node.ownFine ?: LongArray(MAX_OPERATIONS + 1).also { node.ownFine = it }
        own[f] += w
        if (running) (node.ownFineRunning ?: LongArray(MAX_OPERATIONS + 1).also { node.ownFineRunning = it })[f] += w
        val more = widen(ctx, FINE_KEY + f, w)
        if (more > 0) {
            val covered = node.ownFineCovered ?: LongArray(MAX_OPERATIONS + 1).also { node.ownFineCovered = it }
            covered[f] += more
        }
        if (path >= 0) node.nested = countPath(node.nested, path, running, w, more, null)
    }

    /**
     * One sample of [path] in [into], on it alone and on every path around it. [covered] is what it adds to the time an
     * execution was in it: the same for each, an execution's own strand being on one thread; for forks of [forksOf],
     * several of which can be in one op at once, it is asked for each.
     */
    private fun countPath(into: LongArray?, path: Int, running: Boolean, w: Long, covered: Long, forksOf: Execution?): LongArray {
        // A path's id is above those around it, so there is room for them too.
        val need = (path + 1) * NEST_FIELDS
        val a = if (into == null) LongArray(maxOf(need, 8 * NEST_FIELDS)) else if (into.size < need) into.copyOf(maxOf(need, 2 * into.size)) else into
        val at = path * NEST_FIELDS
        a[at + NEST_OWN_HITS] += w
        a[at + NEST_OWN_COVERED] += if (forksOf == null) covered else widen(forksOf, FORK_PATH_KEY + 2 * path + 1, w)
        if (running) a[at + NEST_OWN_RUNNING] += w
        var p = path
        while (p >= 0) {
            val i = p * NEST_FIELDS
            a[i + NEST_HITS] += w
            a[i + NEST_COVERED] += if (forksOf == null) covered else widen(forksOf, FORK_PATH_KEY + 2 * p, w)
            if (running) a[i + NEST_RUNNING] += w
            p = paths.parentOf(p)
        }
        return a
    }

    /** One sample of [path] for the ops around its innermost, each once: see [outerHits]. */
    private fun countOuter(path: Long, w: Long) {
        var rest = path ushr PATH_BITS
        var above = 1
        while (rest != NO_PATH) {
            val op = innermostOf(rest)
            var seen = false
            var inner = path
            for (i in 0 until above) {
                if (innermostOf(inner) == op) seen = true
                inner = inner ushr PATH_BITS
            }
            if (!seen) outerHits[op] += w
            rest = rest ushr PATH_BITS
            above++
        }
        val cut = outermostOfFull(path)
        if (cut >= 0) cutHits[cut] += w
    }

    /**
     * One sample of fine label [f], or of no op, on a fork of [ctx] with no coarse op of its own open, its thread [running] or not:
     * beside [ctx], on its path [node]. See `CoarsePath.forkFine`.
     */
    private fun countFork(ctx: Execution, node: CoarsePath, f: Int, path: Int, running: Boolean, w: Long) {
        val fork = node.forkFine ?: LongArray(MAX_OPERATIONS + 1).also { node.forkFine = it }
        fork[f] += w
        if (running) (node.forkFineRunning ?: LongArray(MAX_OPERATIONS + 1).also { node.forkFineRunning = it })[f] += w
        val more = widen(ctx, FORK_FINE_KEY + f, w)
        if (more > 0) {
            val covered = node.forkFineCovered ?: LongArray(MAX_OPERATIONS + 1).also { node.forkFineCovered = it }
            covered[f] += more
        }
        if (path >= 0) node.forkNested = countPath(node.forkNested, path, running, w, 0, ctx)
    }

    /** The pause this tick is charged, and the latest an execution can have begun and still been open through it. */
    private var tickPaused = 0L
    private var pausedFrom = 0L

    /**
     * Charges this tick's pause to the execution that was the innermost of [strand] on its thread: [ctx], or, begun
     * since the pause, the nearest above it on the strand that was open then. None for a strand with no execution of
     * its own open, a fork; none for one the tables hold, which [countOff] charges. See `CoarsePath.ownPausedNanos`.
     */
    private fun chargeOwnPause(ctx: Execution, strand: Strand?) {
        if (strand != null && counted(strand) === ctx) return
        var e: Execution? = ctx
        var d = 0
        while (e != null && e.ownsWorkOn(strand) && d++ < MAX_COARSE_DEPTH) {
            if (e.startNanos <= pausedFrom) {
                e.path?.let { it.ownPausedNanos += tickPaused }
                return
            }
            e = e.parent
        }
    }


    /**
     * Whether the visited thread is still mounted on its innermost execution: -1 not asked yet this
     * visit, 0 moved on, 1 still there. Reset at each visit; see [stale].
     */
    private var stillMounted = -1

    /**
     * Whether [p], an execution in the chain of [ctx], the innermost one this visit found on slot [s], is
     * stale: closed while [s] still holds [ctx]. The slot is read again on the first closed execution of
     * a visit and the answer kept for the rest of it, so a sample is stale for every counter or for none.
     */
    private fun stale(p: Execution, s: OpSlot, ctx: Execution): Boolean {
        if (!p.isClosed()) return false
        // A virtual thread leaves what it was started in by ending: its slot shows it still.
        if (stillMounted < 0) stillMounted = if (s.executionOpaque() === ctx && (!s.virtual || s.thread.get()?.isAlive == true)) 1 else 0
        return stillMounted == 1
    }

    // What waits on no thread: a request waiting for its reply, a coroutine suspended. Counted from tables
    // this thread keeps, not read again each tick: the threads log each context that leaves them waiting
    // or comes back (`OpSlot.note`), and the tables follow the lines. Each tick then adds what they hold,
    // once per execution and once per parent with one, as the walk counts what a thread is inside - so
    // `Concurrent` counts a request waiting, and the tick costs the contexts that moved, not those waiting.

    /**
     * What this session marks the contexts, executions and nodes its tables touch with: not the sampler
     * itself, which a mark left behind after the session would keep in memory with all it holds.
     */
    private val session = Any()

    /** Nodes the tables hold something on, so that each tick adds it; one let go once it holds nothing. */
    private val offNodes = ArrayList<CoarsePath>()

    /** Per type, the root executions the tables hold, and the node credited for the run having one. */
    private val rootKids = IntArray(MAX_COARSE_TYPES)
    private val rootKidNodes = arrayOfNulls<CoarsePath>(MAX_COARSE_TYPES)

    /** Lines read from the threads' logs. */
    var offLines: Long = 0; private set

    /** Listed contexts the safety net read, and those it found the tables wrong for: lines missed. */
    var netReads: Long = 0; private set
    var netFixes: Long = 0; private set

    /** Time the first tick spent reading every list, and every tick reading logs and the net, the first included. */
    var offFirstNanos: Long = 0; private set
    var offNanos: Long = 0; private set

    private var offStarted = false

    /** Where the safety net goes on from: a slot index and an entry in its list. */
    private var netSlot = 0
    private var netEntry = 0

    /**
     * Contexts the net found the tables wrong for, looked at again on the next tick, after the logs: a line
     * written a moment before the net read the context is read by then. One still wrong and as the net saw
     * it is a miss; one that has changed since may have its line still to come, so it is put right and not
     * counted. [seen] holds what the net found open in each.
     */
    private val suspects = ArrayList<Strand>()
    private val seen = ArrayList<Execution?>()

    /**
     * Brings the tables up to date before the walk: on the first tick, every log taken from where it
     * stands and every listed context read, for what waited before the session began; then the lines
     * written since the last tick, the last ones of threads gone, and the safety net.
     */
    private fun followOff() {
        val t0 = System.nanoTime()
        if (!offStarted) {
            offStarted = true
            val ceiling = Profiler.platformCeiling()
            for (i in 0 until listsUpTo(ceiling)) {
                val s = listAt(i, ceiling) ?: continue
                OpSlot.LOG_READ.setRelease(s, OpSlot.LOG_WRITTEN.getAcquire(s) as Long)
            }
            for (i in 0 until listsUpTo(ceiling)) {
                val s = listAt(i, ceiling) ?: continue
                val n = OpSlot.PARKED_COUNT.getAcquire(s) as Int
                if (n == 0) continue
                val a = OpSlot.PARKED.getAcquire(s) as Array<Strand?>
                for (k in 0 until min(n, a.size)) {
                    val c = a[k] ?: continue
                    if (Strand.PARKED_ON.getOpaque(c) === s) reconcile(c)
                }
            }
            offFirstNanos = System.nanoTime() - t0
        }
        val ceiling = Profiler.platformCeiling()
        for (i in 0 until listsUpTo(ceiling)) readLog(listAt(i, ceiling) ?: continue)
        while (true) readLog(Profiler.retiredLogs.poll() ?: break)
        for (i in suspects.indices) {
            val c = suspects[i]
            val now = waitingIn(c)
            if (reconcile(c) && now === seen[i]) netFixes++
        }
        suspects.clear()
        seen.clear()
        net()
        if (sampleState) followVirtual()
        offNanos += System.nanoTime() - t0
    }

    // A virtual thread that waits is on no platform thread, so the line of work it runs waits on none, as a suspended
    // coroutine's does: the tables hold it until the thread runs again. The JVM tells nobody when a virtual thread
    // stops or goes on, so its state is read, before each walk: at every tick a virtual thread runs or waits, once.

    // These are by virtual thread: its slot index less [MAX_SLOTS]. [fitVirtual] makes room as more arrive.

    /** The virtual threads on no platform thread this tick: the walk passes them by. */
    private var away = arrayOfNulls<OpSlot>(0)

    /** How many indexes of virtual threads this tick asked: the walk goes no further. */
    private var virtualN = 0

    /** The virtual threads that wait this tick and hold their platform thread, inside `synchronized` before Java 24: blocked. */
    private var pinned = arrayOfNulls<OpSlot>(0)

    /** Where Java does not tell which virtual threads have a platform thread: the time ours read as running, and the part they cannot have. */
    internal var virtualRunHits: Long = 0; private set
    internal var virtualReadyHits: Long = 0; private set

    /** The cores the sampled threads can have: all but the one a spinning sampler keeps busy. */
    internal val coresForThreads: Int = maxOf(1, Runtime.getRuntime().availableProcessors() - (if (wait == WaitStrategy.SPIN) 1 else 0))

    /**
     * The time when more of the sampled threads ran or were ready to run than [coresForThreads], so some waited for a
     * core; those threads' time then, all of it; and the same by the innermost op each was in, the fine ops
     * first, then the coarse ones from [MAX_OPERATIONS] on.
     */
    internal var shortNanos: Long = 0; private set
    internal var shortThreadNanos: Long = 0; private set
    internal val shortByOp = LongArray(MAX_OPERATIONS + MAX_COARSE_TYPES)

    /** The op of each thread that ran or was ready this tick, [wantN] of them; -1 in no op. Whether it counts is known after the walk. */
    private var wantOp = IntArray(64)
    private var wantN = 0

    /** The shortage seen since [shortFrom], not yet held against the CPU time the process used meanwhile: see [settleShort]. */
    private var unsureNanos = 0L
    private var unsureThreadNanos = 0L
    private val unsureByOp = LongArray(MAX_OPERATIONS + MAX_COARSE_TYPES)
    private var shortFrom = 0L
    private var shortCpuFrom = -1L

    /** What the tables hold for each of them: its top strand, or its own context, with an execution open. */
    private var awayStrand = arrayOfNulls<Strand>(0)

    /** The innermost execution they held for each at the tick before this one, or null. See [wake]. */
    private var wasTop = arrayOfNulls<Execution>(0)

    /**
     * What [askVirtual] found of each slot this tick, all of one moment: the slot if its thread is virtual and alive, the fine
     * label, context and innermost execution it was in, its count of changes then, whether the thread waited, and whether it
     * was on a platform thread. [askedWhole] is false for one that changed at every try: it ran, and the walk reads it itself.
     */
    private var asked = arrayOfNulls<OpSlot>(0)
    private var askedThread = arrayOfNulls<Thread>(0)
    private var askedAt = IntArray(0)
    private var askedFine = LongArray(0)
    private var askedContext = arrayOfNulls<Strand>(0)
    private var askedTop = arrayOfNulls<Execution>(0)
    private var askedWhole = BooleanArray(0)
    private var waits = BooleanArray(0)
    private var onPlatform = BooleanArray(0)

    /** The virtual threads that wait as they did at the last tick: the tables hold them already. See [stillWaits]. */
    private var still = BooleanArray(0)

    /** The virtual threads found ended this tick, [goneCount] of them: their slots are taken back after the walk. */
    private var gone = IntArray(0)
    private var goneCount = 0

    /** Makes room for [n] virtual threads in every array kept by one. */
    private fun fitVirtual(n: Int) {
        if (n <= asked.size) return
        val size = maxOf(n, 2 * asked.size)
        away = away.copyOf(size)
        pinned = pinned.copyOf(size)
        awayStrand = awayStrand.copyOf(size)
        wasTop = wasTop.copyOf(size)
        asked = asked.copyOf(size)
        askedAt = askedAt.copyOf(size)
        askedFine = askedFine.copyOf(size)
        askedContext = askedContext.copyOf(size)
        askedTop = askedTop.copyOf(size)
        askedWhole = askedWhole.copyOf(size)
        waits = waits.copyOf(size)
        onPlatform = onPlatform.copyOf(size)
        askedThread = askedThread.copyOf(size)
        still = still.copyOf(size)
        gone = gone.copyOf(size)
        fitSlots(MAX_SLOTS + size)
    }

    /**
     * Asks every virtual thread where it is and what it is in, in a loop that does nothing else: they take turns on the
     * platform threads in microseconds, and asked slowly, more would be found on one than there are. The op is read with
     * the state: read later, one that ran would be found in the op it has gone to wait in since. Returns how many run.
     */
    private fun askVirtual(n: Int): Int {
        var run = 0
        goneCount = 0
        for (i in 0 until n) {
            val s = Profiler.slotAt(MAX_SLOTS + i)
            val known = s != null && asked[i] === s
            val owner = if (known) askedThread[i] else s?.thread?.get()
            // Waiting since the last tick, and nothing opened or closed: all that was found then still holds.
            still[i] = known && away[i] === s && owner !== stopping && stillWaits(i, s!!, owner!!)
            if (still[i]) continue
            asked[i] = null
            askedThread[i] = null
            pinned[i] = null
            if (s == null) continue
            if (owner == null || !owner.isAlive) {
                gone[goneCount++] = i
                continue
            }
            // The one stopping the session waits here for this last tick: it ran until it asked.
            val stops = owner === stopping
            asked[i] = s
            askedThread[i] = owner
            var wait = false
            var on = true
            var blocked = false
            var whole = false
            for (attempt in 0 until PAIR_READ_TRIES) {
                val before = s.changesAcquire()
                wait = !stops && owner.state != State.RUNNABLE
                on = stops || (if (tellsPlatformThread) hasPlatformThread(owner) else !wait)
                // Read again: one that woke between the two reads runs.
                blocked = on && wait && owner.state != State.RUNNABLE
                val context = s.sampledContext(OpSlot.CONTEXT.getOpaque(s) as Strand)
                askedAt[i] = before
                askedFine[i] = s.pathOpaque() and PATH_ALL
                askedContext[i] = context
                askedTop[i] = Strand.INNERMOST.getOpaque(context) as Execution?
                VarHandle.loadLoadFence()
                if (s.changesOpaque() == before) {
                    whole = true
                    break
                }
            }
            askedWhole[i] = whole
            waits[i] = whole && wait
            onPlatform[i] = !whole || on
            if (whole && blocked) pinned[i] = s else if (onPlatform[i]) run++
        }
        return run
    }

    /**
     * Whether the thread [owner] of [s], which waited on no platform thread at the last tick, still does, in the same
     * execution and in no fine op. Two reads for what is nearly every virtual thread of a program with many: the thread and
     * its slot. Only for one in its own work: a strand mounted on it can be changed from another thread.
     */
    private fun stillWaits(i: Int, s: OpSlot, owner: Thread): Boolean {
        if (!waits[i] || askedFine[i] != NO_PATH || askedContext[i] !== s.own) return false
        val state = owner.state
        if (state == State.RUNNABLE || state == State.TERMINATED) return false
        if (tellsPlatformThread && hasPlatformThread(owner)) return false
        return s.changesAcquire() == askedAt[i] && (s.pathOpaque() and PATH_ALL) == askedFine[i]
    }

    /**
     * Brings the tables up to date with the virtual threads: what is open on each that waits, and nothing any more for
     * one that runs again, has ended, or has another strand on top. One that is ready and has no platform thread waits for
     * it, on no thread as the rest.
     */
    private fun followVirtual() {
        virtualN = maxOf(0, Profiler.slotCeiling() - MAX_SLOTS)
        fitVirtual(virtualN)
        val runnable = askVirtual(virtualN)
        for (i in 0 until virtualN) {
            if (still[i]) continue
            val s = asked[i]
            val old = awayStrand[i]
            wasTop[i] = if (old == null) null else counted(old)
            away[i] = null
            if (old == null && (s == null || onPlatform[i])) continue
            var c: Strand? = null
            var top: Execution? = null
            if (s != null && !onPlatform[i]) {
                away[i] = s
                val on = askedContext[i]!!
                val x = askedTop[i]
                if (x != null && x !== on.bottom && !x.isClosed()) {
                    c = on
                    top = x
                    // One that is ready waits for a core, and not for anything the fine op does.
                    if (askedFine[i] != NO_PATH && waits[i]) countFineOff(x, innermostOf(askedFine[i]))
                }
            }
            if (old != null && old !== c) {
                awayStrand[i] = null
                // A strand taken off the thread may wait on none; a thread's own work never leaves it.
                count(old, if (old.kind == MADE) waitingIn(old) else null)
            }
            if (c != null) {
                awayStrand[i] = c
                count(c, top)
            }
        }
        if (runnable > 0 && !tellsPlatformThread) {
            val mounted = mountedVirtualThreads()
            if (mounted >= 0) {
                virtualRunHits += runnable * tickW
                if (runnable > mounted) virtualReadyHits += (runnable - mounted) * tickW
            }
        }
    }

    /** Credits what the thread of [s], on no platform thread now, closed in a late tick's gap, running. */
    private fun creditLate(s: OpSlot) {
        val closes = drainLate(s, s.changesAcquire(), offOnly = false)
        if (closes > 1) clipTurns(closes)
        wake(wasTop[s.index - MAX_SLOTS], closes)
        if (closes > 0) creditClosed(s, closes, null, waiting = false)
    }

    /** Notes that [x] waits off thread with the fine op [f] open in it: see `CoarsePath.fineOff`. */
    private fun countFineOff(x: Execution, f: Int) {
        val node = x.path ?: return
        val off = node.fineOff ?: LongArray(MAX_OPERATIONS + 1).also { node.fineOff = it }
        off[f] += tickW
    }

    /** The slot whose list and log come [i]th of [listsUpTo]: the [ceiling] platform threads' slots, then [Profiler.strays]. */
    private fun listAt(i: Int, ceiling: Int): OpSlot? = if (i >= ceiling) Profiler.strays[i - ceiling] else Profiler.slotAt(i)

    private fun listsUpTo(ceiling: Int): Int = ceiling + Profiler.strays.size

    /**
     * The lines [s]'s thread wrote since the last read, each context brought up to date, and each line let
     * go of once read, so that the log keeps no context that is done.
     */
    private fun readLog(s: OpSlot) {
        val w = OpSlot.LOG_WRITTEN.getAcquire(s) as Long
        var r = s.logRead
        if (r >= w) return
        // Read after the count: a log the thread has outgrown since holds every line below it too.
        val a = OpSlot.LOG.getAcquire(s) as Array<Strand?>
        val m = (a.size - 1).toLong()
        offLines += w - r
        while (r < w) {
            val k = (r and m).toInt()
            val c = a[k]
            if (c != null) reconcile(c)
            // Before the read count moves past it: until then the thread writes no line here.
            a[k] = null
            r++
        }
        OpSlot.LOG_READ.setRelease(s, r)
    }

    /**
     * The safety net: [NET_PER_TICK] listed contexts a tick, round all the lists. One the tables have wrong
     * is a suspect, brought up to date on the next tick after the logs; still wrong then, it is a line
     * missed, counted in [netFixes].
     */
    private fun net() {
        var budget = NET_PER_TICK
        val ceiling = Profiler.platformCeiling()
        val lists = listsUpTo(ceiling)
        var slotsSeen = 0
        while (budget > 0 && slotsSeen <= lists) {
            if (netSlot >= lists) {
                netSlot = 0
                netEntry = 0
            }
            val s = listAt(netSlot, ceiling)
            var n = 0
            var a: Array<Strand?>? = null
            if (s != null) {
                n = OpSlot.PARKED_COUNT.getAcquire(s) as Int
                a = OpSlot.PARKED.getAcquire(s) as Array<Strand?>
                n = min(n, a.size)
            }
            if (s == null || a == null || netEntry >= n) {
                netSlot++
                netEntry = 0
                slotsSeen++
                continue
            }
            val end = min(n, netEntry + budget)
            while (netEntry < end) {
                val c = a[netEntry++]
                budget--
                if (c == null || Strand.PARKED_ON.getOpaque(c) !== s) continue
                netReads++
                val now = waitingIn(c)
                if (now !== counted(c)) {
                    suspects.add(c)
                    seen.add(now)
                }
            }
        }
    }

    /**
     * Brings the tables up to date with [c]: what is open in it now if it waits on no thread, nothing if it
     * is on a thread or done, in place of what they count for it. Reads the context itself, so a line read
     * twice, late, or after a later one does no harm. True if the tables were wrong.
     */
    private fun reconcile(c: Strand): Boolean = count(c, waitingIn(c))

    /** Has the tables count [now] open in [c], null for nothing, in place of what they count for it. True if that changed them. */
    private fun count(c: Strand, now: Execution?): Boolean {
        val old = counted(c)
        if (now === old) return false
        if (old != null) offChain(old, c.bottom, -1)
        c.countedTop = null
        c.countedBy = null
        if (now != null) {
            offChain(now, c.bottom, 1)
            c.countedTop = now
            c.countedBy = session
        }
        return true
    }

    /**
     * The innermost execution open in [c] if it waits on no thread, null if it is on a thread or done. On a virtual
     * thread that waited when last read, what the tables count: [followVirtual] keeps that.
     */
    private fun waitingIn(c: Strand): Execution? {
        val on = Strand.ON.getOpaque(c) as OpSlot?
        if (on != null) {
            val v = on.index - MAX_SLOTS
            return if (v >= 0 && v < virtualN && away[v] === on && awayStrand[v] === c) counted(c) else null
        }
        VarHandle.loadLoadFence()
        val x = Strand.INNERMOST.getOpaque(c) as Execution? ?: return null
        // Taken up between the two reads, it may have opened [x] on its thread since.
        VarHandle.loadLoadFence()
        if (Strand.ON.getOpaque(c) != null) return null
        return if (x !== c.bottom && !x.isClosed()) x else null
    }

    /** The innermost execution the tables count open in [c], null for none. */
    private fun counted(c: Strand): Execution? = if (c.countedBy === session) c.countedTop else null

    /**
     * Adds [delta], 1 or -1, to the tables for one context waiting on no thread, [top] its innermost execution:
     * for every execution of it, down to [bottom], the one it borrowed, its path and its parent's count of children
     * of its type; and [top]'s path one more waiting with its innermost execution there.
     */
    private fun offChain(top: Execution, bottom: Execution?, delta: Int) {
        top.path?.let { offNode(it).offOwn += delta }
        var e: Execution? = top
        var first: Execution? = null
        var d = 0
        while (e != null && e !== bottom && d < MAX_COARSE_DEPTH) {
            val node = e.path
            if (node != null) {
                setHeld(e, delta > 0)
                offNode(node).offExecs += delta
                offKid(e.parent, e.type, node, delta)
            }
            first = e
            e = e.parent
            d++
        }
        // The strand's first execution is a fork of the one it borrowed: one more, or one fewer, of its forks waiting.
        if (bottom != null && e === bottom && first != null) forkWaits(first, bottom, delta)
        if (momN > 0) lateOffChain(top, bottom, delta)
    }

    /**
     * On a late tick, takes off what [offChain] counts for executions from [top] down that opened in the tick's gap:
     * each tick adds the whole tick for each, and each stands for only the moments from its start. The strand's
     * innermost then was the one above, which gets those moments as its own time waiting. Added and taken off alike,
     * so a context counted and let go in one tick leaves nothing.
     */
    private fun lateOffChain(top: Execution, bottom: Execution?, delta: Int) {
        var e: Execution? = top
        var below = 0L
        var d = 0
        while (e != null && e !== bottom && d < MAX_COARSE_DEPTH) {
            val we = covOpen(e.startNanos, tickW)
            val node = e.path
            if (node != null) {
                if (we < tickW) node.instanceTicks += (we - tickW) * delta
                if (e === top) {
                    if (we < tickW) node.offOwnTicks += (we - tickW) * delta
                } else if (we > below) {
                    node.offOwnTicks += (we - below) * delta
                }
            }
            if (we >= tickW) break
            below = we
            e = e.parent
            d++
        }
    }

    /**
     * Keeps [parent]'s `Wait efficiency` up to date as its fork [fork] starts ([delta] 1) or stops (-1) waiting on no
     * thread: the time any of its forks waited, and the most one of them waited. Each time the last of them stops,
     * the parent's path is credited with that time, and with what the forks waiting all together would have removed
     * of it: that time less the most one fork waited. A few writes per change, nothing per tick.
     */
    private fun forkWaits(fork: Execution, parent: Execution, delta: Int) {
        val f = markOf(fork)
        val p = markOf(parent)
        if (delta > 0) {
            f.waitSince = ticks
            f.waitIndex = forksWaiting.size
            forksWaiting.add(fork)
            if (p.forksWaiting++ == 0) p.waitingSince = ticks
            return
        }
        val i = f.waitIndex
        if (i < 0) return
        val last = forksWaiting.removeAt(forksWaiting.size - 1)
        if (last !== fork) {
            forksWaiting[i] = last
            markOf(last).waitIndex = i
        }
        f.waitIndex = -1
        if (p.forksWaiting <= 0) return
        f.waited += ticks - f.waitSince
        if (f.waited > p.mostWaited) p.mostWaited = f.waited
        if (--p.forksWaiting > 0) return
        val span = ticks - p.waitingSince
        p.anyWaited += span
        val removable = p.anyWaited - p.mostWaited
        parent.path?.let {
            it.forkWaitTicks += span
            it.forkWaitRemovableTicks += removable - p.removable
        }
        p.removable = removable
    }

    /** Forks waiting on no thread now, as [forkWaits] counts them; the session's end closes each one's wait. */
    private val forksWaiting = ArrayList<Execution>()

    /** Closes every fork's wait still open as the session ends, so the waits under way then count up to now. */
    private fun endForkWaits() {
        while (forksWaiting.isNotEmpty()) {
            val f = forksWaiting[forksWaiting.size - 1]
            val p = f.parent
            if (p == null) {
                markOf(f).waitIndex = -1
                forksWaiting.removeAt(forksWaiting.size - 1)
            } else forkWaits(f, p, -1)
        }
    }

    /** [node], its tables this session's: zeroed and listed the first time this session touches it. */
    private fun offNode(node: CoarsePath): CoarsePath {
        if (node.offBy !== session) {
            node.offBy = session
            node.offExecs = 0
            node.offParents = 0
            node.offOwn = 0
            offNodes.add(node)
        }
        return node
    }

    /**
     * Adds [delta] to [parent]'s count of children of [type] the tables hold, a root's to the run's. The
     * first one makes the parent one with a child open on [node]; the last one out takes that back from the
     * same node, so a path's count stays whole whichever thread's tree its children are on.
     */
    private fun offKid(parent: Execution?, type: Int, node: CoarsePath, delta: Int) {
        if (parent == null) {
            val before = rootKids[type]
            rootKids[type] = before + delta
            if (before == 0 && delta > 0) {
                rootKidNodes[type] = node
                offNode(node).offParents++
            } else if (before + delta == 0) {
                rootKidNodes[type]?.let { it.offParents-- }
                rootKidNodes[type] = null
            }
            return
        }
        val m = markOf(parent)
        var k = m.kidTypes.indexOf(type)
        if (k < 0) {
            if (delta < 0) return
            k = m.kidTypes.indexOf(-1)
            if (k < 0) {
                k = m.kidTypes.size
                val size = maxOf(2, k * 2)
                m.kidTypes = m.kidTypes.copyOf(size).also { it.fill(-1, k) }
                m.kidCounts = m.kidCounts.copyOf(size)
                m.kidNodes = m.kidNodes.copyOf(size)
            }
            m.kidTypes[k] = type
            m.kidCounts[k] = 0
        }
        val before = m.kidCounts[k]
        m.kidCounts[k] = before + delta
        if (before == 0 && delta > 0) {
            m.kidNodes[k] = node
            offNode(node).offParents++
        } else if (before + delta == 0) {
            m.kidNodes[k]?.let { it.offParents-- }
            m.kidNodes[k] = null
            m.kidTypes[k] = -1
        }
    }

    /** Whether the tables count [e] open, waiting on no thread. */
    private fun held(e: Execution): Boolean {
        val o = e.off
        return o === session || (o is OffMark && o.by === session && o.held)
    }

    private fun setHeld(e: Execution, held: Boolean) {
        val o = e.off
        if (o is OffMark && o.by === session) o.held = held
        else e.off = if (held) session else null
    }

    /** [e]'s mark, made for this session the first time a child of it is counted. */
    private fun markOf(e: Execution): OffMark {
        val o = e.off
        if (o is OffMark && o.by === session) return o
        return OffMark(session).also {
            it.held = o === session
            e.off = it
        }
    }

    /** Whether the tables hold a child of [type] under [parent], a root under the run. */
    private fun kidsHeld(parent: Execution?, type: Int): Boolean {
        if (parent == null) return rootKids[type] > 0
        val o = parent.off
        if (o !is OffMark || o.by !== session) return false
        val k = o.kidTypes.indexOf(type)
        return k >= 0 && o.kidCounts[k] > 0
    }

    /**
     * What the tables hold, added to every node they hold something on: once per execution, once per parent
     * with one, once per context inside one, and once per execution waiting with nothing under it. A node
     * that holds nothing any more leaves the list, so the tick costs what waits now, not every node that ever
     * waited; it comes back, zeroed, when something on it waits again. Each adds [w], the tick's time.
     */
    private fun countOff(w: Long) {
        var i = 0
        while (i < offNodes.size) {
            val n = offNodes[i]
            if (n.offExecs == 0 && n.offParents == 0 && n.offOwn == 0) {
                n.offBy = null
                val last = offNodes.removeAt(offNodes.size - 1)
                if (last !== n) offNodes[i] = last
                continue
            }
            n.instanceTicks += n.offExecs * w
            n.coveredTicks += n.offParents * w
            n.offOwnTicks += n.offOwn * w
            n.ownPausedNanos += n.offOwn * tickPaused
            i++
        }
    }

    // A strand moves while the walk reads the threads. The tables are brought up to date before the walk, and the walk
    // reads one thread after another: a strand a thread lets go of after the tables were read, and before the walk
    // reached that thread, is on no thread the walk sees and in no table; one a thread takes up from the tables in
    // that time is in both. Each execution counts once a tick: the walk takes off what the tables will add for one it
    // finds on a thread, and [catchMoves] counts one it missed as waiting on no thread.

    /**
     * Counts, on no thread, the strands the walk missed this tick: each one whose thread wrote a line since the tables
     * were read, whose innermost execution the walk did not find and the tables do not hold. Reads the lines and
     * leaves them, for the next tick's [followOff]. An execution opened after the tick is none of its: a strand that
     * waited at the tick and was taken up since may have opened one on its thread, which the walk had passed.
     */
    private fun catchMoves(w: Long) {
        val ceiling = Profiler.platformCeiling()
        for (i in 0 until listsUpTo(ceiling)) {
            val s = listAt(i, ceiling) ?: continue
            val wr = OpSlot.LOG_WRITTEN.getAcquire(s) as Long
            var r = s.logRead
            if (r >= wr) continue
            val a = OpSlot.LOG.getAcquire(s) as Array<Strand?>
            val m = (a.size - 1).toLong()
            while (r < wr) {
                val c = a[(r and m).toInt()]
                r++
                if (c != null) catchMissed(c, w)
            }
        }
    }

    /**
     * Counts, on no thread, the strands on [s]'s thread other than [top], the one it was found in: each has another mounted
     * over it, and waits until that one comes off. The thread's own work is one of them. Not in the tables: they hold what
     * is on no thread, and these have not been taken off theirs.
     */
    private fun catchCovered(s: OpSlot, top: Strand?, w: Long) {
        val n = OpSlot.FRAME_COUNT.getAcquire(s) as Int
        if (n == 0) return
        val own = s.own
        if (own !== top) catchMissed(own, w)
        val fs = s.frames
        for (i in 0 until minOf(n, fs.size)) {
            val c = fs[i]?.context ?: continue
            // One another thread has taken is counted where it is.
            if (c !== top && Strand.ON.getOpaque(c) === s) catchMissed(c, w)
        }
    }

    /**
     * Counts [c]'s open executions on no thread this tick, if neither the walk nor the tables counted them. See [catchMoves]
     * and [catchCovered].
     */
    private fun catchMissed(c: Strand, w: Long) {
        val bottom = c.bottom
        var top = Strand.INNERMOST.getOpaque(c) as Execution? ?: return
        while (top !== bottom && top.startNanos > tickAt) top = top.parent ?: return
        if (top === bottom || top.isClosed() || c.walkedAt == ticks.toInt() || held(top)) return
        c.walkedAt = ticks.toInt()
        var e: Execution? = top
        var d = 0
        while (e != null && e !== bottom && d < MAX_COARSE_DEPTH) {
            val node = e.path
            val we = if (momN == 0) w else covOpen(e.startNanos, w)
            // Its own time, though a fork of it, on a thread, has stamped it: that says it is open, not where its strand is.
            if (node != null && e === top) {
                node.offOwnTicks += we
                if (tickPaused > 0 && e.startNanos <= pausedFrom) node.ownPausedNanos += tickPaused
            }
            if (node != null && e.nodeStamp != ticks && !held(e)) {
                e.nodeStamp = ticks
                node.instanceTicks += we
                val more = widen(e.parent ?: ROOT, e.type, we)
                if (more > 0 && !kidsHeld(e.parent, e.type)) node.coveredTicks += more
            }
            e = e.parent
            d++
        }
    }

    /** Executions the tables count open, and nodes they hold something on: for tests, once the sampler has stopped. */
    internal fun offHeld(): Int = offNodes.sumOf { it.offExecs }
    internal fun offNodeCount(): Int = offNodes.size

    /** Types already credited while walking one parent chain. Reused; never escapes the tick loop. */
    private val chain = IntArray(MAX_COARSE_DEPTH)

    /** For each type in [chain], the most an execution of it there stood for this tick, and whether it was stale. */
    private val chainW = LongArray(MAX_COARSE_DEPTH)
    private val chainStale = BooleanArray(MAX_COARSE_DEPTH)

    /**
     * Samples that caught a thread inside a fine label and inside **no** coarse execution.
     *
     * The one detector for the failure mode neither the floor check nor the balance check can see:
     * **work escaping its execution onto another thread.** An execution lives on the thread that opened
     * it, so when an operation hands work to a pool, the pool threads run the callers' fine labels
     * with no execution at all — and the caller's span reports that time as *waiting*. Silent, and in the
     * contaminating direction, which is the class of error this project spends its effort on.
     *
     * A search that fans across a pool shows it: at one thread the search's own busy time fills its
     * span, and at eight threads most of the work has gone somewhere the execution could not follow.
     * This counter is where it went.
     *
     * **A measurement and not an accusation.** It also reads high for a perfectly good reason: you
     * bracketed part of your program coarsely and not the rest. The report states the number and
     * names both readings rather than picking one, because it cannot tell them apart and pretending
     * otherwise is how a tool spends its credibility.
     *
     * One branch, in a loop that has both values in registers already.
     */
    internal var labelledOutsideCoarse: Long = 0; private set

    /**
     * Samples that caught a thread inside a coarse execution the owner had already closed, per type.
     *
     * **Attribution invented rather than lost, which is the one direction that cannot be recovered
     * from.** An execution handed to a pool outlives the slot it came from: the thread that opened the
     * request closes its span and moves on, and anything still working within that execution goes on being
     * sampled into an execution that has finished. Nothing else here can see it — the balance check
     * looks at a thread's own slot, the floor check at sizes, and [labelledOutsideCoarse] at work
     * with no execution at all. This is work within an execution that is no longer real.
     *
     * These samples are **excluded** from every number the type reports. Crediting them lets
     * `busy/exec` exceed the mean span it is supposed to sit inside, which is arithmetically
     * impossible and reads as a finding rather than as a fault. Counted here instead, and named in
     * the report against the type they would have contaminated.
     *
     * It is also the failure mode that handing work over makes possible: an execution no task works
     * within on another thread cannot outlive its owner's span.
     *
     * Only for work with no open op of its own. A fork in an op of its own that outlives its origin, as a
     * coroutine launched and not joined, is shown whole on that op's row, beside the origin: the origin's row
     * leaves it out from its end on, as it should, and nothing is lost or said.
     */
    internal val coarseStaleHits = LongArray(MAX_COARSE_TYPES)

    /**
     * Samples that caught a thread whose innermost execution had closed, counted **once per sample**.
     *
     * Deliberately not the sum of [coarseStaleHits], which counts per type: a sample under a closed
     * request containing a closed sub-operation is two entries there and one thread here. Only the
     * per-sample count can be divided by anything and give a share; the per-type sum can come out
     * over 100%.
     */
    internal var staleExecutionHits: Long = 0; private set

    /**
     * Samples that caught a thread inside a coarse execution at all, open or closed.
     *
     * The denominator [staleExecutionHits] belongs over, and the only one it cannot exceed. Not
     * *labelled* samples: a thread can be inside a request without being inside a fine label, and
     * that time is just as much the request's.
     */
    internal var coarseSampleHits: Long = 0; private set

    /**
     * Samples whose coarse half was left out because the thread's coarse execution changed during
     * each of [PAIR_READ_TRIES] reads: the fine label still counts, the coarse rows miss one sample,
     * where a torn read would have put it in the wrong row. See [OpSlot.executionChanges].
     */
    internal var unpairedSamples: Long = 0; private set

    /**
     * Per thread, every sample taken at its slot and those of them that were inside some operation.
     *
     * Paired with the duty cycle's per-thread CPU fractions to bound the error on the shares — see
     * [labelledDuty]. Platform threads only, a virtual one has no CPU clock. Indexed by slot index, which is why that index exists: it is
     * immutable for the life of the slot and it is the only thing the sampler and the duty walk
     * can both use to mean *the same thread*.
     */
    internal val slotHits = LongArray(MAX_SLOTS)
    internal val slotLabelled = LongArray(MAX_SLOTS)

    /**
     * Of those, the ones that caught the thread not runnable — all of them, and the labelled ones.
     *
     * These are what stop the bound being vacuous on a thread pool. A pool thread parks between
     * tasks and works inside a label, so its stall fraction and its labelled fraction are both
     * large and `min` of the two assumes the parking happened inside the label, which can print a
     * true 98% as under 50%. The state read already says where the waiting was;
     * these two counters are the only thing needed to use it. Zero when [sampleState] is off, and
     * the bound falls back to the assumption.
     */
    internal val slotWaiting = LongArray(MAX_SLOTS)
    internal val slotLabelledWaiting = LongArray(MAX_SLOTS)

    /**
     * What the last tick found in each slot, kept on this side of the fence.
     *
     * The test is two words against two words. If a slot holds the same operation as last tick
     * *and* that thread's entry counter for it has not moved, then nobody entered the operation in
     * between, so this is not a new execution — it is the same one, still running, and it has now
     * lasted at least a whole tick. For an operation whose label claims tens of nanoseconds that is
     * four orders of magnitude out.
     */
    private var prevOp = IntArray(MAX_SLOTS) { NO_OP }
    private var prevCount = LongArray(MAX_SLOTS)
    private var prevStuck = BooleanArray(MAX_SLOTS)

    /** How many consecutive ticks the execution on this slot has been seen stuck. */
    private var stuckRun = IntArray(MAX_SLOTS)

    /** The time [stuckRun] stands for: the ticks' own, added up. See [longestStuckTicks]. */
    private var stuckRunNanos = LongArray(MAX_SLOTS)

    /** Makes room for slot indexes below [size] in what the walk keeps by slot, virtual threads' included. */
    private fun fitSlots(size: Int) {
        val old = prevOp.size
        if (size <= old) return
        prevOp = prevOp.copyOf(size).also { it.fill(NO_OP, old, size) }
        prevCount = prevCount.copyOf(size)
        prevStuck = prevStuck.copyOf(size)
        stuckRun = stuckRun.copyOf(size)
        stuckRunNanos = stuckRunNanos.copyOf(size)
        prevThreadId = prevThreadId.copyOf(size).also { it.fill(-1L, old, size) }
    }

    /** Closes the run of stuck ticks on slot [idx], which was inside [op], into the histogram. */
    private fun endStuckRun(op: Int, idx: Int) {
        val run = stuckRun[idx]
        if (op in 0 until MAX_OPERATIONS && run > 0) {
            val bucket = minOf(STUCK_BUCKETS - 1, 31 - Integer.numberOfLeadingZeros(run))
            stuckRunHist[op * STUCK_BUCKETS + bucket]++
        }
        stuckRun[idx] = 0
    }

    /**
     * Which thread each index belonged to last tick, so a recycled one starts clean.
     *
     * An index outlives the thread that held it — `release()` hands it to the next arrival — and
     * the three arrays above would otherwise carry a dead thread's last tick into a live thread's
     * first. A counter going backwards does not catch that:
     * the test is inequality, and the new thread's counter for the old operation only has to *pass
     * through* the old value at a tick boundary to be read as one execution still running. Rare,
     * and worst on exactly the operations where a single false long execution is most visible —
     * the ones entered a handful of times per pass.
     *
     * One long compare per slot per tick, on a thread that has a core to itself.
     */
    private var prevThreadId = LongArray(MAX_SLOTS) { -1L }

    var ticks: Long = 0; private set

    /** The time every tick's samples stood for, added up. See [Run.sampledNanos]. */
    var sampledNanos: Long = 0; private set

    /** The tick whose pause was last charged to each path, by [PathIds] id. See [chargePause]. */
    private var pauseChargedAt = LongArray(256) { -1L }

    /**
     * Whether the pause before this tick is still to be charged to path [id], marking it charged.
     *
     * **Once per path, not once per thread.** A pause stops every thread, and the row it lands on is
     * the path's: four workers inside one operation sat through the same pause once, as the row's
     * wall time does. Charged per thread's node, the merged row would read the pause four times
     * over, and a child could show more pause than the parent it ran in.
     */
    private fun chargePause(id: Int): Boolean {
        if (id >= pauseChargedAt.size) {
            val old = pauseChargedAt.size
            pauseChargedAt = pauseChargedAt.copyOf(maxOf(id + 1, 2 * old)).also { it.fill(-1L, old, it.size) }
        }
        if (pauseChargedAt[id] == ticks) return false
        pauseChargedAt[id] = ticks
        return true
    }
    /** How many times the sampler fell a whole step behind its schedule. See [TickSchedule.next]. */
    val lagged: Long get() = schedule.behind
    var minStep: Long = Long.MAX_VALUE; private set
    var maxStep: Long = 0; private set
    var span: Long = 0; private set

    /** Most slots seen at any one tick. Read after the fact, when the threads may already be gone. */
    var maxSlots: Int = 0; private set

    /**
     * Time spent in the slot walk itself, and how many slot visits that covers, so the walk can be
     * priced per slot with state sampling on and off.
     *
     * Two `nanoTime` calls per tick on a thread that has a core — about 40 ns against a millisecond,
     * and it is the only way this feature's cost can be a number rather than an argument.
     */
    var walkNanos: Long = 0; private set
    var walkVisits: Long = 0; private set

    @Volatile private var running = true

    /** The thread in [shutdown], waiting for the last tick; null until then. Written before [running], which publishes it. */
    private var stopping: Thread? = null

    /**
     * Call counts as they stood when this session began.
     *
     * Every number derived from calls — the implied duration, the floor check — divides *this
     * session's* hits by them, so they have to be this session's calls. The registry's totals are
     * for the life of the process and include calls made by threads that died before sampling
     * started, whose counts are folded into the retired totals and stay there.
     *
     * A warm-up on worker threads that exit before the measured run would otherwise inflate every
     * call count, and the floor check would then put an upper bound on an operation's duration
     * below its true one.
     */
    private val callsAtStart = LongArray(MAX_OPERATIONS)

    /** Calls made since this session began. See [callsAtStart]. */
    internal fun sessionCalls(id: Int): Long = (Profiler.callsOf(id) - callsAtStart[id]).coerceAtLeast(0)

    /** [Profiler.batchExcessOf] when this session began, for the same reason as [callsAtStart]. */
    private val batchExcessAtStart = LongArray(MAX_OPERATIONS)

    /** Calls counted beyond one by batch labels since this session began. */
    internal fun sessionBatchExcess(id: Int): Long = (Profiler.batchExcessOf(id) - batchExcessAtStart[id]).coerceAtLeast(0)

    init {
        isDaemon = true
        priority = MAX_PRIORITY
        // After the counters exist: they are declared below the duty cycle.
        if (sampleState) duty.watch(slotHits, slotLabelled, slotWaiting, slotLabelledWaiting)
    }

    /**
     * Opened once the snapshots and the first tick are taken. [start] waits for it, so it returns into a
     * running session, and the first tick - slow, the walk's code not yet compiled - is over before
     * any work the caller starts: a tick that ran a millisecond late would find that work open and
     * give it the whole millisecond.
     */
    private val started = CountDownLatch(1)

    override fun run() {
        // Anything thrown here would end sampling and leave a run that reads as whole. It fails the
        // run instead: a profile with the rest of the session missing would be a wrong one.
        try {
            loop()
            endForkWaits()
        } catch (e: Throwable) {
            fail(samplerErrorMessage(e))
        } finally {
            // Nothing reads the threads' logs from here on, failed or stopped: they stop writing them.
            Profiler.logging = false
            // A session that failed before its first tick still lets start() return.
            started.countDown()
        }
    }

    /** Made with the sampler: a lambda made in [loop] defines its class at the first tick after start, in the session. */
    private val pauseClock: () -> Long = { GcPauseClock.pauseNanos() }

    /** What the photograph found of each platform thread this tick, by slot index. See [photograph]. */
    private var shotOf = arrayOfNulls<OpSlot>(64)
    private var shotAt = IntArray(64)
    private var shotPath = LongArray(64)
    private var shotStrand = arrayOfNulls<Strand>(64)
    private var shotTop = arrayOfNulls<Execution>(64)
    private var shotLast = IntArray(64)
    private var shotWaits = BooleanArray(64)

    /**
     * Reads what each platform thread is in, before the walk counts any of it, so that all of them are of nearly one
     * moment. The walk is no moment: it takes up to a microsecond a thread, and writes to what the other threads read as
     * they open an op, so it holds them up just as it comes to them. It reads only what the thread keeps itself, the same
     * whatever the thread does: a strand was written by other cores, and a wait for it would fall on threads in one alone.
     */
    private fun photograph(ceiling: Int) {
        if (shotOf.size < ceiling) {
            val n = maxOf(ceiling, shotOf.size * 2)
            shotOf = arrayOfNulls(n)
            shotAt = IntArray(n)
            shotPath = LongArray(n)
            shotStrand = arrayOfNulls(n)
            shotTop = arrayOfNulls(n)
            shotLast = IntArray(n)
            shotWaits = BooleanArray(n)
        }
        for (i in 0 until ceiling) {
            shotOf[i] = null
            val s = Profiler.slotAt(i) ?: continue
            val own = s.own
            for (attempt in 0 until PAIR_READ_TRIES) {
                val before = s.changesAcquire()
                val path = s.pathOpaque()
                val strand = OpSlot.CONTEXT.getOpaque(s) as Strand
                val inOwn = Strand.INNERMOST.getOpaque(own) as Execution?
                val inStrand = OpSlot.INSIDE.getOpaque(s) as Execution?
                val last = s.lastOp
                val waits = sampleState && s.thread.get()?.let { it.state != State.RUNNABLE } ?: false
                VarHandle.loadLoadFence()
                if (s.changesOpaque() != before) continue
                shotOf[i] = s
                shotAt[i] = before
                shotPath[i] = path and PATH_ALL
                shotStrand[i] = strand
                shotTop[i] = if (strand === own) inOwn else inStrand
                shotLast[i] = last
                shotWaits[i] = waits
                break
            }
        }
    }

    /** A tick at which more threads ran or were ready than there are cores for: see [shortNanos]. */
    private fun countShort(w: Long) {
        unsureNanos += w
        unsureThreadNanos += wantN * w
        for (i in 0 until wantN) if (wantOp[i] >= 0) unsureByOp[wantOp[i]] += w
    }

    /**
     * Keeps the shortage seen since the last call if the process used the cores meanwhile, and drops it if not. For the
     * JVM a thread that waits in a native call, such as a socket read, is ready to run: fifty threads that wait for a
     * database look like fifty that want a core. But those leave the cores idle.
     */
    private fun settleShort(now: Long) {
        val cpu = ProcessCpuClock.cpuNanos()
        if (unsureNanos > 0) {
            val used = if (cpu < 0 || shortCpuFrom < 0) Long.MAX_VALUE else cpu - shortCpuFrom
            if (coresWereUsed(used, unsureNanos, Runtime.getRuntime().availableProcessors())) {
                shortNanos += unsureNanos
                shortThreadNanos += unsureThreadNanos
                for (i in shortByOp.indices) shortByOp[i] += unsureByOp[i]
            }
            unsureNanos = 0
            unsureThreadNanos = 0
            unsureByOp.fill(0)
        }
        shortCpuFrom = cpu
        shortFrom = now
    }

    private fun loop() {
        // Before the first tick, so that no call is counted whose sample could not have been taken.
        for (id in 0 until MAX_OPERATIONS) callsAtStart[id] = Profiler.callsOf(id)
        for (id in 0 until MAX_OPERATIONS) batchExcessAtStart[id] = Profiler.batchExcessOf(id)
        // Tick 0 at once, and the grid starts there.
        var next = 0L
        var prev = 0L
        var first = 0L
        // When the sampler was done with the tick before: a tick late only past this is late by its own doing.
        var ready = 0L

        while (running) {
            if (ticks > 0) {
                ready = System.nanoTime()
                waitUntil(next + (holdTick?.invoke(ticks) ?: 0L))
            }
            // Stopped while this sampler was behind: the time since the tick before, which may be a whole lateness, is
            // this last tick's, as a late tick's gap is. Stopped on time, less than a step or so is left out.
            if (!running && (failure != null || System.nanoTime() - next <= stepNanos / 2)) break
            val now = System.nanoTime()
            // The pause, charged: a tick that ran late found every thread stopped for that long,
            // and the spans open now were open through it - a span can only have ended in the
            // microseconds between the pause lifting and this read. So the pause goes to every
            // node this walk finds open, once per node. It is the span that was interrupted, not
            // the span that caused the collection; the report says so. Only what the JVM confirms
            // is a pause: see PauseTracker.pausedAt.
            val pausedNanos = if (ticks == 0L) 0L else pause.pausedAt(next, ready, now, pauseClock)
            val lateNanos = if (ticks == 0L) 0L else pause.lastLateNanos
            // The time this tick's samples stand for: since the previous tick, less the pause in it,
            // which is no thread's time. Tick 0 stands for none: no tick came before it.
            val w = if (ticks == 0L) 0L else (now - prev - pausedNanos).coerceAtLeast(0L)
            tickAt = now
            duty.everyTick(now, lateNanos)
            // Half a step past due is late: the tick stands for the moments due in its gap. See [moments].
            momN = 0
            tickW = w
            tickPaused = pausedNanos
            pausedFrom = now - pausedNanos
            if (ticks > 0 && next > prev && now - next > stepNanos / 2) moments(next, schedule.skipped(now), prev, now, pausedNanos)

            val walkStart = System.nanoTime()
            // Before the walk, so that it knows what the tables count already.
            followOff()
            var live = 0
            wantN = 0
            // A plain indexed loop and not forEachSlot: this body is large, and inlining it into an
            // already-large run() costs more than the lambda saves - measured at 2.7x the walk.
            val ceiling = if (sampleState && virtualN > 0) MAX_SLOTS + virtualN else Profiler.slotCeiling()
            if (!sampleState) fitSlots(ceiling)
            photograph(min(ceiling, Profiler.platformCeiling()))
            for (i in 0 until ceiling) {
                val v = if (sampleState) i - MAX_SLOTS else -1
                if (v >= 0) {
                    // A virtual thread was read when it was asked. On no platform thread, the tables have it, and what it
                    // closed in a late tick's gap it closed running.
                    val off = away[v]
                    if (off != null) {
                        if (momN > 0 && !still[v]) creditLate(off)
                        if (askedContext[v] !== off.own) catchCovered(off, askedContext[v], w)
                        continue
                    }
                }
                val s = (if (v >= 0) asked[v] else Profiler.slotAt(i)) ?: continue
                // A thread that has exited is not sampled: there is no thread for the sample to be
                // of, and counting it under no operation would shrink every share until the slot is
                // reclaimed. A null reference is a thread already collected. Nothing is lost - a
                // sample describes only the instant of its tick, and what the thread counted itself
                // stays in the slot until the reclaim folds it in.
                // A virtual thread was alive when it was asked, and what it was in then is its sample, ended since or not:
                // of threads that live for microseconds, many have.
                val owner = if (v >= 0) askedThread[v] else s.thread.get()
                if (owner == null || (v < 0 && !owner.isAlive)) continue
                live++
                visit++
                // The fine label and the coarse execution as one instant: read between two reads of
                // the slot's count of execution changes, and again if a change fell between them. Read
                // apart, a thread caught in a label could close the label and its coarse execution
                // before the second read, and the sample would land in the parent's own time, where
                // the label never ran. See OpSlot.executionChanges.
                var pairedFine = NO_PATH
                var pairedExecution: Execution? = null
                // The strand the thread is in: its innermost execution is this context's own, or the one it borrowed.
                var pairedContext: Strand? = null
                var paired = false
                var fromShot = false
                var pairedLast = s.lastOp
                // The count of changes the chain was read at: an execution closed after it is in the chain.
                var pairedBefore = 0
                if (v >= 0 && askedWhole[v]) {
                    pairedBefore = askedAt[v]
                    pairedFine = askedFine[v]
                    pairedContext = askedContext[v]
                    pairedExecution = askedTop[v]
                    paired = true
                } else {
                    // The strand itself is read now: it may have changed hands or been stepped on from another thread. If this
                    // thread has moved on since the photograph, the photograph is the sample.
                    val shot = i < shotOf.size && shotOf[i] === s
                    for (attempt in 0 until PAIR_READ_TRIES) {
                        val before = s.changesAcquire()
                        if (shot && before != shotAt[i]) {
                            val c = shotStrand[i]!!
                            val on = if (c === s.own) null else Strand.ON.getOpaque(c)
                            if (on == null || on === s) {
                                pairedBefore = shotAt[i]
                                pairedFine = shotPath[i]
                                pairedContext = c
                                pairedExecution = shotTop[i]
                                pairedLast = shotLast[i]
                                paired = true
                                fromShot = true
                                break
                            }
                        }
                        pairedBefore = before
                        pairedFine = if (shot && before == shotAt[i]) shotPath[i] else s.pathOpaque() and PATH_ALL
                        // Its top strand, unless another thread has taken it: then what it ran below it.
                        pairedContext = s.sampledContext(OpSlot.CONTEXT.getOpaque(s) as Strand)
                        pairedExecution = Strand.INNERMOST.getOpaque(pairedContext) as Execution?
                        pairedLast = s.lastOp
                        VarHandle.loadLoadFence()
                        if (s.changesOpaque() == before) {
                            paired = true
                            fromShot = shot && before == shotAt[i]
                            break
                        }
                    }
                }
                // A fine label read once is always a real instant, so the fine half of an unpaired
                // sample still counts; only its coarse half, which could be torn, is left out.
                if (!paired) unpairedSamples++
                val c = innermostOf(pairedFine)
                val pathId = paths.idOf(pairedFine)
                if (pairedFine > PATH_MASK) countOuter(pairedFine, w)
                counters[if (c < 0) NO_OP_INDEX else c] += w

                // Carried down to the long-execution test below, so that a hit which is both long
                // and waiting is counted as such. Knowing an operation waits somewhere is not the
                // same as knowing its *long* executions are where the waiting is.
                // Asked for every slot, labelled or not. What a thread does *outside* every label is
                // the larger half of some runs — most of the thread-time on an event loop — and
                // "waiting or working" is exactly as worth knowing there. A field read on the Thread
                // object: no handshake, no safepoint.
                // The thread stopping the session waits here for this last tick: it ran until it asked.
                // A virtual thread here was on a platform thread when [followVirtual] read it, which said if it waited there.
                val waiting = sampleState && owner !== stopping &&
                        (if (v >= 0) pinned[v] === s else if (fromShot) shotWaits[i] else owner.state != State.RUNNABLE)
                if (c >= 0) {
                    // Once per operation per tick, not once per slot: this counts the operation's
                    // wall-clock footprint, which is the same whether one thread was inside it or
                    // sixteen.
                    if (seenAt[c] != ticks) {
                        seenAt[c] = ticks
                        activeTicks[c] += w
                        insideThisTick[c] = 1
                    } else {
                        insideThisTick[c]++
                    }
                    // Two array writes on the sampling thread, inside a walk that is already
                    // reading every slot. The application's hook is untouched.
                    if (insideThisTick[c] > peakInside[c]) peakInside[c] = insideThisTick[c]
                    if (waiting) waitingHits[c] += w
                } else if (waiting) {
                    idleWaitingHits += w
                }

                // The coarse half of the same photograph, read with the fine half above. It costs
                // nothing at all when nobody has placed a coarse label: the field is null and the
                // branch is perfectly predicted.
                val ctx = if (paired) pairedExecution else null
                if (!waiting) {
                    if (wantN == wantOp.size) wantOp = wantOp.copyOf(wantN * 2)
                    wantOp[wantN++] = if (c >= 0) c else if (ctx != null) MAX_OPERATIONS + ctx.type else -1
                }
                // Once a tick for a strand, though one that moves from thread to thread may be found on two.
                val strandFirst = paired && pairedContext != null && pairedContext.walkedAt != ticks.toInt()
                if (strandFirst) pairedContext!!.walkedAt = ticks.toInt()
                val fine = if (c < 0) NO_OP_INDEX else c
                // On a late tick, what this thread closed in its gap, which the chain no longer shows: see [moments].
                val closes = drainLate(s, pairedBefore, offOnly = false)
                if (closes > 1) clipTurns(closes)
                wake(if (v >= 0) wasTop[v] else null, closes)
                // How much of the tick this thread had a coarse execution open, and was in one of its own strand's,
                // the innermost, under no fine label: the rest is in no op. On a tick on time, all of it or none.
                var inCoarse = 0L
                var mineSelf = 0L
                if (ctx != null) {
                    // Is the thread *still* in this execution, now that we have seen it closed?
                    //
                    // The two reads are not atomic: the slot is read at the top of the visit and the
                    // closed flag some microseconds later, so a thread that legitimately unmounted
                    // just before its execution ended looks stale though it never was. A clean join
                    // does exactly that — the helper leaves the execution, and only then does the
                    // owner learn it can close — so this benign ordering is the *common* case, not a
                    // rare one. Without this check it can pass 1% of coarse thread-time on a run
                    // where nothing has escaped at all, which is over the threshold that fails the run, and
                    // would stop a correct session a second into the run.
                    //
                    // Re-reading the slot separates the two. If the thread has moved on, the sample
                    // was taken while the execution was open and is credited normally. If it is
                    // still mounted on an execution that has ended, that is the real thing. One
                    // extra opaque read, and only on the rare visit that sees a closed execution.
                    // [stale] asks it, once a visit. An execution confirmed stale is excluded from its own
                    // counters as well as from the inclusive ones: everything about it is over; the only honest
                    // thing left to record is that somebody is still working under it.
                    stillMounted = -1
                    // Everything is credited up the chain, each type at most once per sample. Inclusive and not
                    // self, because the question a coarse label is asked is *what was this request made of* — and
                    // an answer scoped to the operation's own frame would leave out everything it delegated, which
                    // is most of it. Each execution stands for the part of the tick it was open: on a tick on time,
                    // all of it. Its own time is what of that its child in the chain, or a close kept, did not hold:
                    // on a tick on time, all of it for the innermost and none for the rest.
                    var p: Execution? = ctx
                    var d = 0
                    var n = 0
                    // The innermost one closed: work in no op of its own, still going on within one that ended.
                    var late = false
                    var below = 0L
                    while (p != null && d < MAX_COARSE_DEPTH) {
                        val pt = p.type
                        val stale = stale(p, s, ctx)
                        if (p === ctx) late = stale
                        val wp = if (momN == 0) w else covOpen(p.startNanos, w)
                        // Of that, the part this thread was in it: from its turn on, if another strand's execution
                        // closed on this thread in the gap. Its thread-time is this; it was open all of [wp].
                        val from = if (closes > 0) maxOf(turnFrom(p, closes), wokeAt) else Long.MIN_VALUE
                        val wq = if (from <= p.startNanos) wp else covOpen(from, w)
                        // Its own work on its own strand, running or waiting - a caller parked on a join waits there,
                        // and that is its own time. A fork with no execution of its own open is beside it, not in it,
                        // and none of its time: that work is the fork's, `> unlabelled` under it, and `(no op)` in the own table.
                        val own = wq - below - (if (closes > 0) closedUnder(p, closes, true, from) else 0L)
                        // The fine label read is the innermost's: a parent's own part of a late tick, the moments
                        // none of its children was open, goes under no label (see creditClosed).
                        if (own > 0 && !stale) {
                            mineSelf += if (p === ctx) ownTime(p, pairedContext, fine, pathId, waiting, own)
                            else ownTime(p, pairedContext, NO_OP_INDEX, -1, waiting, own)
                        }
                        below = wq
                        inCoarse = wq
                        // The node: every execution in the chain is its own path, so each is credited, with no
                        // once-per-type rule to apply. Skipped when stale, for the reason the per-type counters skip it.
                        val node = p.path
                        if (node != null && !stale) {
                            node.inclusiveHits += wq
                            if (!waiting) node.runningInclusiveHits += wq
                            // For Waiting: once per execution per tick that something under it ran.
                            if (!waiting && p.runStamp != ticks) {
                                p.runStamp = ticks
                                node.workingTicks += wq
                            }
                            // Once per execution per tick, and once per parent execution per tick: the two counts
                            // whose ratio is how many ran at a time under the same parent - CoarseNode.parallel.
                            if (p.nodeStamp != ticks) {
                                p.nodeStamp = ticks
                                // One the tables count, on no thread when last they heard, is theirs this tick; and so
                                // is a parent they hold a child of this path under.
                                if (!held(p)) {
                                    node.instanceTicks += wp
                                    val more = widen(p.parent ?: ROOT, pt, wp)
                                    if (more > 0 && !kidsHeld(p.parent, pt)) node.coveredTicks += more
                                }
                            }
                            // The innermost's own time on no thread, whoever stamped it: a fork of it may have, earlier
                            // in the walk. Taken up after the tables were read, which count it waiting this tick, it is
                            // on a thread instead. And before its turn on this thread it waited on none.
                            if (p === ctx && strandFirst && p.ownsWorkOn(pairedContext)) {
                                if (counted(pairedContext!!) === p) node.offOwnTicks -= wq
                                else if (wq < wp && wokeAt == Long.MIN_VALUE) node.offOwnTicks += wp - wq
                            }
                            val f = node.fine ?: LongArray(MAX_OPERATIONS + 1).also { node.fine = it }
                            f[fine] += wq
                            if (pausedNanos > 0 && chargePause(node.pathId)) node.pausedNanos += pausedNanos
                        }
                        // Recorded in the chain either way, stale or not, so that a type appearing twice at different
                        // depths is still counted at most once, for the longer of the two.
                        var at = -1
                        var j = 0
                        while (j < n) {
                            if (chain[j] == pt) { at = j; break }
                            j++
                        }
                        if (at < 0) {
                            chain[n] = pt
                            chainW[n] = wq
                            chainStale[n] = stale
                            n++
                            if (stale) {
                                if (late) coarseStaleHits[pt] += wq
                            } else {
                                // The pair, and the whole reason both halves are read in one visit. Stamped on the
                                // instance, so an execution occupied by four threads at one tick counts once in the
                                // instances and four times in the hits. That ratio is the parallelism.
                                typeInclusive(p, pt, fine, waiting, wq, wq, first = true)
                            }
                        } else if (wq > chainW[at]) {
                            val more = wq - chainW[at]
                            chainW[at] = wq
                            if (!chainStale[at]) typeInclusive(p, pt, fine, waiting, more, wq, first = false)
                            else if (late) coarseStaleHits[pt] += more
                        }
                        p = p.parent
                        d++
                    }
                    if (late) staleExecutionHits += w
                    else if (pausedNanos > 0) chargeOwnPause(ctx, pairedContext)
                }
                if (closes > 0) {
                    creditClosed(s, closes, ctx, waiting)
                    inCoarse += closedInCoarse
                    mineSelf += closedMine
                }
                if (inCoarse > 0) coarseSampleHits += inCoarse
                if (paired) catchCovered(s, pairedContext, w)
                // Labelled work, under no coarse span at all. See labelledOutsideCoarse.
                if (paired && c >= 0 && inCoarse < w) labelledOutsideCoarse += w - inCoarse
                // In no op what no coarse execution of its own strand took as its own.
                if (c < 0 && mineSelf < w) {
                    noOpFor(w - mineSelf)
                    noOpAfter(pairedLast, w - mineSelf, waiting)
                }

                val idx = s.index
                if (idx < 0) continue           // cannot happen: only indexed slots are in the walk
                // A recycled index starts clean. See [prevThreadId].
                if (prevThreadId[idx] != s.threadId) {
                    prevThreadId[idx] = s.threadId
                    prevOp[idx] = NO_OP
                    prevCount[idx] = 0
                    prevStuck[idx] = false
                    stuckRun[idx] = 0
                    stuckRunNanos[idx] = 0
                }
                // The other half of the per-thread bound. The duty walk knows how much of thread
                // i's time was CPU; this is how much of it was inside a label, and the bound is
                // what the two agree could have been stalling *there*. Two increments on the
                // sampling thread, nothing on the hot path.
                if (idx < MAX_SLOTS) {
                    slotHits[idx] += w
                    if (c >= 0) slotLabelled[idx] += w
                    if (waiting) {
                        slotWaiting[idx] += w
                        if (c >= 0) slotLabelledWaiting[idx] += w
                    }
                }
                if (c < 0) {
                    if (prevStuck[idx]) endStuckRun(prevOp[idx], idx)
                    prevOp[idx] = NO_OP
                    prevStuck[idx] = false
                    continue
                }
                // The second word. One extra cache line per slot per tick, on a thread that has a
                // core to itself, and nothing at all on the hot path — the counter is already
                // maintained by the hook for the calls column.
                val n = s.countOpaque(c)
                if (prevOp[idx] == c && prevCount[idx] == n) {
                    stuckHits[c] += w
                    if (waiting) stuckWaitingHits[c] += w
                    // Only the first tick of a run counts as an instance, so a single execution
                    // spanning ten ticks is one long execution and not ten.
                    if (!prevStuck[idx]) {
                        stuckInstances[c]++
                        prevStuck[idx] = true
                        stuckRun[idx] = 0
                        stuckRunNanos[idx] = 0
                    }
                    // The length of the run, in ticks and in time, and the longest per operation.
                    // Two additions and one compare, on the sampling thread.
                    ++stuckRun[idx]
                    val run = (stuckRunNanos[idx] + w).also { stuckRunNanos[idx] = it }
                    if (run > longestStuckTicks[c]) longestStuckTicks[c] = run
                } else {
                    if (prevStuck[idx]) endStuckRun(prevOp[idx], idx)
                    prevStuck[idx] = false
                }
                prevOp[idx] = c
                prevCount[idx] = n
            }
            // Virtual threads that ended since the last tick: what they closed in a late tick's gap, and their slots back.
            if (sampleState) for (k in 0 until goneCount) {
                val i = MAX_SLOTS + gone[k]
                if (momN > 0) creditLate(Profiler.slotAt(i) ?: continue)
                Profiler.reclaimIfDead(i)
            }
            // Strands closed from threads the walk does not read, on no thread: their late lists are the stray's.
            val strayCloses = drainLate(Profiler.stray, 0, offOnly = true)
            wokeAt = Long.MIN_VALUE
            if (strayCloses > 0) creditClosed(Profiler.stray, strayCloses, null, waiting = true)
            catchMoves(w)
            countOff(w)
            if (sampleState) {
                if (wantN > coresForThreads) countShort(w)
                if (shortFrom == 0L || now - shortFrom >= SHORT_CHECK_NANOS) settleShort(now)
            }
            walkNanos += System.nanoTime() - walkStart
            walkVisits += live
            if (live > maxSlots) maxSlots = live
            ticks++
            sampledNanos += w
            if (ticks == 1L) started.countDown()
            // Self-throttling: these return immediately on all but one tick in a thousand.
            if (duty.due(now)) duty.tick(now, pause.takeSettled(GcPauseClock.pauseNanos()))
            if (now >= nextReclaim) {
                Profiler.reclaimDeadSlots()
                nextReclaim = now + RECLAIM_NANOS
            }

            if (prev == 0L) {
                first = now
            } else {
                val d = now - prev
                if (d < minStep) minStep = d
                if (d > maxStep) maxStep = d
            }
            prev = now
            span = now - first

            // The grid starts once tick 0 is over, its walk slow: its code not yet compiled. Started at tick 0's
            // reading, tick 1 would run late by that walk, and the lateness would read as a pause.
            next = if (ticks == 1L) schedule.start(System.nanoTime()) else schedule.next(now)
            // From here an execution that closes past it closes while this sampler is behind: see [moments].
            Profiler.DUE.setOpaque(next)
        }
        Profiler.DUE.setOpaque(Long.MAX_VALUE)
        if (sampleState) settleShort(System.nanoTime())
        // The tail of the run belongs to the measurement as much as the middle does. Taken here
        // rather than in shutdown() so that it happens on this thread, before the slots go.
        // Settled here whether or not the duty cycle takes a last window, so that the confirmed
        // total covers the whole session even where there is no CPU clock to correct.
        duty.finish(System.nanoTime(), pause.takeSettled(GcPauseClock.pauseNanos()))
        // The table holds executions; let them go with the session.
        pairParent.fill(null)
    }

    /**
     * Stops the session and records why. Called from whatever noticed, on whatever thread.
     *
     * A leaked label reaches here - see [Profiler.expectBalanced]. Work billed to finished executions
     * does not: the walk keeps it out of every figure, so nothing printed is false, and the report's
     * warning says how much was left out. Nor does a label under the timing floor: its number is too
     * imprecise to rank, not false, and it is listed in [Run.tooSmall].
     *
     * Stops sampling rather than the application: this is somebody else's process.
     */
    internal fun fail(reason: String) {
        if (failure != null) return
        failure = reason
        running = false
    }

    /** How much of the occupancy this session sampled was CPU. See [DutyCycle]. */
    internal fun duty(): Duty =
        duty.result(slotHits, slotLabelled, slotWaiting, slotLabelledWaiting, sampleState)

    /**
     * How long this session spent with every thread stopped.
     *
     * Only a spinning sampler is punctual enough for its lateness to mean anything: parking drifts
     * by more than half a step on a quiet machine and by thirteen steps on a loaded one, and every
     * one of those would be counted as a pause that nobody else experienced.
     *
     * @param gcNanos the JVM's own count of collection pauses over the session, or -1.
     */
    internal fun pauses(gcNanos: Long): Pauses = Pauses(
        measured = wait == WaitStrategy.SPIN,
        pausedNanos = pause.pausedNanos, pauses = pause.pauses, longestNanos = pause.longestNanos,
        gcNanos = gcNanos, confirmedNanos = pause.confirmedNanos,
    )

    private fun waitUntil(deadline: Long) {
        when (wait) {
            WaitStrategy.PARK -> {
                var left = deadline - System.nanoTime()
                // parkNanos may return early; loop until the deadline has actually passed.
                while (left > 0 && running) {
                    LockSupport.parkNanos(left)
                    left = deadline - System.nanoTime()
                }
            }

            WaitStrategy.SLEEP -> {
                while (running && deadline - System.nanoTime() > 0) {
                    try {
                        sleep(1)
                    } catch (_: InterruptedException) {
                        return
                    }
                }
            }

            WaitStrategy.SPIN -> {
                while (running && deadline - System.nanoTime() > 0) onSpinWait()
            }
        }
    }

    /**
     * Clears the span statistics **on the caller's thread**, then starts sampling.
     *
     * Synchronously, and that is the whole point. Doing it inside `run()` puts it on the sampling
     * thread, which is racing the caller: the caller goes on to release the workers while this
     * thread is still starting, so the first few milliseconds of spans get recorded and then wiped.
     * That loses a fraction of a percent of every coarse count — small, systematic, and in the direction that
     * makes an execution count look *lower* than the call graph says, which reads exactly like a
     * dropped span.
     *
     * The fine tier's `callsAtStart` snapshot stays in `run()`, before the first tick, and the caller
     * waits for it instead. A call made before the snapshot is subtracted out, so without the wait a
     * session shorter than the thread's start-up would count no calls at all, and a longer one would
     * lose its first calls. Taking the snapshot here would not do: on a busy machine the calls made before
     * the thread runs would be counted with no sample that could have seen them.
     */
    override fun start() {
        Profiler.resetCoarse()
        super.start()
        var interrupted = false
        while (true) {
            try {
                started.await()
                break
            } catch (_: InterruptedException) {
                // Keep waiting: throwing here would leave the thread running with nothing holding it.
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    internal fun shutdown() {
        stopping = Thread.currentThread()
        running = false
        LockSupport.unpark(this)
        // Waited for whatever the caller's interrupt status, as [start] waits: throwing here would
        // leave the session half-stopped, and the next start() refused.
        var interrupted = false
        while (true) {
            try {
                join()
                break
            } catch (_: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    /** Total samples taken, each as the time its tick stood for. */
    internal fun totalSamples(): Long = counters.sum()

    private companion object {
        /** Once a second: this walks the whole ceiling, so it is not a per-tick cost. */
        const val RECLAIM_NANOS = 1_000_000_000L

    }

}
