package com.ticksnick

/**
 * The most paths of fine ops one session tells apart. Past it, time inside a path not seen before counts as its
 * nearest known outer op's.
 */
internal const val MAX_FINE_PATHS = 4096

/** How many slots the table of paths read has, a power of two, and how many it may fill. */
private const val READ_TABLE = 16384
private const val READ_TABLE_FILL = READ_TABLE / 2

/** What is kept of one path, side by side in one array: time at it or deeper, then time at it alone. See [CoarsePath.nested]. */
internal const val NEST_FIELDS = 6
internal const val NEST_HITS = 0
internal const val NEST_COVERED = 1
internal const val NEST_RUNNING = 2
internal const val NEST_OWN_HITS = 3
internal const val NEST_OWN_COVERED = 4
internal const val NEST_OWN_RUNNING = 5

/** The bits of a slot's path that hold ops. The one left over is what is left of an op that dropped out. */
internal const val PATH_ALL = Long.MAX_VALUE

/** The op furthest out that [path] can hold, or [NO_OP] when it is not full: a full one may have lost those outside it. */
internal fun outermostOfFull(path: Long): Int = ((path and PATH_ALL) ushr (PATH_BITS * (PATH_OPS - 1))).toInt() - 1

/**
 * **The paths of fine ops a session's samples were in**, each with a small id: its innermost op and the path around it.
 * An op directly inside itself is one op, so a recursive op is one path however deep it went. The sampler's own: no
 * other thread touches it while the session runs.
 */
internal class FinePaths {
    private val read = LongArray(READ_TABLE)
    private val idRead = IntArray(READ_TABLE)
    private var filled = 0

    private val ops = IntArray(MAX_FINE_PATHS)
    private val parents = IntArray(MAX_FINE_PATHS)
    private var size = 0

    /** Whether any path has one op inside another. */
    var nested = false; private set

    fun parentOf(id: Int): Int = parents[id]

    /** The id of [path], as read from a slot; -1 for no op. */
    fun idOf(path: Long): Int {
        if (path == NO_PATH) return -1
        var i = ((path * -0x61c8864680b583ebL) ushr 40).toInt() and (READ_TABLE - 1)
        while (read[i] != NO_PATH) {
            if (read[i] == path) return idRead[i]
            i = (i + 1) and (READ_TABLE - 1)
        }
        val op = innermostOf(path)
        val parent = idOf(path ushr PATH_BITS)
        val id = if (parent >= 0 && ops[parent] == op) parent else find(op, parent)
        if (filled < READ_TABLE_FILL) {
            // The outer paths may have taken the free place found above.
            while (read[i] != NO_PATH) i = (i + 1) and (READ_TABLE - 1)
            read[i] = path
            idRead[i] = id
            filled++
        }
        return id
    }

    /** The path of [op] in [parent]: known, new, or [parent] itself with no room left. An op in none always has room. */
    private fun find(op: Int, parent: Int): Int {
        for (i in 0 until size) if (ops[i] == op && parents[i] == parent) return i
        if (parent >= 0 && size >= MAX_FINE_PATHS - MAX_OPERATIONS) return parent
        ops[size] = op
        parents[size] = parent
        if (parent >= 0) nested = true
        return size++
    }

    /** The table for a run: none when no op was seen inside another. */
    fun table(): FinePathTable = if (nested) FinePathTable(ops.copyOf(size), parents.copyOf(size)) else FinePathTable.NONE
}

/** The paths of fine ops of a run, by id: each one's innermost op, and the path around it, -1 for none. See [FinePaths]. */
internal class FinePathTable(val ops: IntArray, val parents: IntArray) {
    val size: Int get() = ops.size

    /** Whether [op] was seen inside another fine op. */
    fun inside(op: Int): Boolean = ops.indices.any { ops[it] == op && parents[it] >= 0 }

    companion object {
        val NONE = FinePathTable(IntArray(0), IntArray(0))
    }
}
