package com.ticksnick

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** When threads wait for a core: more of them ran or were ready to run than there are cores for. */
class CoreShortageTest {

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
            // Not sampling: the test stopped it itself.
        }
        Profiler.reclaimDeadSlots()
    }

    @Volatile
    private var sink = 0L

    private val processors = Runtime.getRuntime().availableProcessors()

    private fun spinFor(millis: Long) {
        val until = System.nanoTime() + millis * 1_000_000
        var s = sink or 1L
        while (System.nanoTime() < until) for (i in 0 until 256) s = s * 31 + i
        sink = s
    }

    /** A session in which [threads] threads run [body] in the coarse op [name]. */
    private fun session(name: String, threads: Int, body: () -> Unit): Run {
        val op = Profiler.registerCoarse(name)
        Profiler.start(wait = WaitStrategy.SPIN)
        val go = CountDownLatch(1)
        val all = (1..threads).map { thread { go.await(); op(op) { body() } } }
        go.countDown()
        all.forEach { it.join() }
        return Profiler.stop()
    }

    private fun Run.shortageText(): String? = warnings().firstOrNull { it.kind == Kind.CORES_SHORT }?.text()

    @Test
    fun `threads that compute, three times the cores, are short of cores, and the op is named`() {
        val p = session("short.compute", processors * 3) { spinFor(1_200) }
        assertTrue(p.shortOfCores > 0.5, "short of cores ${p.shortOfCores} of the time")
        val text = p.shortageText() ?: error("no warning at ${p.shortOfCores}")
        assertTrue("mostly in `short.compute`" in text && "the ${processors - 1} there are" in text, text)
        assertTrue("threads waited for a core " in p.render(), p.render())
    }

    @Test
    fun `threads that sleep, three times the cores, want none`() {
        val p = session("short.sleep", processors * 3) { Thread.sleep(700) }
        assertTrue(p.shortOfCores < SHORT_OF_CORES_MIN_SHARE, "short of cores ${p.shortOfCores} of the time")
        assertEquals(null, p.shortageText())
    }

    /** The JVM calls a thread in a socket read ready to run. */
    @Test
    fun `threads that wait for a reply on a socket, three times the cores, want none`() {
        ServerSocket(0, 1_000, InetAddress.getLoopbackAddress()).use { server ->
            val clients = (1..processors * 3).map { Socket(server.inetAddress, server.localPort) }
            val accepted = clients.map { server.accept() }
            thread { Thread.sleep(1_200); accepted.forEach { it.close() } }
            val next = java.util.concurrent.atomic.AtomicInteger()
            val p = session("short.socket", clients.size) { clients[next.getAndIncrement()].getInputStream().read() }
            clients.forEach { it.close() }
            assertTrue(p.shortOfCores < SHORT_OF_CORES_MIN_SHARE, "short of cores ${p.shortOfCores} of the time")
            assertEquals(null, p.shortageText())
        }
    }

    /** With this test's own thread, which waits, as many threads as the sampler leaves cores for. */
    @Test
    fun `as many threads as there are cores for them are not short`() {
        if (processors < 3) return
        val p = session("short.fits", processors - 1) { spinFor(700) }
        assertTrue(p.shortOfCores < SHORT_OF_CORES_MIN_SHARE, "short of cores ${p.shortOfCores} of the time")
    }

    @Test
    fun `the process must have used the cores while they were short`() {
        assertTrue(coresWereUsed(cpuNanos = 800, shortNanos = 100, processors = 8))
        assertTrue(coresWereUsed(cpuNanos = 600, shortNanos = 100, processors = 8))
        assertFalse(coresWereUsed(cpuNanos = 599, shortNanos = 100, processors = 8))
    }

    @Test
    fun `a saved run keeps it, and one saved without it says nothing`() {
        val p = session("short.saved", processors * 3) { spinFor(700) }
        val file = Files.createTempFile("short", ".run")
        try {
            RunStore.save(p, file)
            val back = RunStore.load(file)
            assertEquals(p.shortOfCores, back.shortOfCores)
            assertEquals(p.shortageText(), back.shortageText())
            Files.write(file, Files.readAllLines(file).filter { !it.startsWith("short.") })
            val old = RunStore.load(file)
            assertTrue(old.shortOfCores.isNaN())
            assertFalse("waited for a core" in old.render())
        } finally {
            Files.delete(file)
        }
    }
}
