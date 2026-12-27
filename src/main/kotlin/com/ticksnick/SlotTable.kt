package com.ticksnick

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReferenceArray

/**
 * Slots by index, for the sampler to walk: [room] of them, the first under the index [base].
 *
 * Not a `CopyOnWriteArrayList`: that copies the whole array on every add and every remove, so
 * a process that creates threads in bulk pays O(n) per thread and O(n²) over the run. An
 * `AtomicReferenceArray` gives the same safe publication - each element is a volatile read
 * and write - while registration and release are a single store. It is made a chunk of [SLOT_CHUNK] at a time, as
 * indexes are first handed out, and a chunk made stays.
 *
 * Indexes are recycled: a pool that creates and destroys threads for the life of a process would otherwise use up the
 * room. **A thread past [room] has no index and is not in the walk at all**, and the report says how many such
 * threads there were - see [Run.untrackedSlots]: a bounded, stated blind spot in place of an unbounded walk, which
 * would corrupt every number rather than one.
 */
internal class SlotTable(private val base: Int, private val room: Int) {
    private val chunks = AtomicReferenceArray<AtomicReferenceArray<OpSlot?>?>((room + SLOT_CHUNK - 1) / SLOT_CHUNK)
    private val free = ConcurrentLinkedQueue<Int>()
    private val next = AtomicInteger(0)

    /** One past the highest index ever set, so the walk skips the tail it has never used. Only ever rises. */
    private val ceiling = AtomicInteger(base)

    /** An index for a slot, or -1 when there is no room. */
    fun take(): Int = free.poll() ?: next.getAndIncrement().let { if (it < room) base + it else -1 }

    /** Hands [i] to the next thread that arrives. After [remove], so that the walk is not still reading its slot. */
    fun giveBack(i: Int) {
        free.add(i)
    }

    /** Threads that found no room. */
    fun refused(): Int = (next.get() - room).coerceAtLeast(0)

    fun ceiling(): Int = ceiling.get()

    /** The slot at [i], or null if that index is free right now. */
    fun get(i: Int): OpSlot? {
        val k = i - base
        return chunks.get(k / SLOT_CHUNK)?.get(k % SLOT_CHUNK)
    }

    fun set(i: Int, s: OpSlot) {
        val k = i - base
        val at = k / SLOT_CHUNK
        val chunk = chunks.get(at) ?: AtomicReferenceArray<OpSlot?>(SLOT_CHUNK).let { if (chunks.compareAndSet(at, null, it)) it else chunks.get(at)!! }
        chunk.set(k % SLOT_CHUNK, s)
        // Raised after the slot is published, never before, so the sampler cannot read a null
        // inside the range it has been told to walk. A loop and not getAndUpdate: a lambda's class
        // is made at its first call, which may come in the middle of a session (see loadAhead).
        while (true) {
            val c = ceiling.get()
            if (i < c || ceiling.compareAndSet(c, i + 1)) break
        }
    }

    /** Takes [s] out of the walk; false if it is not at [i] any more. */
    fun remove(i: Int, s: OpSlot): Boolean {
        val k = i - base
        return chunks.get(k / SLOT_CHUNK)?.compareAndSet(k % SLOT_CHUNK, s, null) ?: false
    }
}
