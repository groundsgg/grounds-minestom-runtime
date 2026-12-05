package gg.grounds.runtime.match

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test

class MatchCommandsTest {
    @Test
    fun `saturation preserves cancel positions and ordering while allocation is outstanding`() {
        val decrements = AtomicInteger()
        val registry =
            MatchRegistry(
                object : MatchCounters {
                    override fun decrement() {
                        decrements.incrementAndGet()
                    }

                    override fun reconcile(live: Int) = Unit
                }
            )
        val allocation = CompletableFuture<Boolean>()
        val live = PushedMatch("live", "duel", emptyList())
        val pending = live.copy(matchId = "pending")
        assertTrue(registry.accept(live) {})
        MatchCommands(registry, { allocation }, 1).use { commands ->
            val events = java.util.concurrent.CopyOnWriteArrayList<String>()
            val cancelledLive = CountDownLatch(1)
            val cancelledPending = CountDownLatch(1)
            assertEquals(
                null,
                commands.start("pending") { allowed ->
                    assertEquals(MatchAdmission.Confirmed, allowed)
                    registry.accept(pending) { events.add("start") }
                },
            )
            assertEquals(MatchAdmission.DuplicatePending, commands.start("pending") {})
            repeat(2) { assertTrue(commands.start("overflow") {} is MatchAdmission.Refused) }
            commands.cancel("pending") {
                events.add("cancel")
                registry.finish("pending")
                cancelledPending.countDown()
            }
            commands.cancel("live") {
                registry.finish("live")
                cancelledLive.countDown()
            }
            assertTrue(cancelledLive.await(1, TimeUnit.SECONDS))
            assertTrue(events.isEmpty())
            allocation.complete(true)
            assertTrue(cancelledPending.await(1, TimeUnit.SECONDS))
            assertEquals(listOf("start", "cancel"), events)
            assertEquals(3, decrements.get())
            assertEquals(0, registry.live())
        }
    }
}
