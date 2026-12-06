package gg.grounds.runtime.match

import com.sun.net.httpserver.HttpServer
import gg.grounds.grpc.match.MatchTeam
import gg.grounds.grpc.match.StartMatchRequest
import gg.grounds.runtime.*
import io.nats.client.impl.NatsMessage
import java.net.InetSocketAddress
import java.time.Duration
import java.util.UUID
import java.util.concurrent.*
import java.util.concurrent.atomic.AtomicInteger
import java.util.logging.*
import net.minestom.server.event.Event
import net.minestom.server.event.EventNode
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource

class MatchAdmissionTest {
    private val counters =
        object : MatchCounters {
            override fun decrement() = Unit

            override fun reconcile(live: Int) = Unit
        }

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `a queued or hosted local admission at reservation invalidates the absolute patch`(
        queued: Boolean
    ) {
        val patches = LinkedBlockingQueue<String>()
        val sidecar = HttpServer.create(InetSocketAddress("localhost", 0), 0)
        sidecar.createContext("/") { exchange ->
            exchange.use {
                if (it.requestMethod == "GET") {
                    val body = """{"count":1}""".toByteArray()
                    it.sendResponseHeaders(200, body.size.toLong())
                    it.responseBody.write(body)
                } else {
                    patches.add(it.requestBody.reader().readText())
                    it.sendResponseHeaders(204, -1)
                }
            }
        }
        sidecar.start()
        try {
            val client = AgonesCounters(sidecar.address.port)
            val registry = MatchRegistry(client)
            val waiting = CompletableFuture<Boolean>()
            val commands = MatchCommands(registry, { waiting })
            val settled = client.settledVersion()
            var sampled = false
            val drift =
                SlotDrift(
                    registry,
                    client,
                    clock = {
                        if (!sampled) {
                            sampled = true
                            0L
                        } else {
                            if (queued) assertNull(commands.start("queued") {})
                            else registry.accept(PushedMatch("admitted", "duel", emptyList())) {}
                            Duration.ofMinutes(1).toNanos()
                        }
                    },
                )
            drift.check()
            drift.check()
            try {
                assertEquals(if (queued) 0 else 1, registry.live())
                assertEquals(settled, client.settledVersion(), "stale correction reserved a PATCH")
                assertTrue(patches.isEmpty())
            } finally {
                waiting.complete(true)
                commands.close()
            }
        } finally {
            sidecar.stop(0)
        }
    }

    @Test
    fun `expiry during a replay cannot authorize a fresh handler`() {
        var clock = 0L
        val registry =
            MatchRegistry(counters, null, retention = Duration.ofNanos(10), clock = { clock })
        registry.refuseUnseen("old")
        val ran = CompletableFuture<Boolean>()
        val gates = AtomicInteger()
        MatchCommands(
                registry,
                {
                    gates.incrementAndGet()
                    CompletableFuture.completedFuture(false)
                },
                clock = { 0 },
            )
            .use { commands ->
                val admission =
                    commands.start("old") { allowed ->
                        clock = 10L
                        ran.complete(
                            allowed == MatchAdmission.Confirmed &&
                                registry.accept(PushedMatch("old", "duel", emptyList())) {}
                        )
                    }
                clock = 10L
                if (admission == null) assertFalse(ran.get(1, TimeUnit.SECONDS))
                else assertTrue(admission is MatchAdmission.Refused)
                assertFalse(registry.contains("old"))
                assertEquals(0, registry.live())
                val fresh = CompletableFuture<MatchAdmission>()
                assertNull(commands.start("old") { fresh.complete(it) })
                assertTrue(fresh.get(1, TimeUnit.SECONDS) is MatchAdmission.Refused)
                assertEquals(1, gates.get())
            }
    }

    @Test
    fun `a held malformed reply does not occupy its receive callback`() {
        val host = module()
        val entered = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        try {
            val callback =
                CompletableFuture.runAsync {
                    host.respond(message(byteArrayOf(-1))) { _, _ ->
                        entered.countDown()
                        unblock.await(3, TimeUnit.SECONDS)
                    }
                }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            callback.get(500, TimeUnit.MILLISECONDS)
        } finally {
            unblock.countDown()
            host.stop()
        }
    }

    @Test
    fun `the public module registry requires Allocate confirmation after Ready`() {
        val calls = AtomicInteger()
        val readiness =
            IdleReadiness(
                { true },
                { 0 },
                object : GameServerState {
                    override fun ready() = true

                    override fun allocate(): Boolean {
                        calls.incrementAndGet()
                        return false
                    }
                },
                Duration.ZERO,
            )
        val host = module(readiness)
        try {
            readiness.tick()
            assertFalse(host.matches.accept(PushedMatch("direct", "duel", emptyList())) {})
            assertEquals(1, calls.get())
        } finally {
            host.stop()
        }
    }

    @Test
    fun `a successful Allocate arriving after direct finish cannot start a world`() {
        val allocating = CountDownLatch(1)
        val confirm = CountDownLatch(1)
        val readiness =
            IdleReadiness(
                { true },
                { 0 },
                object : GameServerState {
                    override fun ready() = true

                    override fun allocate(): Boolean {
                        allocating.countDown()
                        return confirm.await(5, TimeUnit.SECONDS)
                    }
                },
                Duration.ZERO,
            )
        val host = module(readiness)
        val starts = AtomicInteger()
        val match = PushedMatch("direct", "duel", emptyList())
        try {
            readiness.tick()
            val accepted =
                CompletableFuture.supplyAsync {
                    host.matches.accept(match) { starts.incrementAndGet() }
                }
            assertTrue(allocating.await(1, TimeUnit.SECONDS))
            host.matches.finish(match.matchId)
            confirm.countDown()
            assertFalse(accepted.get(1, TimeUnit.SECONDS))
            assertEquals(0, starts.get())
            assertEquals(0, host.matches.live())
        } finally {
            confirm.countDown()
            host.stop()
        }
    }

    @Test
    fun `a lost accepted reply is diagnosed once and a replay keeps the hosted round`() {
        val starts = AtomicInteger()
        val host = module(handler = { starts.incrementAndGet() })
        val failure = IllegalStateException("test writer closed")
        val logs = LinkedBlockingQueue<LogRecord>()
        val capture =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    if (record.thrown === failure) logs.add(record)
                }

                override fun flush() = Unit

                override fun close() = Unit
            }
        val logger = Logger.getLogger("gg.grounds.runtime.match")
        logger.addHandler(capture)
        val sent = CountDownLatch(1)
        try {
            val data = request("reply-lost")
            host.respond(message(data)) { _, _ ->
                sent.countDown()
                throw failure
            }
            assertTrue(sent.await(1, TimeUnit.SECONDS))
            val log = logs.poll(500, TimeUnit.MILLISECONDS)
            assertNotNull(log, "publish failure was invisible")
            assertTrue(log.message.contains("matchId=reply-lost"))
            assertTrue(log.message.contains("operation=publish"))
            val replay = CompletableFuture<ByteArray>()
            host.respond(message(data)) { _, reply -> replay.complete(reply) }
            assertTrue(
                gg.grounds.grpc.match.StartMatchReply.parseFrom(replay.get(1, TimeUnit.SECONDS))
                    .accepted
            )
            assertEquals(1, starts.get())
            assertTrue(logs.isEmpty())
        } finally {
            logger.removeHandler(capture)
            host.stop()
        }
    }

    @Test
    fun `a blocked writer reserves accepted replies and refuses excess work before hosting`() {
        val starts = AtomicInteger()
        val host = module(handler = { starts.incrementAndGet() })
        val blocked = CountDownLatch(1)
        val unblock = CountDownLatch(1)
        val replayReplies = CountDownLatch(63)
        val rejected = AtomicInteger()
        val overflow = LinkedBlockingQueue<LogRecord>()
        val capture =
            object : Handler() {
                override fun publish(record: LogRecord) {
                    if (
                        record.message.contains("matchId=excess") &&
                            record.message.contains("writer_unavailable")
                    )
                        overflow.add(record)
                }

                override fun flush() = Unit

                override fun close() = Unit
            }
        val logger = Logger.getLogger("gg.grounds.runtime.match")
        logger.addHandler(capture)
        try {
            assertTrue(
                host.matches.accept(PushedMatch("hosted", "duel", emptyList())) {
                    starts.incrementAndGet()
                }
            )
            val live = message(request("hosted"))
            host.respond(live) { _, _ ->
                blocked.countDown()
                unblock.await(3, TimeUnit.SECONDS)
            }
            assertTrue(blocked.await(1, TimeUnit.SECONDS))
            repeat(63) { host.respond(live) { _, _ -> replayReplies.countDown() } }
            host.respond(message(request("excess"))) { _, _ -> rejected.incrementAndGet() }
            assertNotNull(overflow.poll(1, TimeUnit.SECONDS))
            assertEquals(1, host.matches.live())
            unblock.countDown()
            assertTrue(replayReplies.await(2, TimeUnit.SECONDS))
            val replay = CompletableFuture<ByteArray>()
            host.respond(message(request("excess"))) { _, bytes -> replay.complete(bytes) }
            assertFalse(
                gg.grounds.grpc.match.StartMatchReply.parseFrom(replay.get(1, TimeUnit.SECONDS))
                    .accepted
            )
            assertEquals(0, rejected.get())
            assertEquals(1, starts.get())
        } finally {
            unblock.countDown()
            logger.removeHandler(capture)
            host.stop()
        }
    }

    private fun request(id: String) =
        StartMatchRequest.newBuilder()
            .setMatchId(id)
            .setModeId("duel")
            .addTeams(MatchTeam.newBuilder().addPlayerIds(UUID.randomUUID().toString()))
            .build()
            .toByteArray()

    private fun message(data: ByteArray) =
        NatsMessage.builder().subject("match.host.test.start").replyTo("reply").data(data).build()

    private fun module(readiness: IdleReadiness? = null, handler: MatchHandler = MatchHandler {}) =
        MatchHostModule(handler, "test").also { host ->
            host.install(
                object : GroundsServerContext {
                    override val services = MatchHostServiceTest.MapServiceRegistry()
                    override val serverType = ServerType.MINIGAME
                    override val environment = RuntimeEnvironment.TEST

                    override fun onShutdown(action: () -> Unit) = Unit

                    override fun eventNode(name: String): EventNode<Event> = error("unused")
                },
                AgonesCounters(1),
                readiness,
            )
        }
}
