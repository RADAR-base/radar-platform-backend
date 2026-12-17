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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.slf4j.LoggerFactory
import java.net.URI
import java.net.URLEncoder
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
    private val tuplesUrl = "${readUrl.trimEnd('/')}/relation-tuples"
    private val checkUrl = "$tuplesUrl/check/openapi?max-depth=$MAX_DEPTH"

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
     * The [projects] on which the caller holds [permit]; the same answers as [allowed] for each, for filtering a list.
     * A global role costs one check in all. Otherwise only the projects the caller has a role in, directly or through
     * an organization, are checked, [LIST_PARALLELISM] at a time. A permit that Keto grants in any other way is not
     * listed: extend [projectsWithRole] when the namespaces gain one.
     * @throws ServiceUnavailableException when Keto fails.
     */
    suspend fun allowedProjects(
        projects: Collection<String>,
        permit: String,
        identity: GatewayIdentity,
    ): Set<String> {
        val distinct = projects.toSet()
        if (distinct.isEmpty()) return distinct
        if (check(Namespaces.PLATFORM, Namespaces.PLATFORM_OBJECT, permit, identity)) return distinct
        return inParallel(distinct intersect projectsWithRole(identity)) { project ->
            project.takeIf { check(Namespaces.PROJECT, it, permit, identity) }
        }.filterNotNullTo(mutableSetOf())
    }

    private suspend fun projectsWithRole(identity: GatewayIdentity): Set<String> {
        val subject = identity.ketoSubjectId
        val organizations = objects(Namespaces.ORGANIZATION, "subject_id" to subject)
        val inOrganizations =
            inParallel(organizations) {
                objects(
                    Namespaces.PROJECT,
                    "relation" to "organization",
                    "subject_set.namespace" to Namespaces.ORGANIZATION,
                    "subject_set.object" to it,
                    "subject_set.relation" to "",
                )
            }
        return objects(Namespaces.PROJECT, "subject_id" to subject) + inOrganizations.flatten()
    }

    private suspend fun <T> inParallel(
        items: Collection<String>,
        block: suspend (String) -> T,
    ): List<T> =
        items.chunked(LIST_PARALLELISM).flatMap { chunk ->
            coroutineScope { chunk.map { async { block(it) } }.awaitAll() }
        }

    /** The objects of every tuple in [namespace] that matches [filter]. */
    private suspend fun objects(
        namespace: String,
        vararg filter: Pair<String, String>,
    ): Set<String> {
        val found = mutableSetOf<String>()
        var page = ""
        do {
            val query =
                (listOf("namespace" to namespace) + filter + listOf("page_size" to "$PAGE_SIZE", "page_token" to page))
                    .joinToString("&") { (name, value) -> "$name=${URLEncoder.encode(value, Charsets.UTF_8)}" }
            page =
                send(HttpRequest.newBuilder(URI.create("$tuplesUrl?$query")), namespace, "list", "<redacted>") { body ->
                    body.getValue("relation_tuples").jsonArray.mapTo(found) {
                        it.jsonObject.getValue("object").jsonPrimitive.content
                    }
                    body["next_page_token"]?.jsonPrimitive?.contentOrNull.orEmpty()
                }
        } while (page.isNotEmpty())
        return found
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
        val request =
            HttpRequest.newBuilder(URI.create(checkUrl))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(buildJsonObject(query).toString()))
        return send(request, namespace, relation, logSubject) { body ->
            // Only a JSON boolean counts; "true" as a string, numbers or null are a broken answer.
            val allowed = body["allowed"] as? JsonPrimitive
            when {
                allowed == null || allowed.isString -> error("allowed is not a boolean")
                allowed.content == "true" -> true
                allowed.content == "false" -> false
                else -> error("allowed is not a boolean")
            }
        }
    }

    private suspend fun <T> send(
        request: HttpRequest.Builder,
        namespace: String,
        relation: String,
        logSubject: String,
        parse: (JsonObject) -> T,
    ): T =
        try {
            check(!closed) { "closed" }
            // The JDK timeout stops at the response headers; this bounds the body read too.
            val response =
                withTimeoutOrNull(timeout.toMillis()) {
                    httpClient.sendAsync(request.timeout(timeout).build(), HttpResponse.BodyHandlers.ofString()).await()
                } ?: error("timed out")
            check(response.statusCode() in 200..299) { "status ${response.statusCode()}" }
            parse(Json.parseToJsonElement(response.body()).jsonObject)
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

    override fun close() {
        closed = true
    }

    companion object {
        private val logger = LoggerFactory.getLogger(KetoChecker::class.java)

        /** A request can only lower Keto's `limit.max_read_depth`; servers are configured with 10 (R6). */
        const val MAX_DEPTH = 10

        private const val LIST_PARALLELISM = 10

        private const val PAGE_SIZE = 1000

        private val sharedClient: HttpClient by lazy {
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(1))
                .build()
        }
    }
}
