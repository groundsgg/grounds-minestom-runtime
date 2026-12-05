package gg.grounds.runtime.match

import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import org.slf4j.LoggerFactory

/**
 * Relative releases and absolute corrections share one asynchronous PATCH at a time. Releases
 * arriving during a PATCH occupy one integer and form the next countDiff. A transport error may
 * have followed a successful write, so only a later observed drift can repair the count.
 */
class AgonesCounters
internal constructor(port: Int, private val counterName: String, private val timeout: Duration) :
    MatchCounters {
    @JvmOverloads
    constructor(
        port: Int = System.getenv("AGONES_SDK_HTTP_PORT")?.toIntOrNull() ?: 9358,
        counterName: String = "matches",
    ) : this(port, counterName, Duration.ofSeconds(2))

    private val logger = LoggerFactory.getLogger(AgonesCounters::class.java)
    private val client = HttpClient.newBuilder().connectTimeout(timeout).build()
    private val endpoint = URI.create("http://localhost:$port/v1beta1/counters/$counterName")
    private var writing = false
    private var pending = 0L
    private var revision = 0L

    override fun decrement() {
        synchronized(this) {
            revision++
            if (writing) {
                pending++
                return
            }
            writing = true
        }
        Thread.ofVirtual().name("match-slot-update").start { patch("countDiff", -1) }
    }

    /** Identifies an interval in which the counter had no local writes outstanding. */
    @Synchronized internal fun settledVersion(): Long? = revision.takeUnless { writing }

    override fun reconcile(live: Int) {
        val version = settledVersion() ?: return
        reserveReconciliation(live, version)?.invoke()
    }

    /**
     * Claims the serial PATCH position. The caller dispatches it after releasing ownership locks.
     */
    @Synchronized
    internal fun reserveReconciliation(live: Int, expectedVersion: Long): (() -> Unit)? {
        if (writing || revision != expectedVersion) return null
        writing = true
        revision++
        return { patch("count", live.toLong()) }
    }

    private fun patch(field: String, amount: Long) {
        val body = """{"name":"$counterName","$field":$amount}"""
        val request =
            HttpRequest.newBuilder(endpoint)
                .timeout(timeout)
                .header("Content-Type", "application/json")
                .method("PATCH", HttpRequest.BodyPublishers.ofString(body))
                .build()
        try {
            client
                .sendWithin(request, HttpResponse.BodyHandlers.discarding(), timeout)
                .whenComplete { response, failure ->
                    if (failure != null || response.statusCode() !in 200..299) {
                        logger.warn(
                            "Agones counter update unconfirmed (counter={}, field={}, amount={}, status={})",
                            counterName,
                            field,
                            amount,
                            response?.statusCode(),
                            failure,
                        )
                    } else if (field == "count") {
                        logger.info(
                            "Agones counter reconciliation accepted (counter={}, count={})",
                            counterName,
                            amount,
                        )
                    }
                    nextRelease()
                }
        } catch (e: Exception) {
            logger.warn(
                "Agones counter update failed (counter={}, field={}, amount={})",
                counterName,
                field,
                amount,
                e,
            )
            nextRelease()
        }
    }

    private fun nextRelease() {
        val amount =
            synchronized(this) {
                if (pending == 0L) {
                    writing = false
                    return
                }
                pending.also { pending = 0 }
            }
        patch("countDiff", -amount)
    }

    /** Called only by the maintenance worker. An unconfirmed read never authorizes a correction. */
    fun advertised(): Int? =
        try {
            val request = HttpRequest.newBuilder(endpoint).timeout(timeout).GET().build()
            val response =
                client.sendWithin(request, HttpResponse.BodyHandlers.ofString(), timeout).join()
            if (response.statusCode() !in 200..299) null
            else COUNT.find(response.body())?.groupValues?.get(1)?.toIntOrNull()
        } catch (e: Exception) {
            logger.warn("Agones counter read failed (counter={})", counterName, e)
            null
        }

    private companion object {
        val COUNT = Regex("\"count\"\\s*:\\s*\"?(\\d+)\"?")
    }
}
