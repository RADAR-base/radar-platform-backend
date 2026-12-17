package org.radarbase.gatewayauth

import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.future.await
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * Asks Keto's read API whether the caller holds a permit. Any Keto failure is a 503, never an allow.
 * Uses one process-wide JDK client, as radar-auth's `KetoReadClient` does: it reuses connections, where Ktor CIO
 * opened one per request and ran out of ephemeral ports under load (R38). [close] stops this checker, not the client.
 */
class KetoChecker(
    readUrl: String,
    private val httpClient: HttpClient = sharedClient,
    private val timeout: Duration = Duration.ofSeconds(2),
) : AutoCloseable {
    private val checkUrl = "${readUrl.trimEnd('/')}/relation-tuples/check/openapi?max-depth=$MAX_DEPTH"

    @Volatile
    private var closed = false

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

    /**
     * The [objects] on which the caller holds [permit]; the same answers as [allowed] for each, for filtering a list.
     * A global role costs one check in all; otherwise one per object, [LIST_PARALLELISM] at a time.
     * @throws ServiceUnavailableException when Keto fails.
     */
    suspend fun allowedAmong(
        namespace: String,
        objects: Collection<String>,
        permit: String,
        identity: GatewayIdentity,
    ): Set<String> {
        val distinct = objects.toSet()
        if (distinct.isEmpty()) return distinct
        if (check(Namespaces.PLATFORM, Namespaces.PLATFORM_OBJECT, permit, identity)) return distinct
        return distinct.chunked(LIST_PARALLELISM).flatMapTo(mutableSetOf()) { chunk ->
            coroutineScope {
                chunk.map { obj -> async { obj.takeIf { check(namespace, it, permit, identity) } } }.awaitAll()
            }.filterNotNull()
        }
    }

    /**
     * Whether the tuple `namespace:obj#relation@subjectNamespace:subjectObject` holds, e.g. that participant
     * `Subject:s1` is in `Project:p1` (`project` relation). A fact about the objects, not a permit of the caller.
     * @throws ServiceUnavailableException when Keto fails.
     */
    suspend fun isRelated(
        namespace: String,
        obj: String,
        relation: String,
        subjectNamespace: String,
        subjectObject: String,
    ): Boolean =
        ask(namespace, relation, "$subjectNamespace:<object>") {
            put("namespace", namespace)
            put("object", obj)
            put("relation", relation)
            put(
                "subject_set",
                buildJsonObject {
                    put("namespace", subjectNamespace)
                    put("object", subjectObject)
                    put("relation", "")
                },
            )
        }

    private suspend fun check(
        namespace: String,
        obj: String,
        permit: String,
        identity: GatewayIdentity,
    ): Boolean =
        // MP logins may be email addresses; logs carry no emails.
        ask(namespace, permit, identity.ketoSubjectId.takeUnless { '@' in it } ?: "<redacted>") {
            put("namespace", namespace)
            put("object", obj)
            put("relation", permit)
            put("subject_id", identity.ketoSubjectId)
        }

    private suspend fun ask(
        namespace: String,
        relation: String,
        logSubject: String,
        query: JsonObjectBuilder.() -> Unit,
    ): Boolean {
        val body = buildJsonObject(query)
        return try {
            check(!closed) { "closed" }
            val request =
                HttpRequest.newBuilder(URI.create(checkUrl))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build()
            // The JDK timeout stops at the response headers; this bounds the body read too.
            val response =
                withTimeoutOrNull(timeout.toMillis()) { httpClient.sendAsync(request, HttpResponse.BodyHandlers.ofString()).await() }
                    ?: error("timed out")
            check(response.statusCode() in 200..299) { "status ${response.statusCode()}" }
            // Only a JSON boolean counts; "true" as a string, numbers or null are a broken answer.
            val allowed = Json.parseToJsonElement(response.body()).jsonObject["allowed"] as? JsonPrimitive
            when {
                allowed == null || allowed.isString -> error("allowed is not a boolean")
                allowed.content == "true" -> true
                allowed.content == "false" -> false
                else -> error("allowed is not a boolean")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn(
                "keto_check_error namespace={} permit={} subject={} error={}",
                namespace,
                relation,
                logSubject,
                e.message ?: e.javaClass.simpleName,
            )
            throw ServiceUnavailableException("Authorization service unavailable")
        }
    }

    override fun close() {
        closed = true
    }

    companion object {
        private val logger = LoggerFactory.getLogger(KetoChecker::class.java)

        /** A request can only lower Keto's `limit.max_read_depth`; servers are configured with 10 (R6). */
        const val MAX_DEPTH = 10

        private const val LIST_PARALLELISM = 10

        private val sharedClient: HttpClient by lazy {
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(1))
                .build()
        }
    }
}
