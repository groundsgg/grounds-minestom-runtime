package gg.grounds.runtime.match

import com.sun.net.httpserver.HttpServer
import gg.grounds.grpc.match.MatchTeam
import gg.grounds.grpc.match.StartMatchReply
import gg.grounds.grpc.match.StartMatchRequest
import gg.grounds.runtime.*
import io.nats.client.Nats
import java.net.InetSocketAddress
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import net.minestom.server.event.Event
import net.minestom.server.event.EventNode
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable

@EnabledIfEnvironmentVariable(named = "RUNTIME_TEST_NATS_URL", matches = ".+")
class MatchHostNatsTest {
    @Test
    fun `real broker delivers refusal start cancel and replay while slot PATCH is held`() {
        val url = System.getenv("RUNTIME_TEST_NATS_URL")
        val sidecar =
            HttpServer.create(
                InetSocketAddress("localhost", System.getenv("AGONES_SDK_HTTP_PORT").toInt()),
                0,
            )
        val patch = CountDownLatch(1)
        val release = CountDownLatch(1)
        val threads = java.util.concurrent.CopyOnWriteArrayList<String>()
        val cancelled = CountDownLatch(1)
        sidecar.createContext("/") { exchange ->
            patch.countDown()
            release.await(5, TimeUnit.SECONDS)
            exchange.use { it.sendResponseHeaders(204, -1) }
        }
        sidecar.start()
        val handler =
            object : PreparedMatchHandler {
                override fun start(match: PushedMatch) {
                    threads.add(Thread.currentThread().name)
                    if (match.matchId == "refused") error("full")
                }

                override fun prepared(match: PushedMatch) = CompletableFuture.completedFuture(Unit)

                override fun cancel(matchId: String, reason: String) {
                    threads.add(Thread.currentThread().name)
                    cancelled.countDown()
                }
            }
        val host = MatchHostModule(handler, "task13a", url)
        val ctx =
            object : GroundsServerContext {
                override val services = MatchHostServiceTest.MapServiceRegistry()
                override val serverType = ServerType.MINIGAME
                override val environment = RuntimeEnvironment.TEST

                override fun onShutdown(action: () -> Unit) = Unit

                override fun eventNode(name: String): EventNode<Event> = error("unused")
            }
        try {
            host.install(ctx)
            host.start()
            Nats.connect(url).use { client ->
                fun push(id: String): StartMatchReply {
                    val request =
                        StartMatchRequest.newBuilder()
                            .setMatchId(id)
                            .setModeId("duel")
                            .addTeams(
                                MatchTeam.newBuilder().addPlayerIds(UUID.randomUUID().toString())
                            )
                            .build()
                    val response =
                        client.request(
                            "match.host.task13a.start",
                            request.toByteArray(),
                            Duration.ofSeconds(1),
                        )
                    return StartMatchReply.parseFrom(checkNotNull(response).data)
                }
                assertFalse(push("refused").accepted)
                assertTrue(patch.await(1, TimeUnit.SECONDS))
                assertTrue(push("played").accepted)
                client.publish(
                    "match.host.task13a.cancel",
                    """{"matchId":"played"}""".toByteArray(),
                )
                assertTrue(cancelled.await(1, TimeUnit.SECONDS))
                assertFalse(push("played").accepted)
                assertFalse(push("refused").accepted)
                assertEquals(
                    listOf("match-host-commands", "match-host-commands", "match-host-commands"),
                    threads,
                )
            }
        } finally {
            release.countDown()
            host.stop()
            sidecar.stop(0)
        }
    }
}
