package com.ticksnick

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse.BodyHandlers
import java.util.concurrent.Executor
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

private const val REQUESTS = 2_000
private const val AT_ONCE = 100
private const val QUERIES = 3
private const val QUERY_MS = 10L
private const val ROWS = 20

/** The least of a request that its queries' waits are: the rest is work, and waiting for a core. */
private const val MOSTLY_WAITS = 0.5

/**
 * **A real server and a real client over sockets**, the JDK's own, the requests handled on a pool of platform threads, on a virtual
 * thread each, and by callbacks that block no thread. The same labels in all three read the same tree and counts.
 */
class HttpServerTest {

    private val request = Profiler.registerCoarse("http-request")
    private val query = Profiler.registerCoarse("http-query")
    private val row = Profiler.registerFine("http-row")

    @AfterTest
    fun stopSampling() {
        try {
            Profiler.stop()
        } catch (_: IllegalStateException) {
        }
    }

    private val rows = AtomicLong()

    private fun render(): ByteArray {
        val out = StringBuilder()
        repeat(ROWS) { op(row) { rows.incrementAndGet(); repeat(200) { i -> out.append(i) } } }
        return out.toString().toByteArray()
    }

    private fun reply(exchange: HttpExchange, body: ByteArray) {
        exchange.sendResponseHeaders(200, body.size.toLong())
        exchange.responseBody.use { it.write(body) }
    }

    private fun blocking(exchange: HttpExchange) = op(request) {
        repeat(QUERIES) { op(query) { Thread.sleep(QUERY_MS) } }
        reply(exchange, render())
    }

    private val timer = Executors.newScheduledThreadPool(2)

    private fun callbacks(exchange: HttpExchange, pool: Executor) {
        val s = strand(null)
        s.open(request)
        fun next(left: Int) {
            if (left == 0) {
                s.mount { reply(exchange, render()) }
                s.close(request)
                return
            }
            s.open(query)
            timer.schedule({ s.close(query); pool.execute { next(left - 1) } }, QUERY_MS, TimeUnit.MILLISECONDS)
        }
        next(QUERIES)
    }

    /** Serves the requests on [pool], each by [handle], and gives the run once every reply has arrived. */
    private fun serve(pool: ExecutorService, handle: (HttpExchange) -> Unit): Run {
        val server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), AT_ONCE)
        server.executor = pool
        server.createContext("/") { handle(it) }
        server.start()
        val client = HttpClient.newHttpClient()
        val ask = HttpRequest.newBuilder(URI("http://127.0.0.1:${server.address.port}/")).build()
        try {
            fun load(requests: Int) {
                val room = Semaphore(AT_ONCE)
                val ok = AtomicLong()
                repeat(requests) {
                    room.acquire()
                    client.sendAsync(ask, BodyHandlers.ofByteArray()).whenComplete { r, _ -> if (r?.statusCode() == 200) ok.incrementAndGet(); room.release() }
                }
                room.acquire(AT_ONCE)
                assertEquals(requests.toLong(), ok.get(), "replies")
                // The client has the last reply a moment before the server's op closes.
                Thread.sleep(50)
            }
            load(AT_ONCE)
            rows.set(0)
            Profiler.start()
            load(REQUESTS)
            return Profiler.stop()
        } finally {
            server.stop(0)
            pool.shutdown()
            timer.shutdown()
        }
    }

    private fun check(run: Run, offThread: Boolean) {
        assertEquals(null, run.failure)
        assertEquals(listOf("http-request"), run.coarseTree.map { it.name })
        val r = run.coarseTree.single()
        val q = r.children.single()
        assertEquals(REQUESTS.toLong(), r.count)
        assertEquals(REQUESTS.toLong() * QUERIES, q.count)
        assertEquals(rows.get(), r.calls[row.id], "rows rendered in requests")
        assertEquals(rows.get(), run.operations.first { it.name == "http-row" }.calls)
        val spent = q.spanSumNanos.toDouble()
        val off = q.offOwnTicks * run.sampleNanos
        val blocked = (q.ownFine.sum() - q.ownFineRunning.sum()) * run.sampleNanos
        assertTrue((if (offThread) off else blocked) in spent * 0.95..spent * 1.05, "queries: ${spent / 1e6} ms, off thread ${off / 1e6}, blocked ${blocked / 1e6}")
        assertTrue(spent > MOSTLY_WAITS * r.spanSumNanos, "queries are ${spent / r.spanSumNanos} of the requests")
        val wrong = run.warnings().map { it.kind }
            .filter { it in setOf(Kind.STALE_TIME, Kind.THREADS_UNSAMPLED, Kind.COARSE_OPEN_AT_END, Kind.FINE_WAITED, Kind.COARSE_NOT_IN_TREE) }
        assertTrue(wrong.isEmpty(), run.render())
    }

    @Test
    fun `a pool of platform threads`() = check(serve(Executors.newFixedThreadPool(AT_ONCE), ::blocking), offThread = false)

    @Test
    fun `a virtual thread for each request`() {
        needsVirtualThreads()
        check(serve(Executors.newVirtualThreadPerTaskExecutor(), ::blocking), offThread = true)
    }

    @Test
    fun `callbacks that block no thread`() {
        val pool = Executors.newFixedThreadPool(4)
        check(serve(pool) { callbacks(it, pool) }, offThread = true)
    }
}
