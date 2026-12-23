package com.ticksnick

import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The time every thread was stopped: how it is added up, how much of it the JVM confirms, which of
 * the JVM's counters may be summed for that, and what the report promises to say.
 *
 * The arithmetic is tested here. That the lateness of a tick *is* a pause is not something a unit
 * test can show - only a real run can, where the sampler's lost time agrees with the JVM's own
 * count, 5.75 s against 5.72 s - and the live tests at the bottom only show the wiring carries a
 * real pause through to the report.
 */
class PauseTest {

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
            // Not sampling, which is the normal case when the test stopped it itself.
        }
    }

    private val step = 1_000_000L
    private val ms = 1_000_000L
    private val second = 1_000_000_000L

    // ---------------------------------------------------------------- adding it up

    @Test
    fun `ticks that run on time are not pauses`() {
        val t = PauseTracker(step)
        var due = 0L
        repeat(1_000) {
            due += step
            t.tick(due, due + 2_000) // 2 us late, which is a spinning sampler on an ordinary day
        }
        assertEquals(0, t.pauses)
        assertEquals(0, t.pausedNanos)
    }

    /** Late by less than a step loses no tick, and a busy machine does that to any thread. */
    @Test
    fun `lateness under one step is not a pause`() {
        val t = PauseTracker(step)
        t.tick(dueNanos = 5 * step, nowNanos = 5 * step + step - 1)
        assertEquals(0, t.pauses)
        assertEquals(0, t.pausedNanos)
    }

    @Test
    fun `a tick a whole step late is a pause of exactly its lateness`() {
        val t = PauseTracker(step)
        t.tick(dueNanos = 5 * step, nowNanos = 6 * step)
        assertEquals(1, t.pauses)
        assertEquals(step, t.pausedNanos)
        assertEquals(step, t.longestNanos)
    }

    @Test
    fun `pauses add up and the longest is kept`() {
        val t = PauseTracker(step)
        t.tick(dueNanos = 10 * step, nowNanos = 10 * step + 150 * step)
        t.tick(dueNanos = 200 * step, nowNanos = 200 * step + 10)
        t.tick(dueNanos = 300 * step, nowNanos = 300 * step + 1_800 * step)
        t.tick(dueNanos = 2_200 * step, nowNanos = 2_200 * step + 40 * step)
        assertEquals(3, t.pauses)
        assertEquals((150 + 1_800 + 40) * step, t.pausedNanos)
        assertEquals(1_800 * step, t.longestNanos)
    }

    /**
     * Lateness is measured against when the tick was due, not against the step.
     *
     * The interval is jittered by a quarter of a step either way, so a tick due 1.25 ms after the
     * last one and run on time is 0.25 ms "over the step" and not late at all.
     */
    @Test
    fun `a long jittered interval that ran on time is not a pause`() {
        val t = PauseTracker(step)
        var due = 0L
        for (interval in listOf(1_250_000L, 750_000L, 1_249_999L, 1_100_000L)) {
            due += interval
            t.tick(due, due + 1_000)
        }
        assertEquals(0, t.pauses)
    }

    // ---------------------------------------------------------------- what the JVM confirms

    /** A tracker that has seen one pause of [lost], with the JVM's count at [gcAtStart] when it began. */
    private fun tracker(lost: Long, gcAtStart: Long = 0) =
        PauseTracker(step, gcAtStart).also { if (lost > 0) it.tick(dueNanos = 0, nowNanos = lost) }

    @Test
    fun `a pause the JVM also counted is confirmed`() {
        val t = tracker(lost = 300 * ms, gcAtStart = 40 * ms)
        assertEquals(298 * ms, t.settle(gcNowNanos = 338 * ms))
        assertEquals(298 * ms, t.confirmedNanos)
    }

    /**
     * The negative control, and the reason anything is confirmed at all.
     *
     * A sampler that lost its core while the workers ran on has lateness and no collection behind
     * it. Taking that out of wall time would make the bound on every share tighter than the truth,
     * which is the one direction a bound must not be wrong in.
     */
    @Test
    fun `lateness with no collection behind it confirms nothing`() {
        val t = tracker(lost = 5 * second, gcAtStart = 40 * ms)
        assertEquals(0, t.settle(gcNowNanos = 40 * ms))
        assertEquals(0, t.confirmedNanos)
        assertEquals(5 * second, t.pausedNanos, "what the sampler saw is still reported")
    }

    @Test
    fun `no more is confirmed than the sampler saw, and no more than the JVM counted`() {
        assertEquals(1 * second, tracker(lost = 5 * second).apply { settle(1 * second) }.confirmedNanos)
        assertEquals(1 * second, tracker(lost = 1 * second).apply { settle(5 * second) }.confirmedNanos)
    }

    /** Collections under a step lose no tick, so the sampler has nothing to match them against. */
    @Test
    fun `collection the sampler could not see is not confirmed`() {
        val t = tracker(lost = 0)
        assertEquals(0, t.settle(300 * ms))
        assertEquals(0, t.confirmedNanos)
    }

    @Test
    fun `an unreadable collector confirms nothing`() {
        assertEquals(0, tracker(lost = 5 * second, gcAtStart = -1).settle(5 * second))
        assertEquals(0, tracker(lost = 5 * second, gcAtStart = 0).settle(-1))
    }

    /** Each call hands on only what is new, so a window is never charged for an earlier one's pause. */
    @Test
    fun `settling returns what was confirmed since the last time`() {
        val t = PauseTracker(step, gcAtStartNanos = 0)
        t.tick(dueNanos = 0, nowNanos = 100 * ms)
        assertEquals(100 * ms, t.settle(100 * ms))
        assertEquals(0, t.settle(100 * ms), "nothing happened in between")
        t.tick(dueNanos = second, nowNanos = second + 50 * ms)
        assertEquals(50 * ms, t.settle(150 * ms))
        assertEquals(150 * ms, t.confirmedNanos)
    }

    /**
     * The two halves of one pause can land either side of a call: the JVM counts a collection when
     * it ends, the sampler on its next tick. Matched cumulatively, it is confirmed one call late
     * rather than never.
     */
    @Test
    fun `a pause counted by the JVM before the sampler's next tick is confirmed afterwards`() {
        val t = PauseTracker(step, gcAtStartNanos = 0)
        assertEquals(0, t.settle(200 * ms))
        t.tick(dueNanos = 0, nowNanos = 200 * ms)
        assertEquals(200 * ms, t.settle(200 * ms))
    }

    // ---------------------------------------------------------------- a late tick's time

    /** A tick five steps late, and the JVM counted five steps of collection: the lateness was a pause, no thread's time. */
    @Test
    fun `a late tick the JVM confirms is a pause`() {
        val t = PauseTracker(step, gcAtStartNanos = 0)
        assertEquals(5 * ms, t.pausedAt(dueNanos = ms, readyNanos = 0, nowNanos = 6 * ms) { 5 * ms })
        assertEquals(5 * ms, t.lastLateNanos)
        assertEquals(5 * ms, t.confirmedNanos)
    }

    /**
     * A tick five steps late with no collection behind it: the sampler lost its core while the threads ran on,
     * so the lateness is no pause, and stays the tick's time. Seen still, for the report to say.
     */
    @Test
    fun `a late tick the JVM does not confirm stays the tick's time`() {
        val t = PauseTracker(step, gcAtStartNanos = 0)
        assertEquals(0, t.pausedAt(dueNanos = ms, readyNanos = 0, nowNanos = 6 * ms) { 0 })
        assertEquals(5 * ms, t.lastLateNanos)
        assertEquals(5 * ms, t.pausedNanos)
        assertEquals(0, t.confirmedNanos)
    }

    /**
     * A tick due at 1 ms, but the tick before ran until 3 ms - a slow walk - and this one ran right after it:
     * late by the sampler's own doing, which is no pause: the JVM counted no collection.
     */
    @Test
    fun `a tick late because the tick before ran long is no pause`() {
        val t = PauseTracker(step, gcAtStartNanos = 0)
        assertEquals(0, t.pausedAt(dueNanos = ms, readyNanos = 3 * ms, nowNanos = 3 * ms + 10_000) { 0 })
        assertEquals(0, t.lastLateNanos)
        assertEquals(0, t.pausedNanos)
    }

    /** A tick on time, or late by less than a step: the JVM's count is not read, which costs more than the check. */
    @Test
    fun `the JVM's count is read only on a late tick`() {
        val t = PauseTracker(step, gcAtStartNanos = 0)
        var read = false
        assertEquals(0, t.pausedAt(dueNanos = ms, readyNanos = ms + 10_000, nowNanos = ms + 20_000) { read = true; 5 * ms })
        assertFalse(read, "the JVM's count read on a tick that was not late")
    }

    /**
     * A collection in the middle of the sampler's walk: the walk, due to end before 1 ms, ends at 9 ms, and the next
     * tick runs right after it. The JVM counted 7 ms of collection, so 7 ms were a pause, and the rest the walk's own.
     */
    @Test
    fun `a collection during the sampler's walk is a pause`() {
        val t = PauseTracker(step, gcAtStartNanos = 0)
        assertEquals(7 * ms, t.pausedAt(dueNanos = ms, readyNanos = 9 * ms, nowNanos = 9 * ms + 10_000) { 7 * ms })
        assertEquals(7 * ms, t.lastLateNanos)
        assertEquals(1, t.pauses)
        assertEquals(7 * ms, t.confirmedNanos)
        // Counted once: the next slow walk finds nothing new in the JVM's count.
        assertEquals(0, t.pausedAt(dueNanos = 10 * ms, readyNanos = 14 * ms, nowNanos = 14 * ms + 10_000) { 7 * ms })
        assertEquals(7 * ms, t.confirmedNanos)
    }

    /**
     * An earlier lateness the JVM did not confirm, then a collection that counted more than this tick's lateness:
     * the tick loses at most its own lateness, and the duty cycle is handed all that was confirmed.
     */
    @Test
    fun `a late tick loses at most its lateness, and the duty cycle gets all that was confirmed`() {
        val t = PauseTracker(step, gcAtStartNanos = 0)
        assertEquals(0, t.pausedAt(dueNanos = ms, readyNanos = 0, nowNanos = 3 * ms) { 0 })
        assertEquals(5 * ms, t.pausedAt(dueNanos = 10 * ms, readyNanos = 0, nowNanos = 15 * ms) { 7 * ms })
        assertEquals(7 * ms, t.takeSettled(7 * ms))
        assertEquals(0, t.takeSettled(7 * ms), "handed on once")
    }

    // ---------------------------------------------------------------- the JVM's own count

    @Test
    fun `the stop-the-world collectors are summed`() {
        assertEquals(
            5_720, gcPauseMillis(
                listOf("G1 Young Generation" to 4_050L, "G1 Concurrent GC" to 6L, "G1 Old Generation" to 1_664L)
            )
        )
        assertEquals(30, gcPauseMillis(listOf("PS Scavenge" to 10L, "PS MarkSweep" to 20L)))
        assertEquals(7, gcPauseMillis(listOf("Copy" to 3L, "MarkSweepCompact" to 4L)))
    }

    /**
     * The reason beans are chosen by name. A `Cycles` bean is the length of a concurrent cycle -
     * seconds in which nothing was stopped - and summing it would report those as pauses.
     */
    @Test
    fun `a concurrent cycle is not a pause`() {
        assertEquals(12, gcPauseMillis(listOf("ZGC Cycles" to 9_000L, "ZGC Pauses" to 12L)))
        assertEquals(
            5, gcPauseMillis(
                listOf(
                    "ZGC Minor Cycles" to 700L, "ZGC Minor Pauses" to 2L,
                    "ZGC Major Cycles" to 4_000L, "ZGC Major Pauses" to 3L,
                )
            )
        )
        assertEquals(8, gcPauseMillis(listOf("Shenandoah Cycles" to 6_000L, "Shenandoah Pauses" to 8L)))
    }

    /** A number that might include a concurrent phase is worse than no number. */
    @Test
    fun `one collector of unknown kind makes the count unavailable`() {
        assertEquals(-1, gcPauseMillis(listOf("G1 Young Generation" to 100L, "Some Future Collector" to 5L)))
        assertEquals(GcBeanKind.UNKNOWN, gcBeanKind("Some Future Collector"))
    }

    @Test
    fun `a collector that declines to report makes the count unavailable`() {
        assertEquals(-1, gcPauseMillis(listOf("G1 Young Generation" to -1L)))
        assertEquals(-1, gcPauseMillis(emptyList()))
    }

    // ---------------------------------------------------------------- what the report says

    private fun pause(
        paused: Long, count: Long, longest: Long, gc: Long,
        confirmed: Long = if (gc < 0) 0 else minOf(paused, gc), measured: Boolean = true,
    ) = Pauses(measured, paused, count, longest, gc, confirmed)

    /** The warnings of [this], as printed, for a spinning sampler over a minute of wall time. */
    private fun Pauses.said(wait: WaitStrategy = WaitStrategy.SPIN): List<String> = warnings(wait, 60 * second).map { it.text() }

    /** The table heading says "over N s active", so the word has to be on the page whatever happened. */
    @Test
    fun `wall time is split on a run with no pause too`() {
        for (quiet in listOf(Pauses.NONE, pause(0, 0, 0, gc = 0))) {
            val line = wallOf(quiet, 60 * second)
            assertTrue("60.0s = 60.0s active + 0 paused" in line, line)
            assertTrue(quiet.said().isEmpty(), quiet.said().toString())
        }
    }

    /** One line, with the count and the longest pause on it: the figures GC tuning is about. */
    @Test
    fun `wall time is active plus paused, with the pauses counted on the line`() {
        val p = pause(5_780_000_000, 22, 1_850_000_000, gc = 5_790_000_000)
        val line = wallOf(p, 66 * second)
        assertTrue("66.0s = 60.2s active + 5.78s paused (8.76% of the wall time, in 22 pauses, the longest 1.85s)" in line, line)
        assertTrue(p.said().isEmpty(), "a healthy split printed a warning: ${p.said()}")
    }

    /** They are one quantity seen from two sides, so agreement needs no comment. */
    @Test
    fun `the two counts agreeing is not remarked on`() {
        val careful = pause(5_750_000_000, 26, 1_815_000_000, gc = 5_720_000_000).said()
        assertTrue(careful.isEmpty(), careful.toString())
    }

    /**
     * The split shows what was confirmed, so the page agrees with itself: the active time on the
     * first line is the active time the duty cycle divides by. What the sampler lost beyond that is most
     * likely its own wait for a core, with the threads running on: active time, and not called a pause.
     */
    @Test
    fun `lateness the JVM did not count as collection stays in active time and is the sampler's, not a pause`() {
        val p = pause(5 * second, 10, 1 * second, gc = 1 * second)
        assertTrue("60.0s = 59.0s active + 1.00s paused" in wallOf(p, 60 * second), wallOf(p, 60 * second))
        val late = { time: String, share: String ->
            listOf("Sampler: it ran late for $time, $share of the run, most likely waiting for a free core, so the times below are less exact - leave it a core, run fewer threads")
        }
        assertEquals(late("4.00s", "6.67%"), p.said())
        // With no collection at all, and past the margin only.
        assertEquals(late("280ms", "0.467%"), pause(280 * ms, 20, 30 * ms, gc = 0).said())
        assertTrue(pause(40 * ms, 5, 20 * ms, gc = 0).said().isEmpty(), "lateness within the margin printed a warning")
    }

    @Test
    fun `collection the sampler could not see is called out`() {
        assertEquals(
            listOf("Paused: 2.00s of pauses, 3.33% of the run, are counted as work in the times below"),
            pause(1 * second, 10, 200 * ms, gc = 3 * second).said(),
        )
        // And when every pause was under a step, so the sampler saw none at all.
        val none = pause(0, 0, 0, gc = 300 * ms)
        assertTrue("+ 0 paused" in wallOf(none, 60 * second), wallOf(none, 60 * second))
        assertEquals(listOf("Paused: 300ms of pauses, 0.500% of the run, are counted as work in the times below"), none.said())
    }

    /** Never a number where the evidence is missing: the same rule the bound follows. */
    @Test
    fun `an unreadable collector subtracts nothing and says what the sampler saw`() {
        val p = pause(5 * second, 10, 1 * second, gc = -1)
        assertTrue("60.0s = 60.0s active + 0 paused" in wallOf(p, 60 * second), wallOf(p, 60 * second))
        assertEquals(listOf("Paused: 5.00s of pauses, 8.33% of the run, are counted as work in the times below"), p.said())
    }

    /**
     * Collections each under a step, which the sampler never sees, are said only past the margin the
     * other cases have: a fifth, or 50 ms. ZGC's 4 ms of sub-millisecond pauses in a minute is noise.
     */
    @Test
    fun `pauses the sampler did not see are said only past the margin`() {
        assertEquals(emptyList(), pause(0, 0, 0, gc = 4 * ms).said())
        assertEquals(1, pause(0, 0, 0, gc = 2 * second).said().size)
    }

    /**
     * A parked sampler counts no pause at all, whatever the JVM can read: its lateness is the
     * scheduler's, so nothing may be charged to a row or taken out of wall time, while the report
     * says pauses were not measured.
     */
    @Test
    fun `a parked sampler counts no pause, with collections it could confirm`() {
        val tick = Profiler.registerFine("pauseTestParked")
        Profiler.start(tickMillis = 1.0, wait = WaitStrategy.PARK)
        val live = Array(2_000_000) { LongArray(4) }
        repeat(3) { op(tick) { System.gc() }; Thread.sleep(50) }
        val p = Profiler.stop().pause
        assertTrue(live.isNotEmpty())
        assertFalse(p.measured)
        assertEquals(0L, p.pauses, "a parked sampler's lateness was counted as pauses")
        assertEquals(0L, p.pausedNanos)
    }

    /** A parked sampler is late on every tick, and none of that lateness is anybody's pause. */
    @Test
    fun `a sampler that was not spinning claims no pauses`() {
        val p = pause(9 * second, 9_000, 20 * ms, gc = -1, measured = false)
        assertTrue("+ 0 paused" in wallOf(p, 60 * second), wallOf(p, 60 * second))
        assertEquals(
            listOf(
                "Paused: not measured with `wait = PARK`, so GC pauses are inside the times below - " +
                        "`wait = SPIN` measures them but keeps a core busy"
            ),
            p.said(WaitStrategy.PARK),
        )
    }

    // ---------------------------------------------------------------- time on CPU, of run time

    private fun duty(cpu: Long, wall: Long, paused: Long, labelled: Double = Double.NaN) = Duty(
        labelledDuty = labelled, invisibleOffCpu = 0.0, labelledFraction = 1.0, reason = null,
        resolutionNanos = 15_625_000, windowNanos = second, windows = 60, threads = 1,
        cpuNanos = cpu, wallNanos = wall, minWindowDuty = 0.2, maxWindowDuty = 1.0,
        anomalies = 0, maxSampleNanos = 200_000, pausedNanos = paused,
    )

    /**
     * A run with 59.56 s of CPU over 66.0 s of wall, 5.78 s of it paused. Against
     * wall time that is 90.24% and a bound of 10.8 pp; against the time anything was running it is
     * 98.9% and 1.1 pp.
     */
    @Test
    fun `time on CPU is taken over run time`() {
        val d = duty(cpu = 59_560_000_000, wall = 66_000_000_000, paused = 5_780_000_000)
        assertEquals(0.9024, d.duty, 0.0001, "the wall-clock figure must not move: the machine floor reads it")
        assertEquals(0.9890, d.activeDuty, 0.0001)
        assertEquals(1.11, d.boundPp, 0.01)
        val line = d.summary()
        assertTrue("98.90% of active time" in line, line)
        assertFalse("wall time" in line, line)
        // Nothing here is labelled fine, so there is no labelled share to bound: no Thread-time% warning,
        // where every thread's CPU over wall once stood in for it.
        assertTrue(d.warnings(60_220_000_000, 0).none { it.kind == Kind.THREAD_TIME_BOUND })
    }

    @Test
    fun `with no pause run time is wall time and nothing moves`() {
        val d = duty(cpu = 59_560_000_000, wall = 66_000_000_000, paused = 0)
        assertEquals(d.duty, d.activeDuty, 1e-12)
        assertEquals(10.8, d.boundPp, 0.05)
    }

    /** The CPU counter moves in 15.6 ms steps and the pauses are subtracted exactly. */
    @Test
    fun `time on CPU never reads over a hundred percent`() {
        val d = duty(cpu = 1_010_000_000, wall = 2_000_000_000, paused = 1_000_000_000)
        assertEquals(1.0, d.activeDuty, 1e-12)
        assertEquals(0.0, d.boundPp, 1e-9)
    }

    // ---------------------------------------------------------------- end to end

    /** Somewhere for the spin loop to land, so nothing can be optimised away. */
    @Volatile
    private var sink: Long = 0

    /**
     * A real collection, forced in the middle of a real session, reaches the report - as a pause
     * the sampler saw, as one the JVM confirmed, and as wall time taken out of the duty cycle of a
     * thread that was working throughout.
     *
     * `System.gc()` is a stop-the-world collection on every collector this is likely to run under,
     * and with a quarter of a gigabyte live it holds the world for many steps. The assertions are
     * deliberately loose - that it was seen, and which way each figure moved - because how long a
     * collection takes is the machine's business and not a property of this code.
     */
    @Test
    fun `a forced collection shows up as a pause and comes out of active time`() {
        forcedCollection()
    }

    /**
     * Four threads inside the same coarse operation sit through one pause, not four. Each thread
     * has its own node for the path, and charged per node the merged row would read the pause once
     * per thread: at 4 workers, a row inside a batch paused 362 ms would read 1.45 s.
     */
    @Test
    fun `a pause is charged once to a path however many threads have it open`() {
        val live = Array(4_000_000) { LongArray(4) }
        val inside = Profiler.registerCoarse("pauseTestParallel")
        val stop = AtomicBoolean(false)
        val started = CountDownLatch(4)
        val workers = (1..4).map {
            Thread {
                try {
                    op(inside) {
                        started.countDown()
                        var s = sink or 1L
                        while (!stop.get()) s = s * 31 + 7
                        sink = s
                    }
                } finally {
                    Profiler.release()
                }
            }
        }
        Profiler.start()
        val report = try {
            workers.forEach { it.start() }
            started.await()
            Thread.sleep(100)
            repeat(4) {
                System.gc()
                Thread.sleep(100)
            }
            stop.set(true)
            workers.forEach { it.join() }
            Profiler.stop()
        } finally {
            stop.set(true)
            workers.forEach { it.join() }
        }
        assertTrue(live.size > 0)
        val paused = report.pause.confirmedPausedIn(report.samplingSpanNanos)
        assertTrue(paused > 0, "no pause confirmed")
        val row = report.coarseTree.single { it.name == "pauseTestParallel" }
        assertEquals(4, row.count)
        assertTrue(row.pausedNanos > 0, "the pause reached no row")
        assertTrue(row.pausedNanos <= paused * 1.05, "row paused ${row.pausedNanos}ns, the run ${paused}ns")
    }

    private fun forcedCollection() {
        val live = Array(4_000_000) { LongArray(4) }
        val work = Profiler.registerFine("pauseTestWork")
        val stop = AtomicBoolean(false)
        val stopped = CountDownLatch(1)
        val release = CountDownLatch(1)
        // Working inside a label until told to stop, then alive and outside every label until the
        // session has ended: the last duty window is taken at stop(), and a thread that has already
        // exited reads -1 from its CPU clock and is left out of it.
        val worker = Thread {
            try {
                while (!stop.get()) {
                    op(work) {
                        var s = sink or 1L
                        var i = 0
                        while (i < 4096) {
                            s = s * 31 + i
                            i++
                        }
                        sink = s
                    }
                }
                stopped.countDown()
                release.await()
            } finally {
                Profiler.release()
            }
        }
        Profiler.start()
        worker.start()
        val report = try {
            Thread.sleep(150)
            repeat(4) {
                System.gc()
                Thread.sleep(100)
            }
            stop.set(true)
            stopped.await()
            Profiler.stop()
        } finally {
            stop.set(true)
            release.countDown()
            worker.join()
        }
        assertTrue(live.size > 0)

        val p = report.pause
        assertTrue(p.measured)
        assertTrue(p.pauses >= 1, "pauses seen: ${p.pauses}")
        assertTrue(p.pausedNanos >= 1_000_000, "paused: ${p.pausedNanos}ns")
        assertTrue(p.longestNanos <= p.pausedNanos)
        assertTrue(p.gcNanos > 0, "the JVM counted no collection: ${p.gcNanos}")
        assertTrue(p.confirmedNanos > 0, "nothing was confirmed")
        assertTrue(p.confirmedNanos <= p.pausedNanos && p.confirmedNanos <= p.gcNanos)

        val rendered = report.render()
        assertTrue("Wall time" in rendered && "paused (" in rendered, rendered)

        // Only where the platform has a per-thread CPU clock to take a window with.
        val d = report.duty
        if (d.available) {
            assertTrue(d.pausedNanos > 0, "no pause reached the duty windows")
            assertTrue(d.pausedNanos <= d.wallNanos)
            assertTrue(d.activeDuty > d.duty, "run ${d.activeDuty} against wall ${d.duty}")
            assertTrue(" active" in rendered.lines().first { it.startsWith("OWN THREAD-TIME") }, rendered)
        }
    }

    /** The `Wall time` line of a run with these pauses over [spanNanos]. */
    private fun wallOf(p: Pauses, spanNanos: Long): String {
        val paused = p.confirmedPausedIn(spanNanos).toDouble()
        return wallLine(Estimate(listOf(spanNanos.toDouble())), Estimate(listOf(spanNanos - paused)), Estimate(listOf(paused)), p.pauses, p.longestNanos)
    }
}
