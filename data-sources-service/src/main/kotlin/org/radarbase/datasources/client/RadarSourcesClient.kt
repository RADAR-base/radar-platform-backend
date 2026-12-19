package org.radarbase.datasources.client

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.encodeURLParameter
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import org.radarbase.datasources.config.DataSourcesServiceConfig
import org.radarbase.datasources.model.RadarParticipantSource
import org.radarbase.datasources.service.ServiceTokenProvider
import org.slf4j.LoggerFactory

@Singleton
class RadarSourcesClient
    @Inject
    constructor(
        private val config: DataSourcesServiceConfig,
        private val tokenProvider: ServiceTokenProvider,
    ) {
        private val logger = LoggerFactory.getLogger(RadarSourcesClient::class.java)
        private val managementPortalConfig = config.managementPortal
        private val json =
            Json {
                ignoreUnknownKeys = true
            }

        private val client: HttpClient =
            HttpClient(CIO) {
                install(HttpTimeout) {
                    requestTimeoutMillis = managementPortalConfig.timeoutSeconds * 1_000
                    connectTimeoutMillis = managementPortalConfig.timeoutSeconds * 1_000
                }
            }

        /**
         * MP's sources of [participantId], called as data-sources-service. The id is one encoded path segment (R76);
         * MP failures, and bodies that are not a source list, are 503: never an empty list (fix round 1, item 6).
         */
        suspend fun getParticipantSources(participantId: String): List<RadarParticipantSource> {
            val response: HttpResponse =
                try {
                    val token = tokenProvider.getToken()
                    client.get {
                        url(buildSourcesUrl(participantId))
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw unavailable(e.javaClass.simpleName)
                }
            if (response.status.value !in 200..299) throw unavailable("status=${response.status.value}")
            return try {
                json.decodeFromString<List<RadarParticipantSource>>(response.bodyAsText())
            } catch (e: SerializationException) {
                throw unavailable("unexpected_body")
            }
        }

        private fun unavailable(reason: String): ServiceUnavailableException {
            logger.warn("mp_sources_failed {}", reason)
            return ServiceUnavailableException()
        }

        private fun buildSourcesUrl(participantId: String): String =
            managementPortalConfig.baseUrl +
                managementPortalConfig.endpoints.participantSources
                    .replace("{participantId}", participantId.encodeURLParameter(spaceToPlus = false))
    }
