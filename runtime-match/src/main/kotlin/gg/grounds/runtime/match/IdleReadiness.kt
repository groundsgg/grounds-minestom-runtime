package gg.grounds.runtime.match

import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import org.slf4j.LoggerFactory

/** This GameServer's Agones state, as far as [IdleReadiness] moves it. Never throws. */
interface GameServerState {
    /** Returns true once the SDK accepted the call. */
    fun ready(): Boolean

    /** Returns true once the SDK accepted the call. */
    fun allocate(): Boolean
}

/**
 * Puts a matchmade server back to `Ready` once it has hosted nothing for [grace].
 *
 * The matchmaker's allocation moves a server to `Allocated`, and nothing ever moved it back: when
 * its last match finished it sat there `Allocated` and empty for the rest of its life. Agones only
 * replaces `Ready` GameServers in a Fleet rolling update, so such a server never got a new image,
 * and the autoscaler counted it as busy.
 *
 * `Ready` costs the matchmaker nothing. Its allocation prefers `Allocated` servers with a free slot
 * but falls back to `Ready` ones with a free slot, and allocating a `Ready` server moves it
 * straight back to `Allocated`.
 *
 * **Idle** means no match is live, none is being accepted ([MatchRegistry.idle]), and the `matches`
 * counter is 0. The counter matters because allocation raises it *before* its StartMatch arrives: a
 * server at 0 live matches but 1 on the counter has players on their way.
 *
 * **The race.** An allocation can still land between reading the counter at 0 and the SDK applying
 * `ready()`, leaving the server `Ready` with a match on its way. It accepts that StartMatch as
 * usual, and [busy] moves it back to `Allocated` before the match is built, so a rolling update or
 * scale-down cannot delete it mid-match. [tick] does the same if the counter goes up while it sits
 * `Ready`, in case that StartMatch never comes.
 *
 * A push invalidates a sampled idle period. A Ready already in flight must settle and then be
 * compensated by Allocate before that push can build a round.
 */
class IdleReadiness(
    private val idle: () -> Boolean,
    /** The `matches` counter, or null when the sidecar does not say. */
    private val advertised: () -> Int?,
    private val state: GameServerState,
    private val grace: Duration,
    private val clock: () -> Long = System::nanoTime,
) {
    private val logger = LoggerFactory.getLogger(IdleReadiness::class.java)
    private var idleSince: Long? = null
    private var readied = false

    private var generation = 0L
    private var readying: CompletableFuture<Unit>? = null
    private var allocating: CompletableFuture<Boolean>? = null
    private var uncertainReady = false

    /** Synchronous compatibility entry point for callers on a worker. */
    fun busy() {
        busyAsync(Executor(Runnable::run)).join()
    }

    /** At most one Allocate in flight. Its confirmation gates new hosting after a Ready. */
    internal fun busyAsync(executor: Executor): CompletableFuture<Boolean> {
        val result = CompletableFuture<Boolean>()
        val pendingReady =
            synchronized(this) {
                generation++
                idleSince = null
                val pending = readying
                if (pending == null) {
                    allocating?.let {
                        return it
                    }
                    if (!readied && !uncertainReady) return CompletableFuture.completedFuture(true)
                    allocating = result
                }
                pending
            }
        if (pendingReady != null) return pendingReady.thenCompose { busyAsync(executor) }
        executor.execute {
            var ok = false
            try {
                ok = state.allocate()
            } finally {
                synchronized(this) {
                    if (ok) {
                        readied = false
                        uncertainReady = false
                    }
                    allocating = null
                }
                if (ok)
                    logger.info("GameServer state updated (state=Allocated, reason=match_activity)")
                result.complete(ok)
            }
        }
        return result
    }

    fun tick() {
        if (!idle()) return busy()
        val sample =
            synchronized(this) {
                if (readying != null || allocating != null) return
                val now = clock()
                val since = idleSince ?: now.also { idleSince = it }
                if (!readied && now - since < grace.toNanos()) return
                generation
            }
        val count = advertised()
        val transition = CompletableFuture<Unit>()
        val restore =
            synchronized(this) {
                if (generation != sample || readying != null || allocating != null || !idle())
                    return
                if (readied) {
                    if (count == null || count <= 0) return
                    true
                } else {
                    if (count != 0) {
                        idleSince = clock()
                        return
                    }
                    readying = transition
                    false
                }
            }
        if (restore) return busy()
        var ok = false
        try {
            ok = state.ready()
        } finally {
            synchronized(this) {
                readied = ok
                uncertainReady = !ok
                if (!ok) idleSince = clock()
                readying = null
            }
            if (ok)
                logger.info(
                    "GameServer state updated (state=Ready, graceSeconds={})",
                    grace.seconds,
                )
            transition.complete(Unit)
        }
    }

    companion object {
        const val ENABLED_ENV = "GROUNDS_MATCHMAKING_REREADY"
        const val GRACE_ENV = "GROUNDS_MATCHMAKING_REREADY_GRACE_SECONDS"
        val DEFAULT_GRACE: Duration = Duration.ofSeconds(20)

        /** The grace period, or null when [ENABLED_ENV] turns re-readying off. */
        fun graceFromEnv(getenv: (String) -> String? = System::getenv): Duration? {
            val enabled = getenv(ENABLED_ENV)?.trim()?.lowercase()
            if (enabled == "false" || enabled == "0") return null
            val seconds = getenv(GRACE_ENV)?.trim()?.toLongOrNull()?.takeIf { it >= 0 }
            return seconds?.let(Duration::ofSeconds) ?: DEFAULT_GRACE
        }
    }
}
