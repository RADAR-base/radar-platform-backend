package org.radarbase.user.client

import io.ktor.client.statement.HttpResponse
import io.ktor.http.isSuccess
import jakarta.ws.rs.ServiceUnavailableException
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.CancellationException
import org.slf4j.Logger

/**
 * Runs one call to Kratos or MP. Anything but an answer [block] maps itself (a [WebApplicationException]) is a 503:
 * callers never act on an empty or guessed answer, and the error carries only [service], [op] and its type.
 */
internal inline fun <T> upstream(
    logger: Logger,
    service: String,
    op: String,
    block: () -> T,
): T =
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: WebApplicationException) {
        throw e
    } catch (e: Exception) {
        logger.error("upstream_error service={} op={} error={}", service, op, e.javaClass.simpleName)
        throw ServiceUnavailableException("$service unavailable")
    }

/** @throws IllegalStateException (a 503 inside [upstream]) unless the status is 2xx. */
internal fun HttpResponse.requireSuccess(): HttpResponse {
    check(status.isSuccess()) { "status ${status.value}" }
    return this
}
