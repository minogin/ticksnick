package com.ticksnick

import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Two versions over their runs: the interval on the change, whether it could be noise, and the report over two folders. */
class ProfileDiffTest {

    /**
     * 10, 11, 12 against 8, 9, 10: a variance of 1 on each side, Welch's 4 degrees of freedom, t 2.776,
     * so -2 +- 2.27 - an interval that includes 0 by a hair. Worked by hand.
     */
    @Test
    fun `the change has Welch's interval`() {
        val before = Estimate(listOf(10.0, 11.0, 12.0))
        val c = Change(before, Estimate(listOf(8.0, 9.0, 10.0)))
        assertEquals(-2.0, c.delta, 1e-9)
        assertTrue(abs(c.half - 2.776 * Math.sqrt(2.0 / 3)) < 1e-9, "half-width ${c.half}")
        val one = Change(before, Estimate(listOf(8.0)))
        assertTrue(one.half.isNaN(), "one run on a side has no interval")
    }

    /**
     * Unequal spreads and unequal run counts, where Welch's degrees of freedom are not the pooled
     * n1 + n2 - 2 and rounding down is not rounding: worked by hand.
     */
    @Test
    fun `Welch's degrees of freedom follow the spreads, rounded down`() {
        // Variances 1 and 4, three runs each: df = 50/17 = 2.94, down to 2, t 4.303. Pooled or rounded: 2.776 or 3.182.
        val spread = Change(Estimate(listOf(10.0, 11.0, 12.0)), Estimate(listOf(6.0, 8.0, 10.0)))
        assertEquals(4.303 * Math.sqrt(5.0 / 3), spread.half, 1e-9)
        // Two runs against three: df 2.002, down to 2.
        val uneven = Change(Estimate(listOf(10.0, 10.1)), Estimate(listOf(5.0, 9.0, 13.0)))
        assertEquals(4.303 * Math.sqrt(0.005 / 2 + 16.0 / 3), uneven.half, 1e-9)
    }

    @Test
    fun `two runs, and runs that do not spread at all`() {
        assertEquals(12.706, Estimate(listOf(1.0, 3.0)).half, 1e-9)
        val flat = Estimate(listOf(5.0, 5.0, 5.0))
        assertEquals(0.0, flat.half)
        assertEquals(0.0, Change(flat, Estimate(listOf(4.0, 4.0, 4.0))).half, "no spread at all: a change is a change, exactly")
        // One side flat: all of the spread is the other's, df 2.
        assertEquals(4.303 * Math.sqrt(1.0 / 3), Change(flat, Estimate(listOf(4.0, 5.0, 6.0))).half, 1e-9)
    }

    /**
     * A fine label on one side only reads `-` on the other and has no change; a run where a label
     * was called and never sampled counts at 0, not as a run without it.
     */
    @Test
    fun `fine rows on one side only, and a run that never sampled one`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            val before = dir.resolve("before").also { Files.createDirectories(it) }
            val after = dir.resolve("after").also { Files.createDirectories(it) }
            val tree = listOf(node("runBatch", listOf(1_000_000_000L)))
            for (i in 0..2) {
                save(before, i, tree, listOf(stat("x", 10L + i, 100), stat("rare", listOf(0L, 2L, 3L)[i], 100)))
                save(after, i, tree, listOf(stat("y", 20L + i, 100), stat("unused", 0, 0)))
            }
            val runs = Profile.load(before)
            val rare = runs.ownTable.rows.first { it.name == "rare" }
            assertEquals(3, rare.present, "a run that called it and never sampled it is one of its runs")
            assertEquals(5.0 / 3 * runs.runs[0].sampleNanos, rare.figures.getValue(THREAD_TIME).mean, 1e-6)
            val unused = Profile.load(after).ownTable.rows.last()
            assertEquals("unused", unused.name, "a label never called is the last row")
            assertEquals(setOf(THREAD_SHARE, THREAD_TIME, CALLS), unused.figures.keys, "nothing else applies to it")
            assertTrue(unused.figures.values.all { it.mean == 0.0 }, "no calls is no time")

            val text = ProfileDiff(runs, Profile.load(after)).render()
            val x = diffRow(text, "x")
            val y = diffRow(text, "y")
            assertTrue(x[0].startsWith("x (3 -> 0 runs)") && '%' !in x[2], x.toString())
            assertTrue(y[0].startsWith("y (0 -> 3 runs)") && '%' !in y[2], y.toString())
            assertTrue(diffRow(text, "rare")[0].startsWith("rare (3 -> 0 runs)"), text)
            assertTrue("NaN" !in text, text)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * Every op is a row of the own table: one called and never sampled in any run with its calls and `?` for its
     * time, one never called with 0 calls and 0 time. More than four of them, so that none is left out.
     */
    @Test
    fun `an op never sampled and an op never called are rows of the own table, under the sampled ones`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            val brief = (1..6).map { "brief$it" }
            for (i in 0..1) save(
                dir, i, listOf(node("runBatch", listOf(1_000_000_000L))),
                listOf(stat("unused", 0, 0)) + brief.mapIndexed { k, name -> stat(name, 0, 10L - k) } + stat("x", 10L + i, 100),
            )
            val profile = Profile.load(dir)
            val names = profile.ownTable.rows.map { it.name }
            assertEquals(brief + "unused", names.takeLast(7), "by calls, the never called last")
            assertTrue(names.indexOf("x") < names.indexOf("brief1"), names.toString())

            val text = profile.render()
            val own = text.substring(text.lastIndexOf("OWN THREAD-TIME")).lines()
            fun cells(name: String) = own.single { it.startsWith("$name ") }.split("|").map { it.trim() }
            assertEquals(listOf("brief1", "?", "?", "10", "?"), cells("brief1").take(5), text)
            assertEquals(listOf("unused", "0", "0%", "0", ""), cells("unused").take(5), text)
            assertTrue("never sampled:" !in text && "never called:" !in text, "a line under the table names them again: $text")

            val diff = ProfileDiff(profile, profile).render()
            assertTrue("NaN" !in diff && brief.all { diffRow(diff, it).isNotEmpty() }, diff)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** Every op is a row, so an op the new code no longer calls has 0 calls there, and not a side without it. */
    @Test
    fun `an op no longer called reads minus 100 percent in its calls`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            val before = dir.resolve("before").also { Files.createDirectories(it) }
            val after = dir.resolve("after").also { Files.createDirectories(it) }
            val tree = listOf(node("runBatch", listOf(1_000_000_000L)))
            for (i in 0..2) {
                save(before, i, tree, listOf(stat("dropped", 10L + i, 100), stat("work", 10, 10)))
                save(after, i, tree, listOf(stat("dropped", 0, 0), stat("work", 10, 10)))
            }
            val text = Profile.diff(Profile.load(before), Profile.load(after))
            val row = text.lines().single { it.startsWith("dropped ") }
            assertTrue("-100%" in row.split("|")[3], text)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `two folders diff over their runs, a change per row and a row only one side has`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            val before = dir.resolve("before").also { Files.createDirectories(it) }
            val after = dir.resolve("after").also { Files.createDirectories(it) }
            listOf(10_000_000_000L, 11_000_000_000L, 12_000_000_000L).forEachIndexed { i, t ->
                save(before, i, listOf(node("runBatch", listOf(t, t), listOf(node("gone", listOf(t / 2)), node("same", listOf(1_000_000L + i))))), span = t)
            }
            listOf(7_000_000_000L, 8_000_000_000L, 9_000_000_000L).forEachIndexed { i, t ->
                save(after, i, listOf(node("runBatch", listOf(t, t), listOf(node("same", listOf(1_000_001L - i))))), span = t)
            }
            val text = ProfileDiff(Profile.load(before), Profile.load(after)).render()
            assertTrue("before (3 runs) -> after (3 runs)" in text, text)
            val header = text.lines().first { it.startsWith("Wall time ") }
            // The interval is all that is said about how sure the change is: no mark beside it. A change that moved is,
            // in the full view, its interval's ends, by their real values, in time and in percent. Each side is a figure
            // and written by its rule: 11.0 s ±2.5 s and 8.00 s ±2.5 s are loose, their ranges.
            assertTrue("8.5..13s -> 5.5..10s" in header && Regex("""-[0-9.]+\.\.-[0-9.]+%""").containsMatchIn(header), header)
            assertTrue(text.lines().none { it.startsWith("runBatch ") && "|" !in it }, "no label singled out on the header: $text")
            assertTrue(text.lines().any { it.trim().startsWith("gone (3 -> 0 runs)") }, "a row only before had: $text")
            // `same` moved by a nanosecond either way: no direction, and small against before, so it did not move, `=`.
            val same = diffRow(text, "same")[2]
            // Its Wall's change, that is; a column whose sides are `?` has `?` for a change.
            assertTrue(same.split("|")[1].trim() == "=" && "could be noise" !in text, text)
            assertTrue("WARNINGS" !in text, text)
            assertTrue("no interval, so any" !in text, "runs on each side have their intervals: $text")
            assertTrue(text.lines().first { it.startsWith("NESTED WALL TIME") }.endsWith("each change has its 95% interval"), text)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `one run on a side prints the change with no interval and says so`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            val before = dir.resolve("before").also { Files.createDirectories(it) }
            val after = dir.resolve("after").also { Files.createDirectories(it) }
            save(before, 0, listOf(node("runBatch", listOf(10L, 10L))), span = 1_000_000_000)
            listOf(700_000_000L, 800_000_000L).forEachIndexed { i, t -> save(after, i, listOf(node("runBatch", listOf(7L, 8L))), span = t) }
            val text = ProfileDiff(Profile.load(before), Profile.load(after)).render()
            val lines = text.lines()
            assertTrue(lines[2].isEmpty() && lines[3] == "WARNINGS" && lines[4].startsWith("  Runs: only 1 in 'before', so no figure has an interval") && lines[5].isEmpty(), "a section of its own, right under the title: $text")
            val header = text.lines().first { it.startsWith("Wall time ") }
            assertTrue("-25%" in header && "?" !in header && "+-" !in header.substringAfter("-25%"), header)
            assertTrue("NaN" !in text, text)
            // Right over each table, the side named; and no heading claims an interval the change does not have.
            for (table in listOf("NESTED WALL TIME", "OWN THREAD-TIME")) {
                val at = lines.indexOfFirst { it.startsWith(table) }
                assertEquals(
                    "1 run before: the changes below have no interval, so any of them may be loose or unknown - run at least 3 times on each side to find out",
                    lines[at + 1], "right under $table: $text",
                )
                assertTrue("95% interval" !in lines[at], lines[at])
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `the few-runs line names the side, one run before two, and is absent with three runs on each side`() {
        assertEquals(listOf("1 run: the figures below have no interval, so any of them may be loose or unknown - run at least 3 times to find out"), fewRunsLines(1))
        assertEquals(listOf("2 runs: the intervals from two runs are too wide to say much - run at least 3 times"), fewRunsLines(2))
        assertEquals(emptyList(), fewRunsLines(3))
        assertTrue(fewRunsLines(1, 3).single().startsWith("1 run before: the changes below have no interval, so any of them"))
        assertTrue(fewRunsLines(3, 1).single().startsWith("1 run after: "))
        assertTrue(fewRunsLines(1, 1).single().startsWith("1 run on each side: "))
        assertEquals(listOf("2 runs after: the intervals from two runs are too wide to say much - run at least 3 times on each side"), fewRunsLines(3, 2))
        assertTrue(fewRunsLines(2, 2).single().startsWith("2 runs on each side: "))
        // One line: with a side of one run no change has an interval, which says more than the other side's two.
        assertTrue(fewRunsLines(2, 1).single().startsWith("1 run after: "))
        assertEquals(emptyList(), fewRunsLines(3, 4))
    }

    /** A long name sizes its table in a diff of one run, a diff of several and the report over runs. */
    @Test
    fun `a long name widens its column and no row goes out of line`() {
        val long = "rule:JoinPushThroughJoinRule:right".repeat(2)
        val tree = listOf(node(long, listOf(10L, 20L), listOf(node("short", listOf(5L)))))
        val ops = listOf(stat(long, 10, 10), OperationStat(1, "short", 5, 5, 0, 0, 0, 0, 5))
        val dir = Files.createTempDirectory("ticksnick")
        try {
            val before = dir.resolve("before").also { Files.createDirectories(it) }
            val after = dir.resolve("after").also { Files.createDirectories(it) }
            repeat(2) { save(before, it, tree, ops); save(after, it, tree, ops) }
            val b = Profile.load(before)
            val a = Profile.load(after)
            assertInLine(ProfileDiff(b, a).render())
            assertInLine(diffOf(b.runs[0], a.runs[0]))
            assertInLine(b.render())
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * Every report shape in both symbol sets: ASCII has nothing above 127, Unicode nothing but its six
     * symbols, and each table's bars fall in the same columns in both forms. `+-` in Unicode is one character
     * and `+-` two, so a symbol swapped after the columns were measured would break exactly this.
     */
    @Test
    fun `every report shape lines up in ASCII and in Unicode`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            fun folder(name: String, batches: List<Long>, extra: Boolean): Profile {
                val d = dir.resolve(name).also { Files.createDirectories(it) }
                batches.forEachIndexed { i, t ->
                    val children = listOf(node("left", listOf(t / 3 + i * 1_000_000L), listOf(node("inner", listOf(t / 10)))), node("right", listOf(t / 4))) +
                        if (extra) listOf(node("only", listOf(t / 5))) else emptyList()
                    save(d, i, listOf(node("runBatch", listOf(t, t), children)), listOf(stat("work", 10L + i, 1_000), stat("probe", 3L * (i + 1), 50_000)))
                }
                return Profile.load(d)
            }
            val one = folder("one", listOf(10_000_000_000L), true)
            val three = folder("three", listOf(10_000_000_000L, 11_000_000_000L, 12_000_000_000L), true)
            val other = folder("other", listOf(7_000_000_000L, 9_000_000_000L, 8_500_000_000L), false)
            val otherOne = folder("otherOne", listOf(7_000_000_000L), false)
            // Each shape in both views: the brief one sizes its columns to their figures, so it lines up by its own measure.
            val shapes: List<Pair<String, (Boolean) -> String>> = View.entries.flatMap { v ->
                listOf(
                    "one run, $v" to { u: Boolean -> one.render(u, v) },
                    "three runs, $v" to { u: Boolean -> three.render(u, v) },
                    "diff 1:1, $v" to { u: Boolean -> Profile.diff(one, otherOne, u, v) },
                    "diff 3:1, $v" to { u: Boolean -> Profile.diff(three, otherOne, u, v) },
                    "diff 3:3, $v" to { u: Boolean -> Profile.diff(three, other, u, v) },
                )
            }
            val unicodeSymbols = UNICODE_SYMBOLS.run { plusMinus + micro + arrow + dash + ellipsis + times + down + up }
                .filter { it.code > 127 }.toSet()
            var sawPlusMinus = false
            for ((what, render) in shapes) {
                val ascii = render(false)
                val unicode = render(true)
                ascii.lines().forEach { line -> assertTrue(line.all { it.code <= 127 }, "$what, ASCII: $line") }
                unicode.lines().forEach { line -> assertTrue(line.all { it.code <= 127 || it in unicodeSymbols }, "$what, Unicode: $line") }
                sawPlusMinus = sawPlusMinus || '±' in unicode
                for (text in listOf(ascii, unicode)) for (table in bars(text)) assertTrue(inLine(table), "$what: a table out of line:\n$text")
                // The check has teeth: the symbol swapped after the columns were measured breaks it.
                if ('±' in unicode) assertTrue(bars(ascii.replace("+-", "±")).any { !inLine(it) }, "$what: a late swap went unseen")
            }
            assertTrue(sawPlusMinus, "no report shape printed an interval, so the test checked nothing")
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * Every line's bars at the columns of the table's fullest line: a row whose last groups are empty stops before
     * their bars, since no bar closes an empty group, but each bar it has falls where the heading's does.
     */
    private fun inLine(table: List<List<Int>>): Boolean {
        val fullest = table.maxBy { it.size }
        return table.all { it == fullest.take(it.size) }
    }

    /** Each table's lines as the columns of their bars, one list per table. */
    private fun bars(text: String): List<List<List<Int>>> {
        val tables = mutableListOf<MutableList<List<Int>>>()
        var current: MutableList<List<Int>>? = null
        for (line in text.lines()) {
            if (line.startsWith("COARSE") || line.isBlank()) current = null
            if ('|' !in line && '+' !in line.trim().take(1)) continue
            val at = line.indices.filter { line[it] == '|' || (line[it] == '+' && line.trim().all { c -> c == '-' || c == '+' }) }
            if (at.isEmpty()) continue
            if (current == null) current = mutableListOf<List<Int>>().also { tables += it }
            current += at
        }
        return tables
    }

    /** Every table's bars fall at one column, its head and all its rows. */
    private fun assertInLine(text: String) {
        var bar = -1
        for (line in text.lines()) {
            if (line.startsWith("COARSE")) bar = -1
            if ('|' !in line) continue
            if (bar < 0) bar = line.indexOf('|')
            assertEquals(bar, line.indexOf('|'), "out of line: $line\n$text")
        }
    }

    /** A report's lines by what each is, for comparing their order and not their figures. */
    private fun shape(report: String): List<String> {
        val keys = listOf("Runs", "Wall time", "runBatch", "NESTED WALL TIME", "OWN THREAD-TIME", "Op ", "Sampled", "HOW TO READ THIS")
        return report.lines().mapNotNull { line -> keys.firstOrNull { line.startsWith("$it ") || line == it } }
    }

    @Test
    fun `a report prints the same lines for one run and for several`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            val one = dir.resolve("one").also { Files.createDirectories(it) }
            val two = dir.resolve("two").also { Files.createDirectories(it) }
            val tree = listOf(node("runBatch", listOf(1_000L, 2_000L)))
            save(one, 0, tree)
            repeat(2) { save(two, it, tree) }
            val alone = Profile.load(one).render()
            val many = Profile.load(two).render()
            assertEquals(shape(alone), shape(many))
            assertTrue("1 run of 'one'. A single run gives no figure an interval" in alone, alone)
            assertTrue("runBatch" in alone.lines().first { it.startsWith("runBatch ") }, alone)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a diff has everything a profile has`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            val before = dir.resolve("before").also { Files.createDirectories(it) }
            val after = dir.resolve("after").also { Files.createDirectories(it) }
            fun keyed(key: String) = CoarseNode(
                0, "top", 1, 1_000, 1_000, 1_000, Spans.of(listOf(1_000L)), 10, 10, LongArray(MAX_OPERATIONS + 1), 0,
                listOf(node("runBatch", listOf(100L)), node("other", listOf(100L), listOf(node("runBatch", listOf(50L))))),
                slowest = listOf(SlowExecution(key, 1_000)),
            )
            save(before, 0, listOf(keyed("was slow")))
            save(after, 0, listOf(keyed("is slow")))
            val text = ProfileDiff(Profile.load(before), Profile.load(after)).render()
            assertTrue(SHARED_HEADING in text, text)
            assertTrue(text.lines().any { it.trimStart().startsWith("runBatch (2 parents)") }, text)
            assertTrue(text.lines().any { "slowest before:" in it && "was slow" in it }, text)
            assertTrue(text.lines().any { "slowest after:" in it && "is slow" in it }, text)
            assertTrue(text.lines().any { it.startsWith("Sampled       before") }, text)
            assertTrue("HOW TO READ THIS" in text, text)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** What a run alone could say about itself reaches a profile of several, and so a diff. */
    @Test
    fun `a warning about one run reaches a profile of several`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            val folder = dir.resolve("runs").also { Files.createDirectories(it) }
            repeat(2) { RunStore.save(profile(emptyList(), listOf(stat("work", 10, 10)), stale = 5), folder.resolve("2026-10-25T16-1$it-00$RUN_EXTENSION")) }
            val text = Profile.load(folder).render()
            assertTrue(text.lines().any { it.startsWith("  ") && "of the coarse time came from tasks" in it && "(2 of 2 runs)" in it }, text)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /** A `?` on a line over the tables, with none in them, still has its key. */

    /** 1.0, 3.0 and 0.1 s: a mean of 1.37 s whose interval, ±3.6 s at three runs, reaches 0 - unknown, and so is a change from it. */
    @Test
    fun `a change from a figure not known is not known`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            val before = dir.resolve("before").also { Files.createDirectories(it) }
            val after = dir.resolve("after").also { Files.createDirectories(it) }
            fun spans(folder: Path, vararg nanos: Long) = nanos.forEachIndexed { i, span ->
                RunStore.save(profile(emptyList(), emptyList(), span = span), folder.resolve("2026-10-25T16-1$i-00$RUN_EXTENSION"))
            }
            spans(before, 1_000_000_000, 3_000_000_000, 100_000_000)
            spans(after, 1_000_000_000, 1_050_000_000, 1_100_000_000)
            assertTrue(Estimate(listOf(1.0, 3.0, 0.1)).unknown() && !Estimate(listOf(1.0, 1.05, 1.1)).unknown())
            val line = ProfileDiff(Profile.load(before), Profile.load(after)).render().lines().first { it.startsWith("Wall time") }
            assertTrue(Regex("""\?\s+\?$""").containsMatchIn(line), line)
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * A header line's change is judged once, on its percentage of before, and written in time and in percent alike.
     * 1.0, 1.1, 1.2 s against 1.06, 1.16, 1.11 s: -24..+25%, no direction and large, `?`. 10.0, 10.1, 10.2 s against
     * 10.09, 10.10, 10.14 s: -2.4..+2.6%, no direction but small, `=`. 10.0, 10.1, 10.2 s against 8.0, 8.1, 8.2 s:
     * -18..-22%, certain, a range in the full view and its middle in the brief one.
     */
    @Test
    fun `a header line's change is judged once, in time and in percent`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            fun spans(folder: Path, vararg nanos: Long) = nanos.forEachIndexed { i, span ->
                Files.createDirectories(folder)
                RunStore.save(profile(emptyList(), emptyList(), span = span), folder.resolve("2026-10-25T16-1$i-00$RUN_EXTENSION"))
            }
            fun wallLine(b: String, a: String, view: View = View.FULL) =
                ProfileDiff(Profile.load(dir.resolve(b)), Profile.load(dir.resolve(a)), view).render().lines().first { it.startsWith("Wall time") }
            spans(dir.resolve("b1"), 1_000_000_000, 1_100_000_000, 1_200_000_000)
            spans(dir.resolve("a1"), 1_060_000_000, 1_160_000_000, 1_110_000_000)
            assertTrue(Regex("""0\.85\.\.1\.3s -> 1\.11s \+-11%\s+\?\s+\?$""").containsMatchIn(wallLine("b1", "a1")), wallLine("b1", "a1"))
            spans(dir.resolve("a3"), 10_090_000_000, 10_100_000_000, 10_140_000_000)
            spans(dir.resolve("b2"), 10_000_000_000, 10_100_000_000, 10_200_000_000)
            assertTrue(Regex("""10\.1s \+-[0-9.]+% -> 10\.1s \+-[0-9.]+%\s+=\s+=$""").containsMatchIn(wallLine("b2", "a3")), wallLine("b2", "a3"))
            spans(dir.resolve("a2"), 8_000_000_000, 8_100_000_000, 8_200_000_000)
            assertTrue(Regex("""-1\.8\.\.-2\.2s\s+-18\.\.-22%$""").containsMatchIn(wallLine("b2", "a2")), wallLine("b2", "a2"))
            assertTrue(Regex("""-2\.00s\s+-20%$""").containsMatchIn(wallLine("b2", "a2", View.BRIEF)), wallLine("b2", "a2", View.BRIEF))
            withSymbols(unicode = true) {
                assertTrue(Regex("""↓-1\.8\.\.-2\.2s\s+↓-18\.\.-22%$""").containsMatchIn(wallLine("b2", "a2")), wallLine("b2", "a2"))
                assertTrue(Regex("""↓-2\.00s\s+↓-20%$""").containsMatchIn(wallLine("b2", "a2", View.BRIEF)), wallLine("b2", "a2", View.BRIEF))
            }
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    /**
     * Every figure with an interval is written by its rule, in every section and both views: the header lines' sides of a
     * diff, and the active time the own table's heading quotes. 1.0, 1.1, 1.2 s is 1.10 s ±23%, loose, its range;
     * 1.06, 1.16, 1.11 s is 1.11 s ±11%, certain, with its `+-` in the full view and without it in the brief one; 1.0, 3.0,
     * 0.1 s reaches 0, unknown, `?`. The header lines line up on the arrow whatever their sides' forms.
     */
    @Test
    fun `every figure with an interval is written by its rule, the header lines and the headings too`() {
        val dir = Files.createTempDirectory("ticksnick")
        try {
            fun spans(folder: Path, vararg nanos: Long) = nanos.forEachIndexed { i, span ->
                Files.createDirectories(folder)
                RunStore.save(profile(emptyList(), emptyList(), span = span), folder.resolve("2026-10-25T16-1$i-00$RUN_EXTENSION"))
            }
            spans(dir.resolve("loose"), 1_000_000_000, 1_100_000_000, 1_200_000_000)
            spans(dir.resolve("certain"), 1_060_000_000, 1_160_000_000, 1_110_000_000)
            spans(dir.resolve("unknown"), 1_000_000_000, 3_000_000_000, 100_000_000)
            fun diff(b: String, a: String, view: View) = ProfileDiff(Profile.load(dir.resolve(b)), Profile.load(dir.resolve(a)), view).render()
            fun line(text: String, key: String) = text.lines().first { it.startsWith(key) }
            val full = diff("loose", "certain", View.FULL)
            assertTrue("0.85..1.3s -> 1.11s +-11%" in line(full, "Wall time"), line(full, "Wall time"))
            assertTrue("0.85..1.3s -> 1.11s +-11%" in line(full, "  Active"), line(full, "  Active"))
            val brief = diff("loose", "certain", View.BRIEF)
            assertTrue(Regex("""0\.85\.\.1\.3s -> 1\.11s\s""").containsMatchIn(line(brief, "Wall time")) && "+-" !in line(brief, "Wall time"), line(brief, "Wall time"))
            assertTrue(Regex("""^Wall time\s+\? -> 1\.11s \+-11%""").containsMatchIn(line(diff("unknown", "certain", View.FULL), "Wall time")))
            // A wider side widens the column for every line, so the arrows stay one under another: the pauses' sides,
            // the same each run, are plain and short, the wall time's a range and a `+-`.
            listOf("pausedB" to listOf(1_000_000_000L, 1_100_000_000L, 1_200_000_000L), "pausedA" to listOf(1_060_000_000L, 1_160_000_000L, 1_110_000_000L))
                .forEach { (name, spans) ->
                    val folder = dir.resolve(name).also { Files.createDirectories(it) }
                    val paused = if (name == "pausedB") 50_000_000L else 40_000_000L
                    val pause = Pauses(true, paused, 1, paused, gcNanos = paused, confirmedNanos = paused)
                    spans.forEachIndexed { i, span ->
                        RunStore.save(profile(emptyList(), emptyList(), span = span, pause = pause), folder.resolve("2026-10-25T16-1$i-00$RUN_EXTENSION"))
                    }
                }
            val mixed = diff("pausedB", "pausedA", View.FULL)
            assertTrue("50.0ms -> 40.0ms" in line(mixed, "  Paused"), mixed)
            assertEquals(line(mixed, "Wall time").indexOf("->"), line(mixed, "  Paused").indexOf("->"), mixed)
            // The own table's heading quotes the active time, the header's `Active`: by the same rule.
            val report = Profile.load(dir.resolve("loose"))
            assertTrue("summed over all known threads in 0.85..1.3s of active time" in line(report.render(view = View.FULL), "OWN THREAD-TIME"), report.render(view = View.FULL))
            val certain = Profile.load(dir.resolve("certain"))
            assertTrue("summed over all known threads in 1.11s +-11% of active time" in line(certain.render(view = View.FULL), "OWN THREAD-TIME"))
            assertTrue("summed over all known threads in 1.11s of active time" in line(certain.render(view = View.BRIEF), "OWN THREAD-TIME"))
        } finally {
            dir.toFile().deleteRecursively()
        }
    }

    private fun save(dir: Path, i: Int, tree: List<CoarseNode>, ops: List<OperationStat> = listOf(stat("work", 10, 10)), span: Long = 1_000_000_000) =
        RunStore.save(profile(tree, ops, span), dir.resolve("2026-10-25T16-1$i-00$RUN_EXTENSION"))

    private fun stat(name: String, hits: Long, calls: Long) = OperationStat(0, name, hits, calls, 0, 0, 0, 0, hits)

    private fun node(name: String, durations: List<Long>, children: List<CoarseNode> = emptyList()) = CoarseNode(
        0, name, durations.size.toLong(), durations.sum(), durations.min(), durations.max(), Spans.of(durations),
        10, 10, LongArray(MAX_OPERATIONS + 1), 0, children,
    )

    private fun profile(tree: List<CoarseNode>, ops: List<OperationStat>, span: Long = 1_000_000_000, stale: Long = 0, pause: Pauses = Pauses.NONE) = Run(
        operations = ops, idleHits = 0, ticks = 1_001,
        samplingSpanNanos = span, durationNanos = span, threads = 1, pause = pause,
        staleExecutionHits = stale, coarseSampleHits = 10,
        duty = Duty(
            labelledDuty = 0.999, invisibleOffCpu = 0.0, labelledFraction = 1.0, reason = null,
            resolutionNanos = 15_625_000, windowNanos = 1_000_000_000, windows = 1, threads = 1,
            cpuNanos = 999_000_000, wallNanos = 1_000_000_000, minWindowDuty = 0.999, maxWindowDuty = 0.999,
            anomalies = 0, maxSampleNanos = 200_000,
        ),
        coarse = listOf(
            CoarseStat(0, "runBatch", 3, 3_000_000_000, 1_000_000_000, 1_000_000_000, Spans(), 10, 10, 10, 10, 10, 10, LongArray(MAX_OPERATIONS + 1))
        ),
        coarseTree = tree,
    )
}
