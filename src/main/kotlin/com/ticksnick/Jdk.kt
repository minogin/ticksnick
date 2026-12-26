package com.ticksnick

import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles

/** `Thread.isVirtual`, which Java has since 21: null on an older one, where no thread is virtual. */
private val isVirtualHandle: MethodHandle? = try {
    MethodHandles.lookup().unreflect(Thread::class.java.getMethod("isVirtual"))
} catch (_: NoSuchMethodException) {
    null
}

/** Whether this Java has virtual threads. */
internal val hasVirtualThreads: Boolean = isVirtualHandle != null

/** Whether [t] is a virtual thread, on any Java from 17. Asked once a thread, as its slot is made, and for a failure's text. */
internal fun isVirtual(t: Thread): Boolean = isVirtualHandle != null && isVirtualHandle.invoke(t) as Boolean

/**
 * The calling thread's id. `Thread.getId`, and not `threadId`, which Java has since 19: the two are the same but for a
 * subclass of `Thread` that overrides `getId`.
 */
@PublishedApi
internal fun currentThreadId(): Long = Thread.currentThread().id
