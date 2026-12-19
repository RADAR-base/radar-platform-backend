package org.radarbase.project.client

import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.radarbase.project.config.ProjectServiceConfiguration
import org.radarbase.project.model.CreateGroupRequest
import org.radarbase.project.model.CreateOrganizationRequest
import org.radarbase.project.model.CreateProjectRequest
import org.radarbase.project.model.Group
import org.radarbase.project.model.ProjectParticipant
import org.radarbase.project.model.ProjectSummary
import org.radarbase.project.model.RadarProject
import org.radarbase.project.service.ServiceTokenProvider
import org.slf4j.LoggerFactory

/**
 * Management Portal, called as project-service itself (client credentials), never with the caller's token (R75).
 * Ids are one encoded path segment each (R76). MP's 400/403/404/409 are passed on; anything else, an unreachable MP
 * or a body that is not the expected JSON is 503: an error is never returned as data. Logs carry no ids or bodies.
 */
@Singleton
class RadarProjectClient
    @Inject
    constructor(
        config: ProjectServiceConfiguration,
        ktorClientFactory: KtorClientFactory,
        private val serviceTokenProvider: ServiceTokenProvider,
    ) {
        private val logger = LoggerFactory.getLogger(RadarProjectClient::class.java)
        private val baseUrl = config.radar.baseUrl.trimEnd('/')

        private val client =
            ktorClientFactory.createClient(
                baseUrl = baseUrl,
                timeoutSeconds = config.radar.timeout,
                maxRetriesCount = config.radar.maxRetries,
            )

        suspend fun checkHealth(): Boolean =
            try {
                val response = client.get { url("$baseUrl/management/health") }
                response.status.value in 200..299 &&
                    Json.parseToJsonElement(response.bodyAsText()).jsonObject["status"]?.jsonPrimitive?.content == "UP"
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("mp_health_failed error={}", e.javaClass.simpleName)
                false
            }

        suspend fun getProjects(): List<RadarProject> = call { client.get { mp("projects") } }.parse()

        suspend fun organizationExists(name: String): Boolean = orNull { call { client.get { mp("organizations", name) } } } != null

        /** @return null when MP does not know the project. */
        suspend fun getProject(projectId: Long): RadarProject? =
            orNull { call { client.get { mp("projects", projectId.toString()) } }.parse() }

        suspend fun getProjectParticipants(projectId: Long): List<ProjectParticipant> =
            call { client.get { mp("projects", projectId.toString(), "participants") } }.parse()

        /** @return null when MP does not know the participant in that project. */
        suspend fun getProjectParticipant(
            projectId: Long,
            participantId: String,
        ): ProjectParticipant? =
            orNull {
                call {
                    client.get {
                        mp(
                            "projects",
                            projectId.toString(),
                            "participants",
                            participantId,
                        )
                    }
                }.parse()
            }

        suspend fun listGroups(projectName: String): List<Group> = call { client.get { mp("projects", projectName, "groups") } }.parse()

        suspend fun createGroup(
            projectName: String,
            request: CreateGroupRequest,
        ): Group {
            call {
                client.post {
                    mp("projects", projectName, "groups")
                    contentType(ContentType.Application.Json)
                    setBody(request)
                }
            }
            return Group(name = request.name)
        }

        suspend fun deleteGroup(
            projectName: String,
            groupName: String,
            unlinkSubjects: Boolean = false,
        ) {
            call {
                client.delete {
                    mp("projects", projectName, "groups", groupName)
                    if (unlinkSubjects) parameter("unlinkSubjects", "true")
                }
            }
        }

        /** MP answers a taken organization name with 400, not 409, so look first and say 409 here. */
        suspend fun createOrganization(request: CreateOrganizationRequest) {
            if (organizationExists(request.name)) throw ClientErrorException(409)
            call {
                client.post {
                    mp("organizations")
                    json(
                        buildJsonObject {
                            put("name", request.name)
                            put("description", request.description)
                            put("location", "")
                        },
                    )
                }
            }
        }

        /** MP answers a taken project name with 400, not 409, so look first and say 409 here. */
        suspend fun createProject(request: CreateProjectRequest) {
            if (getProjectJson(request.projectName) != null) throw ClientErrorException(409)
            call {
                client.post {
                    mp("projects")
                    json(
                        buildJsonObject {
                            put("projectName", request.projectName)
                            put("humanReadableProjectName", request.humanReadableProjectName)
                            put("description", request.humanReadableProjectName)
                            put("location", "")
                            put("organizationName", request.organizationName)
                            putJsonObject("organization") { put("name", request.organizationName) }
                            put("projectStatus", request.status)
                        },
                    )
                }
            }
        }

        /** @return null when MP does not know the project. */
        suspend fun getProjectByName(projectName: String): ProjectSummary? =
            getProjectJson(projectName)?.let { project ->
                ProjectSummary(
                    projectName = project.string("projectName") ?: projectName,
                    organizationName = project["organization"]?.jsonObject?.string("name") ?: project.string("organizationName"),
                    status = project.string("projectStatus"),
                )
            }

        /** Puts MP's own copy of the project back with only the status changed. @return false when MP does not know it. */
        suspend fun updateProjectStatus(
            projectName: String,
            status: String,
        ): Boolean {
            val project = getProjectJson(projectName) ?: return false
            call {
                client.put {
                    mp("projects")
                    json(JsonObject(project + ("projectStatus" to JsonPrimitive(status))))
                }
            }
            return true
        }

        /** Counts the subjects MP reports as ACTIVATED: activated and not removed. */
        suspend fun countActiveParticipants(projectName: String): Int {
            var active = 0
            for (page in 0 until MAX_SUBJECT_PAGES) {
                val subjects: List<JsonObject> =
                    call {
                        client.get {
                            mp("projects", projectName, "subjects")
                            parameter("page", page)
                            parameter("size", SUBJECT_PAGE)
                        }
                    }.parse()
                active += subjects.count { it.string("status") == "ACTIVATED" }
                if (subjects.size < SUBJECT_PAGE) return active
            }
            throw unavailable("too_many_subjects")
        }

        private suspend fun getProjectJson(projectName: String): JsonObject? =
            orNull { call { client.get { mp("projects", projectName) } }.parse() }

        private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

        private fun HttpRequestBuilder.json(body: JsonObject) {
            contentType(ContentType.Application.Json)
            setBody(body)
        }

        private suspend fun HttpRequestBuilder.mp(vararg segments: String) {
            url(segments.joinToString("/", prefix = "$baseUrl/") { it.encodeURLParameter(spaceToPlus = false) })
            header(HttpHeaders.Authorization, "Bearer ${serviceTokenProvider.getToken()}")
        }

        private suspend fun call(request: suspend () -> HttpResponse): HttpResponse {
            val response =
                try {
                    request()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    throw unavailable(e.javaClass.simpleName)
                }
            return when (val status = response.status.value) {
                in 200..299 -> response
                in PASSED_ON -> throw ClientErrorException(status)
                else -> throw unavailable("status=$status")
            }
        }

        private suspend inline fun <reified T> HttpResponse.parse(): T =
            try {
                body()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw unavailable("unexpected_body")
            }

        private inline fun <T> orNull(block: () -> T): T? =
            try {
                block()
            } catch (e: ClientErrorException) {
                if (e.response.status == 404) null else throw e
            }

        private fun unavailable(reason: String): ServiceUnavailableException {
            logger.warn("mp_call_failed {}", reason)
            return ServiceUnavailableException()
        }

        private companion object {
            val PASSED_ON = setOf(400, 403, 404, 409)
            const val SUBJECT_PAGE = 500

            // Stops a server that ignores paging from looping forever: 1000 pages is 500k subjects.
            const val MAX_SUBJECT_PAGES = 1000
        }
    }
