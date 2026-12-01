@file:OptIn(ExperimentalCoroutinesApi::class, DelicateCoroutinesApi::class)

package com.ticksnick.co

import com.ticksnick.COROUTINE
import com.ticksnick.Context
import com.ticksnick.OpSlot
import com.ticksnick.Profiler
import com.ticksnick.StrandName
import com.ticksnick.code
import com.ticksnick.mount
import com.ticksnick.takeOff
import kotlinx.coroutines.CopyableThreadContextElement
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import java.lang.invoke.MethodHandles
import java.lang.invoke.VarHandle
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

/** The class kotlinx gives each coroutine in its debug mode, with the number the debugger and thread names show. */
private const val DEBUG_ID_CLASS = "kotlinx.coroutines.CoroutineId"

/**
 * Makes TickSnick follow coroutines: each coroutine started with this in its context gets a context of
 * its own, which goes onto a thread when the coroutine resumes there and comes off when it suspends. A
 * label opened in a coroutine closes in it, whichever thread it ends on, and the coroutines it starts
 * are placed under the label open where they were started.
 *
 * Add it once where coroutines start; every coroutine started under it has it too:
 * ```
 * runBlocking(Profiler.Coroutines) { ... }
 * val scope = CoroutineScope(Dispatchers.IO + Profiler.Coroutines)
 * ```
 * A coroutine started without it is not followed: a label open across one of its suspensions fails the
 * run. A fine op must close before its coroutine suspends.
 */
@Suppress("UnusedReceiverParameter")
val Profiler.Coroutines: CoroutineContext.Element
    get() = Followed.TEMPLATE

/**
 * One coroutine's element, holding its context; or, with no context, the template that only makes them.
 * kotlinx copies an element into each coroutine it starts ([copyForChild]), on the starting thread, and
 * calls it as the coroutine resumes on a thread ([updateThreadContext]) and as it suspends or ends there
 * ([restoreThreadContext]).
 */
internal class Followed private constructor(
    /** This coroutine's context; null for the template. */
    private val context: Context?,
) : CopyableThreadContextElement<OpSlot?>, StrandName, (Throwable?) -> Unit {

    companion object Key : CoroutineContext.Key<Followed> {
        /** What `Profiler.Coroutines` is: it runs no coroutine, it makes each one's own element. */
        @JvmField
        val TEMPLATE = Followed(null)

        /** Numbers for coroutines named in a failure outside kotlinx's debug mode, given as they are named. */
        private val numbers = AtomicInteger()

        private val ENDED: VarHandle = MethodHandles.lookup().findVarHandle(Followed::class.java, "ended", Int::class.javaPrimitiveType)
    }

    init {
        context?.strand = this
    }

    override val key: CoroutineContext.Key<Followed> get() = Key

    /** The coroutine's job, kept at its first resume, read after each suspension to catch its end. */
    private var job: Job? = null

    /** The coroutine's own coroutine context, kept at its first resume, for its name in a failure. */
    private var coroutine: CoroutineContext? = null

    /** A completion handler is on the job: it finished its body, or was cancelled, and its end waits. */
    private var hooked = false

    /** 1 once the context has ended. Set once: a late thread letting the coroutine go may see the end too. */
    @Volatile
    private var ended = 0

    /** TickSnick's number for it, given when a failure first names it; 0 until then. */
    private var number = 0

    /** A new coroutine's element, made on the thread starting it: its context is placed under what that thread is inside. */
    override fun copyForChild(): CopyableThreadContextElement<OpSlot?> = Followed(Context(COROUTINE, Profiler.currentExecution()))

    /** A coroutine started with this again, where its parent has it already: the same, a context of its own. */
    override fun mergeForChild(overwritingElement: CoroutineContext.Element): CoroutineContext = copyForChild()

    /** The coroutine resumes on this thread: its context goes on. The slot it went on, for [restoreThreadContext]. */
    override fun updateThreadContext(context: CoroutineContext): OpSlot? {
        val c = this.context ?: return null
        if (job == null) {
            job = context[Job]
            coroutine = context
        }
        val slot = Profiler.slot()
        return if (slot.mount(c, byMount = true)) slot else null
    }

    /** The coroutine suspended or finished on this thread: its context comes off, and ends if the coroutine has. */
    override fun restoreThreadContext(context: CoroutineContext, oldState: OpSlot?) {
        val c = this.context ?: return
        oldState?.takeOff(c, byMount = true, suspending = true)
        val j = job ?: return
        if (j.isCompleted) invoke(null)
        else if (!j.isActive && !hooked) {
            // Done but waiting for its children, or cancelled: it ends when the job completes.
            hooked = true
            j.invokeOnCompletion(this)
        }
    }

    /** The coroutine's end: whatever its context opened must be closed by now. Once. */
    override fun invoke(cause: Throwable?) {
        if (ENDED.compareAndSet(this, 0, 1)) context!!.finish(byEnd = false)
    }

    /** `coroutine#5 launched in 'resolve'`: see [describeCoroutine]. */
    override fun describe(): String {
        val where = context?.bottom?.let { "launched in ${code(Profiler.coarseNameOf(it.type))}" } ?: "launched outside any op"
        return "${describeCoroutine(coroutine) { if (number == 0) number = numbers.incrementAndGet(); number }} $where"
    }
}

/**
 * How a failure names a coroutine: in kotlinx's debug mode by kotlinx's own number, as the debugger and
 * the thread's name show it, `coroutine#5`, or `coroutine 'fetch#5'` with a `CoroutineName`; otherwise
 * by TickSnick's [number], `coroutine #2`, or `coroutine 'fetch' #2`.
 */
internal fun describeCoroutine(coroutine: CoroutineContext?, number: () -> Int): String {
    val name = coroutine?.get(CoroutineName)?.name
    val id = coroutine?.let(::debugId)
    return when {
        id != null && name != null -> "coroutine ${code("$name#$id")}"
        id != null -> "coroutine#$id"
        name != null -> "coroutine ${code(name)} #${number()}"
        else -> "coroutine #${number()}"
    }
}

/**
 * kotlinx's number for the coroutine, which it gives only in its debug mode; null outside it. Read from
 * its element's text, `CoroutineId(5)`, so a failure costs no reflection on the thread that raises it.
 */
private fun debugId(coroutine: CoroutineContext): Long? =
    coroutine.fold<Long?>(null) { found, e ->
        found ?: if (e.javaClass.name != DEBUG_ID_CLASS) null else e.toString().substringAfter('(').substringBefore(')').toLongOrNull()
    }
