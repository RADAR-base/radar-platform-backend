package org.radarbase.gatewayauth

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/** Asks Keto's read API whether the caller holds a permit. Any Keto failure is a 503, never an allow. */
class KetoChecker(readUrl: String) {
    private val checkUrl = "${readUrl.trimEnd('/')}/relation-tuples/check/openapi"

    private val client =
        HttpClient(CIO) {
            install(HttpTimeout) {
                connectTimeoutMillis = 1_000
                requestTimeoutMillis = 2_000
            }
            expectSuccess = false
        }

    /** @throws ForbiddenException on deny, [ServiceUnavailableException] when Keto fails. */
    suspend fun require(
        namespace: String,
        obj: String,
        permit: String,
        identity: GatewayIdentity,
    ) {
        if (!allowed(namespace, obj, permit, identity)) throw ForbiddenException()
    }

    /** @throws ServiceUnavailableException when Keto fails. */
    suspend fun allowed(
        namespace: String,
        obj: String,
        permit: String,
        identity: GatewayIdentity,
    ): Boolean {
        val body =
            buildJsonObject {
                put("namespace", namespace)
                put("object", obj)
                put("relation", permit)
                put("subject_id", identity.ketoSubjectId)
            }
        return try {
            val response =
                client.post(checkUrl) {
                    contentType(ContentType.Application.Json)
                    setBody(body.toString())
                }
            check(response.status.isSuccess()) { "status ${response.status.value}" }
            Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("allowed").jsonPrimitive.boolean
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "keto_check_error namespace={} permit={} subject={} error={}",
                namespace,
                permit,
                identity.ketoSubjectId,
                e.message ?: e.javaClass.simpleName,
            )
            throw ServiceUnavailableException("Authorization service unavailable")
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(KetoChecker::class.java)
    }
}
