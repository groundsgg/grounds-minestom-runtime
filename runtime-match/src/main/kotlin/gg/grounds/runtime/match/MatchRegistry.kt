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

    private enum class Phase {
        ALLOCATING,
        STARTING,
        LIVE,
        RETIRING,
    }

    private class Entry(
        val match: PushedMatch,
        val signalsReady: Boolean,
        val onRetired: () -> Unit,
    ) {
        val accepted = CompletableFuture<Boolean>()
        var phase = Phase.ALLOCATING
        var afterStart: (() -> Unit)? = null
    }

    private val logger = LoggerFactory.getLogger(MatchRegistry::class.java)
    private val active = mutableMapOf<String, Entry>()
    private val terminal = linkedMapOf<String, Long>()
    private var revision = 0L
    private var releasing = 0
    private var queuedStarts = 0

    fun accept(match: PushedMatch, handler: MatchHandler): Boolean =
        accept(match, handler, false) {}

    /** An in-progress duplicate observes the same decision. Game code runs outside the monitor. */
    internal fun accept(
        match: PushedMatch,
        handler: MatchHandler,
        signalsReady: Boolean,
        allocationConfirmed: Boolean = false,
        onRetired: () -> Unit,
    ): Boolean {
        val id = match.matchId
        val attempt = Entry(match, signalsReady, onRetired)
        val owner =
            synchronized(this) {
                expire()
                val current = active[id]
                if (id in terminal || current?.phase == Phase.RETIRING) return false
                current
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
        val started =
            try {
                if (!allocationConfirmed) onAccepting()
                synchronized(this) {
                    if (active[id] !== attempt || attempt.phase != Phase.ALLOCATING) return false
                    // From this point retirement is recorded immediately, but its cleanup and slot
                    // release belong to the worker returning from this specific handler.
                    attempt.phase = Phase.STARTING
                }
                handler.start(match)
                true
            } catch (failure: Throwable) {
                logger.error("Match admission failed (matchId={})", id, failure)
                false
            }
        val cleanup =
            synchronized(this) {
                if (active[id] !== attempt) return false
                if (attempt.phase == Phase.RETIRING) {
                    // A concurrent finish during Allocate owns its cleanup. Only a committed
                    // handler
                    // receives a deferred retirement action.
                    attempt.afterStart ?: return false
                } else if (started) {
                    attempt.phase = Phase.LIVE
                    attempt.accepted.complete(true)
                    return true
                } else {
                    beginRetirement(attempt)
                    null
                }
            }
        finishRetirement(attempt, cleanup)
        return false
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

    /** A replay result is final for this delivery, even if its entry expires before reply. */
    @Synchronized
    internal fun replay(id: String): MatchAdmission? {
        expire()
        if (id in terminal) return MatchAdmission.Refused("match host refused the match")
        val owner = active[id] ?: return null
        return when (owner.phase) {
            Phase.LIVE -> MatchAdmission.Hosted(owner.signalsReady)
            Phase.RETIRING -> MatchAdmission.Refused("match host refused the match")
            else -> MatchAdmission.DuplicatePending
        }
    }

    @Synchronized internal fun contains(id: String) = id in active

    @Synchronized
    internal fun liveSignalsReady(id: String): Boolean? =
        active[id]?.takeIf { it.phase == Phase.LIVE }?.signalsReady

    @Synchronized
    internal fun owns(match: PushedMatch) =
        active[match.matchId]?.let { it.match === match && it.phase == Phase.LIVE } == true

    internal fun retire(id: String, expected: PushedMatch? = null, cleanup: () -> Unit = {}) {
        val owner =
            synchronized(this) {
                val current = active[id] ?: return
                if (expected != null && current.match !== expected) return
                if (current.phase == Phase.RETIRING) return
                val starting = current.phase == Phase.STARTING
                beginRetirement(current)
                if (starting) {
                    current.afterStart = cleanup
                    return
                }
                current
            }
        finishRetirement(owner, cleanup)
    }

    /** Called under the registry monitor. Keep the ID and its slot until cleanup has finished. */
    private fun beginRetirement(owner: Entry) {
        owner.phase = Phase.RETIRING
        owner.accepted.complete(false)
        revision++
    }

    private fun finishRetirement(owner: Entry, cleanup: (() -> Unit)?) {
        try {
            owner.onRetired()
            cleanup?.invoke()
        } finally {
            synchronized(this) {
                val id = owner.match.matchId
                check(active.remove(id, owner)) { "Retiring match lost ownership (matchId=$id)" }
                remember(id)
            }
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

    /**
     * Requests retirement. A handler already committed to starting keeps its slot until it has
     * returned and cleanup has run. The caller never waits for the handler or its Allocate.
     */
    fun finish(matchId: String) {
        retire(matchId) { timeline?.finished(matchId) }
    }

    @Synchronized fun live(): Int = active.values.count { it.phase == Phase.LIVE }

    @Synchronized fun idle(): Boolean = active.isEmpty() && queuedStarts == 0

    @Synchronized
    internal fun startQueued() {
        queuedStarts++
        revision++
    }

    @Synchronized
    internal fun startProcessed() {
        queuedStarts--
        revision++
    }

    internal data class AllocationSnapshot(val revision: Long, val count: Int)

    /**
     * An unfinished handler owns a slot. A release not yet handed to the transport forbids repair.
     */
    @Synchronized
    internal fun allocationSnapshot(): AllocationSnapshot? =
        if (releasing == 0 && queuedStarts == 0) AllocationSnapshot(revision, active.size) else null

    /** Lock order: registry, then counter. Neither lock covers network I/O. */
    @Synchronized
    internal fun reserveCorrection(
        snapshot: AllocationSnapshot,
        transport: AgonesCounters,
        version: Long,
    ): (() -> Unit)? {
        if (allocationSnapshot() != snapshot) return null
        return transport.reserveReconciliation(snapshot.count, version)
    }
}
