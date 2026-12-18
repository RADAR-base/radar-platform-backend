package org.radarbase.gatewayauth

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.containers.wait.strategy.WaitAllStrategy
import org.testcontainers.images.builder.Transferable
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KetoCheckerTest {
    private val keto =
        GenericContainer("oryd/keto:v26.2.0")
            .withCopyToContainer(Transferable.of(KETO_CONFIG), "/home/ory/keto.yml")
            .withCopyToContainer(Transferable.of(NAMESPACES), "/home/ory/namespaces.ts")
            .withCommand("serve", "-c", "/home/ory/keto.yml")
            .withExposedPorts(4466, 4467)
            // Both APIs: tuples are written to 4467 as soon as the container is up.
            .waitingFor(
                WaitAllStrategy().withStrategy(
                    Wait.forHttp("/health/ready").forPort(4466),
                ).withStrategy(Wait.forHttp("/health/ready").forPort(4467)),
            )

    private lateinit var checker: KetoChecker
    private val alice = GatewayIdentity("alice", isService = false)
    private val bob = GatewayIdentity("bob", isService = false)
    private val root = GatewayIdentity("root", isService = false)

    @BeforeAll
    fun start() {
        keto.start()
        checker = KetoChecker("http://${keto.host}:${keto.getMappedPort(4466)}")
        writeTuple(PROJECT_NAME, "admins", "alice")
        writeTuple("radar", "sys_admins", "root", namespace = Namespaces.PLATFORM)
        // Every project links the platform, as ManagementPortal writes it.
        for (project in listOf(PROJECT_NAME, "a project nobody holds a role in")) {
            writeTuple(project, "platform", subjectSet = Namespaces.PLATFORM to Namespaces.PLATFORM_OBJECT)
        }
        writeTuple("other3", "organization", subjectSet = Namespaces.ORGANIZATION to "org1")
        writeTuple("other4", "organization", subjectSet = Namespaces.ORGANIZATION to "org2")
        writeTuple("org1", "admins", "orgadmin", namespace = Namespaces.ORGANIZATION)
        writeTuple("s1", "project", subjectSet = Namespaces.PROJECT to PROJECT_NAME, namespace = Namespaces.SUBJECT)
    }

    @AfterAll
    fun stop() {
        checker.close()
        keto.stop()
    }

    @Test
    fun keto_allow_passes() =
        runBlocking {
            assertTrue(checker.allowed(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_UPDATE, alice))
            checker.require(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_UPDATE, alice)
        }

    @Test
    fun keto_deny_is_403() {
        runBlocking { assertFalse(checker.allowed(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_UPDATE, bob)) }
        assertThrows<ForbiddenException> {
            runBlocking { checker.require(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_UPDATE, bob) }
        }
        assertThrows<ForbiddenException> {
            runBlocking { checker.require(Namespaces.PROJECT, "other project", Permits.PROJECT_UPDATE, alice) }
        }
    }

    @Test
    fun sys_admin_is_allowed_on_every_object() =
        runBlocking {
            // Projects admit the platform's sys_admins through their platform link; Platform itself directly.
            checker.require(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_UPDATE, root)
            checker.require(Namespaces.PROJECT, "a project nobody holds a role in", Permits.PROJECT_READ, root)
            checker.require(Namespaces.PLATFORM, Namespaces.PLATFORM_OBJECT, Permits.PROJECT_READ, root)
            assertFalse(checker.allowed(Namespaces.PLATFORM, Namespaces.PLATFORM_OBJECT, Permits.PROJECT_READ, alice))
        }

    @Test
    fun sys_admin_passes_on_a_project_keto_does_not_hold_so_the_service_can_answer_404() =
        runBlocking {
            checker.require(Namespaces.PROJECT, "no such project", Permits.PROJECT_READ, root)
            assertFalse(checker.allowed(Namespaces.PROJECT, "no such project", Permits.PROJECT_READ, alice))
        }

    @Test
    fun a_project_or_subject_check_costs_one_call_and_others_check_the_platform_first() {
        fun calls(
            namespace: String,
            allowed: Boolean = false,
        ): Int {
            val checks = AtomicInteger()
            stub { exchange ->
                checks.incrementAndGet()
                val body = """{"allowed":$allowed}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }.use { (url) ->
                KetoChecker(url).use { runBlocking { it.allowed(namespace, "x", Permits.PROJECT_READ, alice) } }
            }
            return checks.get()
        }
        assertEquals(1, calls(Namespaces.PROJECT, allowed = true))
        assertEquals(1, calls(Namespaces.SUBJECT, allowed = true))
        // A denial also asks the platform, for objects Keto does not hold
        assertEquals(2, calls(Namespaces.PROJECT))
        assertEquals(2, calls(Namespaces.SUBJECT))
        assertEquals(2, calls(Namespaces.ORGANIZATION))
        assertEquals(2, calls(Namespaces.USER))
        assertEquals(1, calls(Namespaces.PLATFORM))
    }

    @Test
    fun a_list_keeps_only_the_allowed_objects() =
        runBlocking {
            val objects = listOf(PROJECT_NAME) + (1..25).map { "other$it" }

            suspend fun readable(identity: GatewayIdentity) = checker.allowedProjects(objects, Permits.PROJECT_READ, identity)
            assertEquals(setOf(PROJECT_NAME), readable(alice))
            assertEquals(setOf("other3"), readable(GatewayIdentity("orgadmin", isService = false)))
            assertEquals(emptySet<String>(), readable(bob))
            assertEquals(objects.toSet(), readable(root))
        }

    @Test
    fun a_list_costs_one_check_for_a_global_role_and_fails_closed() {
        val checks = AtomicInteger()
        val objects = (1..25).map { "p$it" }
        stub { exchange ->
            checks.incrementAndGet()
            val body = """{"allowed":true}""".toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }.use { (url) ->
            KetoChecker(url).use { runBlocking { it.allowedProjects(objects, Permits.PROJECT_READ, root) } }
        }
        assertEquals(1, checks.get())
    }

    @Test
    fun a_list_checks_only_the_projects_the_caller_has_a_role_in() {
        val checked = ConcurrentLinkedQueue<String>()
        stub { listStub(it, checked) }.use { (url) ->
            KetoChecker(url).use {
                val objects = (1..25).map { "p$it" }
                // p2 and p3 come from two pages of the caller's own roles, p4 from an organization; Keto denies p3.
                val readable = runBlocking { it.allowedProjects(objects, Permits.PROJECT_READ, alice) }
                assertEquals(setOf("p2", "p4"), readable)
            }
        }
        assertEquals(listOf("p2", "p3", "p4", Namespaces.PLATFORM_OBJECT), checked.sorted())
    }

    @Test
    fun a_list_checks_its_projects_in_batches_of_ten() {
        val batches = ConcurrentLinkedQueue<Int>()
        val roles = (1..25).map { "p$it" }
        stub { exchange ->
            if (exchange.requestMethod == "GET" && "namespace=Project" in exchange.requestURI.query) {
                exchange.respond(
                    200,
                    roles.joinToString(",", """{"relation_tuples":[""", """],"next_page_token":""}""") { """{"object":"$it"}""" },
                )
            } else {
                listStub(exchange, ConcurrentLinkedQueue(), batches = batches)
            }
        }.use { (url) ->
            val readable = KetoChecker(url).use { runBlocking { it.allowedProjects(roles, Permits.PROJECT_READ, alice) } }
            assertEquals(setOf("p2", "p4"), readable)
        }
        // Keto refuses batches over its default limit.max_batch_size of 10.
        assertEquals(listOf(5, 10, 10), batches.sorted())
    }

    @Test
    fun a_list_with_any_broken_answer_is_503() {
        // The caller's roles, their organizations, the projects of one, and a single check.
        for (broken in listOf(
            "namespace=Project&subject_id=",
            "namespace=Organization",
            "subject_set.object=org1",
            "p4",
            "error",
            "short",
        )) {
            stub { listStub(it, ConcurrentLinkedQueue(), broken) }.use { (url) ->
                KetoChecker(url).use {
                    val objects = (1..25).map { "p$it" }
                    assertThrows<ServiceUnavailableException>(broken) {
                        runBlocking { it.allowedProjects(objects, Permits.PROJECT_READ, alice) }
                    }
                }
            }
        }
    }

    @Test
    fun keto_down_is_503() =
        KetoChecker("http://127.0.0.1:1").use<KetoChecker, Unit> { dead ->
            assertThrows<ServiceUnavailableException> {
                runBlocking { dead.allowed(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
            }
            assertThrows<ServiceUnavailableException> {
                runBlocking { dead.require(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
            }
        }

    @Test
    fun keto_timeout_is_503() {
        val release = CountDownLatch(1)
        stub({ release.await() }).use { (url, _) ->
            KetoChecker(url).use { slow ->
                // The server never answers until released; only the client's own timeout can end the call.
                assertTimeoutPreemptively(Duration.ofSeconds(20)) {
                    assertThrows<ServiceUnavailableException> {
                        runBlocking { slow.require(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
                    }
                }
            }
            release.countDown()
        }
    }

    @Test
    fun keto_error_response_is_503() {
        // Keto's write port has no check endpoint, so it answers 404: an error status must never allow.
        KetoChecker("http://${keto.host}:${keto.getMappedPort(4467)}").use { wrongPort ->
            assertThrows<ServiceUnavailableException> {
                runBlocking { wrongPort.require(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
            }
        }
    }

    @Test
    fun allowed_must_be_a_json_boolean() {
        for (body in listOf("""{"allowed":"true"}""", """{"allowed":1}""", """{"allowed":null}""", """{}""")) {
            stub({ it.respond(200, body) }).use { (url, _) ->
                KetoChecker(url).use { odd ->
                    assertThrows<ServiceUnavailableException>(body) {
                        runBlocking { odd.allowed(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
                    }
                }
            }
        }
    }

    @Test
    fun only_a_json_true_allows() {
        stub({ it.respond(200, """{"allowed":true}""") }).use { (url, _) ->
            KetoChecker(url).use { assertTrue(runBlocking { it.allowed(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }) }
        }
        stub({ it.respond(200, """{"allowed":false}""") }).use { (url, _) ->
            KetoChecker(url).use { assertFalse(runBlocking { it.allowed(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }) }
        }
    }

    @Test
    fun connections_are_reused() {
        // Ktor CIO opened a connection per request and ran out of ephemeral ports under load (R38).
        val clientPorts = java.util.Collections.synchronizedSet(mutableSetOf<Int>())
        stub({
            clientPorts += it.remoteAddress.port
            it.respond(200, """{"allowed":false}""")
        }).use { (url, _) ->
            KetoChecker(url).use { checker ->
                repeat(20) { runBlocking { checker.allowed(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) } }
            }
        }
        assertTrue(clientPorts.size <= 2, "connections: ${clientPorts.size}")
    }

    @Test
    fun a_stalled_body_is_503() {
        val release = CountDownLatch(1)
        stub({
            it.sendResponseHeaders(200, 0)
            it.responseBody.write("""{"allo""".toByteArray())
            it.responseBody.flush()
            release.await()
        }).use { (url, _) ->
            KetoChecker(url).use { slow ->
                // Headers arrive at once; only a timeout over the whole call ends it.
                assertTimeoutPreemptively(Duration.ofSeconds(10)) {
                    assertThrows<ServiceUnavailableException> {
                        runBlocking { slow.require(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
                    }
                }
            }
            release.countDown()
        }
    }

    @Test
    fun a_closed_checker_never_allows() {
        stub({ it.respond(200, """{"allowed":true}""") }).use { (url, _) ->
            val closed = KetoChecker(url).apply { close() }
            assertThrows<ServiceUnavailableException> {
                runBlocking { closed.allowed(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
            }
        }
    }

    @Test
    fun relation_to_an_object_is_checked_exactly() {
        runBlocking {
            assertTrue(checker.isRelated(Namespaces.SUBJECT, "s1", "project", Namespaces.PROJECT, PROJECT_NAME))
            assertFalse(checker.isRelated(Namespaces.SUBJECT, "s1", "project", Namespaces.PROJECT, "other"))
            assertFalse(checker.isRelated(Namespaces.SUBJECT, "s2", "project", Namespaces.PROJECT, PROJECT_NAME))
            assertFalse(checker.isRelated(Namespaces.SUBJECT, "s1", "former_projects", Namespaces.PROJECT, PROJECT_NAME))
            KetoChecker("http://127.0.0.1:1").use { dead ->
                assertThrows<ServiceUnavailableException> {
                    runBlocking { dead.isRelated(Namespaces.SUBJECT, "s1", "project", Namespaces.PROJECT, PROJECT_NAME) }
                }
            }
        }
    }

    @Test
    fun error_log_redacts_email_shaped_subject() {
        val logger = LoggerFactory.getLogger(KetoChecker::class.java) as Logger
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        logger.addAppender(appender)
        try {
            KetoChecker("http://127.0.0.1:1").use { dead ->
                val researcher = GatewayIdentity("jane.doe@example.org", isService = false)
                assertThrows<ServiceUnavailableException> {
                    runBlocking { dead.allowed(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, researcher) }
                }
                assertThrows<ServiceUnavailableException> {
                    runBlocking { dead.allowed(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
                }
            }
        } finally {
            logger.detachAppender(appender)
        }
        val lines = appender.list.map { it.formattedMessage }
        assertEquals(2, lines.size, lines.toString())
        assertTrue(lines.none { "jane.doe" in it || "example.org" in it }, lines.toString())
        assertTrue("subject=<redacted>" in lines[0], lines[0])
        assertTrue("subject=alice" in lines[1], lines[1])
    }

    /** Keto as alice sees it: roles in p2, p3 (second page) and, through org1, p4 and p99; a check denies p3. */
    private fun listStub(
        exchange: HttpExchange,
        checked: MutableCollection<String>,
        broken: String? = null,
        batches: MutableCollection<Int>? = null,
    ) {
        fun tuples(
            vararg objects: String,
            next: String = "",
        ) = objects.joinToString(",", """{"relation_tuples":[""", """],"next_page_token":"$next"}""") {
            """{"namespace":"any","object":"$it","relation":"any"}"""
        }
        val request = exchange.requestBody.readBytes().decodeToString()
        if ("/batch/" in exchange.requestURI.path) {
            val objects =
                Json.parseToJsonElement(request).jsonObject.getValue("tuples").jsonArray.map {
                    it.jsonObject.getValue("object").jsonPrimitive.content
                }
            batches?.add(objects.size)
            checked += objects
            val results =
                when (broken) {
                    "short" -> objects.drop(1)
                    else -> objects
                }.joinToString(",", """{"results":[""", "]}") {
                    val failed = broken == "error" && it == "p4"
                    if (failed) """{"allowed":false,"error":"broken"}""" else """{"allowed":${it == "p2" || it == "p4"}}"""
                }
            return exchange.respond(if (broken in objects) 500 else 200, results)
        }
        if (exchange.requestMethod == "POST") {
            val obj = Json.parseToJsonElement(request).jsonObject["object"]!!.jsonPrimitive.content
            checked += obj
            return exchange.respond(if (obj == broken) 500 else 200, """{"allowed":${obj == "p2" || obj == "p4"}}""")
        }
        val query = exchange.requestURI.query
        val body =
            when {
                "subject_set.object=org1" in query -> tuples("p4", "p99")
                "namespace=Organization" in query -> tuples("org1")
                "page_token=second" in query -> tuples("p3")
                else -> tuples("p2", next = "second")
            }
        exchange.respond(if (broken != null && broken in query) 500 else 200, body)
    }

    /** A local HTTP server answering every request with [handler]; closes with the returned pair's second element. */
    private fun stub(handler: (HttpExchange) -> Unit): AutoCloseablePair {
        val server =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                executor = Executors.newCachedThreadPool()
                createContext("/", handler)
                start()
            }
        return AutoCloseablePair("http://127.0.0.1:${server.address.port}", server)
    }

    private data class AutoCloseablePair(val url: String, val server: HttpServer) : AutoCloseable {
        override fun close() = server.stop(0)
    }

    private fun HttpExchange.respond(
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray()
        responseHeaders.add("Content-Type", "application/json")
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }

    private fun writeTuple(
        obj: String,
        relation: String,
        subjectId: String? = null,
        namespace: String = Namespaces.PROJECT,
        subjectSet: Pair<String, String>? = null,
    ) {
        val subject =
            subjectId?.let { "\"subject_id\":\"$it\"" }
                ?: """"subject_set":{"namespace":"${subjectSet!!.first}","object":"${subjectSet.second}","relation":""}"""
        val body = """{"namespace":"$namespace","object":"$obj","relation":"$relation",$subject}"""
        val request =
            HttpRequest.newBuilder(URI("http://${keto.host}:${keto.getMappedPort(4467)}/admin/relation-tuples"))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() in 200..299) { "tuple write failed: ${response.statusCode()} ${response.body()}" }
    }

    companion object {
        // Names MP allows include spaces, apostrophes and @.
        const val PROJECT_NAME = "O'Brien study @x"

        val KETO_CONFIG =
            """
            dsn: memory
            namespaces:
              location: file:///home/ory/namespaces.ts
            limit:
              max_read_depth: 10
            serve:
              read: { host: 0.0.0.0, port: 4466 }
              write: { host: 0.0.0.0, port: 4467 }
            """.trimIndent()

        val NAMESPACES =
            """
            import { Namespace, Context } from "@ory/keto-namespace-types"

            class User implements Namespace {}

            class Platform implements Namespace {
              related: { sys_admins: User[] }
              permits = {
                PROJECT_READ: (ctx: Context): boolean => this.related.sys_admins.includes(ctx.subject),
                PROJECT_UPDATE: (ctx: Context): boolean => this.related.sys_admins.includes(ctx.subject),
              }
            }

            class Organization implements Namespace {
              related: { admins: User[] }
            }

            class Project implements Namespace {
              related: { platform: Platform[]; organization: Organization[]; admins: User[] }
              permits = {
                PROJECT_READ: (ctx: Context): boolean =>
                  this.related.admins.includes(ctx.subject) ||
                  this.related.organization.traverse((o) => o.related.admins.includes(ctx.subject)) ||
                  this.related.platform.traverse((p) => p.related.sys_admins.includes(ctx.subject)),
                PROJECT_UPDATE: (ctx: Context): boolean =>
                  this.related.admins.includes(ctx.subject) ||
                  this.related.platform.traverse((p) => p.related.sys_admins.includes(ctx.subject)),
              }
            }

            class Subject implements Namespace {
              related: { project: Project[]; former_projects: Project[] }
            }
            """.trimIndent()
    }
}
