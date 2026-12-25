package com.ticksnick.co

import com.ticksnick.Strand
import kotlinx.coroutines.CopyableThreadContextElement
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlin.coroutines.CoroutineContext

/**
 * Follows coroutines: put it in a scope's context, `runBlocking(TickSnick) { }` or
 * `CoroutineScope(Dispatchers.Default + TickSnick)`, and each coroutine started in that scope is a strand of its own,
 * made under the op open where it starts. The strand is mounted on whatever thread the coroutine runs on and taken
 * off when it suspends, so a coarse op open across a suspend call waits on no thread meanwhile. A fine op must not be open across one:
 * the run fails.
 */
val TickSnick: CoroutineContext.Element = CoroutineStrand(null)

/** A coroutine's strand in its context; [TickSnick] itself has none, and is only copied. */
@OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)
internal class CoroutineStrand(private val strand: Strand?) : CopyableThreadContextElement<Unit> {
    companion object Key : CoroutineContext.Key<CoroutineStrand>

    override val key: CoroutineContext.Key<*> get() = Key

    /** At a launch, on the launching thread: the new coroutine's strand, under the op open there. */
    override fun copyForChild(): CopyableThreadContextElement<Unit> = CoroutineStrand(com.ticksnick.strand())

    /** A child given [TickSnick] again, inside a coroutine that has a strand: a strand of its own all the same. */
    override fun mergeForChild(overwritingElement: CoroutineContext.Element): CoroutineContext = copyForChild()

    /** The coroutine runs on this thread, from its start or a resume. */
    override fun updateThreadContext(context: CoroutineContext) {
        strand?.mount()
    }

    /** It suspended or ended on this thread. */
    override fun restoreThreadContext(context: CoroutineContext, oldState: Unit) {
        strand?.unmount()
    }
}
