package com.ticksnick

import java.nio.file.Files
import java.nio.file.Path

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * What the report works out from what the sampler collected, and what it promises to say about it.
 *
 * The rendering tests assert **invariants, not wording**. A golden file would be the obvious thing
 * and it would be wrong here: the wording of this report is edited often and on purpose, and a
 * test that fails on every rewrite teaches people to regenerate it without reading. What must not change is that a below-floor label always produces a
 * warning, that a bound which found nothing never prints a number, and that a stopped session
 * cannot render as though it were a result.
 */
class RunTest {


    /**
     * Everything the report can print is ASCII.
     *
     * Not a style rule. A Windows console does not run in UTF-8 by default, and an em-dash arrives
     * there as `?` in a black diamond:
     *
     * ```
     * CPU duty cycle: unavailable ? no window completed
     * nothing was sampled ? 4 ticks is too few
     * ```
     *
     * It is not cosmetic: the mangled character always lands exactly where a sentence explains
     * *why*, because that is what a dash is for.
     *
     * The library cannot fix this at the other end — [Run.render] returns a `String` and somebody
     * else decides the encoding it is printed with — so the default emits nothing that needs an
     * encoding, and Unicode is printed only when the caller asks for it.
     */
    @Test
    fun `every line the report can print is ASCII`() {
        val offenders = mutableListOf<String>()
        fun check(what: String, text: String) {
            for (line in text.lines()) {
                val bad = line.filter { it.code > 127 }
                if (bad.isNotEmpty()) offenders += "$what: [$bad] in: ${line.trim().take(70)}"
            }
        }
        // The message builders, each of which is a path the render only reaches under a fault.
        // Every kind of warning, its gaps filled with words, ASCII outside them.
        for (kind in Kind.entries) check(kind.name, kind.text(List(6) { "x" }))
        check("leak", leftOpenMessage("op", "`expectBalanced()` on thread `worker-1`"))
        check("fine left", fineLeftMessage("op"))
        check("missed exit", missedExitMessage("a", "b"))
        check("overlap", overlapMessage("a", "b", "the strand made by `strand()`"))
        check("suspended", suspendedMessage("a", "b"))
        check("moved", movedMessage("a", "thread `x`", "thread `y`"))
        check("crossed", crossedMessage("a", "b") + crossedMessage("a", "a"))
        check("not open", notOpenMessage("a", "thread `x`", "b"))
        check("borrowed", borrowedMessage("a", "thread `x`", "the strand made by `strand()`"))
        check("stray", strayExitMessage("a", 3, "thread `x`", fine = false) + strayExitMessage("a", 3, "thread `x`", fine = true))
        check("in use", inUseMessage("the strand made by `strand()`", "thread `x`", "thread `y`"))
        check("runs elsewhere", runsElsewhereMessage("a", true, "the strand made by `strand()`", "thread `x`", "thread `y`") +
                runsElsewhereMessage("a", false, "the strand made by `strand()`", "thread `x`", "thread `y`"))
        check("block moved", blockMovedMessage("thread `x`", "thread `y`"))
        check("mount left", blockMountLeftMessage("the strand made by `strand()`") + mountLeftMessage("a", "x", "y"))
        // And a report carrying as many of the optional blocks at once as one can.
        check("render", loadedRun().render())
        check("render, failed", loadedRun(failure = leftOpenMessage("op", "`expectBalanced()` on thread `worker-1`")).render())
        assertTrue(
            offenders.isEmpty(),
            "non-ASCII in printed output:\n" + offenders.joinToString("\n")
        )
    }

    /** A report with the warnings, the duty block and both tables all present at once. */
    private fun loadedRun(failure: String? = null): Run {
        val fine = OperationStat(0, "work", 100, 1_000_000, 60, 3, 20, 10, 100)
        val c = CoarseStat(
            0, "request", 10, 10_000_000, 100, 2_000_000, Spans(),
            80, 40, 80, 40, 40, 40, LongArray(MAX_OPERATIONS + 1) { if (it == 0) 80 else 0 }, 5,
        )
        return Run(
            operations = listOf(fine), idleHits = 50, ticks = 1_000,
            samplingSpanNanos = 1_000_000_000, durationNanos = 1_000_000_000, threads = 4,
            duty = Duty(
                labelledDuty = 0.02, invisibleOffCpu = 0.0, labelledFraction = 1.0, reason = null,
                resolutionNanos = 15_625_000, windowNanos = 1_000_000_000, windows = 1, threads = 4,
                cpuNanos = 20_000_000, wallNanos = 1_000_000_000,
                minWindowDuty = 0.02, maxWindowDuty = 0.02, anomalies = 1, maxSampleNanos = 200_000,
            ),
            failure = failure, imbalances = if (failure == null) 0 else 2, openAtEnd = 1,
            untrackedSlots = 3, reclaimedSlots = 4, idleWaitingHits = 5, noOpActiveTicks = 40,
            coarse = listOf(c), openExecutionsAtEnd = 1, labelledOutsideCoarse = 60,
            staleExecutionHits = 20, coarseSampleHits = 100,
            pause = Pauses(true, 90_000_000, 3, 60_000_000, gcNanos = 10_000_000),
        )
    }

    private fun stat(
        name: String, hits: Long, calls: Long,
        stuck: Long = 0, instances: Long = 0, waiting: Long = 0, active: Long = hits,
    ) = OperationStat(0, name, hits, calls, stuck, instances, waiting, 0, active)

    /** A duty report with no live measurement behind it, for the arithmetic that hangs off one. */
    private fun duty(
        labelled: Double = 0.99,
        runnable: Double = Double.NaN,
        aggregate: Double = 0.99,
        invisible: Double = 0.0,
        labelledFraction: Double = 1.0,
        reason: String? = null,
    ) = Duty(
        labelledDuty = labelled,
        runnableDuty = runnable,
        invisibleOffCpu = invisible,
        labelledFraction = labelledFraction,
        reason = reason,
        resolutionNanos = 15_625_000,
        windowNanos = 1_000_000_000,
        windows = 20,
        threads = 8,
        cpuNanos = (aggregate * 1e9).toLong(),
        wallNanos = 1_000_000_000,
        minWindowDuty = aggregate,
        maxWindowDuty = aggregate,
        anomalies = 0,
        maxSampleNanos = 200_000,
    )

    private fun report(
        ops: List<OperationStat>,
        idle: Long = 0,
        idleWaiting: Long = 0,
        state: Boolean = true,
        d: Duty = duty(),
        failure: String? = null,
    ) = Run(
        operations = ops,
        idleHits = idle,
        ticks = 20_000,
        samplingSpanNanos = 20_000_000_000,
        durationNanos = 20_000_000_000,
        threads = 8,
        duty = d,
        failure = failure,
        stateSampled = state,
        idleWaitingHits = idleWaiting,
    )

    // ---------------------------------------------------------------- shares and coverage

    /**
     * Shares are over every sample, so a share is a share of active time.
     *
     * Over labelled samples only, a share would stay still when idle time changed and every row
     * would move whenever a label was added. Unlabelled time is a row of its own,
     * `(no op)`, and the rows add up to the run.
     */
    @Test
    fun `a share is of every sample, and unlabelled time is the rest`() {
        val ops = listOf(stat("a", hits = 300, calls = 1000), stat("b", hits = 100, calls = 1000))
        val quiet = report(ops, idle = 0)
        val noisy = report(ops, idle = 400)
        assertEquals(0.75, quiet.rows()[0].shareOf(), 1e-9)
        assertEquals(0.375, noisy.rows()[0].shareOf(), 1e-9, "a share must be of every sample")
        val text = noisy.render()
        assertTrue(text.lines().any { it.startsWith("(no op)") && "50.0%" in it }, text)
        assertFalse(quiet.render().contains("(no op)"), "a row for nothing")
    }

    // ---------------------------------------------------------------- the long-execution verdict

    /**
     * A baseline must not contain the effect it is used to detect.
     *
     * The rule takes the *lower* of what the duty cycle blames on the machine and what a typical
     * operation experienced, and the second term is what stops one blocking operation raising the
     * floor it is then measured against. Here: an operation with 88.61% of its occupancy in long
     * executions, against a floor of about 35% it would create itself.
     */
    @Test
    fun `one blocking operation cannot raise the floor it is judged against`() {
        val blocker = stat("blocks", hits = 10_000, calls = 10_000, stuck = 8_861, instances = 500)
        val quiet = List(6) { stat("quiet$it", hits = 10_000, calls = 1_000_000, stuck = 20, instances = 2) }
        val r = report(listOf(blocker) + quiet, d = duty(labelled = 0.6455, aggregate = 0.6455))
        // The duty cycle alone would blame the machine for 35.45 points of it.
        assertTrue(r.machineFloor < 0.35, "the floor is still the duty cycle's, which the blocker moved")
        assertTrue(
            isSuspect(blocker.hits, blocker.stuckHits, blocker.stuckInstances, r.machineFloor),
            "the operation that created the floor hid behind it"
        )
    }

    /** A single long execution on a quiet machine is not evidence, whatever ratio it clears. */
    @Test
    fun `a ratio against a small number is not evidence`() {
        assertFalse(
            isSuspect(hits = 2000, stuckHits = 1, stuckInstances = 1, machineFloor = 0.0001),
            "one long execution out of two thousand was treated as a finding"
        )
    }

    /**
     * What `Long calls`, `Long time` and `Longest` say of a fine op: with no long call, 0 for certain; with long calls
     * holding no more of its time than the machine gives every op, `?`, since its own cannot be told from the noise;
     * above that, its figures. A `Blocked` where nothing was blocked is 0 too, not blank.
     */
    @Test
    fun `long calls print 0 with none and unknown within the noise`() {
        val blocker = stat("blocks", hits = 10_000, calls = 10_000, stuck = 8_861, instances = 500)
        val quiet = List(6) { stat("quiet$it", hits = 10_000, calls = 1_000_000, stuck = 20, instances = 2) }
        val noise = stat("noise", hits = 10_000, calls = 1_000_000, stuck = 10, instances = 1)
        val none = stat("none", hits = 10_000, calls = 1_000_000)
        val r = report(listOf(blocker, noise, none) + quiet)
        assertTrue(noise.stuckShare < r.machineFloor, "the floor is ${r.machineFloor}")
        val lines = r.render().lines()
        val header = lines.first { it.startsWith("Op ") && "Long calls" in it }
        fun cell(row: String, heading: String): String {
            val end = header.indexOf(heading) + heading.length
            val line = lines.dropWhile { it != header }.first { it.startsWith("$row ") }
            return line.padEnd(end).substring(0, end).substringAfterLast(' ')
        }
        val long = listOf("Long calls", "Long time", "Longest")
        assertEquals(listOf("0", "0", "0"), long.map { cell("none", it) }, "no long call is a zero for certain")
        assertEquals(listOf("?", "?", "?"), long.map { cell("noise", it) }, "within the noise is unknown")
        assertEquals("500", cell("blocks", "Long calls"))
        assertEquals("0.00", cell("none", "Blocked]"), "nothing was blocked")
    }

    // ---------------------------------------------------------------- rendering invariants

    /**
     * A batch label, `op(x, times = n)`, runs its hook once for n calls, so it is judged per entry: the
     * fix the floor warning recommends is not itself warned about. The same calls, one per entry, are.
     */
    @Test
    fun `a batch label is judged per entry, not per call`() {
        val batched = OperationStat(0, "lookup", 559, 31_497_063, 0, 0, 0, 0, 559, entries = 31_497)
        assertEquals(emptyList(), report(listOf(batched)).tooSmall())
        val single = stat("lookup", hits = 559, calls = 31_497_063)
        assertEquals(listOf(single), report(listOf(single)).tooSmall())
    }

    /** `Per parent` never reads `0.0` for a rate that is not 0, and keeps its separators when the runs differ. */
    @Test
    fun `a small rate per parent keeps its digits`() {
        assertEquals("0.000300", perParentText(3, 10_000))
        assertEquals("2.5", perParentText(5, 2))
        assertEquals("340", perParentText(1_020, 3))
        assertEquals("30,890", perParentText(30_889.5))
    }

    /** A label below the floor always produces a warning line, and never stops the run. */
    @Test
    fun `a below-floor label always warns`() {
        val tiny = stat("tiny", hits = 559, calls = 31_497_063)
        val r = report(listOf(tiny))
        assertEquals(listOf(tiny), r.tooSmall())
        val text = r.render()
        assertTrue(text.contains("tiny"), "the below-floor label was not named")
        assertTrue(text.contains("  `tiny`: its calls are shorter than the recommended 50ns, so the label itself is a visible part of their time"), "no floor warning in the report: $text")
        assertTrue(r.ok, "a below-floor label invalidated the report")
    }

    /** The op that slept the longest is first by Thread-time and last by what it kept a processor busy for; the two parts make the whole. */
    @Test
    fun `Running time and Blocked time are the parts of Thread-time, and a sort ranks by them`() {
        val run = report(listOf(stat("sleeps", hits = 3_000, calls = 5, waiting = 2_990), stat("spins", hits = 2_000, calls = 5), stat("half", hits = 1_000, calls = 5, waiting = 500)))
        val profile = Profile("p", listOf(Path.of("0.tsr")), listOf(run))
        for (row in profile.ownTable.rows.filter { it.name in setOf("sleeps", "spins", "half") }) {
            fun of(c: Column) = row.figures.getValue(c).mean
            assertEquals(of(THREAD_TIME), of(RUNNING_TIME) + of(BLOCKED_TIME), 1.0, row.name)
        }
        fun rows(text: String) = text.lines().dropWhile { !it.startsWith("$OWN_TITLE -") }.map { it.substringBefore('|').trim() }.filter { it in setOf("sleeps", "spins", "half") }
        assertEquals(listOf("sleeps", "spins", "half"), rows(profile.render()))
        val sorted = profile.render(sort = Sort.by("own.runningTime"))
        assertEquals(listOf("spins", "half", "sleeps"), rows(sorted), sorted)
        assertTrue("[Running time v" in sorted && "Blocked time]" in sorted && "Peak threads" !in sorted, sorted)
        val stateless = Profile("p", listOf(Path.of("0.tsr")), listOf(report(listOf(stat("op", hits = 1_000, calls = 5)), state = false)))
        assertEquals(0, stateless.ownTable.rows.single { it.name == "op" }.figures.getValue(RUNNING_TIME).n, "unknown, not all of it")
    }

    /** An op that is there for its calls alone has next to no time, which nobody reads, and says nothing; its calls are in the table. */
    @Test
    fun `a below-floor label warns from 1% of the time on`() {
        fun warned(hits: Long) = report(listOf(stat("counted", hits = hits, calls = 31_497_063), stat("work", hits = 100_000 - hits, calls = 1_000)))
            .render().let { text ->
                assertTrue("31,497,063" in text, "the calls are in the table")
                "`counted`: its calls are shorter" in text
            }
        assertFalse(warned(0))
        assertFalse(warned(900))
        assertTrue(warned(1_100))
    }

    /**
     * When the bound found nothing, the report says so in words and never prints a percentage.
     *
     * Event loops whose waiting is native are the case: 34.4% of thread-time is off the CPU while
     * reading `RUNNABLE`, and labels cover 13.9%. Printing "0.00%" and "100pp" there
     * would read as a measurement, and a reader would rightly distrust shares that are fine.
     */
    @Test
    fun `an unbounded duty explains itself instead of printing a number`() {
        val d = duty(labelled = 0.0, runnable = 0.0, aggregate = 0.6563, invisible = 0.344, labelledFraction = 0.139)
        assertTrue(d.unbounded, "the event-loop regime is no longer recognised as unbounded")
        val lines = d.warnings(activeNanos = 20_000_000_000L, reclaimedSlots = 0).joinToString("\n") { it.text() }
        assertTrue(lines.contains("Runnable time: all of it inside labels may have been off a CPU") && lines.contains("label the call"), "no diagnosis for an unbounded run: $lines")
        assertFalse(lines.contains("may be off by"), "printed a bound it does not have")
        assertFalse(lines.contains("%"), "printed a share it does not have: $lines")
    }

    /** When the bound *did* find something, it prints it — and the diagnosis stays away. */
    @Test
    fun `a real bound is printed as a bound`() {
        val d = duty(labelled = 0.9846, aggregate = 0.6927, invisible = 0.014, labelledFraction = 0.595)
        assertFalse(d.unbounded)
        val lines = d.warnings(activeNanos = 20_000_000_000L, reclaimedSlots = 0).joinToString("\n") { it.text() }
        assertTrue(lines.contains("off by up to 1.56pp"), "the bound was not printed")
        assertFalse(lines.contains("off a CPU"), "printed the diagnosis over a real bound")
        assertEquals(1.56, d.boundPp, 0.05, "the 1.57pp bound moved")
    }

    /**
     * Where the cores went, a line of its own: five workers on six processors. 10 s of windows; the workers' 29.4 s, the sampler's 10 s, the JIT's 3 s and 11 s
     * more in the JVM, 6 s of it in pauses, are 2.94, 1.00, 0.30, 1.10 and 0.60 cores.
     */
    @Test
    fun `the cores line says where the cores went`() {
        val d = Duty(
            labelledDuty = 0.5, runnableDuty = 0.588, invisibleOffCpu = 0.4, labelledFraction = 1.0, reason = null,
            resolutionNanos = 15_625_000, windowNanos = 1_000_000_000, windows = 10, threads = 6,
            cpuNanos = 29_400_000_000, wallNanos = 60_000_000_000, minWindowDuty = 0.5, maxWindowDuty = 0.5,
            anomalies = 0, maxSampleNanos = 200_000,
            processCpuNanos = 53_400_000_000, samplerCpuNanos = 10_000_000_000, spanNanos = 10_000_000_000,
            jitNanos = 3_000_000_000, pausedProcessCpuNanos = 6_000_000_000, processors = 6,
        )
        assertEquals(
            "Of 6 processors, on average 2.94 ran the profiled threads and 2.40 ran everything else: GC 1.10 (0.60 of it in pauses), the sampler 1.00, JIT 0.30",
            coresOf(d)
        )
        val careful = d.warnings(activeNanos = 10_000_000_000L, reclaimedSlots = 0).single().text()
        assertFalse("processors" in careful, "the cores line is the header's now, not the warning's: $careful")
        // A profile without the figures has no line.
        assertEquals(null, coresOf(duty()))
    }

    private fun dutyWith(
        runnable: Double = Double.NaN,
        cpu: Long = 29_400_000_000,
        process: Long = 53_400_000_000,
        sampler: Long = 10_000_000_000,
        jit: Long = 3_000_000_000,
        paused: Long = 6_000_000_000,
        profiled: Long = -1,
    ) = Duty(
        labelledDuty = 0.5, runnableDuty = runnable, invisibleOffCpu = 0.0, labelledFraction = 1.0, reason = null,
        resolutionNanos = 15_625_000, windowNanos = 1_000_000_000, windows = 10, threads = 6,
        cpuNanos = cpu, wallNanos = 60_000_000_000, minWindowDuty = 0.5, maxWindowDuty = 0.5,
        anomalies = 0, maxSampleNanos = 200_000,
        processCpuNanos = process, samplerCpuNanos = sampler, spanNanos = 10_000_000_000,
        jitNanos = jit, pausedProcessCpuNanos = paused, profiledCpuNanos = profiled, processors = 6,
    )

    /**
     * The Thread-time% warning's number comes from the labelled time that read Runnable, not from all the
     * labelled time: with a share duty of 50% - a main thread parked in plain sight - and 90% of the
     * Runnable part on a CPU, it says 11.1 pp, and with 99.5% it says nothing. Taken from the share
     * duty, the line would print 100 pp in both.
     */
    @Test
    fun `the Thread-time% warning's number is the Runnable part's`() {
        val line = dutyWith(runnable = 0.9).warnings(activeNanos = 10_000_000_000L, reclaimedSlots = 0).single().text()
        assertTrue("off by up to 11.1pp" in line, line)
        assertTrue(dutyWith(runnable = 0.995).warnings(activeNanos = 10_000_000_000L, reclaimedSlots = 0).isEmpty(),
            "a Runnable part on a CPU 99.5% of the time printed a warning")
    }

    /** The Cores line's other branches: no JIT clock, no pause, more counted than the JVM's own clock, the profiled threads' own figure. */
    @Test
    fun `the cores line leaves out what it does not have and never goes negative`() {
        val noJit = coresOf(dutyWith(jit = -1))!!
        assertFalse("JIT" in noJit, noJit)
        assertTrue("GC 1.40 (0.60 of it in pauses), the sampler 1.00" in noJit, noJit)

        val noPause = coresOf(dutyWith(paused = 0))!!
        assertFalse("in pauses" in noPause, noPause)

        // The threads and the sampler read more than the process: quantisation, never negative GC.
        val over = coresOf(dutyWith(cpu = 50_000_000_000, process = 53_400_000_000, sampler = 10_000_000_000))!!
        assertTrue("GC 0.00" in over && "JIT 0.00" in over, over)

        // The profiled threads read ten times a second win over the window figure when present.
        val newer = coresOf(dutyWith(profiled = 32_400_000_000))!!
        assertTrue("3.24 ran the profiled threads and 2.10 ran everything else: the sampler 1.00, GC 0.80 (0.60 of it in pauses)" in newer, newer)
    }

    /**
     * The warning gives the cause from the seconds the hidden waiting happened in, always as the split:
     * full processors, threads waiting for a core; spare ones, I/O, native calls or other programs.
     * One wording, so it merges over runs; with nothing measured, no second line rather than a guess.
     */
    @Test
    fun `the Thread-time warning gives the cause as the split of full and spare seconds`() {
        fun careful(full: Double, spare: Double) = Duty(
            labelledDuty = 0.5, runnableDuty = 0.588, invisibleOffCpu = 0.4, labelledFraction = 1.0, reason = null,
            resolutionNanos = 15_625_000, windowNanos = 1_000_000_000, windows = 10, threads = 6,
            cpuNanos = 29_400_000_000, wallNanos = 60_000_000_000, minWindowDuty = 0.5, maxWindowDuty = 0.5,
            anomalies = 0, maxSampleNanos = 200_000, processors = 6,
            hiddenWhenFull = full, hiddenWhenSpare = spare,
        ).warnings(activeNanos = 10_000_000_000L, reclaimedSlots = 0).single().text()

        val crowded = careful(full = 9_000.0, spare = 500.0).lines()
        assertEquals(
            "Of that time, 94.7% waited for a free core - run fewer threads; 5.26% waited in I/O, native calls or other programs - label the wait",
            crowded[1],
        )

        val both = careful(full = 5_000.0, spare = 5_000.0).lines()
        assertTrue(both[1].startsWith("Of that time, 50.0% waited for a free core") && "; 50.0% waited in I/O" in both[1], both[1])

        assertEquals("All of that time waited for a free core - run fewer threads", careful(full = 9_000.0, spare = 0.0).lines()[1])
        assertEquals(
            "All of that time waited in I/O, native calls or other programs - label the wait",
            careful(full = 0.0, spare = 500.0).lines()[1],
        )

        val unknown = careful(full = 0.0, spare = 0.0).lines()
        assertEquals(1, unknown.size, "with nothing measured there is no cause line: $unknown")
    }

    /** Shares are bounded by the labelled duty, not the aggregate one. */
    @Test
    fun `the bound comes from labelled occupancy and not from every thread`() {
        val starved = duty(labelled = 0.9694, aggregate = 0.1940, labelledFraction = 0.2)
        assertEquals(0.9694, starved.shareDuty, 1e-9)
        assertEquals(3.16, starved.boundPp, 0.05, "starvation's recorded 3.16pp moved")
    }

    /** With no per-thread figure the aggregate stands in: a looser bound, not a wrong one. */
    @Test
    fun `the aggregate stands in when there is no per-thread figure`() {
        val d = duty(labelled = Double.NaN, aggregate = 0.80)
        assertEquals(0.80, d.shareDuty, 1e-9)
    }

    /**
     * A failed run is no result: cut short, and already billed to the wrong operation before the
     * failure was caught. So it renders as its failure and nothing else, and `ok` is false.
     */
    @Test
    fun `a failed run renders as its failure and nothing else`() {
        val r = report(listOf(stat("a", hits = 100, calls = 1000)), failure = leftOpenMessage("leaked", "`expectBalanced()` on thread `worker-1`"))
        assertFalse(r.ok)
        val text = r.render()
        assertTrue(text.contains("FAILED: the run failed, so there is no profile"), text)
        assertTrue(text.contains("leaked"), "the failure did not name the operation")
        assertFalse(text.contains("Wall time"), "a failed run rendered figures: $text")
    }

    /**
     * A label still open at `stop()` is a warning, not a failure: the thread may still be working in
     * it. Named, or counted for a run saved without the names.
     */
    @Test
    fun `a label still open at stop is a warning`() {
        fun run(names: List<String>) = Run(
            operations = listOf(stat("a", hits = 100, calls = 1000)),
            idleHits = 0, ticks = 20_000, samplingSpanNanos = 20_000_000_000,
            durationNanos = 20_000_000_000, threads = 8, duty = duty(),
            stateSampled = true, openAtEnd = 2, openAtEndNames = names,
        )
        assertTrue(run(emptyList()).ok)
        val counted = run(emptyList()).render()
        assertTrue(counted.contains("  2 labels: entered and not exited before `stop()` - an exception probably skipped the `exitFine`"), counted)
        val named = run(listOf("merge", "parse")).render()
        assertTrue(named.contains("  `merge`, `parse`: entered and not exited before `stop()` - "), named)
    }

    // ---------------------------------------------------------------- formatting

    /** Four orders of magnitude in one column: a duration picks the unit that keeps it readable. */
    @Test
    fun `durations pick a readable unit`() {
        assertTrue(duration(20.0).contains("n"), "20ns should print in nanoseconds")
        assertTrue(duration(9_000.0).contains("u"), "9us should print in microseconds")
        assertTrue(duration(1_500_000.0).contains("m"), "1.5ms should print in milliseconds")
        assertEquals("-", duration(Double.NaN))
    }

    /** A duration crosses to seconds at a second, so 40 s never prints as "40080.00ms". */
    @Test
    fun `a duration crosses to seconds at a second`() {
        assertTrue(duration(999_000_000.0).endsWith("ms"))
        assertTrue(duration(40_080_000_000.0).endsWith("s"))
        assertFalse(duration(40_080_000_000.0).contains("ms"))
    }

    @Test
    fun `a profile survives a round trip through a file`() {
        val p = loadedRun()
        val path = Files.createTempFile("ticksnick", RUN_EXTENSION)
        try {
            RunStore.save(p, path)
            val back = Run.load(path)
            assertEquals(p.render(), back.render(), "the file lost something")
        } finally {
            Files.delete(path)
        }
    }

    @Test
    fun `a diff matches operations by name and marks unchanged calls`() {
        val text = diffOf(loadedRun(), loadedRun(), "a", "b")
        val row = diffRow(text, "work")
        assertTrue("1,000,000" in row[0] && "1,000,000" in row[1], row.toString())
        assertTrue(row[2].split("|")[1].trim().split(Regex(" +")).all { it == "=" }, "equal figures should read as =: ${row[2]}")
        assertTrue("a (1 run) -> b (1 run)" in text, "the names are missing: $text")
    }

    // ---------------------------------------------------------------- the Sampling line

    /** One second of sampling, [ticks] of it, on [processors], with the step asked at 1 ms. */
    private fun sampled(wait: WaitStrategy, processors: Int, ticks: Long) = Run(
        operations = emptyList(), idleHits = 0, ticks = ticks,
        samplingSpanNanos = 1_000_000_000, durationNanos = 1_000_000_000, threads = 1,
        duty = Duty(
            labelledDuty = 0.99, invisibleOffCpu = 0.0, labelledFraction = 1.0, reason = null,
            resolutionNanos = 15_625_000, windowNanos = 1_000_000_000, windows = 1, threads = 1,
            cpuNanos = 990_000_000, wallNanos = 1_000_000_000, minWindowDuty = 0.99, maxWindowDuty = 0.99,
            anomalies = 0, maxSampleNanos = 200_000, processors = processors,
        ),
        wait = wait, askedStepNanos = 1_000_000,
    )

    /** A parked sampler says it freed a processor, and the step it got against the one asked. */
    @Test
    fun `a parked sampler says what it freed and the step it got`() {
        assertEquals(
            "A sample every 1.6ms (1.0ms asked). The sampler sleeps between samples, so it takes no processor",
            sampled(WaitStrategy.PARK, processors = 2, ticks = 626).samplingLine(),
        )
    }

    @Test
    fun `a spinning sampler on enough processors says what it holds, with no remedy`() {
        assertEquals(
            "A sample every 1.0ms. To hold that pace, the sampler occupies one of the 14 processors",
            sampled(WaitStrategy.SPIN, processors = 14, ticks = 1_001).samplingLine(),
        )
    }

    @Test
    fun `a spinning sampler on few processors names the remedy`() {
        assertEquals(
            "A sample every 1.0ms. To hold that pace, the sampler occupies one of the 2 processors - start(wait = PARK) frees it",
            sampled(WaitStrategy.SPIN, processors = 2, ticks = 1_001).samplingLine(),
        )
    }

    @Test
    fun `the default spins from four processors and parks below`() {
        assertEquals(WaitStrategy.PARK, defaultWait(2))
        assertEquals(WaitStrategy.PARK, defaultWait(3))
        assertEquals(WaitStrategy.SPIN, defaultWait(4))
    }

    /** The strategy and the asked step survive the file, and a file without them has no line. */
    @Test
    fun `the Sampling line survives the file`() {
        val path = Files.createTempFile("ticksnick", RUN_EXTENSION)
        try {
            RunStore.save(sampled(WaitStrategy.PARK, processors = 2, ticks = 626), path)
            val loaded = RunStore.load(path)
            assertEquals(WaitStrategy.PARK, loaded.wait)
            assertEquals(1_000_000, loaded.askedStepNanos)
            assertTrue("Sampling      A sample every 1.6ms (1.0ms asked)" in loaded.render())

            RunStore.save(report(emptyList()), path)
            assertEquals(null, RunStore.load(path).samplingLine())
        } finally {
            Files.deleteIfExists(path)
        }
    }
}
