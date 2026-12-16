package org.radarbase.delegate.service

import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.future.await
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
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
 * Any MP failure is a 503 and is not cached.
 */
@Singleton
class ManagementPortalClient
    @Inject
    constructor(
        config: DelegateConfig,
    ) {
        private val mp = config.managementPortal
        private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build()
        private val mutex = Mutex()
        private val json = Json { ignoreUnknownKeys = true }

        @Volatile
        private var snapshot: Pair<Instant, List<MpProject>>? = null
        private var token: Pair<Instant, String>? = null

        /** The project named exactly [name], or null if MP has none. */
        suspend fun project(name: String): MpProject? = projects().find { it.projectName == name }

        /**
         * [projectId] as the project name: an all-digit value is MP's numeric project id (404 if unknown), anything
         * else already is the name. Same rule as user-service.
         */
        suspend fun resolveProjectName(projectId: String): String {
            if (projectId.isEmpty() || projectId.any { it !in '0'..'9' }) return projectId
            val id = projectId.toLongOrNull() ?: throw NotFoundException()
            return projects().find { it.id == id }?.projectName ?: throw NotFoundException()
        }

        /** The name of the project project-service lists as [listedId]: MP id or its `External-project-id`. */
        suspend fun nameOfListed(listedId: String): String? =
            projects().find { it.attributes?.get(EXTERNAL_ID) == listedId || it.id.toString() == listedId }?.projectName

        suspend fun projects(): List<MpProject> {
            snapshot?.let { (at, projects) -> if (at.plus(TTL).isAfter(Instant.now())) return projects }
            return mutex.withLock {
                // Single flight: whoever waited for the lock uses the list the previous holder fetched.
                snapshot?.let { (at, projects) -> if (at.plus(TTL).isAfter(Instant.now())) return@withLock projects }
                val projects = fetch()
                snapshot = Instant.now() to projects
                projects
            }
        }

        private suspend fun fetch(): List<MpProject> =
            try {
                val response =
                    send(
                        HttpRequest.newBuilder(
                            URI("${mp.url.trimEnd('/')}/api/projects"),
                        ).header("Authorization", "Bearer ${token()}").GET(),
                    )
                if (response.statusCode() == 401) token = null
                check(response.statusCode() == 200) { "status ${response.statusCode()}" }
                json.decodeFromString<List<MpProject>>(response.body())
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("mp_projects_error error={}", e.message?.take(100) ?: e.javaClass.simpleName)
                throw ServiceUnavailableException("Management Portal unavailable")
            }

        /** Called under [mutex]. */
        private suspend fun token(): String {
            token?.let { (expiresAt, value) -> if (expiresAt.isAfter(Instant.now())) return value }
            val form =
                listOf("grant_type" to "client_credentials", "scope" to mp.scope, "audience" to mp.audience)
                    .joinToString("&") { (k, v) -> "$k=${URLEncoder.encode(v, Charsets.UTF_8)}" }
            val basic = Base64.getEncoder().encodeToString("${enc(mp.clientId)}:${enc(mp.clientSecret)}".toByteArray())
            val response =
                send(
                    HttpRequest.newBuilder(URI(mp.tokenEndpoint))
                        .header("Authorization", "Basic $basic")
                        .header("Content-Type", "application/x-www-form-urlencoded")
                        .POST(HttpRequest.BodyPublishers.ofString(form)),
                )
            check(response.statusCode() == 200) { "token status ${response.statusCode()}" }
            val body = Json.parseToJsonElement(response.body()).jsonObject
            val value = body.getValue("access_token").jsonPrimitive.content
            val expiresIn = body["expires_in"]?.jsonPrimitive?.long ?: 60
            token = Instant.now().plusSeconds(expiresIn - 30) to value
            return value
        }

        private suspend fun send(request: HttpRequest.Builder): HttpResponse<String> =
            http.sendAsync(request.timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString()).await()

        // client_secret_basic: id and secret are form-encoded before Base64 (RFC 6749 §2.3.1).
        private fun enc(value: String) = URLEncoder.encode(value, Charsets.UTF_8)

        companion object {
            private val logger = LoggerFactory.getLogger(ManagementPortalClient::class.java)
            val TTL: Duration = Duration.ofSeconds(10)
            private const val EXTERNAL_ID = "External-project-id"
        }
    }
