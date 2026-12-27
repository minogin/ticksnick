package com.ticksnick

import java.lang.invoke.MethodHandle
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.lang.reflect.Field

/** From this Java on, `Unsafe` prints a warning to the program's console when it is used. */
private const val UNSAFE_WARNS_SINCE = 24

/** Calls of a method handle after which the JDK has made all its classes for it: it makes one more at the 127th. */
private const val ASKED_AHEAD = 200

/** What a user adds to the command line, from that Java on, to let TickSnick see which virtual threads have a platform thread. */
internal const val OPEN_JAVA_LANG = "--add-opens java.base/java.lang=ALL-UNNAMED"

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

/** The JDK's class of virtual threads, or null. */
private val virtualThreadClass: Class<*>? = if (!hasVirtualThreads) null else try {
    Class.forName("java.lang.VirtualThread")
} catch (_: ClassNotFoundException) {
    null
}

/**
 * Reads the platform thread a virtual thread is on, null for none, from the JDK's private field: `getState` says `RUNNABLE`
 * for one that runs and for one that is ready and has no platform thread alike. Null where the field cannot be read without
 * a word on the user's console, or is not there.
 */
private val carrierHandle: MethodHandle? = virtualThreadClass?.let { c ->
    try {
        val field = c.getDeclaredField("carrierThread")
        when {
            field.trySetAccessible() -> MethodHandles.lookup().unreflectGetter(field)
            Runtime.version().feature() < UNSAFE_WARNS_SINCE -> throughUnsafe(field)
            else -> null
        }
    } catch (_: ReflectiveOperationException) {
        null
    } catch (_: RuntimeException) {
        null
    }
}

private fun throughUnsafe(field: Field): MethodHandle {
    val type = Class.forName("sun.misc.Unsafe")
    val unsafe = type.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null)
    val offset = type.getMethod("objectFieldOffset", Field::class.java).invoke(unsafe, field) as Long
    val signature = MethodType.methodType(Any::class.java, Any::class.java, Long::class.javaPrimitiveType)
    val read = MethodHandles.lookup().findVirtual(type, "getObjectVolatile", signature).bindTo(unsafe)
    return MethodHandles.insertArguments(read, 1, offset)
}

/** Whether [hasPlatformThread] can tell. */
internal val tellsPlatformThread: Boolean = carrierHandle != null

/** Whether the virtual thread [t] is on a platform thread now. True where it cannot be told. */
internal fun hasPlatformThread(t: Thread): Boolean {
    val h = carrierHandle ?: return true
    if (!virtualThreadClass!!.isInstance(t)) return true
    val carrier: Any? = h.invoke(t)
    return carrier != null
}

/** How many virtual threads are on a platform thread now, which Java tells since 24, or null. */
private val mountedHandle: MethodHandle? = if (!hasVirtualThreads || tellsPlatformThread) null else try {
    @Suppress("UNCHECKED_CAST")
    val type = Class.forName("jdk.management.VirtualThreadSchedulerMXBean") as Class<java.lang.management.PlatformManagedObject>
    val bean = java.lang.management.ManagementFactory.getPlatformMXBean(type)
    MethodHandles.lookup().unreflect(type.getMethod("getMountedVirtualThreadCount")).bindTo(bean)
} catch (_: ReflectiveOperationException) {
    null
} catch (_: RuntimeException) {
    null
}

/** The virtual threads on a platform thread now, ours or not, or -1 where Java does not tell. */
internal fun mountedVirtualThreads(): Int = if (mountedHandle == null) -1 else mountedHandle.invoke() as Int

/**
 * Asks once all that the sampler asks of a virtual thread, so that its first one in a session finds the JDK's classes loaded and the
 * handles linked: that takes some 5 ms, and the tick that met it came as late.
 */
internal val virtualThreadsAsked: Boolean by lazy {
    try {
        repeat(ASKED_AHEAD) { mountedVirtualThreads() }
        if (tellsPlatformThread) {
            val builder = Thread::class.java.getMethod("ofVirtual").invoke(null)
            val never = Class.forName("java.lang.Thread\$Builder").getMethod("unstarted", Runnable::class.java).invoke(builder, Runnable { })
            repeat(ASKED_AHEAD) { hasPlatformThread(never as Thread) }
        }
        true
    } catch (_: ReflectiveOperationException) {
        false
    }
}

/**
 * The calling thread's id. `Thread.getId`, and not `threadId`, which Java has since 19: the two are the same but for a
 * subclass of `Thread` that overrides `getId`.
 */
@PublishedApi
internal fun currentThreadId(): Long = Thread.currentThread().id
