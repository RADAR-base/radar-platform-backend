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
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory

/**
 * Asks Keto's read API whether the caller holds a permit. Any Keto failure is a 503, never an allow.
 * Owns an HTTP client: use one instance per service and [close] it on shutdown.
 */
class KetoChecker(readUrl: String) : AutoCloseable {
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

    /**
     * Global roles first, as radar-auth does: `Platform:radar#permit`, then the object itself.
     * @throws ServiceUnavailableException when Keto fails.
     */
    suspend fun allowed(
        namespace: String,
        obj: String,
        permit: String,
        identity: GatewayIdentity,
    ): Boolean =
        check(Namespaces.PLATFORM, Namespaces.PLATFORM_OBJECT, permit, identity) ||
            (namespace != Namespaces.PLATFORM && check(namespace, obj, permit, identity))

    private suspend fun check(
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
            val allowed = Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("allowed").jsonPrimitive
            // Only a JSON boolean counts; "true" as a string, numbers or null are a broken answer.
            check(!allowed.isString) { "allowed is not a boolean" }
            checkNotNull(allowed.booleanOrNull) { "allowed is not a boolean" }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "keto_check_error namespace={} permit={} subject={} error={}",
                namespace,
                permit,
                // MP logins may be email addresses; logs carry no emails.
                identity.ketoSubjectId.takeUnless { '@' in it } ?: "<redacted>",
                e.message ?: e.javaClass.simpleName,
            )
            throw ServiceUnavailableException("Authorization service unavailable")
        }
    }

    override fun close() = client.close()

    companion object {
        private val logger = LoggerFactory.getLogger(KetoChecker::class.java)
    }
}
