package gg.grounds.runtime.match

import com.google.protobuf.InvalidProtocolBufferException
import gg.grounds.grpc.match.StartMatchReply
import gg.grounds.grpc.match.StartMatchRequest
import gg.grounds.modules.get
import gg.grounds.runtime.GroundsModule
import gg.grounds.runtime.GroundsServerContext
import gg.grounds.runtime.playerPrefetches
import io.micrometer.core.instrument.MeterRegistry
import io.micrometer.core.instrument.composite.CompositeMeterRegistry
import io.nats.client.Connection
import io.nats.client.Dispatcher
import io.nats.client.Message
import io.nats.client.Nats
import io.nats.client.Options
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import org.slf4j.LoggerFactory

/**
 * Answers the matchmaker's StartMatch over NATS request-reply, on the one subject that names this
 * server: `match.host.<gameServerName>.start`.
 *
 * Request-reply rather than an event, because the matchmaker cannot act on the push until it knows
 * the answer: an accepted match means it routes the players here, a refused one means they go back
 * on the queue. A published event would tell it neither.
 *
 * Deliberately ships with no `META-INF/services` SPI provider. `GroundsModuleProvider.create()` is
 * no-arg, but this module needs the game's own [MatchHandler] to build arenas with, so it cannot be
 * auto-discovered like other modules — the gamemode constructs `MatchHostModule(myHandler)` itself
 * in its own provider.
 */
class MatchHostModule(
    private val handler: MatchHandler,
    // Agones names the pod after the GameServer it created, so `HOSTNAME` inside that pod is
    // literally the GameServer name the matchmaker allocated and is now addressing. The explicit
    // override exists for runs that are not a GameServer pod at all.
    private val serverName: String? =
        System.getenv("GROUNDS_MATCH_HOST_NAME") ?: System.getenv("HOSTNAME"),
    private val natsUrl: String = System.getenv("NATS_URL") ?: DEFAULT_NATS_URL,
) : GroundsModule {
    override val id: String = "grounds.match-host"

    private val logger = LoggerFactory.getLogger(MatchHostModule::class.java)
    private lateinit var service: MatchHostService
    private lateinit var counters: AgonesCounters
    private var connection: Connection? = null
    private var dispatcher: Dispatcher? = null
    private var drift: ScheduledExecutorService? = null
    private val replies = MatchReplies()
    private lateinit var commands: MatchCommands
    private lateinit var slotDrift: SlotDrift
    private var readiness: IdleReadiness? = null
    private var tracing: MatchTracing? = null
    private lateinit var recorder: RuntimeMatchTimeline

    /** So the gamemode can call [MatchRegistry.finish] when a match ends. */
    lateinit var matches: MatchRegistry
        private set

    /** Where the gamemode reports its own marks: map loaded, players joined, round started. */
    lateinit var timeline: MatchTimeline
        private set

    override fun install(ctx: GroundsServerContext) {
        val counters = AgonesCounters()
        val readiness =
            IdleReadiness.graceFromEnv()?.let { grace ->
                IdleReadiness(
                    { matches.idle() },
                    counters::advertised,
                    AgonesGameServerState(),
                    grace,
                )
            }
        install(ctx, counters, readiness)
    }

    internal fun install(
        ctx: GroundsServerContext,
        counters: AgonesCounters,
        readiness: IdleReadiness?,
    ) {
        this.counters = counters
        // The runtime's registry when its metrics endpoint is on; otherwise one that records into
        // nothing, so the timeline still logs and traces.
        val meters = ctx.services.get<MeterRegistry>() ?: CompositeMeterRegistry()
        val tracer = MatchTracing.fromEnv().also { tracing = it }.tracer
        recorder = RuntimeMatchTimeline(meters, tracer)
        timeline = recorder
        this.readiness = readiness
        val beforeStart = {
            readiness?.busyAsync { task -> Thread.ofVirtual().name("match-reallocate").start(task) }
                ?: java.util.concurrent.CompletableFuture.completedFuture(true)
        }
        // Public synchronous accept is a worker API. An NATS command already awaits the same
        // gate asynchronously while its queue reservation prevents the server going idle.
        matches =
            MatchRegistry(counters, recorder) {
                check(beforeStart().join()) { "GameServer allocation unconfirmed" }
            }
        commands = MatchCommands(matches, beforeStart)
        slotDrift = SlotDrift(matches, counters)
        // Looked up per push, so a module installed after this one still gets the roster.
        service =
            MatchHostService(
                matches,
                handler,
                recorder,
                // A server that does not know its own name cannot be addressed by the matchmaker
                // at all (see subscribe), so it has nothing to report either.
                readySignal =
                    serverName?.takeIf { it.isNotBlank() }?.let { HttpMatchReadySignal(it) },
            ) {
                ctx.services.playerPrefetches()
            }
    }

    override fun start() {
        subscribe()

        drift =
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "match-slot-drift").apply { isDaemon = true }
            }
        drift?.scheduleAtFixedRate(
            ::correctDrift,
            DRIFT_INTERVAL_SECONDS,
            DRIFT_INTERVAL_SECONDS,
            TimeUnit.SECONDS,
        )
        drift?.scheduleAtFixedRate(
            ::expireTimelines,
            DRIFT_INTERVAL_SECONDS,
            DRIFT_INTERVAL_SECONDS,
            TimeUnit.SECONDS,
        )
        readiness?.let { readiness ->
            drift?.scheduleAtFixedRate(
                { idleCheck(readiness) },
                READINESS_INTERVAL_SECONDS,
                READINESS_INTERVAL_SECONDS,
                TimeUnit.SECONDS,
            )
        }
    }

    private fun idleCheck(readiness: IdleReadiness) {
        try {
            readiness.tick()
        } catch (e: Exception) {
            logger.warn("Idle readiness check failed", e)
        }
    }

    /** Forgets the timelines of matches nothing ever finished, so they cannot pile up. */
    private fun expireTimelines() {
        try {
            recorder.expire()
        } catch (e: Exception) {
            logger.warn("Match timeline expiry failed", e)
        }
    }

    /**
     * A server that cannot work out its own name must not subscribe at all. The subject carries the
     * addressing, so guessing one wrong would silently answer another server's StartMatch and take
     * matches meant for it.
     */
    private fun subscribe() {
        if (serverName.isNullOrBlank()) {
            logger.error(
                "Neither GROUNDS_MATCH_HOST_NAME nor HOSTNAME is set; not accepting matches"
            )
            return
        }
        val connection = connect() ?: return
        val subject = "match.host.$serverName.start"
        this.connection = connection
        val cancelSubject = "match.host.$serverName.cancel"
        dispatcher =
            connection.createDispatcher().also {
                it.subscribe(subject) { message -> respond(message, connection::publish) }
                it.subscribe(cancelSubject) { message -> cancel(message) }
            }
        logger.info("MatchHost listening on {} and {}", subject, cancelSubject)
    }

    /**
     * A broker that is down leaves this server running without a responder rather than refusing to
     * boot: the matchmaker still falls back to gRPC for one release, and a gamemode that will not
     * start is worse than one that cannot be given matches.
     */
    private fun connect(): Connection? =
        try {
            val builder = Options.Builder().server(natsUrl).connectionName("$id/$serverName")
            // The projected SA token as the NATS bearer, re-read per (re)connect so kubelet
            // rotation is picked up. Absent file means no token, which is right for local runs.
            val tokenPath = Path.of(System.getenv("GROUNDS_TOKEN_FILE") ?: DEFAULT_TOKEN_FILE)
            if (Files.exists(tokenPath)) {
                builder.tokenSupplier { Files.readString(tokenPath).trim().toCharArray() }
            }
            Nats.connect(builder.build())
        } catch (e: Exception) {
            logger.error("Failed to connect to NATS at {}; not accepting matches", natsUrl, e)
            null
        }

    internal fun respond(message: Message, publish: (String, ByteArray) -> Unit) {
        val replyTo = message.replyTo
        if (replyTo == null) {
            logger.warn("Dropping a StartMatch with no reply subject; there is nobody to answer")
            return
        }
        val request =
            try {
                StartMatchRequest.parseFrom(message.data)
            } catch (e: InvalidProtocolBufferException) {
                // Refuse out loud rather than let the parse throw out of the dispatcher.
                // A throw here publishes nothing, so the matchmaker waits out its whole
                // deadline and then reads a contract mismatch as a server that went quiet
                // — the one failure it has no way to tell apart from a lost message.
                logger.error("Unparseable StartMatch on {}", message.subject, e)
                reserveReply("unknown")?.publish { publish(replyTo, refusal("malformed request")) }
                return
            }
        val id = request.matchId
        val reply =
            reserveReply(id)
                ?: run {
                    commands.refuseUnanswered(id)
                    return
                }
        fun complete(admission: MatchAdmission) {
            val response =
                when (admission) {
                    MatchAdmission.Confirmed ->
                        service
                            .startMatch(request, headers(message), allocationConfirmed = true)
                            .toByteArray()
                    is MatchAdmission.Refused -> refusal(admission.reason)
                    is MatchAdmission.Hosted ->
                        StartMatchReply.newBuilder()
                            .setAccepted(true)
                            .setSignalsReady(admission.signalsReady)
                            .build()
                            .toByteArray()
                    MatchAdmission.DuplicatePending -> {
                        reply.abandon()
                        logger.warn(
                            "Match reply omitted (matchId={}, operation=publish, reason=decision_pending)",
                            id,
                        )
                        return
                    }
                }
            reply.publish { publish(replyTo, response) }
        }
        commands.start(id, reply::abandon, ::complete)?.let(::complete)
    }

    private fun reserveReply(id: String): MatchReplies.Reply? {
        val reservation = replies.reserve(id)
        if (reservation == null)
            logger.warn(
                "Match reply omitted (matchId={}, operation=publish, reason=writer_unavailable)",
                id,
            )
        return reservation
    }

    private fun refusal(reason: String) =
        StartMatchReply.newBuilder().setReason(reason).build().toByteArray()

    /**
     * The matchmaker gave a prepared round up before its players came: `{"matchId": "...",
     * "reason": "timeout|cancelled|failed"}`. Fire-and-forget; nothing to answer.
     */
    private fun cancel(message: Message) {
        try {
            val body = String(message.data, Charsets.UTF_8)
            val matchId = CANCEL_MATCH_ID.find(body)?.groupValues?.get(1)
            if (matchId.isNullOrBlank()) {
                logger.warn("Dropping a match cancel without a matchId on {}", message.subject)
                return
            }
            val reason = CANCEL_REASON.find(body)?.groupValues?.get(1) ?: "cancelled"
            commands.cancel(matchId) { service.cancel(matchId, "matchmaker: $reason") }
        } catch (e: Exception) {
            logger.error("Failed to handle a match cancel on {}", message.subject, e)
        }
    }

    /**
     * The timeline's NATS headers. A service-match that predates them sends none, which leaves the
     * stages they feed unrecorded rather than refusing the match.
     */
    private fun headers(message: Message): PushHeaders {
        val headers = message.headers ?: return PushHeaders.NONE
        return PushHeaders.parse(
            traceparent = headers.getFirst(PushHeaders.TRACEPARENT),
            enqueuedAt = headers.getFirst(PushHeaders.ENQUEUED_AT),
            formedAt = headers.getFirst(PushHeaders.FORMED_AT),
        )
    }

    private fun correctDrift() {
        try {
            slotDrift.check()
        } catch (e: Exception) {
            logger.warn("Match slot reconciliation failed (serverName={})", serverName, e)
        }
    }

    override fun stop() {
        drift?.shutdownNow()
        drift = null
        dispatcher?.let { connection?.closeDispatcher(it) }
        dispatcher = null
        if (::commands.isInitialized) commands.close()
        replies.close()
        connection?.close()
        connection = null
        tracing?.close()
        tracing = null
    }

    private companion object {
        const val DEFAULT_NATS_URL = "nats://nats.nats.svc.cluster.local:4222"
        const val DEFAULT_TOKEN_FILE = "/var/run/secrets/grounds/token"
        const val DRIFT_INTERVAL_SECONDS = 60L
        const val READINESS_INTERVAL_SECONDS = 5L
        val CANCEL_MATCH_ID = Regex("\"matchId\"\\s*:\\s*\"([^\"]+)\"")
        val CANCEL_REASON = Regex("\"reason\"\\s*:\\s*\"([^\"]*)\"")
    }
}
