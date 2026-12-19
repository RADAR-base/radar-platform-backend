package org.radarbase.user.client

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.serialization.kotlinx.json.json
import jakarta.inject.Singleton
import kotlinx.serialization.json.Json
import java.time.Duration

@Singleton
class KtorClientFactory {
    fun createClient(
        baseUrl: String,
        timeoutSeconds: Long,
        maxRetriesCount: Int,
    ): HttpClient =
        HttpClient(CIO) {
            install(ContentNegotiation) {
                json(json)
            }
            // Before HttpTimeout, so that each attempt gets its own timeout instead of sharing a cancelled one.
            install(HttpRequestRetry) {
                // At most one retry, exactly 200 ms after the first try (no jitter): a hung GET is a 503 after 10.2 s (R47).
                maxRetries = maxRetriesCount.coerceIn(0, 1)
                constantDelay(200, randomizationMs = 0)
                // Only reads are repeated: a POST or PUT that timed out may have been applied.
                retryIf { request, response -> request.method == HttpMethod.Get && response.status.value >= 500 }
                retryOnExceptionIf { request, cause ->
                    // Ktor hands over a timeout wrapped in a CancellationException.
                    request.method == HttpMethod.Get &&
                        generateSequence(cause) { it.cause }.any { it is HttpRequestTimeoutException || it is ConnectTimeoutException }
                }
            }
            install(HttpTimeout) {
                // Never longer than 5 s a request (R47).
                val millis = Duration.ofSeconds(timeoutSeconds.coerceIn(1, 5)).toMillis()
                requestTimeoutMillis = millis
                connectTimeoutMillis = millis
            }
            expectSuccess = false
            defaultRequest {
                url(baseUrl)
                header(HttpHeaders.Accept, ContentType.Application.Json)
            }
        }

    companion object {
        /** How Kratos and MP JSON is read and written. */
        val json =
            Json {
                ignoreUnknownKeys = true
                isLenient = true
                encodeDefaults = true
            }
    }
}
