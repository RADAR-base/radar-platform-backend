package org.radarbase.delegate.service

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.contentType
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.time.Duration

/**
 * Calls the platform-backend services. Every attempt is bounded by [requestTimeout]; only GET is retried, once
 * (a repeated POST or PUT could create twice, R76). A downstream that is unreachable, slow or answers 5xx is a 503;
 * 400/403/404 keep their meaning. Error bodies are never parsed as data, and logs name the service and status only,
 * never a body or a URL with ids in it (R40).
 */
@Singleton
class HttpClientService(
    requestTimeout: Duration,
    connectTimeout: Duration,
) {
    @Inject
    constructor() : this(Duration.ofSeconds(4), Duration.ofSeconds(2))

    val client: HttpClient =
        HttpClient(CIO) {
            expectSuccess = false
            // Per attempt: no requestTimeout, which in Ktor spans the retries too and cancels them. The request
            // deadline (DelegateResource.DEADLINE) bounds the whole call.
            install(HttpTimeout) {
                connectTimeoutMillis = connectTimeout.toMillis()
                socketTimeoutMillis = requestTimeout.toMillis()
            }
            install(HttpRequestRetry) {
                retryIf(maxRetries = 1) { _, _ -> false }
                retryOnExceptionIf(maxRetries = 1) { request, cause -> request.method == HttpMethod.Get && cause !is CancellationException }
                constantDelay(100)
            }
        }

    @PublishedApi
    internal val json = Json { ignoreUnknownKeys = true }

    /** The body of a 2xx answer to `GET [url]`. */
    suspend fun getText(
        url: String,
        authToken: String?,
    ): String {
        val response = send(url) { client.get(url) { auth(authToken) } }
        when (response.status.value) {
            in 200..299 -> return response.bodyAsText()
            400 -> throw BadRequestException()
            403 -> throw ForbiddenException()
            404 -> throw NotFoundException()
            else -> throw unavailable(url, "status ${response.status.value}")
        }
    }

    suspend inline fun <reified T> getJson(
        url: String,
        authToken: String?,
    ): T {
        val body = getText(url, authToken)
        return try {
            json.decodeFromString<T>(body)
        } catch (e: IllegalArgumentException) {
            throw unavailable(url, "unexpected body")
        }
    }

    /** POST with a JSON body; returns (status, body) of a 2xx or client-error answer. */
    suspend fun postWithBody(
        url: String,
        body: String,
        authToken: String?,
    ): Pair<Int, String> =
        passOn(
            url,
            send(url) {
                client.post(url) {
                    auth(authToken)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            },
        )

    /** PUT with a JSON body; returns (status, body) of a 2xx or client-error answer. */
    suspend fun putWithBody(
        url: String,
        body: String,
        authToken: String?,
    ): Pair<Int, String> =
        passOn(
            url,
            send(url) {
                client.put(url) {
                    auth(authToken)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            },
        )

    /** DELETE; returns (status, body) of a 2xx or client-error answer. */
    suspend fun delete(
        url: String,
        authToken: String?,
    ): Pair<Int, String> = passOn(url, send(url) { client.delete(url) { auth(authToken) } })

    /** A logged 503 naming the downstream service, not the ids in [url]. */
    @PublishedApi
    internal fun unavailable(
        url: String,
        reason: String,
    ): ServiceUnavailableException {
        logger.warn("downstream_error service={} error={}", service(url), reason)
        return ServiceUnavailableException("Upstream service unavailable")
    }

    private suspend fun send(
        url: String,
        call: suspend () -> HttpResponse,
    ): HttpResponse =
        try {
            call()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            throw unavailable(url, e.javaClass.simpleName)
        }

    private suspend fun passOn(
        url: String,
        response: HttpResponse,
    ): Pair<Int, String> {
        val status = response.status.value
        if (status in 200..299 || status in PASSED_ON) return status to response.bodyAsText()
        throw unavailable(url, "status $status")
    }

    private fun HttpRequestBuilder.auth(token: String?) {
        token?.let { header(HttpHeaders.Authorization, "Bearer $it") }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(HttpClientService::class.java)

        /** Client errors a caller can act on; anything else from a downstream is our failure, a 503. */
        private val PASSED_ON = setOf(400, 403, 404, 409, 422)

        /** Host and first path segment, e.g. `radar-oathkeeper-proxy/user-service`. */
        private fun service(url: String): String =
            runCatching { URI(url).let { "${it.host}/${it.rawPath.trimStart('/').substringBefore('/')}" } }.getOrDefault("unknown")
    }
}

/** MP project names and logins (ManagementPortal `Constants.ENTITY_ID_REGEX`, non-empty). */
private val MP_ID = Regex("^[_'.@A-Za-z0-9- ]+$")

/**
 * [value] if MP could hold it as a project name or login, else 400. Anything else cannot exist in MP, and `%`, `/`,
 * `?`, `#` or control characters would change the meaning of a downstream URL.
 */
fun requireMpId(value: String): String {
    if (!MP_ID.matches(value)) throw BadRequestException("Invalid id")
    return value
}

/**
 * [value] as one encoded URL path segment for the downstream services: project names may hold spaces and
 * apostrophes, and no id may add segments (`/`) or climb (`.`, `..`).
 */
fun pathSegment(value: String): String {
    if (value.isEmpty() || value == "." || value == "..") throw BadRequestException("Invalid id")
    return URLEncoder.encode(value, Charsets.UTF_8).replace("+", "%20")
}
