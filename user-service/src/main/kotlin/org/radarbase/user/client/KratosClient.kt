package org.radarbase.user.client

import io.ktor.client.call.body
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.encodeURLParameter
import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.NotFoundException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.radarbase.user.config.UserServiceConfig
import org.radarbase.user.model.KratosCreateIdentityRequest
import org.radarbase.user.model.KratosRecoveryFlow
import org.radarbase.user.model.KratosRecoverySubmitRequest
import org.radarbase.user.model.KratosUser
import org.radarbase.user.service.ServiceTokenProvider
import org.slf4j.LoggerFactory

@Singleton
class KratosClient
    @Inject
    constructor(
        private val config: UserServiceConfig,
        ktorClientFactory: KtorClientFactory,
        private val tokenProvider: ServiceTokenProvider,
    ) {
        private val logger = LoggerFactory.getLogger(KratosClient::class.java)
        private val kratosConfig = config.kratos

        private val client =
            ktorClientFactory.createClient(
                baseUrl = kratosConfig.baseUrl,
                timeoutSeconds = kratosConfig.timeoutSeconds,
                maxRetriesCount = kratosConfig.maxRetries,
            )

        suspend fun checkHealth(): Boolean {
            return try {
                val response =
                    client
                        .get {
                            url("${config.kratos.baseUrl}${config.kratos.endpoints.health}")
                            header("Accept", "application/json")
                        }.body<String>()
                Json
                    .parseToJsonElement(response)
                    .jsonObject["status"]
                    ?.jsonPrimitive
                    ?.content == "ok"
            } catch (e: Exception) {
                logger.error("kratos_health_error error={}", e.javaClass.simpleName)
                false
            }
        }

        /** Every identity; one Kratos cannot decode is skipped and logged by id (R42). */
        suspend fun getIdentities(): List<KratosUser> =
            upstream(logger, "Kratos", "list_identities") {
                val token = tokenProvider.getToken()
                val body =
                    client
                        .get {
                            url("${config.kratos.baseUrl}${kratosConfig.endpoints.identities}")
                            header(HttpHeaders.Authorization, "Bearer $token")
                        }.requireSuccess()
                        .bodyAsText()
                Json.parseToJsonElement(body).jsonArray.mapNotNull { element ->
                    try {
                        json.decodeFromJsonElement(KratosUser.serializer(), element)
                    } catch (e: IllegalArgumentException) {
                        val id = (element as? JsonObject)?.get("id")?.jsonPrimitive?.contentOrNull
                        logger.warn("kratos_identity_skipped id={} error={}", id, e.javaClass.simpleName)
                        null
                    }
                }
            }

        /** @return null when Kratos has no such identity. */
        suspend fun getIdentity(identityId: String): KratosUser? =
            upstream(logger, "Kratos", "get_identity") {
                val token = tokenProvider.getToken()
                val response =
                    client.get {
                        url(
                            "${config.kratos.baseUrl}${kratosConfig.endpoints.identity.replace(
                                "{id}",
                                identityId.encodeURLParameter(spaceToPlus = false),
                            )}",
                        )
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }
                if (response.status == HttpStatusCode.NotFound) null else response.requireSuccess().body()
            }

        suspend fun getIdentityByEmail(email: String): KratosUser? =
            upstream(logger, "Kratos", "find_identity") {
                val token = tokenProvider.getToken()
                client
                    .get {
                        url("${config.kratos.baseUrl}${kratosConfig.endpoints.identities}")
                        parameter("credentials_identifier", email)
                        header(HttpHeaders.Authorization, "Bearer $token")
                    }.requireSuccess()
                    .body<List<KratosUser>>()
                    // Kratos ignores filters it does not know and then lists everyone: never take another identity.
                    .firstOrNull { it.traits.email.equals(email, ignoreCase = true) }
            }

        /**
         * Create an identity in Kratos.
         *
         * Note: creating identities via the admin API may not trigger Kratos webhooks,
         * so callers may need to manually notify downstream systems (e.g. Management Portal).
         */
        suspend fun createIdentity(request: KratosCreateIdentityRequest): KratosUser =
            upstream(logger, "Kratos", "create_identity") {
                val token = tokenProvider.getToken()
                val response =
                    client.post {
                        url("${config.kratos.baseUrl}${kratosConfig.endpoints.identities}")
                        header(HttpHeaders.Authorization, "Bearer $token")
                        contentType(ContentType.Application.Json)
                        setBody(request)
                    }
                when (response.status) {
                    HttpStatusCode.Conflict -> throw ClientErrorException("Identity already exists", 409)
                    HttpStatusCode.BadRequest -> throw BadRequestException("Kratos rejected the identity")
                    else -> response.requireSuccess().body()
                }
            }

        /** Deletes an identity; one Kratos does not have (any more) is not an error. */
        suspend fun deleteIdentity(identityId: String): Unit =
            upstream(logger, "Kratos", "delete_identity") {
                val response =
                    client.delete {
                        url(
                            "${config.kratos.baseUrl}${kratosConfig.endpoints.identity.replace(
                                "{id}",
                                identityId.encodeURLParameter(spaceToPlus = false),
                            )}",
                        )
                        header(HttpHeaders.Authorization, "Bearer ${tokenProvider.getToken()}")
                    }
                if (response.status != HttpStatusCode.NotFound) response.requireSuccess()
            }

        /**
         * Changes only `traits.email` and `state`, as a JSON Patch: everything else on the identity (metadata, other
         * traits, credentials) is left exactly as Kratos has it (R36). Nothing is sent when both are null.
         */
        suspend fun patchIdentity(
            identityId: String,
            email: String?,
            state: String?,
        ): KratosUser =
            upstream(logger, "Kratos", "patch_identity") {
                val ops =
                    buildJsonArray {
                        email?.let { add(replace("/traits/email", it)) }
                        state?.let { add(replace("/state", it)) }
                    }
                val token = tokenProvider.getToken()
                val response =
                    client.patch {
                        url(
                            "${config.kratos.baseUrl}${kratosConfig.endpoints.identity.replace(
                                "{id}",
                                identityId.encodeURLParameter(spaceToPlus = false),
                            )}",
                        )
                        header(HttpHeaders.Authorization, "Bearer $token")
                        contentType(ContentType.Application.Json)
                        setBody(ops.toString())
                    }
                when (response.status) {
                    HttpStatusCode.NotFound -> throw NotFoundException()
                    HttpStatusCode.Conflict -> throw ClientErrorException("Email already in use", 409)
                    HttpStatusCode.BadRequest -> throw BadRequestException("Kratos rejected the change")
                    else -> response.requireSuccess().body()
                }
            }

        private fun replace(
            path: String,
            value: String,
        ) = buildJsonObject {
            put("op", "replace")
            put("path", path)
            put("value", value)
        }

        /**
         * Trigger a Kratos recovery email for the provided email address.
         *
         * This uses the Kratos self-service recovery API flow:
         * 1) GET /self-service/recovery/api  → flow id
         * 2) POST /self-service/recovery?flow=<id> with { email, method }
         */
        suspend fun triggerRecoveryEmail(
            email: String,
            method: String = "link",
        ): Boolean =
            upstream(logger, "Kratos", "recovery") {
                val token = tokenProvider.getToken()
                val flow =
                    client
                        .get {
                            url("${config.kratos.baseUrl}${kratosConfig.endpoints.recoveryApi}")
                            header(HttpHeaders.Authorization, "Bearer $token")
                        }.requireSuccess()
                        .body<KratosRecoveryFlow>()

                val response =
                    client.post {
                        url("${config.kratos.baseUrl}${kratosConfig.endpoints.recovery}")
                        parameter("flow", flow.id)
                        header(HttpHeaders.Authorization, "Bearer $token")
                        contentType(ContentType.Application.Json)
                        setBody(KratosRecoverySubmitRequest(email = email, method = method))
                    }

                response.status.value in 200..299
            }

        companion object {
            private val json = KtorClientFactory.json
        }
    }
