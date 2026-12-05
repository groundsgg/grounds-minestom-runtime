package gg.grounds.runtime.match

import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors

/**
 * This worker runs game callbacks received through the NATS subscription. A pending readiness
 * confirmation pauses its own match chain. A known or queued match has one cancel position
 * independent of the start limit.
 */
internal class MatchCommands(
    private val registry: MatchRegistry,
    private val beforeStart: () -> CompletableFuture<Boolean>,
    private val startLimit: Int = 32,
    private val admissionWait: java.time.Duration = java.time.Duration.ofSeconds(1),
    private val clock: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val tails = mutableMapOf<String, CompletableFuture<Void>>()
    private val pendingCancels = mutableSetOf<String>()
    private var starts = 0
    private var closed = false
    private val worker =
        Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("match-host-commands").factory()
        )

    sealed interface Admission {
        data object Queued : Admission

        data object Refused : Admission

        data object DuplicatePending : Admission

        data class Hosted(val signalsReady: Boolean) : Admission
    }

    @Synchronized
    fun start(id: String, work: (Boolean) -> Unit): Admission {
        if (closed || id.isBlank()) return Admission.Refused
        if (starts == startLimit) {
            if (id in tails) return Admission.DuplicatePending
            registry.liveSignalsReady(id)?.let {
                return Admission.Hosted(it)
            }
            if (!registry.refuseUnseen(id)) return Admission.DuplicatePending
            return Admission.Refused
        }
        val received = clock()
        starts++
        append(
            id,
            {
                val remaining = admissionWait.toNanos() - (clock() - received)
                val gate =
                    when {
                        registry.known(id) -> CompletableFuture.completedFuture(true)
                        remaining <= 0 -> CompletableFuture.completedFuture(false)
                        else ->
                            beforeStart()
                                .copy()
                                .completeOnTimeout(
                                    false,
                                    remaining,
                                    java.util.concurrent.TimeUnit.NANOSECONDS,
                                )
                    }
                gate.handleAsync(
                    { ready, _ ->
                        val allowed =
                            ready == true &&
                                !synchronized(this) { closed } &&
                                (registry.known(id) || clock() - received < admissionWait.toNanos())
                        if (!allowed) registry.refuseUnseen(id)
                        work(allowed)
                        null
                    },
                    worker,
                )
            },
        ) {
            starts--
        }
        return Admission.Queued
    }

    @Synchronized fun hasStarts(): Boolean = starts > 0

    @Synchronized
    fun cancel(id: String, work: () -> Unit) {
        if (closed || (id !in tails && !registry.contains(id)) || !pendingCancels.add(id)) return
        append(
            id,
            {
                work()
                CompletableFuture.completedFuture(null)
            },
        ) {
            pendingCancels.remove(id)
        }
    }

    private fun append(id: String, work: () -> CompletionStage<Void?>, finished: () -> Unit) {
        val previous = tails[id] ?: CompletableFuture.completedFuture(null)
        val next = previous.handleAsync({ _, _ -> work() }, worker).thenCompose { it }.thenAccept {}
        tails[id] = next
        next.whenComplete { _, _ ->
            synchronized(this) {
                finished()
                tails.remove(id, next)
                if (closed && tails.isEmpty()) worker.shutdown()
            }
        }
    }

    @Synchronized
    override fun close() {
        closed = true
        if (tails.isEmpty()) worker.shutdown()
    }
}
