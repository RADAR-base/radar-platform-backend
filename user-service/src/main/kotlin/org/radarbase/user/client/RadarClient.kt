package org.radarbase.user.client

import io.ktor.client.call.body
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.radarbase.user.config.UserServiceConfig
import org.radarbase.user.model.KratosSubjectWebhookDTO
import org.radarbase.user.model.ManagementPortalProxyResponse
import org.radarbase.user.model.RadarOrganization
import org.radarbase.user.model.RadarProject
import org.radarbase.user.model.RadarUser
import org.radarbase.user.service.ServiceTokenProvider
import org.slf4j.LoggerFactory

@Singleton
class RadarClient
    @Inject
    constructor(
        private val config: UserServiceConfig,
        ktorClientFactory: KtorClientFactory,
        private val tokenProvider: ServiceTokenProvider,
    ) {
        private val logger = LoggerFactory.getLogger(RadarClient::class.java)
        private val radarConfig = config.managementPortal

        private val client =
            ktorClientFactory.createClient(
                baseUrl = radarConfig.baseUrl,
                timeoutSeconds = radarConfig.timeoutSeconds,
                maxRetriesCount = radarConfig.maxRetries,
            )

        suspend fun checkHealth(): Boolean {
            return try {
                val response =
                    client
                        .get {
                            url("${config.managementPortal.baseUrl}${config.managementPortal.endpoints.health}")
                            header("Accept", "application/json")
                        }.body<String>()

                // TODO: Check other components like db are UP too
                Json
                    .parseToJsonElement(response)
                    .jsonObject["status"]
                    ?.jsonPrimitive
                    ?.content == "UP"
            } catch (e: Exception) {
                logger.error("mp_health_error error={}", e.javaClass.simpleName)
                false
            }
        }

        /** All MP projects (id and name only). */
        suspend fun getProjects(): List<RadarProject> =
            upstream(logger, "Management Portal", "list_projects") {
                client.get {
                    url("${config.managementPortal.baseUrl}/api/projects?minimized=true")
                    bearer()
                }.requireSuccess().body()
            }

        suspend fun getOrganizations(): List<RadarOrganization> =
            upstream(logger, "Management Portal", "list_organizations") {
                client.get {
                    url("${config.managementPortal.baseUrl}/api/organizations")
                    bearer()
                }.requireSuccess().body()
            }

        suspend fun getUsers(projectId: String): List<RadarUser> =
            upstream(logger, "Management Portal", "list_users") {
                client.get {
                    url(usersUrl(projectId))
                    bearer()
                }.requireSuccess().body()
            }

        /**
         * Create a researcher, which MP creates the Kratos identity for, at `POST {endpoints.createUser}`: upstream
         * MP's `/api/users` by default, or the fork's `/api/projects/{projectId}/users` when configured (R48).
         *
         * @return MP's status and, on success only, its body.
         */
        suspend fun createUserRaw(
            projectId: String,
            jsonBody: String,
        ): ManagementPortalProxyResponse =
            upstream(logger, "Management Portal", "create_user") {
                val response =
                    client.post {
                        url(
                            "${config.managementPortal.baseUrl}${radarConfig.endpoints.createUser.replace(
                                "{projectId}",
                                projectId.encodeURLParameter(spaceToPlus = false),
                            )}",
                        )
                        bearer()
                        contentType(ContentType.Application.Json)
                        setBody(jsonBody)
                    }
                ManagementPortalProxyResponse(
                    status = response.status.value,
                    body = response.bodyAsText().takeIf { response.status.isSuccess() }?.ifBlank { null },
                )
            }

        suspend fun getParticipants(projectId: String): List<RadarUser> =
            upstream(logger, "Management Portal", "list_subjects") {
                client.get {
                    url(
                        "${config.managementPortal.baseUrl}${radarConfig.endpoints.participants.replace(
                            "{projectId}",
                            projectId.encodeURLParameter(spaceToPlus = false),
                        )}?size=1000",
                    )
                    bearer()
                }.requireSuccess().body()
            }

        /** MP subject [participantId] (its login), whatever its project; null when MP has none. */
        suspend fun getParticipant(
            projectId: String,
            participantId: String,
        ): RadarUser? =
            upstream(logger, "Management Portal", "get_subject") {
                val response =
                    client.get {
                        url(
                            "${config.managementPortal.baseUrl}${radarConfig.endpoints.participant}/${participantId.encodeURLParameter(
                                spaceToPlus = false,
                            )}",
                        )
                        bearer()
                    }
                if (response.status == HttpStatusCode.NotFound) null else response.requireSuccess().body()
            }

        suspend fun updateUser(
            projectId: String,
            userId: String,
            updatedUser: RadarUser,
        ): RadarUser =
            upstream(logger, "Management Portal", "update_user") {
                client.put {
                    url("${usersUrl(projectId)}/${userId.encodeURLParameter(spaceToPlus = false)}")
                    bearer()
                    contentType(ContentType.Application.Json)
                    setBody(updatedUser)
                }.requireSuccess().body()
            }

        suspend fun updateParticipant(
            projectId: String,
            participantId: String,
            updatedParticipant: RadarUser,
        ): RadarUser =
            upstream(logger, "Management Portal", "update_subject") {
                client.put {
                    url("${config.managementPortal.baseUrl}${radarConfig.endpoints.participant}")
                    bearer()
                    contentType(ContentType.Application.Json)
                    setBody(updatedParticipant)
                }.requireSuccess().body()
            }

        /**
         * Manually call the Management Portal Kratos subjects webhook.
         * This is needed when identities are created via the Kratos admin API (webhook may not fire).
         *
         * @return true if the call succeeded, false otherwise
         */
        suspend fun callKratosSubjectsWebhook(payload: KratosSubjectWebhookDTO): Boolean =
            try {
                upstream(logger, "Management Portal", "subjects_webhook") {
                    client.post {
                        url("${config.managementPortal.baseUrl}${radarConfig.endpoints.kratosSubjectsWebhook}")
                        bearer()
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }.status.isSuccess()
                }
            } catch (e: ServiceUnavailableException) {
                false
            }

        private fun usersUrl(projectId: String) =
            "${config.managementPortal.baseUrl}${radarConfig.endpoints.users.replace(
                "{projectId}",
                projectId.encodeURLParameter(spaceToPlus = false),
            )}"

        private suspend fun HttpRequestBuilder.bearer() = header(HttpHeaders.Authorization, "Bearer ${tokenProvider.getToken()}")
    }
