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
 * How the sampler waits for its next tick.
 *
 * PARK and SLEEP depend on the scheduler: on a busy machine they overshoot the step and fall behind,
 * and after falling behind PARK fires several ticks in quick succession - bunched samples are
 * correlated samples, which more samples will not fix. SPIN holds the step, at the price of a core.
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
 * Slots in the table of (execution, key) pairs counted in one tick - see `Sampler.bump`. A power of
 * two, and far more than a tick holds: an entry per open coarse execution, per (execution, fine
 * label) running, and per execution with a thread under it.
 */
private const val PAIR_TABLE = 8192

/** How far one lookup probes before it gives up and answers "first": a full table reads parallelism low, never wrong-way. */
private const val PAIR_PROBES = 64

/** Where fine labels start among the table's keys: a fine label `f` is `FINE_KEY + f`. */
private const val FINE_KEY = MAX_COARSE_TYPES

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
     * nothing is cleared between ticks. See [bump].
     */
    private val pairParent = arrayOfNulls<Any>(PAIR_TABLE)
    private val pairType = IntArray(PAIR_TABLE)
    private val pairStamp = LongArray(PAIR_TABLE) { -1L }
    private val pairCount = IntArray(PAIR_TABLE)

    /**
     * Counts one more (execution, key) this tick and returns the count, 1 the first time. Keys are a
     * coarse child's type or [FINE_KEY] plus a fine label.
     */
    private fun bump(parent: Any, key: Int): Int {
        var i = slotOf(parent, key)
        repeat(PAIR_PROBES) {
            if (pairStamp[i] != ticks) {
                pairStamp[i] = ticks
                pairParent[i] = parent
                pairType[i] = key
                pairCount[i] = 1
                return 1
            }
            if (pairParent[i] === parent && pairType[i] == key) return ++pairCount[i]
            i = (i + 1) and (PAIR_TABLE - 1)
        }
        return 1
    }

    private fun slotOf(parent: Any, key: Int): Int =
        (((System.identityHashCode(parent) * 31 + key) * -0x61c88647) ushr 16) and (PAIR_TABLE - 1)

    /**
     * One sample of fine label [f] in [ctx]'s own time, on its path [node], its thread [running] or not. See
     * `CoarsePath.ownFine`.
     */
    private fun countOwn(ctx: Execution, node: CoarsePath, f: Int, running: Boolean, w: Long) {
        val own = node.ownFine ?: LongArray(MAX_OPERATIONS + 1).also { node.ownFine = it }
        own[f] += w
        if (running) (node.ownFineRunning ?: LongArray(MAX_OPERATIONS + 1).also { node.ownFineRunning = it })[f] += w
        if (bump(ctx, FINE_KEY + f) == 1) {
            val covered = node.ownFineCovered ?: LongArray(MAX_OPERATIONS + 1).also { node.ownFineCovered = it }
            covered[f] += w
        }
    }

    /**
     * Whether this tick has not yet seen an execution of [type] under [parent]: true the first time,
     * false after. Keyed by the type and not by the path node, because each thread keeps a tree of
     * its own until the end: the four branches of one request on four pool threads are four nodes,
     * but under one parent execution a type is one path. One probe in the usual case; a full table
     * - more open executions in one tick than it has slots - answers true, which overcounts the
     * parents and reads the parallelism low.
     */
    private fun firstUnder(parent: Any, type: Int): Boolean = bump(parent, type) == 1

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
        if (stillMounted < 0) stillMounted = if (s.executionOpaque() === ctx) 1 else 0
        return stillMounted == 1
    }

    // What waits on no thread: a request waiting for its reply, a coroutine suspended. Counted from tables
    // this thread keeps, not read again each tick: the threads log each context that leaves them waiting
    // or comes back (`OpSlot.note`), and the tables follow the lines. Each tick then adds what they hold,
    // once per execution and once per parent with one, as the walk counts what a thread is inside - so
    // `In flight` counts a request waiting, and the tick costs the contexts that moved, not those waiting.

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
            val ceiling = Profiler.slotCeiling()
            for (i in 0..ceiling) {
                val s = listAt(i, ceiling) ?: continue
                OpSlot.LOG_READ.setRelease(s, OpSlot.LOG_WRITTEN.getAcquire(s) as Long)
            }
            for (i in 0..ceiling) {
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
        val ceiling = Profiler.slotCeiling()
        for (i in 0..ceiling) readLog(listAt(i, ceiling) ?: continue)
        while (true) readLog(Profiler.retiredLogs.poll() ?: break)
        for (i in suspects.indices) {
            val c = suspects[i]
            val now = waitingIn(c)
            if (reconcile(c) && now === seen[i]) netFixes++
        }
        suspects.clear()
        seen.clear()
        net()
        offNanos += System.nanoTime() - t0
    }

    /** The slot whose list and log come [i]th of [ceiling] + 1: the threads' slots, then [Profiler.stray]. */
    private fun listAt(i: Int, ceiling: Int): OpSlot? = if (i == ceiling) Profiler.stray else Profiler.slotAt(i)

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
        val ceiling = Profiler.slotCeiling()
        var slotsSeen = 0
        while (budget > 0 && slotsSeen <= ceiling + 1) {
            if (netSlot > ceiling) {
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
    private fun reconcile(c: Strand): Boolean {
        val now = waitingIn(c)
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

    /** The innermost execution open in [c] if it waits on no thread, null if it is on a thread or done. */
    private fun waitingIn(c: Strand): Execution? {
        if (Strand.ON.getOpaque(c) != null) return null
        val x = Strand.INNERMOST.getOpaque(c) as Execution? ?: return null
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
    }

    /**
     * Keeps [parent]'s `Sequential` up to date as its fork [fork] starts ([delta] 1) or stops (-1) waiting on no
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
            i++
        }
    }

    /** Executions the tables count open, and nodes they hold something on: for tests, once the sampler has stopped. */
    internal fun offHeld(): Int = offNodes.sumOf { it.offExecs }
    internal fun offNodeCount(): Int = offNodes.size

    /** Types already credited while walking one parent chain. Reused; never escapes the tick loop. */
    private val chain = IntArray(MAX_COARSE_DEPTH)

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
     */
    internal val coarseStaleHits = LongArray(MAX_COARSE_TYPES)

    /**
     * Samples that caught a thread under at least one closed execution, counted **once per sample**.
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
     * [labelledDuty]. Indexed by slot index, which is why that index exists: it is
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
    private val prevOp = IntArray(MAX_SLOTS) { NO_OP }
    private val prevCount = LongArray(MAX_SLOTS)
    private val prevStuck = BooleanArray(MAX_SLOTS)

    /** How many consecutive ticks the execution on this slot has been seen stuck. */
    private val stuckRun = IntArray(MAX_SLOTS)

    /** The time [stuckRun] stands for: the ticks' own, added up. See [longestStuckTicks]. */
    private val stuckRunNanos = LongArray(MAX_SLOTS)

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
    private val prevThreadId = LongArray(MAX_SLOTS) { -1L }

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

    /**
     * Threads that had already called each operation when this session started, for the same reason
     * as [callsAtStart]: a warm-up on workers that exit before the measured run would otherwise
     * report a thread count for work no sample could cover.
     */
    private val threadsAtStart = IntArray(MAX_OPERATIONS)

    /**
     * Distinct threads that have called an operation since this session began.
     *
     * A scalar difference, like [sessionCalls], which costs one failure mode worth naming: a thread
     * that called the operation *before* sampling started and goes on calling it during the session
     * is subtracted out and not counted again. Threads created after `start()`, the ordinary case,
     * are exact.
     */
    internal fun sessionThreads(id: Int): Int =
        (Profiler.threadsOf(id) - threadsAtStart[id]).coerceAtLeast(0)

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

    private fun loop() {
        // Before the first tick, so that no call is counted whose sample could not have been taken.
        for (id in 0 until MAX_OPERATIONS) callsAtStart[id] = Profiler.callsOf(id)
        for (id in 0 until MAX_OPERATIONS) batchExcessAtStart[id] = Profiler.batchExcessOf(id)
        for (id in 0 until MAX_OPERATIONS) threadsAtStart[id] = Profiler.threadsOf(id)
        // Tick 0 at once, and the grid starts there.
        var next = 0L
        var prev = 0L
        var first = 0L
        // When the sampler was done with the tick before: a tick late only past this is late by its own doing.
        var ready = 0L

        while (running) {
            if (ticks > 0) {
                ready = System.nanoTime()
                waitUntil(next)
            }
            if (!running) break
            val now = System.nanoTime()
            // The pause, charged: a tick that ran late found every thread stopped for that long,
            // and the spans open now were open through it - a span can only have ended in the
            // microseconds between the pause lifting and this read. So the pause goes to every
            // node this walk finds open, once per node. It is the span that was interrupted, not
            // the span that caused the collection; the report says so. Only what the JVM confirms
            // is a pause: see PauseTracker.pausedAt.
            val pausedNanos = if (ticks == 0L) 0L else pause.pausedAt(next, ready, now) { GcPauseClock.pauseNanos() }
            val lateNanos = if (ticks == 0L) 0L else pause.lastLateNanos
            // The time this tick's samples stand for: since the previous tick, less the pause in it,
            // which is no thread's time. Tick 0 stands for none: no tick came before it.
            val w = if (ticks == 0L) 0L else (now - prev - pausedNanos).coerceAtLeast(0L)
            duty.everyTick(now, lateNanos)

            val walkStart = System.nanoTime()
            // Before the walk, so that it knows what the tables count already.
            followOff()
            var live = 0
            // A plain indexed loop and not forEachSlot: this body is large, and inlining it into an
            // already-large run() costs more than the lambda saves - measured at 2.7x the walk.
            val ceiling = Profiler.slotCeiling()
            for (i in 0 until ceiling) {
                val s = Profiler.slotAt(i) ?: continue
                // A thread that has exited is not sampled: there is no thread for the sample to be
                // of, and counting it under no operation would shrink every share until the slot is
                // reclaimed. A null reference is a thread already collected. Nothing is lost - a
                // sample describes only the instant of its tick, and what the thread counted itself
                // stays in the slot until the reclaim folds it in.
                val owner = s.thread.get()
                if (owner == null || !owner.isAlive) continue
                live++
                // The fine label and the coarse execution as one instant: read between two reads of
                // the slot's count of execution changes, and again if a change fell between them. Read
                // apart, a thread caught in a label could close the label and its coarse execution
                // before the second read, and the sample would land in the parent's own time, where
                // the label never ran. See OpSlot.executionChanges.
                var pairedFine = NO_OP
                var pairedExecution: Execution? = null
                // The strand the thread is in: its innermost execution is this context's own, or the one it borrowed.
                var pairedContext: Strand? = null
                var paired = false
                for (attempt in 0 until PAIR_READ_TRIES) {
                    val before = s.changesAcquire()
                    pairedFine = s.getOpaque()
                    // Its top strand, unless another thread has taken it: then what it ran below it.
                    pairedContext = s.sampledContext(OpSlot.CONTEXT.getOpaque(s) as Strand)
                    pairedExecution = Strand.INNERMOST.getOpaque(pairedContext) as Execution?
                    VarHandle.loadLoadFence()
                    if (s.changesOpaque() == before) {
                        paired = true
                        break
                    }
                }
                // A fine label read once is always a real instant, so the fine half of an unpaired
                // sample still counts; only its coarse half, which could be torn, is left out.
                if (!paired) unpairedSamples++
                val c = pairedFine
                counters[if (c < 0) NO_OP_INDEX else c] += w

                // Carried down to the long-execution test below, so that a hit which is both long
                // and waiting is counted as such. Knowing an operation waits somewhere is not the
                // same as knowing its *long* executions are where the waiting is.
                // Asked for every slot, labelled or not. What a thread does *outside* every label is
                // the larger half of some runs — most of the thread-time on an event loop — and
                // "waiting or working" is exactly as worth knowing there. A field read on the Thread
                // object: no handshake, no safepoint.
                val waiting = sampleState && owner.state != State.RUNNABLE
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
                // In no op until a coarse execution takes the sample as its own.
                var noOp = c < 0
                if (ctx != null) {
                    coarseSampleHits += w
                    val t = ctx.type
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
                    // [stale] asks it, once a visit.
                    stillMounted = -1
                    // An execution confirmed stale is excluded from its own self counters as well as
                    // from the inclusive walk below. Everything about this execution is over; the
                    // only honest thing left to record is that somebody is still working under it.
                    if (!stale(ctx, s, ctx)) {
                        coarseHits[t] += w
                        if (!waiting) coarseRunningHits[t] += w
                        // This execution's own time, by fine label: its own strand on this thread, running or
                        // waiting - a caller parked on a join waits there, and that is its own time. A fork with
                        // no execution of its own open is beside it, not in it, and none of its time.
                        val own = ctx.path
                        val mine = ctx.ownsWorkOn(pairedContext)
                        if (own != null && mine) countOwn(ctx, own, if (c < 0) NO_OP_INDEX else c, !waiting, w)
                        // No fine label open, so this sample is the span's own work rather than
                        // something nested in it. Counted here, where the innermost execution and the
                        // fine label are both already in hand. Not on a fork with no execution of its own
                        // open: that work is beside the execution, in no op, `(no op)` in the own table.
                        if (c < 0 && mine) {
                            noOp = false
                            coarseSelfHits[t] += w
                            if (!waiting) coarseSelfRunningHits[t] += w
                            if (coarseSelfSeenAt[t] != ticks) {
                                coarseSelfSeenAt[t] = ticks
                                coarseSelfActiveTicks[t] += w
                                coarseSelfInsideThisTick[t] = 1
                            } else {
                                coarseSelfInsideThisTick[t]++
                            }
                            if (coarseSelfInsideThisTick[t] > coarseSelfPeak[t]) {
                                coarseSelfPeak[t] = coarseSelfInsideThisTick[t]
                            }
                        }
                    }
                    val fine = if (c < 0) NO_OP_INDEX else c
                    // Everything else is credited up the chain, each type at most once per sample.
                    // Inclusive and not self, because the question a coarse label is asked is *what
                    // was this request made of* — and an answer scoped to the operation's own frame
                    // would leave out everything it delegated, which is most of it.
                    var p: Execution? = ctx
                    var d = 0
                    var n = 0
                    var anyStale = false
                    while (p != null && d < MAX_COARSE_DEPTH) {
                        val pt = p.type
                        val stale = stale(p, s, ctx)
                        // The node: every execution in the chain is its own path, so each is
                        // credited, with no once-per-type rule to apply. Skipped when stale, for
                        // the reason the per-type counters skip it.
                        val node = p.path
                        if (node != null && !stale) {
                            node.inclusiveHits += w
                            if (!waiting) node.runningInclusiveHits += w
                            // Working: once per execution per tick that something under it ran.
                            if (!waiting && p.runStamp != ticks) {
                                p.runStamp = ticks
                                node.workingTicks += w
                            }
                            // Once per execution per tick, and once per parent execution per tick:
                            // the two counts whose ratio is how many ran at a time under the same
                            // parent - CoarseNode.parallel.
                            if (p.nodeStamp != ticks) {
                                p.nodeStamp = ticks
                                // One the tables count, on no thread when last they heard, is theirs
                                // this tick; and so is a parent they hold a child of this path under.
                                if (!held(p)) {
                                    node.instanceTicks += w
                                    if (firstUnder(p.parent ?: ROOT, pt) && !kidsHeld(p.parent, pt)) node.coveredTicks += w
                                }
                            }
                            val f = node.fine ?: LongArray(MAX_OPERATIONS + 1).also { node.fine = it }
                            f[fine] += w
                            if (pausedNanos > 0 && chargePause(node.pathId)) node.pausedNanos += pausedNanos
                        }
                        var seen = false
                        var j = 0
                        while (j < n) {
                            if (chain[j] == pt) { seen = true; break }
                            j++
                        }
                        if (!seen) {
                            // Recorded in the chain either way, stale or not, so that a type
                            // appearing twice at different depths is still counted at most once.
                            chain[n++] = pt
                            if (stale) {
                                coarseStaleHits[pt] += w
                                anyStale = true
                            } else {
                                coarseInclusiveHits[pt] += w
                                if (!waiting) coarseRunningInclusiveHits[pt] += w
                                // The pair, and the whole reason both halves are read in one visit.
                                pairHits[pt * (MAX_OPERATIONS + 1) + fine] += w
                                if (coarseSeenAt[pt] != ticks) {
                                    coarseSeenAt[pt] = ticks
                                    coarseActiveTicks[pt] += w
                                }
                                // Stamped on the instance, so an execution occupied by four threads at
                                // one tick counts once here and four times in the hits above. That
                                // ratio is the parallelism.
                                if (p.tickStamp != ticks) {
                                    p.tickStamp = ticks
                                    coarseInstanceTicks[pt] += w
                                }
                            }
                        }
                        p = p.parent
                        d++
                    }
                    if (anyStale) staleExecutionHits += w
                } else if (paired && c >= 0) {
                    // Labelled work, under no coarse span at all. See labelledOutsideCoarse.
                    labelledOutsideCoarse += w
                }
                if (noOp && noOpSeenAt != ticks) {
                    noOpSeenAt = ticks
                    noOpActiveTicks += w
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
                slotHits[idx] += w
                if (c >= 0) slotLabelled[idx] += w
                if (waiting) {
                    slotWaiting[idx] += w
                    if (c >= 0) slotLabelledWaiting[idx] += w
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
            countOff(w)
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
        }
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
