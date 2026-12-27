package com.ticksnick

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference
import kotlin.random.Random

/** Threads of the pool that non-blocking programs run on. */
private const val POOL = 6

/** How long a program may take before it counts as hung, in seconds. */
private const val HUNG_SECONDS = 60L

/** What a [Program]'s line of work does next. */
internal sealed interface Step

/** Computes for so long. */
internal data class Work(val nanos: Long) : Step

/** Waits for so long: on its thread, or on none, as the [Way] has it. */
internal data class Wait(val nanos: Long) : Step

/** An execution of a coarse op, by its number in [ProgramOps]; with [throws] its body ends in an exception, caught around it. */
internal data class Coarse(val op: Int, val body: List<Step>, val keyed: Boolean = false, val throws: Boolean = false) : Step

/** A call of a fine op. Its body is [Work] and other [Fine]s. */
internal data class Fine(val op: Int, val times: Int, val body: List<Step>) : Step

/** Lines of work beside this one, which waits for them all. */
internal data class Fork(val lines: List<List<Step>>) : Step

/** Lines of work that start together, each under no op: the clients of a server. */
internal data class Program(val lines: List<List<Step>>)

internal class ProgramOps(prefix: String, coarse: Int, fine: Int) {
    val coarse = List(coarse) { Profiler.registerCoarse("$prefix-c$it") }
    val fine = List(fine) { Profiler.registerFine("$prefix-f$it") }
}

/**
 * What the program itself saw of one path: its executions, and their times by its own clock. An execution's time lies between
 * [inner], read just inside it, and [outer], read just outside.
 */
internal class Seen(val parent: Seen?, val op: Int, val forked: Boolean, private val fines: Int) {
    val children = ConcurrentHashMap<Pair<Int, Boolean>, Seen>()
    val count = AtomicLong()
    val inner = AtomicLong()
    val outer = AtomicLong()
    val least = AtomicLong(Long.MAX_VALUE)
    val most = AtomicLong()

    /** Its own lines' time, and that of forks with no op of their own open. Work by fine op, the last entry none. */
    val own = Times(fines)
    val forks = Times(fines)

    class Times(fines: Int) {
        val calls = AtomicLongArray(fines)
        val work = AtomicLongArray(fines + 1)
        val wait = AtomicLong()
        /** Stretches of work and waits: each end may be a step off in the samples. */
        val stretches = AtomicLong()
        val worked: Long get() = (0 until work.length()).sumOf { work.get(it) }
    }

    fun child(op: Int, forked: Boolean): Seen = children.computeIfAbsent(op to forked) { Seen(this, op, forked, fines) }

    fun done(innerNanos: Long, outerNanos: Long) {
        count.incrementAndGet()
        inner.addAndGet(innerNanos)
        outer.addAndGet(outerNanos)
        least.accumulateAndGet(innerNanos, ::minOf)
        most.accumulateAndGet(outerNanos, ::maxOf)
    }

    fun flatten(): List<Seen> = listOf(this) + children.values.flatMap { it.flatten() }

    override fun toString(): String = if (parent == null) "" else "$parent/${if (forked) "> " else ""}c$op"
}

/** A line's place: the path it is in, and whether by an op of its own; a fork that has opened none is in its origin's. */
private class At(val seen: Seen, val own: Boolean) {
    val times get() = if (own) seen.own else seen.forks
    fun open(op: Int) = At(seen.child(op, forked = !own && seen.parent != null), own = true)
}

private class Boom : RuntimeException(null, null, false, false)

/** How a program's lines run. Each gives the same tree and the same counts; a wait is on a thread, or on none. */
internal enum class Way(val offThread: Boolean, val virtual: Boolean) {
    PLATFORM(false, false),
    NON_BLOCKING(true, false),
    VIRTUAL(true, true),
    VIRTUAL_MOUNTED(true, true),
}

/** Runs programs one way, and keeps what they saw. */
internal class Runner(private val ops: ProgramOps, private val way: Way) {

    var root = Seen(null, -1, false, ops.fine.size)
        private set

    /** The time of each keyed execution, inside and outside, by its key. */
    val keyed = ConcurrentHashMap<String, LongArray>()
    private val keys = AtomicLong()
    private val thrown = AtomicReference<Throwable?>()

    /**
     * The clock of one line of work: each stretch of its time goes to what the line did in it, so that all of it is accounted for, but
     * for the moments an op is being opened or closed.
     */
    private inner class Clock {
        /** Whether TickSnick knows the line: a virtual thread with no strand only from its first op on, and its work before is in no row. */
        var known = way != Way.VIRTUAL
        private var mark = System.nanoTime()

        fun lap(): Long {
            val now = System.nanoTime()
            return (now - mark).also { mark = now }
        }

        /** The time since the last lap was work, in the fine op [fine] or in none. */
        fun worked(times: Seen.Times, fine: Int = -1) {
            val nanos = lap()
            if (known) times.work.addAndGet(if (fine < 0) ops.fine.size else fine, nanos)
        }

        fun waited(times: Seen.Times) {
            times.wait.addAndGet(lap())
            times.stretches.incrementAndGet()
        }
    }

    fun forget() {
        root = Seen(null, -1, false, ops.fine.size)
        keyed.clear()
    }

    /** Runs [program] to its end. One that does not end fails with what every thread was doing. */
    fun run(program: Program) {
        val left = CountDownLatch(program.lines.size)
        val at = At(root, own = false)
        val pool = if (way == Way.NON_BLOCKING) ScheduledThreadPoolExecutor(POOL) else null
        try {
            for (line in program.lines) {
                if (pool != null) Machine(pool, strand(null), line, at) { left.countDown() }.start()
                else start(null) { try { blocking(line, at, Clock()) } finally { left.countDown() } }
            }
            if (!left.await(HUNG_SECONDS, TimeUnit.SECONDS)) throw AssertionError("$way hung\n${threads()}")
        } finally {
            pool?.shutdown()
        }
        thrown.get()?.let { throw AssertionError("$way threw in the program", it) }
    }

    private fun threads() = Thread.getAllStackTraces().entries.joinToString("\n\n") { (t, s) -> "${t.name} ${t.state}\n" + s.joinToString("\n") { "    $it" } }

    /** Starts a line on a thread of its own, in [strand] if there is one. */
    private fun start(strand: Strand?, body: () -> Unit): Thread {
        val task = Runnable {
            try {
                if (strand == null) body() else strand.mount { body() }
            } catch (e: Throwable) {
                thrown.compareAndSet(null, e)
            }
        }
        return if (way.virtual) Thread.startVirtualThread(task) else Thread(task).also { it.start() }
    }

    private fun work(nanos: Long, times: Seen.Times) {
        val t0 = System.nanoTime()
        while (System.nanoTime() - t0 < nanos) Thread.onSpinWait()
        times.stretches.incrementAndGet()
    }

    /** A fine call, inside the fine op [outer] or in none. */
    private fun fine(step: Fine, times: Seen.Times, clock: Clock, outer: Int = -1) {
        clock.worked(times, outer)
        op(ops.fine[step.op], step.times) {
            clock.known = true
            times.calls.addAndGet(step.op, step.times.toLong())
            for (s in step.body) when (s) {
                is Work -> work(s.nanos, times)
                is Fine -> fine(s, times, clock, step.op)
                else -> error("$s inside a fine op")
            }
            clock.worked(times, step.op)
        }
    }

    /** The end of an execution: what the program saw of it, under its key if it had one. */
    private fun close(at: At, key: String?, inner: Long, outer: Long) {
        at.seen.done(inner, outer)
        if (key != null) keyed[key] = longArrayOf(inner, outer)
    }

    private fun keyOf(step: Coarse) = if (step.keyed) "k${keys.incrementAndGet()}" else null

    private fun blocking(steps: List<Step>, at: At, clock: Clock) {
        for (s in steps) when (s) {
            is Work -> work(s.nanos, at.times)
            is Wait -> {
                clock.worked(at.times)
                Thread.sleep(s.nanos / 1_000_000, (s.nanos % 1_000_000).toInt())
                clock.waited(at.times)
            }
            is Fine -> fine(s, at.times, clock)
            is Coarse -> {
                val inside = at.open(s.op)
                val key = keyOf(s)
                var inner = 0L
                clock.worked(at.times)
                val t0 = System.nanoTime()
                try {
                    op(ops.coarse[s.op], { key }) {
                        val t1 = System.nanoTime()
                        clock.known = true
                        clock.lap()
                        blocking(s.body, inside, clock)
                        clock.worked(inside.times)
                        inner = System.nanoTime() - t1
                        if (s.throws) throw Boom()
                    }
                } catch (_: Boom) {
                }
                close(inside, key, inner, System.nanoTime() - t0)
                clock.lap()
            }
            is Fork -> {
                val under = At(at.seen, own = false)
                val threads = s.lines.map { line ->
                    start(if (way == Way.VIRTUAL) null else strand()) {
                        val own = Clock()
                        blocking(line, under, own)
                        own.worked(under.times)
                    }
                }
                clock.worked(at.times)
                for (t in threads) t.join()
                clock.waited(at.times)
            }
        }
        clock.worked(at.times)
    }

    private class Frame(val steps: List<Step>, val at: At, val of: Coarse?, val key: String?, val before: Long, val since: Long) {
        var next = 0
    }

    /**
     * One line as code that never blocks runs it: a strand mounted while there is work, off its thread at each wait, and on a thread
     * of the pool again after it. A wait of no length may be over before the block that began it has ended, as a reply may come early.
     */
    private inner class Machine(
        private val pool: ScheduledExecutorService, private val strand: Strand, steps: List<Step>, at: At, private val end: () -> Unit,
    ) {
        private val frames = ArrayDeque(listOf(Frame(steps, at, null, null, 0, 0)))

        private val clock = Clock()
        private var waits = false

        fun start() = pool.execute(::go)

        private fun go() {
            try {
                var after: (() -> Unit)? = null
                strand.mount {
                    if (waits) clock.waited(frames.last().at.times) else clock.lap()
                    waits = false
                    after = advance()
                }
                after?.invoke()
            } catch (e: Throwable) {
                thrown.compareAndSet(null, e)
                end()
            }
        }

        /** Works until the line must wait or ends, and gives what to do once the strand is off this thread. */
        private fun advance(): (() -> Unit)? {
            while (true) {
                val f = frames.last()
                if (f.next == f.steps.size) {
                    clock.worked(f.at.times)
                    val op = f.of ?: return end
                    val inner = System.nanoTime() - f.since
                    exit(ops.coarse[op.op], f.key)
                    close(f.at, f.key, inner, System.nanoTime() - f.before)
                    frames.removeLast()
                    clock.lap()
                    continue
                }
                when (val s = f.steps[f.next++]) {
                    is Work -> work(s.nanos, f.at.times)
                    is Fine -> fine(s, f.at.times, clock)
                    is Wait -> {
                        clock.worked(f.at.times)
                        waits = true
                        if (s.nanos > 0) return { pool.schedule(::go, s.nanos, TimeUnit.NANOSECONDS) }
                        pool.execute(::go)
                        return null
                    }
                    is Coarse -> {
                        clock.worked(f.at.times)
                        val only = s.body.singleOrNull()
                        if (only is Wait) return { call(s, only, f.at) }
                        val before = System.nanoTime()
                        enter(ops.coarse[s.op])
                        frames.addLast(Frame(s.body, f.at.open(s.op), s, keyOf(s), before, System.nanoTime()))
                        clock.lap()
                    }
                    is Fork -> {
                        val under = At(f.at.seen, own = false)
                        val left = AtomicInteger(s.lines.size)
                        val forks = s.lines.map { Machine(pool, strand(), it, under) { if (left.decrementAndGet() == 0) start() } }
                        clock.worked(f.at.times)
                        waits = true
                        return { for (m in forks) m.start() }
                    }
                }
            }
        }

        /** An op that only waits: opened and closed on the strand from whichever thread, which never has it mounted. */
        private fun call(s: Coarse, wait: Wait, at: At) {
            val inside = at.open(s.op)
            val key = keyOf(s)
            val before = System.nanoTime()
            strand.open(ops.coarse[s.op])
            clock.lap()
            val since = System.nanoTime()
            pool.schedule({
                try {
                    val inner = System.nanoTime() - since
                    clock.waited(inside.times)
                    strand.close(ops.coarse[s.op], key)
                    close(inside, key, inner, System.nanoTime() - before)
                    go()
                } catch (e: Throwable) {
                    thrown.compareAndSet(null, e)
                    end()
                }
            }, wait.nanos, TimeUnit.NANOSECONDS)
        }
    }
}

/** A program drawn at random, the same for the same [seed]. */
internal fun randomProgram(seed: Int, ops: ProgramOps): Program {
    val r = Random(seed)
    var budget = 60
    fun work() = Work(if (r.nextInt(3) == 0) r.nextLong(1_000, 100_000) else r.nextLong(100_000, 5_000_000))
    fun fine(depth: Int): Fine = Fine(
        r.nextInt(ops.fine.size), if (r.nextInt(4) == 0) r.nextInt(2, 100) else 1,
        List(r.nextInt(1, 3)) { if (depth < 2 && r.nextInt(4) == 0) fine(depth + 1) else work() },
    )
    fun line(depth: Int): List<Step> = List(r.nextInt(1, 5)) {
        budget--
        when (r.nextInt(12)) {
            0, 1 -> work()
            2 -> Wait(0)
            3, 4 -> Wait(r.nextLong(100_000, 20_000_000))
            5, 6 -> fine(0)
            7 -> if (depth < 3 && budget > 0) Fork(List(r.nextInt(1, 5)) { line(depth + 1) }) else work()
            8 -> Coarse(r.nextInt(ops.coarse.size), listOf(Wait(r.nextLong(100_000, 20_000_000))), keyed = r.nextBoolean())
            else -> if (depth < 5 && budget > 0) Coarse(r.nextInt(ops.coarse.size), line(depth + 1), r.nextInt(3) == 0, r.nextInt(6) == 0) else fine(0)
        }
    }
    // Most clients do the same, as those of a server do: many executions on one path at once.
    val kinds = List(r.nextInt(1, 4)) { line(0).let { l -> if (l.any { it is Coarse }) l else listOf(Coarse(0, l)) } }
    return Program(List(r.nextInt(1, 13)) { kinds[it % kinds.size] })
}

/** A sampled time beside the program's own, in nanoseconds, over so many [stretches]. */
internal class Sampled(val what: String, val path: String, val expected: Long, val actual: Double, val stretches: Long)

/**
 * Everything the report says that the program knows too: the tree, the counts, the calls and the measured times are checked here, and
 * what is wrong is given in words; sampled times are given for the caller to judge.
 */
internal class Compared(run: Run, runner: Runner, ops: ProgramOps, way: Way) {
    val wrong = mutableListOf<String>()
    val sampled = mutableListOf<Sampled>()

    init {
        if (run.failure != null) wrong += "the run failed: ${run.failure}"
        val never = setOf(
            Kind.STALE_TIME, Kind.COARSE_NOT_IN_TREE, Kind.THREADS_UNSAMPLED, Kind.LABELS_LEFT_OPEN, Kind.COARSE_OPEN_AT_END, Kind.FINE_WAITED,
        )
        for (w in run.warnings()) if (w.kind in never) wrong += "warning ${w.kind}"
        level(run, runner.root, run.coarseTree, ops, way)
        val all = runner.root.flatten()
        for ((i, f) in ops.fine.withIndex()) {
            val calls = all.sumOf { it.own.calls.get(i) + it.forks.calls.get(i) }
            same("calls of f$i", calls, run.operations.firstOrNull { it.id == f.id }?.calls ?: 0L)
        }
        for (n in run.coarseTree.flatMap { it.flatten() }) for (s in n.slowest) {
            val t = runner.keyed[s.key]
            if (t == null) wrong += "${n.name}: no execution had the key ${s.key}" else within("${n.name}, key ${s.key}", t[0], s.nanos, t[1])
        }
    }

    private fun same(what: String, expected: Long, actual: Long) {
        if (expected != actual) wrong += "$what: $expected, the report has $actual"
    }

    private fun within(what: String, least: Long, actual: Long, most: Long) {
        if (actual !in least..most) wrong += "$what: $actual ns, not in $least..$most"
    }

    private fun level(run: Run, seen: Seen, nodes: List<CoarseNode>, ops: ProgramOps, way: Way) {
        val left = nodes.toMutableList()
        for (child in seen.children.values) {
            val n = left.firstOrNull { it.type == ops.coarse[child.op].id && it.forked == child.forked }
            if (n == null) {
                wrong += "$child: not in the report"
                continue
            }
            left -= n
            node(run, child, n, ops, way)
            level(run, child, n.children, ops, way)
        }
        for (n in left) wrong += "$seen: the report has ${if (n.forked) "> " else ""}${n.name}, which the program never ran there"
    }

    private fun node(run: Run, s: Seen, n: CoarseNode, ops: ProgramOps, way: Way) {
        same("$s executions", s.count.get(), n.count)
        within("$s time", s.inner.get(), n.spanSumNanos, s.outer.get())
        within("$s shortest", s.least.get(), n.spanMinNanos, n.spanMaxNanos)
        within("$s longest", n.spanMinNanos, n.spanMaxNanos, s.most.get())
        for ((i, f) in ops.fine.withIndex()) {
            same("$s calls of f$i", s.own.calls.get(i), n.calls.getOrElse(f.id) { 0L })
            same("$s calls of f$i on forks", s.forks.calls.get(i), n.forkCalls.getOrElse(f.id) { 0L })
        }
        val tick = run.sampleNanos
        fun add(what: String, expected: Long, actual: Double, stretches: Long) { sampled += Sampled(what, s.toString(), expected, actual, stretches) }
        val worked = s.own.worked
        val waited = s.own.wait.get()
        val stretches = s.own.stretches.get()
        if (way.offThread) {
            add("work", worked, n.ownFine.sum() * tick, stretches)
            add("wait", waited, n.offOwnTicks * tick, stretches)
        } else {
            add("work", worked, n.ownFineRunning.sum() * tick, stretches)
            add("wait", waited, (n.ownFine.sum() - n.ownFineRunning.sum()) * tick, stretches)
            same("$s off thread", 0L, n.offOwnTicks)
        }
        add("fork work", s.forks.worked, n.forkFineRunning.sum() * tick, s.forks.stretches.get())
        for ((i, f) in ops.fine.withIndex()) {
            add("fine", s.own.work.get(i) + s.forks.work.get(i),
                (n.ownFine.getOrElse(f.id) { 0L } + n.forkFine.getOrElse(f.id) { 0L }) * tick, stretches + s.forks.stretches.get())
        }
    }
}
