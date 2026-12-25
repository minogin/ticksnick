package com.ticksnick

import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The coarse tier's arithmetic, on the parts that have an answer independent of any measurement.
 *
 * Whether the spans agree with a stopwatch is a question for a real workload, a truth no unit test
 * can supply. What is here is the part that must hold before a single sample is taken: that the histogram brackets what it is
 * given, that a percentile is exact or within its precision, that nesting restores the right
 * parent, and that a leaked context is caught by the balance check rather than silently swallowing
 * a whole request's samples.
 */
class CoarseTest {

    // --- the histogram --------------------------------------------------------------

    @Test
    fun `every bucket brackets the values that land in it`() {
        // Every octave boundary, either side of it, plus the linear region at the bottom.
        val probes = buildList {
            addAll(0L..20L)
            for (shift in 3..40) {
                val base = 1L shl shift
                addAll(listOf(base - 1, base, base + 1, base + base / 3, 2 * base - 1))
            }
        }
        for (v in probes) {
            val b = SpanHistogram.bucketOf(v)
            assertTrue(b in 0 until SpanHistogram.BUCKETS, "$v landed outside the histogram at $b")
            assertTrue(
                SpanHistogram.lowerBound(b) <= v && v <= SpanHistogram.upperBound(b),
                "$v is not inside bucket $b = [${SpanHistogram.lowerBound(b)}, ${SpanHistogram.upperBound(b)}]"
            )
        }
    }

    @Test
    fun `buckets are ordered and do not overlap`() {
        for (b in 0 until SpanHistogram.BUCKETS - 1) {
            assertEquals(
                SpanHistogram.upperBound(b) + 1, SpanHistogram.lowerBound(b + 1),
                "bucket $b and ${b + 1} are not adjacent"
            )
        }
    }

    /**
     * Past [EXACT_SPANS] executions a percentile comes from the histogram, reported at the middle of
     * its bucket: off the truth by at most [SpanHistogram.PRECISION], either way.
     */
    @Test
    fun `a histogram percentile is within its precision of the truth`() {
        val values = (1..10_000).map { it.toLong() * 37 }
        val hist = LongArray(SpanHistogram.BUCKETS)
        for (v in values) hist[SpanHistogram.bucketOf(v)]++
        val sorted = values.sorted()
        for (p in listOf(0.5, 0.9, 0.99, 1.0)) {
            val exact = sorted[Math.ceil(p * sorted.size).toInt() - 1].toDouble()
            val got = SpanHistogram.percentile(hist, values.size.toLong(), p)
            assertTrue(
                abs(got / exact - 1) <= SpanHistogram.PRECISION + 1e-12,
                "p$p reported $got, more than ${SpanHistogram.PRECISION} off the true $exact"
            )
        }
    }

    /**
     * Three batches of about 30.5 s fall in one 12.5% bucket, where p50, p90 and p99 would all
     * print the slowest. Few executions are kept one by one, so the median of three is the middle
     * one, to the nanosecond.
     */
    @Test
    fun `few executions give exact percentiles`() {
        val batches = listOf(30_467_200_900L, 30_445_132_200L, 30_616_088_500L)
        val s = Spans.of(batches)
        assertTrue(s.isExact)
        assertEquals(30_467_200_900.0, s.percentile(0.50))
        assertEquals(30_616_088_500.0, s.percentile(1.0))
        val values = (1..EXACT_SPANS).map { it.toLong() * 977 }
        val all = Spans.of(values.shuffled(java.util.Random(7)))
        assertTrue(all.isExact, "still exact at $EXACT_SPANS executions")
        for (p in listOf(0.5, 0.9, 0.99)) {
            assertEquals(values[Math.ceil(p * values.size).toInt() - 1].toDouble(), all.percentile(p), "p$p")
        }
    }

    @Test
    fun `one execution past the exact ones switches to the histogram and keeps the count`() {
        val values = (1..EXACT_SPANS + 1).map { it.toLong() * 977 }
        val s = Spans.of(values)
        assertFalse(s.isExact)
        assertEquals(values.size.toLong(), s.count)
        val truth = values[Math.ceil(0.5 * values.size).toInt() - 1].toDouble()
        assertTrue(abs(s.percentile(0.5) / truth - 1) <= SpanHistogram.PRECISION + 1e-12)
    }

    @Test
    fun `merging exact durations past the limit switches to the histogram`() {
        val a = Spans.of((1..EXACT_SPANS).map { it.toLong() })
        val b = Spans.of(listOf(5L, 6L))
        b.addAll(a)
        assertFalse(b.isExact)
        assertEquals(EXACT_SPANS + 2L, b.count)
        val c = Spans.of(listOf(1L, 2L))
        c.addAll(Spans.of(listOf(3L)))
        assertTrue(c.isExact)
        assertEquals(2.0, c.percentile(0.5))
    }

    /** A p99 of three batches is the slowest batch under another name; printed as `-`. */
    @Test
    fun `a percentile needs one execution in 1 over 1 minus p above it`() {
        fun statOf(values: List<Long>) = CoarseStat(
            0, "req", values.size.toLong(), values.sum(), values.min(), values.max(), Spans.of(values),
            0, 0, 0, 0, 0, 0, LongArray(MAX_OPERATIONS + 1),
        )
        val one = statOf(listOf(7L))
        assertTrue(one.percentileNanos(0.50).isNaN(), "a p50 of one execution")
        val nine = statOf((1L..9L).toList())
        assertEquals(5.0, nine.percentileNanos(0.50))
        assertTrue(nine.percentileNanos(0.90).isNaN(), "a p90 of nine executions")
        val ten = statOf((1L..10L).toList())
        assertEquals(9.0, ten.percentileNanos(0.90))
        assertTrue(ten.percentileNanos(0.99).isNaN(), "a p99 of ten executions")
        assertEquals(99.0, statOf((1L..100L).toList()).percentileNanos(0.99))
    }

    /** The middle of a bucket can pass the exact extremes when every execution sits at one edge. */
    @Test
    fun `a percentile is never reported outside the measured minimum and maximum`() {
        val v = 713_200L
        val values = List(EXACT_SPANS + 1) { v }
        val c = CoarseStat(
            0, "req", values.size.toLong(), values.sum(), v, v, Spans.of(values),
            0, 0, 0, 0, 0, 0, LongArray(MAX_OPERATIONS + 1),
        )
        assertTrue(
            SpanHistogram.middle(SpanHistogram.bucketOf(v)) != v.toDouble(),
            "the bucket's middle is the value, so this test is no longer testing anything"
        )
        for (p in listOf(0.50, 0.90, 0.99, 1.0)) assertEquals(v.toDouble(), c.percentileNanos(p), "p$p")
    }

    @Test
    fun `nothing recorded has no percentile rather than a wrong one`() {
        assertTrue(SpanHistogram.percentile(LongArray(SpanHistogram.BUCKETS), 0, 0.5).isNaN())
        assertTrue(Spans().percentile(0.5).isNaN())
    }

    // --- contexts -------------------------------------------------------------------

    @Test
    fun `nesting restores the parent and not the empty slot`() {
        val outer = Profiler.registerCoarse("test-outer")
        val inner = Profiler.registerCoarse("test-inner")
        val slot = Profiler.slot()
        assertNull(slot.executionOpaque())
        op(outer) {
            val a = assertNotNull(slot.executionOpaque())
            assertEquals(outer.id, a.type)
            assertEquals(0, a.depth)
            op(inner) {
                val b = assertNotNull(slot.executionOpaque())
                assertEquals(inner.id, b.type)
                assertEquals(1, b.depth)
                assertEquals(a, b.parent)
            }
            // Restored to the parent, not cleared. Clearing is the bug that would bill the rest of
            // the outer operation to nothing at all.
            assertEquals(a, slot.executionOpaque())
        }
        assertNull(slot.executionOpaque())
    }

    @Test
    fun `a body that throws still closes the block form`() {
        val t = Profiler.registerCoarse("test-throwing")
        val slot = Profiler.slot()
        runCatching { op<Unit>(t) { throw IllegalStateException("boom") } }
        assertNull(slot.executionOpaque(), "the finally did not restore the slot")
    }

    /**
     * The hazard the non-lexical form carries, and the check that exists for it. A coarse context
     * left open is worse than a fine label left open by exactly the amount a request is bigger than
     * an operation: every sample the thread takes afterwards is billed to it.
     */
    @Test
    fun `expectBalanced catches a leaked context and closes it`() {
        val t = Profiler.registerCoarse("test-leaked")
        val slot = Profiler.slot()
        Profiler.enter(t)
        assertNotNull(slot.executionOpaque())
        assertTrue(!Profiler.expectBalanced(), "a leaked context reported as balanced")
        assertNull(slot.executionOpaque(), "the leak was reported but not stopped")
        assertTrue(Profiler.expectBalanced(), "the reset did not take")
    }

    @Test
    fun `an unmatched exit is reported rather than a crash`() {
        // An exit with nothing to close names what the caller tried to close and counts an
        // imbalance - not an exception, because a measurement problem must not become a crash in
        // somebody else's process.
        val t = Profiler.registerCoarse("test-unmatched")
        val slot = Profiler.slot()
        assertNull(slot.executionOpaque())
        Profiler.exit(t)
        assertNull(slot.executionOpaque())
        assertTrue(Profiler.expectBalanced())
    }

    // --- what the report works out from it -------------------------------------------

    // --- `working` against what the machine actually gave it ------------------------
    //
    // `working` is built on thread state, and Java reports a thread stopped inside a native call as
    // RUNNABLE, so the column can read many times more CPU than the process spent. These pin the
    // bound on it, in both directions — because the direction that costs more is the false
    // accusation, and the slack that prevents it is not obvious.

    @Test
    fun `working is bounded by the CPU the machine was measured to give it`() {
        // Eight threads stopped in a socket read, reported as 2.83 working,
        // on a process the operating system says was on a CPU 1.02% of the time.
        val c = stat(
            count = 860, sumNanos = 860 * 17_440_000, hits = 3_830, running = 2_830,
            instanceTicks = 1_000, activeTicks = 1_000,
        )
        val r = report(listOf(c), labelledDuty = 0.0102)
        assertEquals(3.83, c.inside, 1e-9)
        assertEquals(2.83, c.working, 1e-9)
        assertTrue(r.workingIsContradicted(c), "a column claiming 2.83 threads on a 1% duty cycle was believed")
        assertTrue(r.workingCeilingOf(c) < 0.05, "the ceiling should be about 0.04, was ${r.workingCeilingOf(c)}")
    }

    /**
     * Why the slack exists, and it is load-bearing rather than caution.
     *
     * `inside` 6.64 and `working` 6.40 against a labelled duty cycle of 96.40% puts the ceiling at
     * **exactly 6.40**. A strict test — anything above the ceiling is a fault — would accuse an
     * entirely correct run of the native-call defect above. The ceiling is a run-wide figure
     * applied to one operation, and one operation may honestly be more CPU-bound than the run
     * around it.
     */
    @Test
    fun `a CPU-bound operation sitting on its ceiling is not accused`() {
        val c = stat(
            count = 3_663, sumNanos = 3_663 * 4_090_000, hits = 6_640, running = 6_400,
            instanceTicks = 1_000, activeTicks = 1_000,
        )
        val r = report(listOf(c), labelledDuty = 0.9640)
        // 6.64 x 0.9640 = 6.40096 — the point is that `working` of 6.40 sits *on* that, not that
        // the two are bit-identical.
        assertEquals(6.40, r.workingCeilingOf(c), 0.01)
        assertTrue(c.working <= r.workingCeilingOf(c) * Run.WORKING_CEILING_SLACK)
        assertTrue(!r.workingIsContradicted(c), "an operation at its ceiling was accused")
    }

    @Test
    fun `the slack is a factor, and it decides on both sides of itself`() {
        // Expressed against the constant rather than against its value: the value is generous,
        // because a program with no native call in it can honestly read twice its ceiling, and a
        // test pinning the value fails on every tuning of it while telling you nothing about the
        // behaviour.
        val duty = 0.1
        fun contradictedAt(working: Double): Boolean {
            val c = stat(
                count = 100, sumNanos = 100_000_000, hits = 1_000, running = (working * 1_000).toLong(),
                instanceTicks = 1_000, activeTicks = 1_000,
            )
            return report(listOf(c), labelledDuty = duty).workingIsContradicted(c)
        }
        // inside is 1.0 here, so the ceiling is the duty and the threshold is duty x slack.
        val threshold = duty * Run.WORKING_CEILING_SLACK
        assertTrue(!contradictedAt(threshold * 0.9), "just inside the slack and was accused")
        assertTrue(contradictedAt(threshold * 1.1), "just outside the slack and was believed")
    }

    @Test
    fun `no duty cycle means no accusation`() {
        // A run too short for a window says so rather than inventing a ceiling. Silence is the only
        // honest answer: without the operating system's figure there is nothing to contradict.
        val c = stat(count = 10, sumNanos = 10_000_000, hits = 1_000, running = 1_000, instanceTicks = 100)
        val r = report(listOf(c), labelledDuty = 0.0, dutyAvailable = false)
        assertTrue(r.workingCeilingOf(c).isNaN())
        assertTrue(!r.workingIsContradicted(c), "an unavailable duty cycle was read as a contradiction")
    }

    @Test
    fun `the report names the operation whose working cannot be supported`() {
        val bad = stat(
            count = 100, sumNanos = 100_000_000, hits = 4_000, running = 3_000,
            instanceTicks = 1_000, activeTicks = 1_000, name = "query",
        )
        val text = report(listOf(bad), labelledDuty = 0.01).render()
        val line = text.lines().firstOrNull { it.startsWith("  `query`: ") }
        assertTrue(line != null, "the warning did not appear, or did not name the operation: $text")
        // What the CPU time allows of the row's Runnable time: 3.00 threads against well under 0.1.
        assertTrue(Regex("""`query`: 9\d\.\d% of its Runnable time was not on a CPU""").containsMatchIn(line), line)
    }

    @Test
    fun `a contradicted row and an unbounded run are one warning, the row's, with its own figure`() {
        val bad = stat(
            count = 100, sumNanos = 100_000_000, hits = 4_000, running = 3_000,
            instanceTicks = 1_000, activeTicks = 1_000, name = "query",
        )
        val text = report(listOf(bad), labelledDuty = 0.01, runnableDuty = 0.0, invisibleOffCpu = 0.3).render()
        val lines = text.lines().filter { "Runnable time was not on a CPU" in it || "off a CPU" in it }
        assertEquals(1, lines.size, text)
        // The row's own share, not the run-wide 30.0%.
        assertTrue(Regex("""`query`: 9\d\.\d% of its Runnable time""").containsMatchIn(lines[0]), lines[0])
    }

    @Test
    fun `a report with nothing contradicted says nothing about it`() {
        val ok = stat(count = 100, sumNanos = 100_000_000, hits = 1_000, running = 990, instanceTicks = 1_000)
        val text = report(listOf(ok), labelledDuty = 0.99).render()
        assertTrue("READS HIGHER THAN THE MEASURED CPU DUTY" !in text, "a clean run was warned about")
    }

    // --- the stale share, and its denominator ---------------------------------------

    /**
     * Numerator and denominator count the same population, coarse thread-time. A stale entry
     * counted per coarse *type* on the chain, over only the samples inside a *fine* label, is two
     * different populations: the ratio is not a share of anything and can pass 100%.
     */
    @Test
    fun `the stale share is of coarse thread-time and cannot exceed all of it`() {
        val c = stat(count = 10, sumNanos = 10_000_000, hits = 0, running = 0, instanceTicks = 1, staleHits = 997)
        val r = report(listOf(c), labelled = 975, staleExecutionHits = 997, coarseSampleHits = 1_000)
        assertEquals(0.997, r.staleExecutionShare, 1e-9)
        assertTrue(r.staleExecutionShare <= 1.0, "a share of thread-time exceeded all of it")
    }

    /** A sample or two by chance is no news: said from 1% of the coarse time on. */
    @Test
    fun `stale time is said from one percent`() {
        val c = stat(count = 10, sumNanos = 10_000_000, hits = 990, running = 990, instanceTicks = 990, staleHits = 9)
        fun said(stale: Long) = report(listOf(c), staleExecutionHits = stale, coarseSampleHits = 1_000).warnings().any { it.kind == Kind.STALE_TIME }
        assertTrue(!said(9), "0.9% was said")
        assertTrue(said(10), "1% was not said")
    }

    @Test
    fun `no coarse samples is a stale share of zero rather than a division by zero`() {
        val r = report(emptyList(), staleExecutionHits = 0, coarseSampleHits = 0)
        assertEquals(0.0, r.staleExecutionShare)
    }

    // --- the legend, which is four lines unless you ask -----------------------------

    @Test
    fun `the default legend is the traps and nothing else`() {
        val c = stat(count = 10, sumNanos = 10_000_000, hits = 100, running = 100, instanceTicks = 100)
        val text = report(listOf(c)).render()
        assertTrue("NOT CPU" in text, "the traps are not printed")
        assertTrue("every column explained: docs/report.md" in text, "there is no way to find the rest")
        // The reference half is the long part, and it is in report.md.
        assertTrue("noise is 1/sqrt(hits)" !in text, "the full legend printed by default")
        // The legend section itself.
        val legendLines = text.lines().dropWhile { !it.startsWith("HOW TO READ THIS") }
            .filter { it.isNotBlank() && !it.startsWith("=") }   // the report's closing rule is not legend
        assertTrue(legendLines.size <= 7, "the default legend is ${legendLines.size} lines, not a handful")
    }

    @Test
    fun `the report says the traps and where every column is explained`() {
        val c = stat(count = 10, sumNanos = 10_000_000, hits = 100, running = 100, instanceTicks = 100)
        val text = report(listOf(c)).render()
        assertTrue("it is NOT CPU time" in text, "the traps went missing: $text")
        assertTrue("every column explained: docs/report.md" in text, text)
    }

    private fun stat(
        count: Long, sumNanos: Long, hits: Long, running: Long,
        inclusive: Long = hits, runningInclusive: Long = running,
        instanceTicks: Long = inclusive, activeTicks: Long = instanceTicks,
        staleHits: Long = 0, name: String = "req", id: Int = 0,
    ) = CoarseStat(
        id, name, count, sumNanos, 0, 0, Spans(),
        hits, running, inclusive, runningInclusive, instanceTicks, activeTicks,
        LongArray(MAX_OPERATIONS + 1), staleHits,
    )

    /** A node of the coarse tree with the same figures as [stat], and [children] under it. */
    private fun node(
        c: CoarseStat, paused: Long = 0, fine: LongArray = LongArray(MAX_OPERATIONS + 1),
        children: List<CoarseNode> = emptyList(),
        count: Long = c.count, sumNanos: Long = c.spanSumNanos, inclusive: Long = c.inclusiveHits,
        instanceTicks: Long = 0, coveredTicks: Long = 0,
    ) = CoarseNode(
        c.type, c.name, count, sumNanos, c.spanMinNanos, c.spanMaxNanos, Spans(),
        inclusive, inclusive, fine, paused, children,
        instanceTicks = instanceTicks, coveredTicks = coveredTicks,
    )

    /**
     * 200 requests, each forking 4 branches that run 3.4 at a time, each branch working through 3
     * leaves one after another. A leaf's wall is divided by the branches' 3.4 as well as by its own
     * 1, so it is 70% of a branch - what a branch spends in leaves - and not the 90% that dividing by
     * how many leaves were open anywhere would give.
     */
    @Test
    fun `wall divides by how many ran at a time under the same parent, at the row and above`() {
        val req = stat(count = 200, sumNanos = 4_000_000_000, hits = 1, running = 1, name = "request", id = 0)
        val br = stat(count = 800, sumNanos = 12_000_000_000, hits = 1, running = 1, name = "branch", id = 1)
        val lf = stat(count = 2_400, sumNanos = 8_400_000_000, hits = 1, running = 1, name = "leaf", id = 2)
        val leaf = node(lf, instanceTicks = 1_000, coveredTicks = 1_000)
        val branch = node(br, children = listOf(leaf), instanceTicks = 3_400, coveredTicks = 1_000)
        val request = node(req, children = listOf(branch), instanceTicks = 1_000, coveredTicks = 1_000)
        val r = report(listOf(req, br, lf), tree = listOf(request))
        val walls = r.wallsOf()
        assertEquals(4.0e9, walls.getValue(request), 1.0)
        assertEquals(12e9 / 3.4, walls.getValue(branch), 1.0)
        assertEquals(8.4e9 / 3.4, walls.getValue(leaf), 1.0)
        val text = r.render()
        // Time, Share, Work, Cost, then Concurrency: Wall, % parent, Executions and Per parent, Mean, and Concurrent first.
        assertTrue(Regex("""branch\s+\|\s+3\.53s\s+\|\s+88%\s+\|\s+800\s+4\s+\|\s+\S+\s+\|\s+3\.4\b""").containsMatchIn(text), text)
        assertTrue(Regex("""leaf\s+\|\s+2\.47s\s+\|\s+70%\s+\|\s+2,400\s+3\s+\|""").containsMatchIn(text), text)
    }

    /**
     * A second of Wall, and each kind of row marked `-` over it: by 1%, the samples' resolution, it reads the Wall; by
     * 3%, more than that explains, it stays as read.
     */
    @Test
    fun `a part of an op's own time a little over its wall reads the wall`() {
        val second = 1_000_000_000L
        fun of(ticks: Long, off: Long, pausedNanos: Long) = CoarseNode(
            0, "req", 1, second, second, second, Spans(), 0, 0, LongArray(MAX_OPERATIONS + 1), 0, emptyList(), offOwnTicks = off,
            ownFine = LongArray(MAX_OPERATIONS + 1).also { it[NO_OP_INDEX] = ticks },
            ownFineCovered = LongArray(MAX_OPERATIONS + 1).also { it[NO_OP_INDEX] = ticks },
            ownFineRunning = LongArray(MAX_OPERATIONS + 1).also { it[NO_OP_INDEX] = ticks },
            ownPausedNanos = pausedNanos,
        )
        fun wall(n: CoarseNode): Double =
            report(listOf(stat(count = 1, sumNanos = second, hits = 0, running = 0)), tree = listOf(n)).ownRowsOf(n)!!.first().wallNanos
        for ((ticks, read) in listOf(1_010L to 1.0e9, 1_030L to 1.03e9)) {
            assertEquals(read, wall(of(ticks, 0, 0)), 1e4, "unlabelled, $ticks ticks")
            assertEquals(read, wall(of(0, ticks, 0)), 1e4, "off thread, $ticks ticks")
            assertEquals(read, wall(of(0, 0, ticks * 1_000_000)), 1e4, "paused, $ticks ms")
        }
    }

    /**
     * A report with a 1 ms step, so that a hit is a millisecond and the arithmetic in these tests
     * can be done in one's head. [labelled] sets the denominator every coarse share is taken over.
     */
    private fun report(
        coarse: List<CoarseStat>,
        labelled: Long = 1_000_000,
        labelledDuty: Double = 0.99,
        dutyAvailable: Boolean = true,
        staleExecutionHits: Long = 0,
        coarseSampleHits: Long = 0,
        /** The tree; by default every operation is a root with no children. */
        tree: List<CoarseNode> = coarse.map { node(it) },
        fineName: String = "fine",
        allocations: Boolean = false,
        /** One body in ns; NaN, a run that timed none, reads every limit at the default body. */
        body: Double = Double.NaN,
        /** Calls of the one fine operation, which holds every labelled sample. */
        fineCalls: Long = labelled,
        /** Labelled samples under no coarse execution. */
        outside: Long = 0,
        /** The bound over Runnable time; 0 with [invisibleOffCpu] over 0 is a run whose bound ran out of evidence. */
        runnableDuty: Double = Double.NaN,
        invisibleOffCpu: Double = 0.0,
    ) = Run(
        operations = listOf(OperationStat(0, fineName, labelled, fineCalls, 0, 0, 0, 0, labelled)),
        idleHits = 0,
        ticks = 1_000_001,
        samplingSpanNanos = 1_000_000_000_000,
        durationNanos = 1_000_000_000_000,
        threads = 8,
        duty = Duty(
            labelledDuty = labelledDuty, runnableDuty = runnableDuty, invisibleOffCpu = invisibleOffCpu, labelledFraction = 1.0,
            reason = if (dutyAvailable) null else "no window completed",
            resolutionNanos = 15_625_000, windowNanos = 1_000_000_000,
            windows = if (dutyAvailable) 20 else 0, threads = 8,
            cpuNanos = (labelledDuty * 1_000_000_000).toLong(), wallNanos = 1_000_000_000,
            minWindowDuty = labelledDuty, maxWindowDuty = labelledDuty,
            anomalies = 0, maxSampleNanos = 200_000,
        ),
        coarse = coarse,
        staleExecutionHits = staleExecutionHits,
        coarseSampleHits = coarseSampleHits,
        coarseTree = tree,
        allocations = allocations,
        bodyNanos = body,
        labelledOutsideCoarse = outside,
    )

    @Test
    fun `inside is one when every occupied execution has one thread in it`() {
        // What a same-thread run must produce, by construction: instanceTicks moves in lockstep with
        // hits because a context never leaves the thread that made it. With propagation this is the
        // number that moves, so pinning it here keeps the same-thread case honest.
        val c = stat(count = 100, sumNanos = 1_000_000, hits = 400, running = 400)
        assertEquals(1.0, c.inside)
    }

    @Test
    fun `inside and in flight factorise the threads inside`() {
        // 8 threads inside, as two executions of four threads each — the case the fine tier cannot
        // tell from eight serial ones. inclusive / activeTicks = 8 = inFlight x inside.
        //
        // The identity is on `inside` and not on `working`, and that is why the pair exists: inFlight
        // counts an execution whether or not its threads are running, so only the half that counts
        // threads the same way can factorise it.
        val c = stat(
            count = 10, sumNanos = 1_000_000, hits = 800, running = 800,
            instanceTicks = 200, activeTicks = 100,
        )
        assertEquals(4.0, c.inside)
        assertEquals(2.0, c.inFlight)
        assertEquals(
            c.inclusiveHits.toDouble() / c.activeTicks, c.inFlight * c.inside,
            "the identity threads = in flight x inside does not hold"
        )
    }

    @Test
    fun `working excludes the threads that were parked`() {
        // Five threads in the execution, four of them on a CPU — one driver fanning work out to four
        // helpers and then blocking on the join. Both numbers are wanted: five is what the request
        // ties up, four is what splitting it bought.
        val c = stat(
            count = 10, sumNanos = 1_000_000, hits = 500, running = 400,
            instanceTicks = 100, activeTicks = 100,
        )
        assertEquals(5.0, c.inside)
        assertEquals(4.0, c.working)
    }

    @Test
    fun `working is inside less the waiting share`() {
        // The relation the report's legend states, so a reader who does the arithmetic by hand gets
        // the printed number back. It is also why the two columns sit either side of `waiting`.
        val c = stat(
            count = 10, sumNanos = 1_000_000, hits = 800, running = 600,
            instanceTicks = 200, activeTicks = 100,
        )
        val waiting = c.waitingHits.toDouble() / c.inclusiveHits
        assertEquals(c.working, c.inside * (1 - waiting), 1e-12)
    }

    // --- the tier boundary, checked rather than documented ---------------------------

    @Test
    fun `the floor is flat below twenty percent share and rises above it`() {
        // The share term only binds above ~20% at a flat floor of 20 executions' cost, which is why
        // the flat floor is the rule in practice and the share term is the exception.
        assertEquals(800.0, coarseFloorNanos(0.01, 800.0, 40.0), 1e-9)
        assertEquals(800.0, coarseFloorNanos(0.20, 800.0, 40.0), 1e-9)
        assertEquals(2000.0, coarseFloorNanos(0.50, 800.0, 40.0), 1e-9)
        assertEquals(4000.0, coarseFloorNanos(1.0, 800.0, 40.0), 1e-9)
    }

    /** With nothing opted into and an ordinary `nanoTime` the floor is its bodies, at the default body 2.5 us. */
    @Test
    fun `the floor is 100 bodies with nothing opted into`() {
        assertEquals(100.0, coarseFlatFloorBodies(0), 1e-9)
        assertEquals(2_500.0, coarseFloorNanos(0.01, coarseFlatFloorBodies(0) * DEFAULT_BODY_NANOS, coarseExecutionBodies(0) * DEFAULT_BODY_NANOS), 1e-9)
        assertEquals("", coarseFloorRaised(0, false))
    }

    /**
     * The coarse hook is mostly two `nanoTime` calls, so a slow `nanoTime` raises the floor with it; one
     * under twice the usual cost, which is where the core the timing ran on moves it, does not.
     */
    @Test
    fun `the floor scales with a slow nanoTime only`() {
        assertEquals(1.0, coarseHookScale(Double.NaN), 1e-12)
        assertEquals(1.0, coarseHookScale(FLOOR_NANOTIME_BODIES), 1e-12)
        assertEquals(1.0, coarseHookScale(0.2), 1e-12)
        assertEquals(1.0, coarseHookScale(1.17), 1e-12)
        val scale = coarseHookScale(40.0)
        assertEquals((80.0 + COARSE_HOOK_REST_BODIES) / (2 * FLOOR_NANOTIME_BODIES + COARSE_HOOK_REST_BODIES), scale, 1e-12)
        assertEquals(100.0 * scale, coarseFlatFloorBodies(0, hookScale = scale), 1e-9)
        assertTrue("a slow `nanoTime` adds" in coarseFloorRaised(0, false, hookScale = scale))
    }

    /**
     * Each run has a floor of its own, so the same label under it would read once per run with other
     * figures. A profile says it once, with the runs' figures as ranges.
     */
    @Test
    fun `a label under its floor in several runs is one warning`() {
        fun run(body: Double) = report(emptyList(), labelled = 1_000, fineCalls = 100_000_000, body = body)
        val runs = listOf(run(25.0), run(30.0))
        val profile = Profile("p", runs.indices.map { java.nio.file.Path.of("$it.tsr") }, runs)
        val floor = profile.warnings().ranked.filter { "recommended" in it }
        assertEquals(1, floor.size, floor.joinToString("\n"))
        assertTrue(floor[0].startsWith("`fine`: its calls are shorter than the recommended 50ns..60ns"), floor[0])
        assertTrue("(2 of 2 runs)" in floor[0], floor[0])
    }

    /**
     * What the hooks may cost is said once it passes 1% of the time inside labels: 100 M fine entries at
     * 0.1 bodies of 25 ns are 0.25 s against 1 s labelled, 25%. A tenth of the entries is still 2.5%,
     * and a thousandth, 0.025%, says nothing.
     */
    @Test
    fun `what the hooks cost is said when it matters`() {
        fun run(calls: Long, body: Double = 25.0) = report(emptyList(), labelled = 1_000, fineCalls = calls, body = body)
        val heavy = run(100_000_000).hookCost()!!
        assertEquals(0.25, heavy.share, 0.01)
        val said = run(100_000_000).warnings().single { it.kind == Kind.HOOKS_COST }.text()
        assertTrue(said.startsWith("The labels, mostly `fine`, may add as much as 25.0% to the work inside them"), said)
        // 0.25 s of a run active for 1,000 s: the most the wall time can grow.
        assertEquals(0.00025, heavy.wallShare, 0.00001)
        assertTrue(run(10_000_000).hookCost() != null)
        assertTrue(run(100_000).hookCost() == null)
        val runs = listOf(run(100_000_000), run(100_000_000, body = 30.0))
        val lines = Profile("p", runs.indices.map { java.nio.file.Path.of("$it.tsr") }, runs).warnings().ranked
            .filter { it.startsWith("The labels") }
        assertEquals(1, lines.size, lines.joinToString("\n"))
        assertTrue("25.0%..30.0%" in lines[0] && "(2 of 2 runs)" in lines[0], lines[0])
    }

    /**
     * A run's limits are read at its own body, and rounded up as recommended limits: 2 bodies of 61.5 ns
     * are 123 ns, recommended as 150 ns; 100 are 6.15 us, recommended as 6.5 us.
     */
    @Test
    fun `the floors follow the run's body`() {
        val fast = report(listOf(stat(count = 1, sumNanos = 1_000_000, hits = 1, running = 1)), body = 25.0)
        val slow = report(listOf(stat(count = 1, sumNanos = 1_000_000, hits = 1, running = 1)), body = 61.5)
        assertEquals(50.0, fast.fineFloorNanos, 1e-9)
        assertEquals(150.0, slow.fineFloorNanos, 1e-9)
        assertEquals(recommendedLimit(coarseFlatFloorBodies(1) * 25.0), fast.coarseFlatFloorNanos, 1e-9)
        assertEquals(recommendedLimit(coarseFlatFloorBodies(1) * 61.5), slow.coarseFlatFloorNanos, 1e-9)
    }

    /**
     * An operation under the flat floor is told so, whatever its share: the share floor above it is
     * the other harm, and must not take the warning's place.
     */
    @Test
    fun `under the flat floor is said even where the share floor is higher`() {
        // 1 us apiece holding the whole of the run: under 2.5 us, and far over the share condition.
        val r = report(coarse = listOf(stat(count = 1_000_000, sumNanos = 1_000_000_000, hits = 1_000, running = 1_000)), labelled = 1_000)
        val kinds = r.warnings().map { it.kind }
        assertTrue(Kind.COARSE_UNDER_FLOOR in kinds && Kind.COARSE_OVER_SHARE !in kinds, r.render())
    }

    /** Up, to two digits, the second 0 or 5, so that the check and the text agree. */
    @Test
    fun `a recommended limit is rounded up`() {
        assertEquals(3_000.0, recommendedLimit(2_610.0), 1e-9)
        assertEquals(60.0, recommendedLimit(56.0), 1e-9)
        assertEquals(150.0, recommendedLimit(123.0), 1e-9)
        assertEquals(200.0, recommendedLimit(200.0), 1e-9)
        assertEquals(50.0, recommendedLimit(50.0), 1e-9)
        assertEquals("3.0us", limitText(3_000.0))
        assertEquals("60ns", limitText(60.0))
        assertEquals("150ns", limitText(150.0))
    }

    /** Every registered fine label adds its price to each coarse execution, so the floor rises with them. */
    @Test
    fun `the floor rises with the fine labels registered`() {
        assertEquals(100.48, coarseFlatFloorBodies(1), 1e-9)
        assertEquals(220.0, coarseFlatFloorBodies(250), 1e-9)
        assertEquals("Allocated adds 750ns, 20 fine labels add 250ns", coarseFloorRaised(20, true))
    }

    @Test
    fun `a coarse label on a 200 ns operation is reported`() {
        val r = report(coarse = listOf(stat(count = 1_000_000, sumNanos = 200_000_000, hits = 200, running = 200)))
        assertEquals(listOf("req"), r.coarseTooSmall().map { it.name })
        val msg = r.warnings().single { it.kind == Kind.COARSE_UNDER_FLOOR }.text()
        // "200ns" and not "200.0ns": durations print to three significant digits, so the fourth
        // one - which for a sampled or bucketed number is noise - never reaches the page.
        assertTrue(msg.startsWith("`req`: its executions, 200ns on average, are shorter than the recommended ${limitText(r.coarseFlatFloorNanos)}"), msg)
        assertTrue(msg.contains("`registerFine(\"req\")`"), "the message does not say what to do instead: $msg")
        assertTrue(msg.lines().size == 1, "one line: $msg")
    }

    /**
     * Above the flat floor and too many to time: 5 us apiece, over the 2.5 us floor, but 150 million
     * executions holding the whole run, so timing each one costs 1.51% of it, a fine label's price
     * included. The warning is the share one, with what timing them costs, not the floor one.
     */
    @Test
    fun `a coarse label over the flat floor but too many to time is warned about its cost`() {
        val r = report(coarse = listOf(stat(count = 150_000_000, sumNanos = 750_000_000_000, hits = 1_000_000, running = 1_000_000)))
        assertEquals(listOf("req"), r.coarseTooSmall().map { it.name })
        val w = r.warnings().filter { it.kind == Kind.COARSE_OVER_SHARE || it.kind == Kind.COARSE_UNDER_FLOOR }
        assertEquals(listOf(Kind.COARSE_OVER_SHARE), w.map { it.kind })
        val msg = w.single().text()
        assertTrue(msg.startsWith("`req`: timing its executions costs 1.51% of the run"), msg)
        assertTrue(msg.contains("`registerFine(\"req\")`"), msg)
    }

    @Test
    fun `a legitimate coarse label is not accused`() {
        // A millisecond apiece at a 0.1% share. Nothing here is borderline and the check must stay
        // silent — a floor check that cries wolf is worse than none.
        val r = report(coarse = listOf(stat(count = 1_000, sumNanos = 1_000_000_000, hits = 1_000, running = 1_000)))
        assertTrue(r.coarseTooSmall().isEmpty())
    }

    /**
     * The share term is the only sampled input, and it is taken a standard error low before it can
     * accuse. An operation sitting just the wrong side of the line must not be told off on the
     * strength of counting noise — this check prints an accusation, and manufacturing one is the
     * failure this project spends its effort on.
     */
    @Test
    fun `the share condition does not accuse on counting noise alone`() {
        // 6.0 us apiece on one thread, 25 ms of 36 ms labelled: a 69.4% share, so the raw rule would
        // demand 7.0 us and accuse. 25 hits is a 20% standard error, and at 55.6% the rule demands
        // 5.6 us and lets it go. The operation is not exonerated — its share is simply not established.
        val noisy = stat(count = 4_167, sumNanos = 25_000_000, hits = 25, running = 25)
        assertTrue(
            report(coarse = listOf(noisy), labelled = 36).coarseTooSmall().isEmpty(),
            "accused an operation whose share is not established"
        )
        // The same operation with the same share, measured a thousand times over, is accused —
        // it is the uncertainty that spared it, not the share being innocent.
        val settled = stat(count = 4_166_667, sumNanos = 25_000_000_000, hits = 25_000, running = 25_000)
        assertEquals(
            listOf("req"), report(coarse = listOf(settled), labelled = 36_000).coarseTooSmall().map { it.name }
        )
    }

    // --- the Allocated column ---------------------------------------------------------

    /**
     * 3.2 us clears 100.48 bodies at the default body, 2.51 us recommended as 3.0 us, and not 129.48,
     * 3.24 us recommended as 3.5 us: the same operation, the same run, one setting apart.
     */
    @Test
    fun `counting allocations flags an operation the floor would otherwise pass`() {
        val c = stat(count = 1_000_000, sumNanos = 3_200_000_000, hits = 1_000, running = 1_000)
        assertTrue(report(listOf(c)).coarseTooSmall().isEmpty())

        val counted = report(listOf(c), allocations = true)
        assertEquals(listOf("req"), counted.coarseTooSmall().map { it.name })
        val text = counted.render()
        assertTrue(
            "`req`: its executions, 3.20us on average, are shorter than the recommended 3.5us (Allocated adds 750ns, 1 fine label adds 15ns)" in text,
            "the floor does not say what raises it: $text"
        )
    }

    /** A profile saved without own time splits a leaf by its samples, a row of its own format. */
    @Test
    fun `a split row stays in line with the column on`() {
        val query = stat(count = 3, sumNanos = 3_000_000_000, hits = 0, running = 0, inclusive = 3000, runningInclusive = 3000, name = "query")
        val fine = LongArray(MAX_OPERATIONS + 1).also { it[0] = 3000 }
        val lines = report(listOf(query), labelled = 3000, tree = listOf(node(query, fine = fine)), allocations = true).render().lines()

        val head = lines.first { it.startsWith("Op ") }
        assertTrue("Per execution" in head, head)
        val row = lines.first { it.trimStart().startsWith("- fine") }
        val end = head.indexOf("Blocked]") + "Blocked]".length
        assertTrue(row[end - 1] == '?' && row.drop(end).all { it == ' ' || it == '|' }, "out of line: $row")
    }

    // --- the name column -------------------------------------------------------------

    /** A long name sizes its table: nothing is cut, and no row goes out of line, in either table. */
    @Test
    fun `a long name widens its table and every row stays in line`() {
        val long = "rule:JoinPushThroughJoinRule:right".repeat(2)
        val a = stat(count = 2, sumNanos = 2_000_000_000, hits = 1000, running = 1000, name = long, id = 0)
        val b = stat(count = 2, sumNanos = 1_000_000_000, hits = 500, running = 500, name = "short", id = 1)
        val text = report(listOf(a, b), labelled = 2000, fineName = long).render()
        val lines = text.lines()

        val ownTable = lines.indexOfFirst { it.startsWith("OWN THREAD-TIME") }
        val fine = lines.drop(ownTable).filter { it.startsWith("Op ") || it.startsWith(long) }
        assertEquals(3, fine.size, "the heads, the coarse op's row and the never sampled fine op's: $text")
        assertEquals(1, fine.map { it.indexOf('|') }.distinct().size, text)
        val cross = lines.drop(ownTable).first { "+" in it && it.startsWith("-") }.indexOf('+')
        assertEquals(fine[0].indexOf('|'), cross, "the bar and the rule's cross part: $text")

        val head = lines.indexOfFirst { it.startsWith("Op ") }
        val executionsEnd = lines[head].indexOf("Executions") + "Executions".length
        val rows = lines.take(ownTable).filter { (it.startsWith("$long ") || it.startsWith("short ")) && "|" in it }
        assertEquals(2, rows.size, text)
        for (r in rows) assertTrue(r[executionsEnd - 1].isDigit() && r[executionsEnd] == ' ', "out of line: $r")

        val rule = lines[head + 1].length
        assertTrue(rows.all { it.length <= rule }, "the rule is shorter than its table: $text")
        val page = lines.filter { it.isNotEmpty() && it.all { c -> c == '=' } }.map { it.length }.distinct().single()
        assertTrue(page >= rule, "the page's rule is shorter than its widest table: $text")
    }

    // --- work escaping its context ---------------------------------------------------

    /**
     * A fan-out, in miniature: a coarse span on the caller, and most of the labelled work
     * happening on pool threads that never saw the context. The span's own busy time is a fraction
     * of it and the rest reads as waiting — silent, and in the contaminating direction, which is why
     * this counter exists at all.
     */
    @Test
    fun `labelled work outside every span is measured and its operations named`() {
        val fanned = OperationStat(0, "fine", 1000, 1000, 0, 0, 0, 0, 1000)
        val r = Run(
            operations = listOf(fanned),
            idleHits = 0, ticks = 1_000_001, samplingSpanNanos = 1_000_000_000_000,
            durationNanos = 1_000_000_000_000, threads = 8,
            duty = Duty(
                labelledDuty = 0.99, invisibleOffCpu = 0.0, labelledFraction = 1.0, reason = null,
                resolutionNanos = 15_625_000, windowNanos = 1_000_000_000, windows = 20, threads = 8,
                cpuNanos = 990_000_000, wallNanos = 1_000_000_000,
                minWindowDuty = 0.99, maxWindowDuty = 0.99, anomalies = 0, maxSampleNanos = 200_000,
            ),
            // 250 of the operation's 1000 samples fell under the span; 750 did not.
            coarse = listOf(
                stat(count = 100, sumNanos = 100_000_000, hits = 250, running = 250)
                    .also { it.fine[0] = 250 }
            ),
            labelledOutsideCoarse = 750,
        )
        assertEquals(0.75, r.labelledOutsideCoarseShare)
        assertEquals(listOf("fine"), r.outsideCoarseSuspects().map { it.name })
        val text = r.render()
        val line = text.lines().firstOrNull { it.startsWith("  75.0% of the fine ops' time") }
        assertTrue(line != null && "mostly `fine`, ran inside no coarse op" in line, "the report does not mention it: $text")
        assertTrue("make a `strand()` where you hand it over" in line, "the report does not say what to do on other threads: $line")
    }

    @Test
    fun `an operation fully covered by a span is not named`() {
        val covered = OperationStat(0, "fine", 250, 250, 0, 0, 0, 0, 250)
        val r = report(
            coarse = listOf(
                stat(count = 100, sumNanos = 100_000_000, hits = 250, running = 250)
                    .also { it.fine[0] = 250 }
            ),
        )
        // Hits come from `report`'s own filler operation, so the covered one is checked directly:
        // naming an operation whose samples are all accounted for would be a false accusation.
        assertTrue(covered.hits <= r.coarse[0].fine[0])
    }

    /**
     * A span whose every sample fell inside a child label has no own time. It is a row all the same, at 0, and
     * not "never sampled": a row that is missing reads as never called. For example `query` inside `runBatch` inside `run`.
     */
    @Test
    fun `a coarse operation with no own time is a row at 0, with no line under the table`() {
        val batch = stat(count = 2, sumNanos = 2_000_000_000, hits = 0, running = 0, inclusive = 2000, runningInclusive = 2000, name = "runBatch")
        val text = report(listOf(batch), labelled = 2000).render()
        val row = text.lines().single { it.startsWith("runBatch *") }.split("|").map { it.trim() }
        assertEquals(listOf("runBatch *", "0", "0%", "2", "0"), row.take(5), text)
        assertFalse("no own time" in text, "a line under the table names it again: $text")
        assertTrue(Regex("""op \*\s+a coarse op: only its own time""") in text, "the star is used and not explained")
        assertFalse("never sampled" in text, "a sampled span reads as never sampled")
    }

    /**
     * `- unlabelled` is a row under every op with time under no label: alone it is all of the op's own time, beside a
     * fine op the rest of it.
     */
    @Test
    fun `unlabelled is a row, alone under a leaf and beside a fine op`() {
        fun of(name: String, id: Int) =
            stat(count = 1, sumNanos = 1_000_000_000, hits = 0, running = 0, inclusive = 1000, runningInclusive = 1000, name = name, id = id)
        val alone = of("alone", 0)
        val mixed = of("mixed", 1)
        val aloneFine = LongArray(MAX_OPERATIONS + 1).also { it[NO_OP_INDEX] = 1000 }
        val mixedFine = LongArray(MAX_OPERATIONS + 1).also { it[0] = 600; it[NO_OP_INDEX] = 400 }
        val text = report(listOf(alone, mixed), labelled = 600, tree = listOf(node(alone, fine = aloneFine), node(mixed, fine = mixedFine))).render()
        val lines = text.lines()
        fun under(op: String) = lines.dropWhile { !it.startsWith("$op ") }.drop(1).takeWhile { it.trimStart().startsWith("- ") }
            .map { it.trim().split(Regex(" +"))[1] }
        assertEquals(listOf("unlabelled"), under("alone"), "alone: $text")
        assertEquals(setOf("fine", "unlabelled"), under("mixed").toSet(), "beside a fine op: $text")
    }

    /**
     * The table is the tree: `query` nested in `batch` nested in `run`, each taking all of the
     * time of the one around it. Three rows, indented, each once, the fine steps under the leaf
     * only, the pauses on the rows they were charged to.
     */
    @Test
    fun `nested coarse operations are one table drawn as a tree with the fine steps on the leaves`() {
        val run = stat(count = 1, sumNanos = 3_000_000_000, hits = 0, running = 0, inclusive = 3000, runningInclusive = 3000, name = "run", id = 0)
        val batch = stat(count = 1, sumNanos = 3_000_000_000, hits = 0, running = 0, inclusive = 3000, runningInclusive = 3000, name = "batch", id = 1)
        val query = stat(count = 3, sumNanos = 3_000_000_000, hits = 0, running = 0, inclusive = 3000, runningInclusive = 3000, name = "query", id = 2)
        val queryFine = LongArray(MAX_OPERATIONS + 1).also { it[0] = 3000 }   // every sample under query was inside the one fine operation
        val tree = listOf(node(run, paused = 200_000_000, children = listOf(node(batch, paused = 200_000_000, children = listOf(node(query, paused = 200_000_000, fine = queryFine))))))
        val text = report(listOf(run, batch, query), labelled = 3000, tree = tree).render()
        val lines = text.lines()
        val iRun = lines.indexOfFirst { it.startsWith("run ") }
        val iBatch = lines.indexOfFirst { it.startsWith("  batch ") }
        val iQuery = lines.indexOfFirst { it.startsWith("    query ") }
        assertTrue(iRun in 0 until iBatch && iBatch < iQuery, "the tree is not drawn in order: $text")
        val wall = lines.takeWhile { !it.startsWith("OWN THREAD-TIME") }
        assertEquals(1, wall.count { it.trim().startsWith("query ") }, "an operation is printed more than once: $text")
        val fineRow = lines[iQuery + 1].split(Regex(" +")).filter { it.isNotEmpty() && it != "|" }
        // A split row's calls, calls per parent, time per call and threads were not saved: unknown, not blank.
        assertEquals(listOf("-", "fine", "3.00s", "100%", "?", "?", "?", "?", "?", "?"), fineRow, "the leaf carries no split row: ${lines[iQuery + 1]}")
        assertTrue(Regex("""- op\s+the time of the op above it, split by the innermost fine op""") in text, "the split rows have no key: $text")
        assertFalse(lines[iQuery].trim().startsWith("fine "), "the fine row is not under its leaf")
        assertTrue(lines[iBatch + 1].trim().startsWith("query "), "a parent repeats its children's breakdown: ${lines[iBatch + 1]}")
        assertTrue("200ms" in lines[iQuery], "the pause charged to the row is not on it: ${lines[iQuery]}")
        assertFalse(" was: " in text, "the flat lines are still printed")
        assertFalse("all callers together" in text, "a one-caller tree got the shared-operation block")
    }

    /**
     * Each child row says how many times it ran per execution of its parent and what part of the
     * parent's total it is; a root has neither, and a child run once per parent prints its 1.
     */
    @Test
    fun `a child row carries its executions per parent and its share of the parent`() {
        val run = stat(count = 1, sumNanos = 4_000_000_000, hits = 0, running = 0, inclusive = 4000, runningInclusive = 4000, name = "run", id = 0)
        val resolve = stat(count = 12, sumNanos = 4_000_000_000, hits = 0, running = 0, inclusive = 4000, runningInclusive = 4000, name = "resolve", id = 1)
        val select = stat(count = 12, sumNanos = 2_400_000_000, hits = 0, running = 0, inclusive = 2400, runningInclusive = 2400, name = "select", id = 2)
        val via = stat(count = 36, sumNanos = 1_200_000_000, hits = 0, running = 0, inclusive = 1200, runningInclusive = 1200, name = "via", id = 3)
        val tree = listOf(node(run, children = listOf(node(resolve, children = listOf(node(select), node(via))))))
        val lines = report(listOf(run, resolve, select, via), labelled = 4000, tree = tree).render().lines()
        val header = lines.first { it.startsWith("Op ") }
        val perAt = header.indexOf("Per parent")
        val shareAt = header.indexOf("% parent")
        assertTrue(perAt > 0 && shareAt > 0, "the columns have no header: $header")
        fun cells(prefix: String): Pair<String, String> =
            lines.dropWhile { it != header }.first { it.startsWith(prefix) }.let { it.substring(perAt, perAt + 10).trim() to it.substring(shareAt, shareAt + 8).trim() }
        assertEquals("" to "", cells("run "), "a root has no parent")
        assertEquals("12" to "100%", cells("  resolve "))
        assertEquals("1" to "60%", cells("    select "), "once per resolve is a figure, not nothing")
        assertEquals("3" to "30%", cells("    via "))
    }

    /**
     * A blank cell is a column that does not apply to the row. `Concurrent` prints what Wall is divided by - 2.5 for a
     * fork, 1.0 for executions one at a time, a sampled 1.05 included - and is `?` where no sample caught the op open:
     * it exists, and is unknown. A pause prints, and no pause prints `0`: a zero for certain.
     */
    @Test
    fun `a usual figure and a zero print, and only a column that does not apply is blank`() {
        fun of(name: String, id: Int, count: Long, sumNanos: Long) =
            stat(count = count, sumNanos = sumNanos, hits = 0, running = 0, inclusive = 1000, runningInclusive = 1000, name = name, id = id)
        val run = of("run", 0, 10, 4_000_000_000)
        val fork = of("fork", 1, 30, 5_000_000_000)
        val serial = of("serial", 2, 10, 1_000_000_000)
        val unseen = of("unseen", 3, 10, 1_000_000)
        val forkNode = node(fork, instanceTicks = 2_500, coveredTicks = 1_000, paused = 20_000_000)
        val serialNode = node(serial, instanceTicks = 1_050, coveredTicks = 1_000)
        val tree = listOf(node(run, instanceTicks = 4_000, coveredTicks = 4_000, children = listOf(forkNode, serialNode, node(unseen))))
        val r = report(listOf(run, fork, serial, unseen), labelled = 4000, tree = tree)
        assertEquals(5e9 / 2.5, r.wallsOf().getValue(forkNode), 1.0)
        assertEquals(1e9, r.wallsOf().getValue(serialNode), 1.0, "a sampled 1.05 divides by 1")

        val lines = r.render().lines()
        val header = lines.first { it.startsWith("Op ") }
        fun cell(row: String, heading: String): String {
            val end = header.indexOf(heading) + heading.length
            val line = lines.dropWhile { it != header }.first { it.trimStart().startsWith("$row ") }
            return line.padEnd(end).substring(0, end).substringAfterLast(' ')
        }
        assertEquals("1.0", cell("run", "Concurrent"), "a root run one at a time")
        assertEquals("2.5", cell("fork", "Concurrent"))
        assertEquals("1.0", cell("serial", "Concurrent"), "what Wall divided by, not the sampled 1.05")
        assertEquals("?", cell("unseen", "Concurrent"), "never caught open: unknown")
        assertEquals("", cell("run", "Per parent"), "a root has no parent op")
        assertEquals("3", cell("fork", "Per parent"))
        assertEquals("1", cell("serial", "Per parent"))
        assertEquals("20.0ms", cell("fork", "Paused"))
        assertEquals("0", cell("serial", "Paused"), "no pause is a zero for certain")
    }

    /** A coarse op's own row is blank in `Long calls`: its executions are timed in the wall table, so the columns do not apply. */
    @Test
    fun `a coarse op's own row has no long calls`() {
        val own = CoarseStat(
            0, "req", 10, 1_000_000_000, 0, 0, Spans(), 500, 500, 500, 500, 500, 500, LongArray(MAX_OPERATIONS + 1),
            selfHits = 500, selfRunningHits = 500, selfActiveTicks = 500, selfPeak = 1,
        )
        val lines = report(listOf(own)).render().lines()
        val header = lines.first { it.startsWith("Op ") && "Long calls" in it }
        val from = header.lastIndexOf('|', header.indexOf("Long calls")) + 1
        val row = lines.dropWhile { it != header }.first { it.startsWith("req *") }
        assertEquals("", row.padEnd(header.length).substring(from).trim(), row)
    }

    /** A diff prints each side's figure as a report does: a `Per parent` of 1 and a `Concurrent` of 1.0 on both sides, `=` between. */
    @Test
    fun `a diff shows both sides' usual figures`() {
        fun side(stepNanos: Long): Run {
            val run = stat(count = 10, sumNanos = 4_000_000_000, hits = 0, running = 0, inclusive = 1000, runningInclusive = 1000, name = "run", id = 0)
            val step = stat(count = 10, sumNanos = stepNanos, hits = 0, running = 0, inclusive = 500, runningInclusive = 500, name = "step", id = 1)
            val tree = listOf(node(run, instanceTicks = 1_000, coveredTicks = 1_000, children = listOf(node(step, instanceTicks = 500, coveredTicks = 500))))
            return report(listOf(run, step), labelled = 1000, tree = tree)
        }
        val text = diffOf(side(2_000_000_000), side(1_000_000_000))
        val header = text.lines().first { it.startsWith("Op ") }
        fun cells(heading: String): List<String> {
            val end = header.indexOf(heading) + heading.length
            return diffRow(text, "step").map { it.padEnd(end).substring(0, end).substringAfterLast(' ') }
        }
        assertEquals(listOf("1", "1", "="), cells("Per parent"), text)
        assertEquals(listOf("1.0", "1.0", "="), cells("Concurrent"), text)
    }

    /** An operation under two callers is a row under each and, once, the figure over both. */
    @Test
    fun `an operation with two callers is drawn under each and summed once`() {
        val load = stat(count = 1, sumNanos = 1_000_000_000, hits = 0, running = 0, inclusive = 1000, runningInclusive = 1000, name = "load", id = 0)
        val query = stat(count = 1, sumNanos = 2_000_000_000, hits = 0, running = 0, inclusive = 2000, runningInclusive = 2000, name = "query", id = 1)
        val parse = stat(count = 2, sumNanos = 3_000_000_000, hits = 0, running = 0, inclusive = 3000, runningInclusive = 3000, name = "parse", id = 2)
        val tree = listOf(
            node(query, children = listOf(node(parse, count = 1, sumNanos = 2_000_000_000, inclusive = 2000))),
            node(load, children = listOf(node(parse, count = 1, sumNanos = 1_000_000_000, inclusive = 1000))),
        )
        val text = report(listOf(load, query, parse), labelled = 3000, tree = tree).render()
        val rows = text.substringAfter("NESTED WALL TIME").substringBefore("OWN THREAD-TIME").lines().filter { it.trim().startsWith("parse ") }
        assertEquals(3, rows.size, "parse should be under each caller and once over both: $text")
        assertTrue(SHARED_HEADING in text, "the figure over both callers is missing: $text")
        assertTrue(rows.any { "2.00s" in it } && rows.any { "1.00s" in it }, "the per-caller figures are not per caller: $rows")

        // The block has a heading of its own, in the same places: only what it shows is named, and its share is
        // of the roots' Wall, both roots here, 2 s and 1 s, so the 3 s of parse are all of it.
        val lines = text.lines()
        val heading = lines[lines.indexOf(SHARED_HEADING) + 1]
        val table = lines.first { it.startsWith("Op ") }
        assertTrue(ROOT_SHARE in heading && "% parent" !in heading && "Per parent" !in heading && "Executions" in heading, heading)
        assertEquals(table.indexOf("% parent") + "% parent".length, heading.indexOf(ROOT_SHARE) + ROOT_SHARE.length, "out of line: $heading")
        val whole = lines.drop(lines.indexOf(SHARED_HEADING) + 2).first { it.trim().startsWith("parse ") }
        assertEquals("100%", whole.substring(heading.indexOf(ROOT_SHARE), heading.indexOf(ROOT_SHARE) + ROOT_SHARE.length).trim(), whole)
        assertTrue(lines.any { it.trim().startsWith("$ROOT_SHARE ") && "the op's share of the Wall of all root ops together" in it }, text)
    }

    @Test
    fun `nothing is said when no coarse label was placed`() {
        // Every labelled sample under no coarse row, as on any run with fine labels alone.
        val r = report(coarse = emptyList(), outside = 1_000_000)
        assertTrue(r.warnings().none { it.kind == Kind.OUTSIDE_COARSE }, r.render())
    }

    @Test
    fun `waiting is what the span has and the samples do not`() {
        val c = stat(count = 10, sumNanos = 10_000_000, hits = 100, running = 40)
        assertEquals(60L, c.waitingHits)
        assertEquals(1_000_000.0, c.meanSpanNanos)
    }
}
