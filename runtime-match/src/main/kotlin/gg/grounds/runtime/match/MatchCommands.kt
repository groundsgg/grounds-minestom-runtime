package gg.grounds.runtime.match

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.CompletionStage
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory

internal sealed interface MatchAdmission {
    data object Confirmed : MatchAdmission

    data object DuplicatePending : MatchAdmission

    data class Refused(val reason: String) : MatchAdmission

    data class Hosted(val signalsReady: Boolean) : MatchAdmission
}

/**
 * This worker runs game callbacks received through the NATS subscription. A pending readiness
 * confirmation pauses its own match chain. A known or queued match has one cancel position
 * independent of the start limit.
 */
internal class MatchCommands(
    private val registry: MatchRegistry,
    private val beforeStart: () -> CompletableFuture<Boolean>,
    private val startLimit: Int = 32,
    private val admissionWait: Duration = Duration.ofSeconds(1),
    private val clock: () -> Long = System::nanoTime,
) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(MatchCommands::class.java)
    private val tails = mutableMapOf<String, CompletableFuture<Void>>()
    private val pendingCancels = mutableSetOf<String>()
    private var starts = 0
    private var closed = false
    private val worker =
        Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("match-host-commands").factory()
        )

    /** Returns an immediate decision, or null once the command owns the response. */
    @Synchronized
    fun start(
        id: String,
        onFailure: () -> Unit = {},
        work: (MatchAdmission) -> Unit,
    ): MatchAdmission? {
        if (closed || id.isBlank()) return MatchAdmission.Refused("match host unavailable")
        if (id !in tails)
            registry.replay(id)?.let {
                return it
            }
        if (starts == startLimit) {
            if (id in tails) return MatchAdmission.DuplicatePending
            return refuse(id, "match host busy")
        }
        val received = clock()
        registry.startQueued()
        starts++
        append(
            id,
            "start",
            {
                val replay = registry.replay(id)
                if (replay != null) {
                    work(replay)
                    CompletableFuture.completedFuture(null)
                } else {
                    val remaining = admissionWait.toNanos() - (clock() - received)
                    val gate =
                        if (remaining <= 0) CompletableFuture.completedFuture(false)
                        else
                            beforeStart()
                                .copy()
                                .completeOnTimeout(false, remaining, TimeUnit.NANOSECONDS)
                    gate.handleAsync(
                        { ready, _ ->
                            val allowed =
                                ready == true &&
                                    !synchronized(this) { closed } &&
                                    clock() - received < admissionWait.toNanos()
                            work(
                                if (allowed) MatchAdmission.Confirmed
                                else refuse(id, "allocation unconfirmed")
                            )
                            null
                        },
                        worker,
                    )
                }
            },
        ) { failed ->
            starts--
            registry.startProcessed()
            if (failed) onFailure()
        }
        return null
    }

    private fun refuse(id: String, reason: String): MatchAdmission {
        if (registry.refuseUnseen(id)) return MatchAdmission.Refused(reason)
        return registry.replay(id) ?: MatchAdmission.DuplicatePending
    }

    /** No game starts without space for its reply. Preserve a decision already in progress. */
    @Synchronized
    fun refuseUnanswered(id: String) {
        if (id.isNotBlank() && id !in tails) registry.refuseUnseen(id)
    }

    @Synchronized
    fun cancel(id: String, work: () -> Unit) {
        if (closed || (id !in tails && !registry.contains(id)) || !pendingCancels.add(id)) return
        append(
            id,
            "cancel",
            {
                work()
                CompletableFuture.completedFuture(null)
            },
        ) {
            pendingCancels.remove(id)
        }
    }

    private fun append(
        id: String,
        operation: String,
        work: () -> CompletionStage<Void?>,
        finished: (Boolean) -> Unit,
    ) {
        val previous = tails[id] ?: CompletableFuture.completedFuture(null)
        val next = previous.handleAsync({ _, _ -> work() }, worker).thenCompose { it }.thenAccept {}
        tails[id] = next
        next.whenComplete { _, failure ->
            if (failure != null)
                logger.error(
                    "Match command failed (matchId={}, operation={})",
                    id,
                    operation,
                    if (failure is CompletionException) failure.cause else failure,
                )
            synchronized(this) {
                finished(failure != null)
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
