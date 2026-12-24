package com.ticksnick

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The list under a table explains every form, mark and column the table shows, and nothing else. */
class KeysTest {
    private fun e(vararg v: Double) = Estimate(v.toList())
    private fun table(vararg rows: Row, runs: Int = 3) = Table(WALL_COLUMNS, rows.toList(), runs, WALL)
    private fun keys(t: Table, view: View = View.BRIEF, lenses: Set<Lens> = emptySet()) = wallKeys(t, view, lenses)

    /** The keys of the list, its headings left out. */
    private fun List<String>.signs() = filter { it.startsWith("    ") }.map { it.trim().split(Regex(" {3,}"))[0] }

    @Test
    fun `every column shown has a line and no other`() {
        val t = table(Row("run", mapOf(WALL to e(1e9, 1e9, 1e9)), 3))
        for ((view, lenses) in listOf(View.BRIEF to emptySet(), View.BRIEF to setOf(Lens.CONCURRENCY), View.FULL to emptySet())) {
            val shown = shownIn(view, WALL_COLUMNS, lenses).map { it.name }
            val all = keys(t, view, lenses).signs()
            assertEquals(shown.toSet(), all.toSet() - "3.4", "$view $lenses")
            assertEquals(all.size, all.toSet().size, "a line twice: $all")
        }
        val own = Table(OWN_COLUMNS, listOf(Row("run", mapOf(THREAD_TIME to e(1e9, 1e9, 1e9)), 3)), 3, THREAD_TIME)
        assertEquals(OWN_COLUMNS.map { it.name }.toSet(), ownKeys(own, View.FULL, emptySet(), "").signs().toSet() - "3.4")
    }

    @Test
    fun `a form has a line only where a figure is written in it`() {
        fun forms(vararg v: Double) = keys(table(Row("run", mapOf(WALL to e(*v)), 3))).signs().filter { it in setOf("3.4", "2.2..7.0", "<1%", "?") }
        assertEquals(listOf("3.4"), forms(100e6, 101e6, 102e6))
        assertEquals(listOf("2.2..7.0"), forms(100e6, 120e6, 140e6))
        assertEquals(listOf("?"), forms(1e6, 100e6, 300e6))
        val small = Row("op", mapOf(WALL to e(1e6, 1e6, 1e6), PARENT_SHARE to e(0.1, 0.1, 0.1)), 3)
        assertTrue("<1%" in keys(table(Row("run", mapOf(WALL to e(1e9, 1e9, 1e9)), 3, children = listOf(small)))).signs())
    }

    @Test
    fun `one run has no line on a certain figure`() {
        assertFalse("3.4" in keys(table(Row("run", mapOf(WALL to e(1e9)), 1), runs = 1)).signs())
    }

    @Test
    fun `a mark has a line only where a row has it`() {
        val marks = setOf("op", "> op", "- op", "> unlabelled", "- off thread", "- unlabelled", "- paused", "(2 of 3 runs)")
        fun of(vararg children: Row) = keys(table(Row("run", mapOf(WALL to e(1e9, 1e9, 1e9)), 3, children = children.toList()))).signs().filter { it in marks }
        val f = mapOf(WALL to e(1e8, 1e8, 1e8))
        assertEquals(emptyList(), of())
        assertEquals(listOf("op"), of(Row("a", f, 3)))
        assertEquals(listOf("> op"), of(Row("a", f, 3, forked = true)))
        assertEquals(listOf("- op"), of(Row("a", f, 3, own = true)))
        assertEquals(listOf("- unlabelled"), of(Row(UNLABELLED_ROW, f, 3, own = true)))
        assertEquals(listOf("> unlabelled"), of(Row(UNLABELLED_ROW, f, 3, own = true, forked = true)))
        assertEquals(listOf("- off thread", "(2 of 3 runs)"), of(Row(OFF_THREAD_ROW, f, 2, own = true)))
    }

    @Test
    fun `a diff's list explains its changes and marks both sides, and only what it prints`() {
        fun side(wall: Double, runs: Int, vararg children: Row) = Table(WALL_COLUMNS, listOf(Row("run", mapOf(WALL to e(wall, wall * 1.01, wall * 1.02)), 3, children = children.toList())), runs, WALL)
        fun list(b: Table, a: Table) = wallKeys(
            DiffText(b, a, paired(b.rows, a.rows), emptyList(), "T", "Op", 10, WALL, View.BRIEF), View.BRIEF, emptySet(),
        ).signs()
        val f = mapOf(WALL to e(1e8, 1e8, 1e8))
        val halved = list(side(2e9, 3, Row("gone", f, 3, forked = true)), side(1e9, 3))
        assertTrue("-40%" in halved, "$halved")
        assertTrue("> op" in halved && "(3 -> 0 runs)" in halved, "a row only before has: $halved")
        for (sign in listOf("=", "?", "-20..-36%", "pp", "op")) assertFalse(sign in halved, "$sign in $halved")
        assertTrue("=" in list(side(1e9, 3), side(1e9, 3)))
        assertFalse("-40%" in list(side(2e9, 1), side(1e9, 3)), "a side of one run gives a change no interval")
    }
}
