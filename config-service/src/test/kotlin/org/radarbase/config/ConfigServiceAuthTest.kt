package org.radarbase.config

import jakarta.ws.rs.core.Application
import jakarta.ws.rs.core.HttpHeaders
import org.glassfish.jersey.test.JerseyTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.radarbase.config.config.ConfigServiceConfig
import org.radarbase.gatewayauth.InternalGatewayConfig
import org.radarbase.gatewayauth.TestJwks
import org.radarbase.jersey.config.ConfigLoader

/** R75: only delegate-api's client reaches config-service; a direct call without Oathkeeper's id_token is 401. */
class ConfigServiceAuthTest {
    private val jwks = TestJwks()
    private val config =
        ConfigServiceConfig(
            providers =
                ConfigServiceConfig.ProviderConfig(
                    github = ConfigServiceConfig.GithubProviderConfig(enabled = false),
                    order = emptyList(),
                ),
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
        jwks.close()
    }

    private fun status(
        path: String,
        token: String? = null,
    ) = jersey.target(path).request().apply { token?.let { header(HttpHeaders.AUTHORIZATION, "Bearer $it") } }.get().status

    private fun client(id: String) = jwks.token(AUDIENCE) { withSubject(id).withClaim("client_id", id) }

    @Test
    fun only_delegate_api_may_call() {
        assertEquals(401, status("config-service/projects/p1"))
        assertEquals(401, status("config-service/projects/p1", "not-a-jwt"))
        assertEquals(403, status("config-service/projects/p1", jwks.token(AUDIENCE) { withSubject("kratos-id") }))
        assertEquals(403, status("config-service/projects/p1", client("agent")))
        assertTrue(status("config-service/projects/p1", client("delegate-api")) !in setOf(401, 403))
        assertEquals(200, status("health"))
    }

    @Test
    fun config_without_gateway_fails_at_startup() {
        val incomplete = config.copy(gateway = InternalGatewayConfig())
        assertTrue(runCatching { incomplete.validate() }.isFailure)
    }

    private companion object {
        const val AUDIENCE = "config-service"
    }
}
