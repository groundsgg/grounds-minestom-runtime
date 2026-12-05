package gg.grounds.runtime.match

import java.time.Duration

/** A relative update with an unknown outcome is repaired only from fresh sidecar observations. */
internal class SlotDrift(
    private val matches: MatchRegistry,
    private val counters: AgonesCounters,
    private val hasQueuedStarts: () -> Boolean,
    private val interval: Duration = Duration.ofMinutes(1),
    private val clock: () -> Long = System::nanoTime,
) {
    private data class Observation(
        val registryVersion: Long,
        val counterVersion: Long,
        val advertised: Int,
    )

    private var previous: Observation? = null
    private var observedAt = 0L

    /** Run on the maintenance worker, a minute apart in production. */
    fun check() {
        val prior = previous
        previous = null
        val version = counters.settledVersion() ?: return
        if (hasQueuedStarts()) return
        val snapshot = matches.allocationSnapshot() ?: return
        val advertised = counters.advertised() ?: return
        if (
            advertised <= snapshot.count ||
                hasQueuedStarts() ||
                snapshot != matches.allocationSnapshot() ||
                counters.settledVersion() != version
        )
            return
        val current = Observation(snapshot.revision, version, advertised)
        val now = clock()
        if (current == prior && now - observedAt >= interval.toNanos()) {
            counters.reconcile(snapshot.count, version)
        } else {
            if (current != prior) observedAt = now
            previous = current
        }
    }
}
