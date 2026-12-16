package org.radarbase.delegate.service

import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.radarbase.delegate.config.DelegateConfig
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.time.Instant

/** An MP project as `GET /api/projects` returns it (only what delegate-api uses). */
@Serializable
data class MpProject(
    val id: Long,
    val projectName: String,
    val projectStatus: String? = null,
    val attributes: Map<String, String>? = null,
) {
    /** MP's `acceptsEnrolment()`: a project without status counts as ONGOING (spec §8.5). */
    val acceptsEnrolment: Boolean get() = (projectStatus ?: "ONGOING") == "ONGOING"

    /** The comma-separated MP project attribute `tags`. */
    val tags: List<String> get() = attributes?.get("tags")?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
}

/**
 * Reads MP's project list with delegate-api's own client-credentials token. The whole list is fetched at most
 * once per [TTL] and every lookup is answered from it, so the anonymous status endpoint costs MP the same whatever
 * names callers send, and a name's answer does not depend on whether someone asked for it before.
 *
 * R73: one fetch at a time, shared by every waiting caller ([SingleFlight]) and bounded by [FETCH_TIMEOUT]; a failure
 * is a 503 for everyone, remembered for [FAILURE_TTL] so a struggling MP is not asked again by each caller.
 */
@Singleton
class ManagementPortalClient
    @Inject
    constructor(
        config: DelegateConfig,
        private val credentials: ClientCredentials,
    ) {
        private val mp = config.managementPortal
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
        private val json = Json { ignoreUnknownKeys = true }
        private val flights = SingleFlight<List<MpProject>>()

        @Volatile
        private var snapshot: Pair<Instant, List<MpProject>>? = null

        @Volatile
        private var failedAt: Instant? = null

        /** The project named exactly [name], or null if MP has none. */
        suspend fun project(name: String): MpProject? = projects().find { it.projectName == name }

        /** The project with MP's numeric id [id], or null if MP has none. */
        suspend fun projectById(id: Long): MpProject? = projects().find { it.id == id }

        /** The name of the project project-service lists as [listedId]: MP id or its `External-project-id`. */
        suspend fun nameOfListed(listedId: String): String? =
            projects().find { it.attributes?.get(EXTERNAL_ID) == listedId || it.id.toString() == listedId }?.projectName

        suspend fun projects(): List<MpProject> {
            val now = Instant.now()
            snapshot?.let { (at, projects) -> if (at.plus(TTL).isAfter(now)) return projects }
            failedAt?.let { if (it.plus(FAILURE_TTL).isAfter(now)) throw unavailable() }
            return flights.get(SNAPSHOT) { refresh() }
        }

        private suspend fun refresh(): List<MpProject> =
            try {
                withTimeout(FETCH_TIMEOUT.toMillis()) { fetch() }.also {
                    snapshot = Instant.now() to it
                    failedAt = null
                }
            } catch (e: Exception) {
                // Runs in SingleFlight's own scope: the only cancellation here is FETCH_TIMEOUT.
                failedAt = Instant.now()
                logger.warn("mp_projects_error error={}", e.javaClass.simpleName)
                throw unavailable()
            }

        private suspend fun fetch(): List<MpProject> {
            val request =
                HttpRequest.newBuilder(URI("${mp.url.trimEnd('/')}/api/projects"))
                    .timeout(FETCH_TIMEOUT)
                    .header("Authorization", "Bearer ${credentials.token(mp.audience, mp.scope)}")
                    .GET()
                    .build()
            val response = http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await()
            if (response.statusCode() == 401) credentials.invalidate(mp.audience)
            check(response.statusCode() == 200) { "status ${response.statusCode()}" }
            return json.decodeFromString<List<MpProject>>(response.body())
        }

        private fun unavailable() = ServiceUnavailableException("Management Portal unavailable")

        companion object {
            private val logger = LoggerFactory.getLogger(ManagementPortalClient::class.java)
            val TTL: Duration = Duration.ofSeconds(10)

            /** At most 5 s (R73). */
            val FAILURE_TTL: Duration = Duration.ofSeconds(2)
            val FETCH_TIMEOUT: Duration = Duration.ofSeconds(5)
            private const val SNAPSHOT = "projects"
            private const val EXTERNAL_ID = "External-project-id"
        }
    }
