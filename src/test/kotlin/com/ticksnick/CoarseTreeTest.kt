package com.ticksnick

import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** How long a thread waits for a tree before it is let go: long enough for its loop to be compiled. */
private const val HELD_MS = 500L

/** The trees virtual threads share: one thread at a time in each. */
class CoarseTreeTest {

    @Test
    fun `a tree is one thread's until it is let go`() {
        val tree = CoarseTree(0)
        assertTrue(tree.claim())
        assertFalse(tree.claim(), "claimed twice")
        tree.free()
        assertTrue(tree.claim(), "still claimed once let go")
    }

    /** However long it waited: its look at whether the tree is free must be made anew each time round. */
    @Test
    fun `a thread that waits for a tree gets it once it is let go`() {
        val tree = CoarseTree(0)
        assertTrue(tree.claim())
        val waiting = thread(isDaemon = true) { tree.whole { it.count++ } }
        Thread.sleep(HELD_MS)
        assertTrue(waiting.isAlive, "did not wait")
        tree.free()
        waiting.join(10 * HELD_MS)
        assertFalse(waiting.isAlive, "still waits for a tree that is free")
        assertTrue(tree.root.count == 1L)
    }
}
