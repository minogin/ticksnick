package com.ticksnick

import java.lang.reflect.Method
import java.util.concurrent.atomic.AtomicReference
import org.junit.jupiter.api.extension.ExtensionContext
import org.junit.jupiter.api.extension.InvocationInterceptor
import org.junit.jupiter.api.extension.ReflectiveInvocationContext

/** Runs each test on a virtual thread of its own. Found by JUnit itself, where the build turns that on: the task `virtualTest`. */
class OnVirtualThread : InvocationInterceptor {
    override fun interceptTestMethod(
        invocation: InvocationInterceptor.Invocation<Void>, context: ReflectiveInvocationContext<Method>, extension: ExtensionContext,
    ) {
        val thrown = AtomicReference<Throwable?>()
        Thread.ofVirtual().name("test").start {
            try {
                invocation.proceed()
            } catch (e: Throwable) {
                thrown.set(e)
            }
        }.join()
        thrown.get()?.let { throw it }
    }
}
