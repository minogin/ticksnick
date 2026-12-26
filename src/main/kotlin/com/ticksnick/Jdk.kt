package com.ticksnick

import java.lang.reflect.Method

/** `Thread.isVirtual`, which Java has since 21: null on an older one, where no thread is virtual. */
private val isVirtualMethod: Method? = try {
    Thread::class.java.getMethod("isVirtual")
} catch (_: NoSuchMethodException) {
    null
}

/** Whether [t] is a virtual thread, on any Java from 17. By reflection: for a failure's text, not for a hook. */
internal fun isVirtual(t: Thread): Boolean = isVirtualMethod?.invoke(t) == true

/**
 * The calling thread's id. `Thread.getId`, and not `threadId`, which Java has since 19: the two are the same but for a
 * subclass of `Thread` that overrides `getId`.
 */
@PublishedApi
internal fun currentThreadId(): Long = Thread.currentThread().id
