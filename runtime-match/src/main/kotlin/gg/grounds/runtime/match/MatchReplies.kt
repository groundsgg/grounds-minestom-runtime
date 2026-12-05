package gg.grounds.runtime.match

import java.util.concurrent.Executors
import org.slf4j.LoggerFactory

/**
 * Reserve before admitting a request. One writer and a fixed number of reservations bound queued
 * replies, including those still waiting for a start decision. NATS publish may wait for its
 * connection writer. It runs only here.
 */
internal class MatchReplies(private val capacity: Int = 64) : AutoCloseable {
    private val logger = LoggerFactory.getLogger(MatchReplies::class.java)
    private val writer =
        Executors.newSingleThreadExecutor(
            Thread.ofPlatform().daemon().name("match-host-replies").factory()
        )
    private var reserved = 0
    private var closed = false

    @Synchronized
    fun reserve(matchId: String): Reply? {
        if (closed || reserved >= capacity) return null
        reserved++
        return Reply(matchId)
    }

    inner class Reply internal constructor(private val matchId: String) {
        fun publish(send: () -> Unit) {
            writer.execute {
                try {
                    send()
                } catch (failure: Exception) {
                    logger.error(
                        "Match reply failed (matchId={}, operation=publish)",
                        matchId,
                        failure,
                    )
                } finally {
                    release()
                }
            }
        }

        /** The caller explicitly abandoned an undecidable duplicate or a failed command. */
        fun abandon() = release()
    }

    @Synchronized
    private fun release() {
        reserved--
        if (closed && reserved == 0) writer.shutdown()
    }

    @Synchronized
    override fun close() {
        closed = true
        if (reserved == 0) writer.shutdown()
    }
}
