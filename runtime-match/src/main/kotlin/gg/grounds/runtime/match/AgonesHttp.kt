package gg.grounds.runtime.match

import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * On Java 25 HttpRequest.timeout does not cover a body stalled after headers. Bound body
 * consumption as well.
 */
internal fun <T> HttpClient.sendWithin(
    request: HttpRequest,
    handler: HttpResponse.BodyHandler<T>,
    timeout: Duration,
): CompletableFuture<HttpResponse<T>> {
    val transport = sendAsync(request, handler)
    return transport.copy().orTimeout(timeout.toNanos(), TimeUnit.NANOSECONDS).whenComplete {
        _,
        error ->
        if (error is TimeoutException) transport.cancel(true)
    }
}
