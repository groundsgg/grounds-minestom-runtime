package gg.grounds.runtime.match

import java.time.Duration
import java.util.concurrent.CompletableFuture
import org.slf4j.LoggerFactory

/** Hosting ownership and recent terminal match IDs for this GameServer process. */
class MatchRegistry
internal constructor(
    private val counters: MatchCounters,
    private val timeline: MatchTimeline?,
    private val capacity: Int = 256,
    private val terminalCapacity: Int = 4096,
    private val retention: Duration = Duration.ofMinutes(10),
    private val clock: () -> Long = System::nanoTime,
    private val onAccepting: () -> Unit = {},
) {
    constructor(counters: MatchCounters) : this(counters, null)

    private class Entry(
        val match: PushedMatch,
        val signalsReady: Boolean,
        val onRetired: () -> Unit,
    ) {
        val accepted = CompletableFuture<Boolean>()
    }

    private val logger = LoggerFactory.getLogger(MatchRegistry::class.java)
    private val active = mutableMapOf<String, Entry>()
    private val terminal = linkedMapOf<String, Long>()
    private var revision = 0L
    private var releasing = 0

    fun accept(match: PushedMatch, handler: MatchHandler): Boolean =
        accept(match, handler, false) {}

    /** An in-progress duplicate observes the same decision. Game code runs outside the monitor. */
    internal fun accept(
        match: PushedMatch,
        handler: MatchHandler,
        signalsReady: Boolean,
        onRetired: () -> Unit,
    ): Boolean {
        val id = match.matchId
        val attempt = Entry(match, signalsReady, onRetired)
        val owner =
            synchronized(this) {
                expire()
                if (id in terminal) return false
                active[id]
                    ?: if (active.size >= capacity) {
                        remember(id)
                        null
                    } else {
                        revision++
                        attempt.also { active[id] = it }
                    }
            }
        if (owner == null) {
            release()
            return false
        }
        if (owner !== attempt) return owner.accepted.join()
        try {
            onAccepting()
            handler.start(match)
        } catch (failure: Throwable) {
            logger.error("Match admission failed (matchId={})", id, failure)
            retire(id, match)
            return false
        }
        return synchronized(this) {
            if (active[id] !== owner) false
            else {
                owner.accepted.complete(true)
                true
            }
        }
    }

    /** Refuse an unprocessed new ID without issuing a second relative update for a replay. */
    internal fun refuseUnseen(id: String): Boolean {
        synchronized(this) {
            expire()
            if (id in active) return false
            if (id in terminal) return true
            remember(id)
        }
        release()
        return true
    }

    @Synchronized
    internal fun known(id: String): Boolean {
        expire()
        return id in active || id in terminal
    }

    @Synchronized internal fun contains(id: String) = id in active

    @Synchronized
    internal fun liveSignalsReady(id: String): Boolean? =
        active[id]?.takeIf { it.accepted.getNow(false) }?.signalsReady

    @Synchronized internal fun owns(match: PushedMatch) = active[match.matchId]?.match === match

    internal fun retire(id: String, expected: PushedMatch? = null, cleanup: () -> Unit = {}) {
        val owner =
            synchronized(this) {
                val current = active[id] ?: return
                if (expected != null && current.match !== expected) return
                active.remove(id)
                remember(id)
                current.accepted.complete(false)
                current
            }
        try {
            owner.onRetired()
            cleanup()
        } finally {
            release()
        }
    }

    private fun release() {
        try {
            counters.decrement()
        } finally {
            synchronized(this) {
                releasing--
                revision++
            }
        }
    }

    private fun remember(id: String) {
        revision++
        releasing++
        expire()
        if (terminal.size >= terminalCapacity) terminal.remove(terminal.keys.first())
        terminal[id] = clock()
    }

    private fun expire() {
        val now = clock()
        val entries = terminal.iterator()
        while (entries.hasNext()) {
            if (now - entries.next().value < retention.toNanos()) break
            entries.remove()
        }
    }

    fun finish(matchId: String) {
        retire(matchId) { timeline?.finished(matchId) }
    }

    @Synchronized fun live(): Int = active.values.count { it.accepted.getNow(false) }

    @Synchronized fun idle(): Boolean = active.isEmpty()

    internal data class AllocationSnapshot(val revision: Long, val count: Int)

    /**
     * An unfinished handler owns a slot. A release not yet handed to the transport forbids repair.
     */
    @Synchronized
    internal fun allocationSnapshot(): AllocationSnapshot? =
        if (releasing == 0) AllocationSnapshot(revision, active.size) else null
}
