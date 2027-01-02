package com.ticksnick

import jdk.jfr.Event
import jdk.jfr.Name
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile
import java.nio.file.Files
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals

/** How long each part of the program runs, in milliseconds: long enough for several ticks to see it. */
private const val PART_MS = 20L

/**
 * How long the program runs on after its parts, in milliseconds: past the sampler's once-a-second work, the
 * duty cycle's window and the reclaiming of dead threads' slots.
 */
private const val TAIL_MS = 2_200L

/** Every this many ticks one is held back, for what a late tick does. */
private const val HELD_EVERY = 10L

/** How long a held tick waits past its due, in nanoseconds: well past half a step, so it counts as late. */
private const val HELD_NANOS = 3_000_000L

/** Threads of the pool that hands strands between its threads. */
private const val POOL_THREADS = 4

/** Prefix of the threads the program starts, so their loads can be told from the JVM's and TickSnick's own. */
private const val PROGRAM_THREAD = "load-ahead-"

/**
 * **A session loads no class on the sampler, and the program loads no TickSnick class**: a JVM can take
 * tens of milliseconds to load one class while threads are busy, and a sampler stuck that long mid-walk
 * reads executions opened since its tick began as open for the whole tick. So `start()` loads what the
 * session needs. Its own JVM: a class another test loaded first would hide a miss.
 *
 * The program runs every kind of work the sampler reads, each part for a few ticks: ops nested on one
 * thread, fine ops in every form, strands on threads, handed between threads, waiting on no thread with
 * children, closed on no thread, a thread that ends, and a collection; then work on for two seconds, for what
 * the sampler does once a second. Every tenth tick is held back, so the program's parts meet late ticks too.
 */
class LoadAheadTest {

    /**
     * Where the session's program starts and ends, in the recording: JFR stamps it with the clock it stamps the
     * class loads with. `Instant.now()` read beside them let a load made inside `start()` fall after it.
     */
    @Name("com.ticksnick.LoadAheadTest.Edge")
    class Edge : Event()

    private val batch = Profiler.registerCoarse("la-batch")
    private val work = Profiler.registerCoarse("la-work")
    private val query = Profiler.registerCoarse("la-query")
    private val step = Profiler.registerFine("la-step")
    private val part = Profiler.registerFine("la-part")

    @Volatile
    private var sink: Long = 0

    private fun spin(ms: Long) {
        val until = System.nanoTime() + ms * 1_000_000
        var s = sink or 1L
        while (System.nanoTime() < until) s = s * 31 + 7
        sink = s
    }

    private fun program() {
        op(batch) {
            op(work) { op(step) { spin(PART_MS) } }
            op(work) { op(step) { op(part) { spin(PART_MS) } } }
            strand().mount { op(step) { op(part) { spin(PART_MS) } } }
            enterFine(step)
            spin(1)
            exitFine(step)
            Profiler.fine(step).use { spin(1) }
            enter(query)
            spin(1)
            exit(query)

            val waiting = List(8) { strand().also { s -> s.open(query); s.mount { op(work) { spin(1) } } } }
            // The scope form, as Java and a coroutine element mount a strand; an op around a future's reply.
            waiting[0].mount().use { op(work) { spin(1) } }
            strand().opAsync(query) { CompletableFuture.supplyAsync { spin(1) } }.join()
            spin(PART_MS)
            for (s in waiting) s.close(query)

            val pool = Executors.newFixedThreadPool(POOL_THREADS) { r -> Thread(r, PROGRAM_THREAD + "pool") }
            val handed = List(16) { strand() }
            // Each round waits for the one before: a strand works on one thread at a time.
            repeat(4) {
                val done = CountDownLatch(handed.size)
                for (s in handed) pool.execute { s.op(work) { op(step) { spin(1) } }; done.countDown() }
                done.await()
            }
            pool.shutdown()
            pool.awaitTermination(1, TimeUnit.SECONDS)

            val other = strand()
            other.open(query)
            thread(name = PROGRAM_THREAD + "closer") { other.close(query) }.join()

            thread(name = PROGRAM_THREAD + "ends") { op(work) { spin(PART_MS) } }.join()
            if (Runtime.version().feature() >= 21) {
                // One that works, waits, and has a fine op alone; and more of them than there are cores.
                Thread.startVirtualThread { op(work) { spin(PART_MS); Thread.sleep(PART_MS); op(step) { spin(1) } } }.join()
                Thread.startVirtualThread { op(step) { spin(PART_MS) } }.join()
                List(4 * Runtime.getRuntime().availableProcessors()) { Thread.startVirtualThread { op(work) { spin(1); Thread.yield(); spin(1) } } }.forEach { it.join() }
            }
            System.gc()
            op(work) { spin(TAIL_MS) }
        }
    }

    @Test
    fun `a session loads no class on the sampler, and no TickSnick class on the program's threads`() {
        val recording = Recording()
        recording.enable("jdk.ClassLoad").withThreshold(Duration.ZERO).withStackTrace()
        recording.enable("jdk.ClassDefine").withStackTrace()
        recording.enable(Edge::class.java)
        val first = Edge()
        val last = Edge()
        recording.start()
        holdTick = { k -> if (k % HELD_EVERY == 0L) HELD_NANOS else 0L }
        Profiler.start()
        first.commit()
        program()
        last.commit()
        Profiler.stop()
        holdTick = null
        recording.stop()
        val file = Files.createTempFile("load-ahead", ".jfr")
        try {
            recording.dump(file)
            val events = RecordingFile.readAllEvents(file)
            val edges = events.filter { it.eventType.name == Edge::class.java.getAnnotation(Name::class.java).value }.map { it.startTime }.sorted()
            assertEquals(2, edges.size, "the program's start and end in the recording")
            val loads = events
                .filter { it.eventType.name != Edge::class.java.getAnnotation(Name::class.java).value }
                .filter { it.startTime >= edges[0] && it.startTime <= edges[1] }
                .mapNotNull { e ->
                    val thread = e.thread?.javaName ?: return@mapNotNull null
                    val field = if (e.hasField("loadedClass")) "loadedClass" else "definedClass"
                    val name = e.getClass(field)?.name ?: return@mapNotNull null
                    val program = thread == "Test worker" || thread.startsWith(PROGRAM_THREAD)
                    val ours = name.startsWith("com.ticksnick.") && !name.startsWith(LoadAheadTest::class.java.name)
                    // On the program's threads, only a class made anew: before Java 21 a `ClassLoad` is also a loaded class
                    // looked up by its loader, at each class's first use in the program.
                    val made = e.eventType.name == "jdk.ClassDefine"
                    if (!(thread == "sampler" || program && ours && made)) return@mapNotNull null
                    // Where the class is first needed: the innermost TickSnick frame.
                    val at = e.stackTrace?.frames?.firstOrNull { f -> f.method.type.name.startsWith("com.ticksnick.") && "\$\$" !in f.method.type.name }
                    "$name on $thread" + (at?.let { f -> ", at ${f.method.type.name.substringAfterLast('.')}.${f.method.name}:${f.lineNumber}" } ?: "")
                }
                .distinct()
            assertEquals(emptyList(), loads, "classes loaded during the session")
        } finally {
            Files.deleteIfExists(file)
            recording.close()
        }
    }
}
