package gg.grounds.runtime.match

import gg.grounds.grpc.match.StartMatchReply
import gg.grounds.grpc.match.StartMatchRequest
import gg.grounds.runtime.PlayerPrefetch
import java.util.UUID
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.Semaphore
import org.slf4j.LoggerFactory

/**
 * Turns a [StartMatchRequest] the matchmaker pushed at this server into a [PushedMatch] and hands
 * it to [MatchRegistry.accept].
 *
 * Transport-free on purpose: [MatchHostModule] owns the NATS subscription and only ever asks this
 * class the one question. That the exchange is request-reply rather than a fire-and-forget event is
 * the whole point — the reply is what the matchmaker uses to decide whether to route the players
 * here or put them back on the queue, so a match nobody answered for has to end up back in the
 * queue rather than nowhere.
 *
 * Which is also why [startMatch] always returns a reply and never throws: a thrown exception leaves
 * the matchmaker unable to tell "refused" from "lost".
 */
class MatchHostService
internal constructor(
    private val registry: MatchRegistry,
    private val handler: MatchHandler,
    private val timeline: RuntimeMatchTimeline?,
    /** Where a [PreparedMatchHandler]'s rounds are reported ready; null: never wait for them. */
    private val readySignal: MatchReadySignal? = null,
    /** Runs the ready signal, which blocks on HTTP; never the dispatcher or the tick. */
    private val signalling: Executor = Executor { task -> Thread.ofVirtual().start(task) },
    private val preparationLimit: Int = 32,
    private val prefetches: () -> List<PlayerPrefetch> = { emptyList() },
) {
    constructor(registry: MatchRegistry, handler: MatchHandler) : this(registry, handler, null)

    private val logger = LoggerFactory.getLogger(MatchHostService::class.java)

    /** Covers waiting for the world and the complete HTTP signal, including its bounded retries. */
    private val preparations = Semaphore(preparationLimit)

    fun startMatch(request: StartMatchRequest): StartMatchReply =
        startMatch(request, PushHeaders.NONE)

    internal fun startMatch(
        request: StartMatchRequest,
        headers: PushHeaders,
        allocationConfirmed: Boolean = false,
    ): StartMatchReply {
        if (request.matchId.isBlank()) return reply(accepted = false, reason = "missing match id")
        val teams = request.teamsList
        if (teams.all { it.playerIdsList.isEmpty() }) {
            registry.refuseUnseen(request.matchId)
            return reply(accepted = false, reason = "empty roster")
        }

        val roster =
            try {
                teams.map { team -> team.playerIdsList.map(UUID::fromString) }
            } catch (e: IllegalArgumentException) {
                registry.refuseUnseen(request.matchId)
                return reply(accepted = false, reason = "malformed player id")
            }

        val match = PushedMatch(request.matchId, request.modeId, roster, request.mapAddress)
        val signalsReady =
            request.waitForReady && handler is PreparedMatchHandler && readySignal != null
        val prepared = if (signalsReady) CompletableFuture<Unit>() else null
        var reserved = false
        var traced = false
        val accepted =
            registry.accept(
                match,
                {
                    traced = timeline?.pushed(match, headers) == true
                    if (prepared != null) {
                        check(preparations.tryAcquire()) { "match preparation capacity exhausted" }
                        reserved = true
                    }
                    prefetch(match)
                    handler.start(match)
                },
                signalsReady,
                allocationConfirmed,
            ) {
                prepared?.cancel(false)
            }
        if (traced) timeline?.accepted(match.matchId, accepted)
        if (reserved) {
            if (accepted)
                watchPreparation(handler as PreparedMatchHandler, match, checkNotNull(prepared))
            else preparations.release()
        }
        val confirmed = if (accepted) registry.liveSignalsReady(match.matchId) else null
        return if (confirmed != null) {
            reply(accepted = true, reason = "", signalsReady = confirmed)
        } else {
            logger.debug("Match hosting refused (matchId={})", match.matchId)
            reply(accepted = false, reason = "match host refused the match")
        }
    }

    /**
     * Before the handler: the matchmaker routes the players here as soon as this answers, and a
     * game's start() can take seconds. A prefetch that throws costs nothing but the log line.
     */
    private fun prefetch(match: PushedMatch) {
        val players = match.teams.flatten()
        for (prefetch in prefetches()) {
            try {
                prefetch.prefetch(players, "match ${match.matchId}")
            } catch (e: Exception) {
                logger.warn("Player prefetch failed for match {}", match.matchId, e)
            }
        }
    }

    /**
     * Reports [match] ready once [handler] has prepared it. A round that failed to get ready, or
     * that the matchmaker no longer routes (it gave up in the meantime), is cancelled here.
     */
    private fun watchPreparation(
        handler: PreparedMatchHandler,
        match: PushedMatch,
        gate: CompletableFuture<Unit>,
    ) {
        gate.whenCompleteAsync(
            { _, error ->
                try {
                    if (gate.isCancelled || !registry.owns(match)) return@whenCompleteAsync
                    val ok = error == null
                    timeline?.prepared(match.matchId, ok)
                    val routed =
                        readySignal?.send(
                            match.matchId,
                            ok,
                            error?.let { it.message ?: it.javaClass.simpleName } ?: "",
                        )
                    if (!ok) cancel(match.matchId, "preparation failed", match)
                    else if (routed == false)
                        cancel(match.matchId, "the matchmaker gave it up", match)
                } finally {
                    preparations.release()
                }
            },
            signalling,
        )
        try {
            handler.prepared(match).whenComplete { _, error ->
                if (error == null) gate.complete(Unit) else gate.completeExceptionally(error)
            }
        } catch (t: Throwable) {
            gate.completeExceptionally(t)
        }
    }

    fun cancel(matchId: String, reason: String) = cancel(matchId, reason, null)

    private fun cancel(matchId: String, reason: String, expected: PushedMatch?) {
        registry.retire(matchId, expected) {
            try {
                (handler as? PreparedMatchHandler)?.cancel(matchId, reason)
            } catch (e: Exception) {
                logger.error("Match cancellation failed (matchId={})", matchId, e)
            } finally {
                timeline?.finished(matchId)
            }
        }
    }

    private fun reply(
        accepted: Boolean,
        reason: String,
        signalsReady: Boolean = false,
    ): StartMatchReply =
        StartMatchReply.newBuilder()
            .setAccepted(accepted)
            .setReason(reason)
            .setSignalsReady(signalsReady)
            .build()
}
