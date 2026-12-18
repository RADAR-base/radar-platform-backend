package org.radarbase.project

import jakarta.ws.rs.core.Application
import jakarta.ws.rs.core.HttpHeaders
import org.glassfish.jersey.test.JerseyTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.radarbase.gatewayauth.InternalGatewayConfig
import org.radarbase.gatewayauth.StubHttp
import org.radarbase.gatewayauth.TestJwks
import org.radarbase.jersey.config.ConfigLoader
import org.radarbase.project.config.LoggingConfiguration
import org.radarbase.project.config.ProjectServiceConfiguration
import org.radarbase.project.config.RadarConfiguration
import org.radarbase.project.config.ServerConfiguration

/**
 * R75: only delegate-api's client reaches project-service, which calls MP as itself (never with the caller's
 * token), with ids as encoded path segments (R76); MP failures are 503, never an empty answer (fix round 1, item 6).
 */
class ProjectServiceAuthTest {
    private val jwks = TestJwks()
    private val mp =
        StubHttp { _, path ->
            when (path) {
                "/api/projects/1/participants" -> 200 to "[]"
                "/api/projects/my%20study%27s/groups" -> 200 to "[]"
                "/api/projects/1/participants/a%3Fb%23" -> 404 to """{"error":"not found"}"""
                else -> 500 to """{"error":"boom"}"""
            }
        }
    private val config =
        ProjectServiceConfiguration(
            radar =
                RadarConfiguration(
                    "${mp.baseUrl}/api",
                    2,
                    1,
                    RadarConfiguration.RadarAuthConfiguration(true, "Authorization", "Bearer"),
                ),
            server =
                ServerConfiguration(
                    0,
                    "127.0.0.1",
                    ServerConfiguration.CorsConfiguration(false, emptyList(), emptyList(), emptyList()),
                ),
            logging = LoggingConfiguration(),
            serviceAuth = ProjectServiceConfiguration.ServiceAuthConfig("project-service", "s", mp.tokenEndpoint),
            gateway = InternalGatewayConfig(jwks.jwksUrl, TestJwks.ISSUER, AUDIENCE),
        )
    private val jersey =
        object : JerseyTest() {
            override fun configure(): Application = ConfigLoader.loadResources(config.resourceConfig, config)
        }

    @BeforeEach
    fun setUp() = jersey.setUp()

    @AfterEach
    fun tearDown() {
        jersey.tearDown()
        mp.close()
        jwks.close()
    }

    private fun get(
        path: String,
        token: String? = null,
    ) = jersey.target(path).request().apply { token?.let { header(HttpHeaders.AUTHORIZATION, "Bearer $it") } }.get()

    private fun client(id: String) = jwks.token(AUDIENCE) { withSubject(id).withClaim("client_id", id) }

    @Test
    fun only_delegate_api_may_call() {
        assertEquals(401, get("project-service/projects/1/participants").status)
        assertEquals(
            401,
            get(
                "project-service/projects/1/participants",
                jwks.token {
                    withSubject("delegate-api").withClaim("client_id", "delegate-api")
                },
            ).status,
        )
        assertEquals(403, get("project-service/projects/1/participants", jwks.token(AUDIENCE) { withSubject("kratos-id") }).status)
        assertEquals(403, get("project-service/projects/1/participants", client("agent")).status)
        assertEquals(200, get("project-service/projects/1/participants", client("delegate-api")).status)
        assertEquals(200, get("health").status)
    }

    @Test
    fun mp_is_called_as_project_service_with_encoded_ids() {
        val delegate = client("delegate-api")
        assertEquals(200, get("project-service/projects/my%20study's/groups", delegate).status)
        assertEquals(404, get("project-service/projects/1/participants/a%3Fb%23", delegate).status)
        assertEquals(
            listOf(
                "GET /api/projects/my%20study%27s/groups Bearer svc-token",
                "GET /api/projects/1/participants/a%3Fb%23 Bearer svc-token",
            ),
            mp.seen.toList(),
        )
        assertTrue(mp.tokenForms.single().contains("grant_type=client_credentials"))
    }

    @Test
    fun mp_failures_are_503_not_empty_answers() {
        val delegate = client("delegate-api")
        assertEquals(503, get("project-service/projects/2/participants", delegate).status)
        assertEquals(503, get("project-service/projects", delegate).status)
        assertEquals(503, get("project-service/projects/2", delegate).status)
        // Only GET is retried, once.
        assertEquals(2, mp.seen.count { it.startsWith("GET /api/projects/2/participants ") })
    }

    private companion object {
        const val AUDIENCE = "project-service"
    }
}
