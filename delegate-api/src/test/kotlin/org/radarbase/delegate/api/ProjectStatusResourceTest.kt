package org.radarbase.delegate.api

import jakarta.ws.rs.core.Response
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.glassfish.jersey.client.ClientConfig
import org.glassfish.jersey.server.ResourceConfig
import org.glassfish.jersey.test.JerseyTest
import org.glassfish.jersey.test.TestProperties
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.radarbase.delegate.service.ManagementPortalClient
import org.radarbase.gatewayauth.TestJwks
import java.time.Duration
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** `GET /api/v2/delegate/projects/{projectName}/status`: anonymous, answered from MP's projects (spec §8.3, §8.5). */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ProjectStatusResourceTest {
    private val jwks = TestJwks()
    private lateinit var mp: MpStub
    private lateinit var app: JerseyTest

    @BeforeEach
    fun setUp() {
        mp =
            MpStub(
                listOf(
                    MpStub.project(1, "ongoing", "ONGOING", mapOf("tags" to "covid, sleep ,,wearables")),
                    MpStub.project(2, "unset", null),
                    MpStub.project(3, "ended", "ENDED", mapOf("tags" to "secret-tag")),
                    MpStub.project(4, "planning", "PLANNING"),
                    MpStub.project(5, "follow-up", "FOLLOW_UP"),
                    MpStub.project(6, "archived", "ARCHIVED"),
                    MpStub.project(7, "my study's 2", "ONGOING"),
                ).joinToString(",", "[", "]"),
            )
        app =
            object : JerseyTest() {
                override fun configure(): ResourceConfig {
                    forceSet(TestProperties.CONTAINER_PORT, "0")
                    // Keto is never asked: the endpoint is anonymous.
                    return delegateApp(delegateConfig(jwks, "http://127.0.0.1:9", mp))
                }

                override fun configureClient(config: ClientConfig) {
                    config.withTimeouts()
                }
            }.apply { setUp() }
    }

    @AfterEach
    fun tearDown() {
        app.tearDown()
        mp.close()
    }

    @AfterAll
    fun closeJwks() = jwks.close()

    @Test
    fun status_ongoing_accepts() {
        val body = json(status("ongoing"))
        assertEquals(
            Json.parseToJsonElement("""{"projectName":"ongoing","acceptingEnrolment":true,"tags":["covid","sleep","wearables"]}"""),
            body,
        )
    }

    @Test
    fun status_null_accepts() {
        assertEquals(
            Json.parseToJsonElement("""{"projectName":"unset","acceptingEnrolment":true,"tags":[]}"""),
            json(status("unset")),
        )
    }

    @Test
    fun status_ended_rejects() {
        // Exists but closed: 200 with false, and no tags, exactly as for an unknown project (R71).
        for (name in listOf("ended", "planning", "follow-up", "archived")) {
            val response = status(name)
            assertEquals(200, response.status, name)
            assertEquals(
                Json.parseToJsonElement("""{"projectName":"$name","acceptingEnrolment":false,"tags":[]}"""),
                json(response),
                name,
            )
        }
    }

    @Test
    fun status_unknown_project_is_not_accepting() {
        // R71: no existence oracle. Unknown names, numeric ids and case variants look like a closed project.
        for (name in listOf("nope", "1", "Ongoing")) {
            assertEquals(
                Json.parseToJsonElement("""{"projectName":"$name","acceptingEnrolment":false,"tags":[]}"""),
                json(status(name)),
                name,
            )
        }
    }

    @Test
    fun status_name_mp_cannot_hold_is_400() {
        for (encoded in listOf("50%25", "%C3%A9", "a%3Fb", "x%01y")) {
            assertEquals(400, app.target("api/v2/delegate/projects/$encoded/status").request().get().status, encoded)
        }
    }

    @Test
    fun status_name_with_space_and_apostrophe() {
        val response = app.target("api/v2/delegate/projects/my%20study's%202/status").request().get()
        assertEquals(200, response.status)
        assertEquals("my study's 2", json(response)["projectName"].toString().trim('"'))
    }

    @Test
    fun status_needs_no_token_and_ignores_a_bad_one() {
        assertEquals(200, status("ongoing").status)
        assertEquals(
            200,
            app.target("api/v2/delegate/projects/ongoing/status").request().header("Authorization", "Bearer junk").get().status,
        )
    }

    @Test
    fun status_mp_down_is_503_briefly_cached() {
        mp.projectsStatus = 500
        assertEquals(503, status("ongoing").status)
        mp.projectsStatus = 200
        // A failure is remembered for at most 5 s (R73), so MP is not hammered while it recovers ...
        assertEquals(503, status("ongoing").status)
        assertEquals(1, mp.projectCalls.get())
        // ... and then retried.
        Thread.sleep(ManagementPortalClient.FAILURE_TTL.toMillis() + 200)
        assertEquals(200, status("ongoing").status)
    }

    @Test
    fun hung_mp_does_not_stall_the_service() {
        mp.hangMillis = 30_000
        val pool = Executors.newFixedThreadPool(60)
        try {
            val started = System.nanoTime()
            val calls = (1..60).map { i -> pool.submit<Int> { status("p$i").status } }
            Thread.sleep(500)
            // Health and authenticated-route rejection stay fast while 60 anonymous calls wait on MP.
            val health = System.nanoTime()
            assertEquals(200, app.target("api/v2/delegate/health").request().get().status)
            assertTrue(Duration.ofNanos(System.nanoTime() - health) < Duration.ofSeconds(2))
            assertEquals(401, app.target("api/v2/delegate/participants").request().get().status)
            // Every caller gets 503 within the request deadline; MP was asked once (single flight).
            assertEquals(List(60) { 503 }, calls.map { it.get(15, TimeUnit.SECONDS) })
            assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(12))
            assertEquals(1, mp.projectCalls.get())
        } finally {
            pool.shutdownNow()
            mp.hangMillis = 0
        }
    }

    @Test
    fun status_calls_mp_at_most_once_per_refresh() {
        // Unknown names cost nothing extra: an anonymous caller cannot make delegate-api hammer MP.
        repeat(20) { i -> status("random-$i") }
        assertEquals(1, mp.projectCalls.get())
        status("ongoing")
        assertEquals(1, mp.projectCalls.get())
        assertEquals(1, mp.tokenCalls.get())
    }

    private fun status(name: String): Response = app.target("api/v2/delegate/projects/$name/status").request().get()

    private fun json(response: Response): JsonObject {
        val text = response.readEntity(String::class.java)
        assertEquals(200, response.status, text)
        return Json.parseToJsonElement(text).jsonObject
    }
}
