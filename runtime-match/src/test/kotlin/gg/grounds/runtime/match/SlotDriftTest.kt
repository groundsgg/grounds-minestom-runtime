package gg.grounds.runtime.match

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class SlotDriftTest {
    @Test
    fun `a reclaimed allocation with the same match ID waits for two stable drift observations`() {
        val patches = LinkedBlockingQueue<String>()
        val count = AtomicInteger(1)
        val server = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        server.createContext("/") { exchange ->
            exchange.use {
                if (it.requestMethod == "GET") {
                    val bytes = """{"count":${count.get()}}""".toByteArray()
                    it.sendResponseHeaders(200, bytes.size.toLong())
                    it.responseBody.write(bytes)
                } else {
                    val body = it.requestBody.reader().readText()
                    patches.add(body)
                    if ("countDiff" in body) count.decrementAndGet() else count.set(0)
                    it.sendResponseHeaders(204, -1)
                }
            }
        }
        server.start()
        try {
            val counters = AgonesCounters(server.address.port)
            val registry = MatchRegistry(counters)
            var waiting = false
            var clock = 0L
            val drift = SlotDrift(registry, counters, { waiting }, clock = { clock })
            val match = PushedMatch("reclaimed", "duel", emptyList())
            assertFalse(registry.accept(match) { error("full") })
            assertEquals("""{"name":"matches","countDiff":-1}""", patches.poll(1, TimeUnit.SECONDS))
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
            while (counters.settledVersion() == null && System.nanoTime() < deadline) Thread.sleep(
                5
            )
            assertNotNull(counters.settledVersion())
            count.incrementAndGet() // A genuinely new Agones allocation, indistinguishable on the
            // wire.
            assertFalse(registry.accept(match) {})
            drift.check()
            waiting = true
            drift.check()
            waiting = false
            drift.check()
            drift.check() // A fixed-rate scheduler can catch up back-to-back after a pause.
            assertTrue(patches.isEmpty())
            clock = TimeUnit.MINUTES.toNanos(1)
            drift.check()
            assertEquals("""{"name":"matches","count":0}""", patches.poll(1, TimeUnit.SECONDS))
        } finally {
            server.stop(0)
        }
    }
}
