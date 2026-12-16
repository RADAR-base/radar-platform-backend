package org.radarbase.delegate.service

import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.future.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.radarbase.delegate.config.DelegateConfig
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * delegate-api's own Hydra client-credentials tokens, one per audience, cached until shortly before they expire:
 * MP's audience to read projects, and [serviceToken] for project-, config- and data-sources-service through
 * Oathkeeper (spec §5.8, R75). Concurrent callers share one token request; Hydra failures are a 503.
 */
@Singleton
class ClientCredentials
    @Inject
    constructor(
        config: DelegateConfig,
    ) {
        private val oauth = config.managementPortal
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
        private val tokens = ConcurrentHashMap<String, Pair<Instant, String>>()
        private val flights = SingleFlight<String>()

        /** For the platform-backend services behind Oathkeeper; carries no scope, they only check who calls. */
        suspend fun serviceToken(): String = token(oauth.serviceAudience, scope = null)

        suspend fun token(
            audience: String,
            scope: String?,
        ): String {
            tokens[audience]?.let { (expiresAt, value) -> if (expiresAt.isAfter(Instant.now())) return value }
            return flights.get(audience) { fetch(audience, scope) }
        }

        /** After a 401 with [audience]'s token: the next call fetches a new one. */
        fun invalidate(audience: String) {
            tokens.remove(audience)
        }

        private suspend fun fetch(
            audience: String,
            scope: String?,
        ): String {
            val form =
                listOfNotNull("grant_type" to "client_credentials", scope?.let { "scope" to it }, "audience" to audience)
                    .joinToString("&") { (k, v) -> "$k=${enc(v)}" }
            val basic = Base64.getEncoder().encodeToString("${enc(oauth.clientId)}:${enc(oauth.clientSecret)}".toByteArray())
            val request =
                HttpRequest.newBuilder(URI(oauth.tokenEndpoint))
                    .timeout(Duration.ofSeconds(5))
                    .header("Authorization", "Basic $basic")
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build()
            try {
                val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
                check(response.statusCode() == 200) { "status ${response.statusCode()}" }
                val body = Json.parseToJsonElement(response.body()).jsonObject
                val value = body.getValue("access_token").jsonPrimitive.content
                val expiresIn = body["expires_in"]?.jsonPrimitive?.long ?: 60
                tokens[audience] = Instant.now().plusSeconds((expiresIn - 30).coerceAtLeast(1)) to value
                return value
            } catch (e: Exception) {
                logger.warn("token_error audience={} error={}", audience, e.javaClass.simpleName)
                throw ServiceUnavailableException("Authorization server unavailable")
            }
        }

        // client_secret_basic: id and secret are form-encoded before Base64 (RFC 6749 §2.3.1).
        private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8)

        companion object {
            private val logger = LoggerFactory.getLogger(ClientCredentials::class.java)
        }
    }
