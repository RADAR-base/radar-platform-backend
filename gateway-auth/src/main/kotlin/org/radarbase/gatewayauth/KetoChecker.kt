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
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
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
    private val batchCheckUrl = "$tuplesUrl/batch/check?max-depth=$MAX_DEPTH"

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
     * A project or subject is checked first: every project links `Platform:radar`, so its permits admit the
     * platform's sys_admins and a subject's admit them through its project, in one call. Only a denial checks
     * `Platform:radar#permit` too, so a sys_admin still passes for a project or subject Keto does not hold and the
     * service answers 404 for it. Organizations and users do not link the platform: the platform is checked first.
     * @throws ServiceUnavailableException when Keto fails.
     */
    suspend fun allowed(
        namespace: String,
        obj: String,
        permit: String,
        identity: GatewayIdentity,
    ): Boolean =
        when (namespace) {
            Namespaces.PLATFORM -> check(namespace, obj, permit, identity)
            Namespaces.PROJECT, Namespaces.SUBJECT ->
                check(namespace, obj, permit, identity) ||
                    check(Namespaces.PLATFORM, Namespaces.PLATFORM_OBJECT, permit, identity)
            else ->
                check(Namespaces.PLATFORM, Namespaces.PLATFORM_OBJECT, permit, identity) ||
                    check(namespace, obj, permit, identity)
        }

    /**
     * The [projects] on which the caller holds [permit]; the same answers as [allowed] for each, for filtering a list.
     * A global role costs one check in all. Otherwise only the projects the caller has a role in, directly or through
     * an organization, are checked, in batches of [BATCH_SIZE], [LIST_PARALLELISM] batches at a time. A permit that Keto grants in any other way is not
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
        val batches = (distinct intersect projectsWithRole(identity)).chunked(BATCH_SIZE)
        return inParallel(batches) { batch ->
            batch.zip(checkAll(Namespaces.PROJECT, batch, permit, identity)).filter { it.second }.map { it.first }
        }.flatten().toSet()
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

    private suspend fun <I, T> inParallel(
        items: Collection<I>,
        block: suspend (I) -> T,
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
        ask(namespace, permit, logSubject(identity)) {
            put("namespace", namespace)
            put("object", obj)
            put("relation", permit)
            put("subject_id", identity.ketoSubjectId)
        }

    /** One answer per object, in order, from one batch request of at most [BATCH_SIZE] objects. */
    private suspend fun checkAll(
        namespace: String,
        objects: List<String>,
        permit: String,
        identity: GatewayIdentity,
    ): List<Boolean> {
        val query =
            buildJsonObject {
                putJsonArray("tuples") {
                    objects.forEach {
                        addJsonObject {
                            put("namespace", namespace)
                            put("object", it)
                            put("relation", permit)
                            put("subject_id", identity.ketoSubjectId)
                        }
                    }
                }
            }
        val request =
            HttpRequest.newBuilder(URI.create(batchCheckUrl))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(query.toString()))
        return send(request, namespace, permit, logSubject(identity)) { body ->
            val results = body.getValue("results").jsonArray
            check(results.size == objects.size) { "${results.size} answers for ${objects.size} checks" }
            results.map { result ->
                // Keto reports a failed check in the batch as a result with an error, not as a status.
                check(result.jsonObject["error"]?.jsonPrimitive?.contentOrNull.isNullOrEmpty()) { "a check failed" }
                allowedOf(result.jsonObject)
            }
        }
    }

    // MP logins may be email addresses; logs carry no emails.
    private fun logSubject(identity: GatewayIdentity) = identity.ketoSubjectId.takeUnless { '@' in it } ?: "<redacted>"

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
        return send(request, namespace, relation, logSubject, ::allowedOf)
    }

    /** Only a JSON boolean counts; "true" as a string, numbers or null are a broken answer. */
    private fun allowedOf(answer: JsonObject): Boolean {
        val allowed = answer["allowed"] as? JsonPrimitive
        return when {
            allowed == null || allowed.isString -> error("allowed is not a boolean")
            allowed.content == "true" -> true
            allowed.content == "false" -> false
            else -> error("allowed is not a boolean")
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

        /** Keto's default `limit.max_batch_size`; it answers a larger batch with 400. */
        private const val BATCH_SIZE = 10

        private const val PAGE_SIZE = 1000

        private val sharedClient: HttpClient by lazy {
            HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1)
                .connectTimeout(Duration.ofSeconds(1))
                .build()
        }
    }
}
