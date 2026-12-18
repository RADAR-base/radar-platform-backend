package org.radarbase.datasources

import jakarta.ws.rs.core.Application
import jakarta.ws.rs.core.HttpHeaders
import org.glassfish.jersey.test.JerseyTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.radarbase.datasources.config.DataSourcesServiceConfig
import org.radarbase.gatewayauth.InternalGatewayConfig
import org.radarbase.gatewayauth.StubHttp
import org.radarbase.gatewayauth.TestJwks

/**
 * R75: only delegate-api's client reaches data-sources-service. The participant id is one encoded path segment in
 * MP's URL (R76), and an MP failure is 503, never an empty source list (fix round 1, item 6).
 */
class DataSourcesServiceAuthTest {
    private val jwks = TestJwks()
    private val mp =
        StubHttp { _, path ->
            when (path) {
                "/api/subjects/s1/sources" -> 200 to "[]"
                "/api/subjects/victim%3Fprojection%3Dfull%23/sources" -> 200 to "[]"
                else -> 500 to """{"error":"boom"}"""
            }
        }
    private val restSources = StubHttp { _, _ -> 200 to "[]" }
    private val config =
        DataSourcesServiceConfig(
            serviceAuth = DataSourcesServiceConfig.ServiceAuthConfig("data-sources-service", "s", mp.tokenEndpoint),
            managementPortal = DataSourcesServiceConfig.ManagementPortalConfig(baseUrl = mp.baseUrl, timeoutSeconds = 2),
            restSources = DataSourcesServiceConfig.RestSourcesConfig(baseUrl = restSources.baseUrl, timeoutSeconds = 2),
            gateway = InternalGatewayConfig(jwks.jwksUrl, TestJwks.ISSUER, AUDIENCE),
        )
    private val jersey =
        object : JerseyTest() {
            override fun configure(): Application = DataSourcesApplication.resourceConfig(config)
        }

    @BeforeEach
    fun setUp() = jersey.setUp()

    @AfterEach
    fun tearDown() {
        jersey.tearDown()
        mp.close()
        restSources.close()
        jwks.close()
    }

    private fun get(
        path: String,
        token: String? = null,
    ) = jersey.target(path).request().apply { token?.let { header(HttpHeaders.AUTHORIZATION, "Bearer $it") } }.get()

    private fun client(id: String) = jwks.token(AUDIENCE) { withSubject(id).withClaim("client_id", id) }

    @Test
    fun only_delegate_api_may_call() {
        val path = "data-sources-service/projects/p1/participants/s1/sources"
        assertEquals(401, get(path).status)
        assertEquals(403, get(path, jwks.token(AUDIENCE) { withSubject("kratos-id") }).status)
        assertEquals(403, get(path, client("agent")).status)
        assertEquals(200, get(path, client("delegate-api")).status)
        assertEquals(200, get("data-sources-service/health").status)
    }

    @Test
    fun participant_id_is_one_encoded_segment_and_failures_are_503() {
        val delegate = client("delegate-api")
        assertEquals(200, get("data-sources-service/projects/p1/participants/victim%3Fprojection%3Dfull%23/sources", delegate).status)
        assertEquals("GET /api/subjects/victim%3Fprojection%3Dfull%23/sources Bearer svc-token", mp.seen.single())
        assertEquals(503, get("data-sources-service/projects/p1/participants/broken/sources", delegate).status)
    }

    private companion object {
        const val AUDIENCE = "data-sources-service"
    }
}
