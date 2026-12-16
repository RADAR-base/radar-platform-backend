package org.radarbase.project.client

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpRequestRetry
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.serialization.kotlinx.json.json
import jakarta.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import java.time.Duration

@Singleton
class KtorClientFactory {
    private val json =
        Json {
            ignoreUnknownKeys = true
            isLenient = true
            encodeDefaults = true
        }

    fun createClient(
        baseUrl: String,
        timeoutSeconds: Long,
        maxRetriesCount: Int,
    ): HttpClient =
        HttpClient(CIO) {
            install(ContentNegotiation) {
                json(json)
            }
            // Per attempt; Ktor's requestTimeout would span the retries and cancel them.
            install(HttpTimeout) {
                connectTimeoutMillis = Duration.ofSeconds(timeoutSeconds).toMillis()
                socketTimeoutMillis = Duration.ofSeconds(timeoutSeconds).toMillis()
            }
            // Only GET is retried (R76): a retried write could apply twice.
            install(HttpRequestRetry) {
                retryIf(maxRetriesCount) { request, response -> request.method == HttpMethod.Get && response.status.value >= 500 }
                retryOnExceptionIf(
                    maxRetriesCount,
                ) { request, cause -> request.method == HttpMethod.Get && cause !is CancellationException }
                constantDelay(100)
            }
            defaultRequest {
                url(baseUrl)
                header(HttpHeaders.Accept, ContentType.Application.Json)
            }
        }
}
