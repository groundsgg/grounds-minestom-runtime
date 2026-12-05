package gg.grounds.runtime.match

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class AgonesCountersTest {
    @Test
    fun `a held absolute correction leaves the registry available and orders subsequent releases`() {
        val requests =
            java.util.concurrent.LinkedBlockingQueue<com.sun.net.httpserver.HttpExchange>()
        val server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        server.createContext("/") { requests.add(it) }
        server.start()
        val counters = AgonesCounters(server.address.port)
        val registry = MatchRegistry(counters)
        try {
            counters.reconcile(0)
            checkNotNull(requests.poll(1, TimeUnit.SECONDS)).use { correction ->
                assertEquals(
                    """{"name":"matches","count":0}""",
                    correction.requestBody.reader().readText(),
                )
                val match = PushedMatch("live", "duel", emptyList())
                assertTrue(registry.accept(match) {})
                registry.finish("live")
                assertFalse(registry.accept(match.copy(matchId = "refused")) { error("full") })
                assertTrue(requests.isEmpty())
                correction.sendResponseHeaders(204, -1)
            }
            checkNotNull(requests.poll(1, TimeUnit.SECONDS)).use {
                assertEquals(
                    """{"name":"matches","countDiff":-2}""",
                    it.requestBody.reader().readText(),
                )
                it.sendResponseHeaders(204, -1)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `a burst behind an outstanding PATCH sends a single subsequent relative update`() {
        val requests =
            java.util.concurrent.LinkedBlockingQueue<com.sun.net.httpserver.HttpExchange>()
        val server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        server.createContext("/") { requests.add(it) }
        server.start()
        val counters = AgonesCounters(server.address.port)
        try {
            counters.decrement()
            val first = checkNotNull(requests.poll(1, TimeUnit.SECONDS))
            first.use {
                assertEquals(
                    """{"name":"matches","countDiff":-1}""",
                    it.requestBody.reader().readText(),
                )
                repeat(1000) { counters.decrement() }
                assertNull(counters.settledVersion())
                assertTrue(requests.isEmpty())
                it.sendResponseHeaders(503, -1) // Its effect at the sidecar is unknown.
            }
            checkNotNull(requests.poll(1, TimeUnit.SECONDS)).use {
                assertEquals(
                    """{"name":"matches","countDiff":-1000}""",
                    it.requestBody.reader().readText(),
                )
                it.sendResponseHeaders(204, -1)
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `partial HTTP body expires on both read and write and a timed out relative write is not retried`() {
        val patches = java.util.concurrent.atomic.AtomicInteger()
        val exchanges =
            java.util.concurrent.ConcurrentLinkedQueue<com.sun.net.httpserver.HttpExchange>()
        val server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        server.createContext("/") { exchange ->
            if (exchange.requestMethod == "PATCH") patches.incrementAndGet()
            exchanges.add(exchange)
            exchange.sendResponseHeaders(200, 10)
            exchange.responseBody.write(123)
            exchange.responseBody.flush()
        }
        server.start()
        val counters =
            AgonesCounters(server.address.port, "matches", java.time.Duration.ofMillis(200))
        try {
            counters.decrement()
            val read = CompletableFuture.supplyAsync { counters.advertised() }
            assertNull(read.get(1, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (counters.settledVersion() == null && System.nanoTime() < deadline) Thread.sleep(
                5
            )
            assertNotNull(
                counters.settledVersion(),
                "PATCH still in flight after its request deadline",
            )
            assertEquals(1, patches.get())
        } finally {
            exchanges.forEach { it.close() }
            server.stop(0)
        }
    }

    @Test
    fun `held decrement does not stall refusal subsequent start or cancel`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        server.createContext("/") { exchange ->
            started.countDown()
            release.await(5, TimeUnit.SECONDS)
            exchange.use { it.sendResponseHeaders(204, -1) }
        }
        server.start()
        try {
            val registry = MatchRegistry(AgonesCounters(server.address.port))
            val host = MatchHostService(registry) {}
            val refused = PushedMatch("first", "duel", emptyList())
            val processed =
                CompletableFuture.runAsync {
                    assertFalse(registry.accept(refused) { error("full") })
                    assertTrue(registry.accept(refused.copy(matchId = "second")) {})
                    host.cancel("second", "cancelled")
                }
            assertTrue(started.await(2, TimeUnit.SECONDS))
            processed.get(1, TimeUnit.SECONDS)
            assertEquals(0, registry.live())
        } finally {
            release.countDown()
            server.stop(0)
        }
    }
}
