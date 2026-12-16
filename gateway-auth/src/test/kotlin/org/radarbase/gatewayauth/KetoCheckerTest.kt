package org.radarbase.gatewayauth

import com.sun.net.httpserver.HttpServer
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class KetoCheckerTest {
    private val keto =
        GenericContainer("oryd/keto:v26.2.0")
            .withCopyToContainer(Transferable.of(KETO_CONFIG), "/home/ory/keto.yml")
            .withCopyToContainer(Transferable.of(NAMESPACES), "/home/ory/namespaces.ts")
            .withCommand("serve", "-c", "/home/ory/keto.yml")
            .withExposedPorts(4466, 4467)
            .waitingFor(Wait.forHttp("/health/ready").forPort(4466))

    private lateinit var checker: KetoChecker
    private val alice = GatewayIdentity("alice", isService = false)
    private val bob = GatewayIdentity("bob", isService = false)

    @BeforeAll
    fun start() {
        keto.start()
        checker = KetoChecker("http://${keto.host}:${keto.getMappedPort(4466)}")
        writeTuple(PROJECT_NAME, "admins", "alice")
    }

    @AfterAll
    fun stop() = keto.stop()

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
    fun keto_down_is_503() {
        val dead = KetoChecker("http://127.0.0.1:1")
        assertThrows<ServiceUnavailableException> {
            runBlocking { dead.allowed(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
        }
        assertThrows<ServiceUnavailableException> {
            runBlocking { dead.require(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
        }
    }

    @Test
    fun keto_timeout_is_503() {
        val stalled =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                createContext("/") { Thread.sleep(4_000) }
                start()
            }
        try {
            val slow = KetoChecker("http://127.0.0.1:${stalled.address.port}")
            val started = System.nanoTime()
            assertThrows<ServiceUnavailableException> {
                runBlocking { slow.require(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
            }
            assertTrue((System.nanoTime() - started) / 1_000_000 < 3_500, "must give up at the request timeout")
        } finally {
            stalled.stop(0)
        }
    }

    @Test
    fun keto_error_response_is_503() {
        // Keto's write port has no check endpoint, so it answers 404: an error status must never allow.
        val wrongPort = KetoChecker("http://${keto.host}:${keto.getMappedPort(4467)}")
        assertThrows<ServiceUnavailableException> {
            runBlocking { wrongPort.require(Namespaces.PROJECT, PROJECT_NAME, Permits.PROJECT_READ, alice) }
        }
    }

    private fun writeTuple(
        project: String,
        relation: String,
        subjectId: String,
    ) {
        val body = """{"namespace":"Project","object":"$project","relation":"$relation","subject_id":"$subjectId"}"""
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
            serve:
              read: { host: 0.0.0.0, port: 4466 }
              write: { host: 0.0.0.0, port: 4467 }
            """.trimIndent()

        val NAMESPACES =
            """
            import { Namespace, Context } from "@ory/keto-namespace-types"

            class User implements Namespace {}

            class Project implements Namespace {
              related: { admins: User[] }
              permits = {
                PROJECT_READ: (ctx: Context): boolean => this.related.admins.includes(ctx.subject),
                PROJECT_UPDATE: (ctx: Context): boolean => this.related.admins.includes(ctx.subject),
              }
            }
            """.trimIndent()
    }
}
