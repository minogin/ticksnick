package com.ticksnick

/**
 * Tells a virtual thread the execution it was started in, so that its ops are forks of it with no `strand()` in the
 * code. A thread's value is its [OpSlot], or, until it has one, the execution its starter was inside.
 *
 * **Virtual threads alone take it up.** One is started for one task, so the op that started it is the op that wants
 * the work. A pool's platform thread is started in the op of its first task and works for others ever after.
 *
 * A thread started with inheritance switched off, `inheritInheritableThreadLocals(false)`, is under nothing.
 */
internal class StartedIn : InheritableThreadLocal<Any?>() {

    /** Runs on the starting thread, in the new one's constructor. */
    override fun childValue(parentValue: Any?): Any? = when (parentValue) {
        is OpSlot -> parentValue.executionOpaque()
        // A starter with no slot opened nothing: a virtual one passes on what it was started in, a platform one nothing.
        is Execution -> if (isVirtual(Thread.currentThread())) parentValue else null
        else -> null
    }

    /** The execution the calling thread was started in, if it is a virtual thread, or null. */
    fun ofThisThread(): Execution? = if (isVirtual(Thread.currentThread())) get() as? Execution else null
}
