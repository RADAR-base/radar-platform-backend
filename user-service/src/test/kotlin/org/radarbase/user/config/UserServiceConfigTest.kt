package org.radarbase.user.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows

class UserServiceConfigTest {
    @Test
    fun `only delegate-api is a service client by default`() {
        assertEquals(listOf("delegate-api"), UserServiceConfig().serviceClients)
    }

    @Test
    fun `service clients can be set from the environment`() {
        val config = UserServiceConfig().withEnv(mapOf("USER_SERVICE_SERVICE_CLIENTS" to " delegate-api, other ,"))
        assertEquals(listOf("delegate-api", "other"), config.serviceClients)
        // Set but empty: no service may call.
        assertEquals(emptyList<String>(), UserServiceConfig().withEnv(mapOf("USER_SERVICE_SERVICE_CLIENTS" to "")).serviceClients)
        assertEquals(listOf("delegate-api"), UserServiceConfig().withEnv(emptyMap()).serviceClients)
    }

    private val ready =
        UserServiceConfig(
            serviceAuth = UserServiceConfig.ServiceAuthConfig("platform_backend", "s", "http://hydra/token"),
            gateway = UserServiceConfig.GatewayConfig("http://gw/jwks", "http://gw/"),
        )

    @Test
    fun missing_client_secret_fails_at_startup() {
        assertThrows<IllegalStateException> { ready.copy(serviceAuth = ready.serviceAuth.copy(clientSecret = "")).validate() }
            .let { assertEquals("serviceAuth.clientId, clientSecret and tokenEndpoint are required", it.message) }
        assertDoesNotThrow { ready.validate() }
    }

    @Test
    fun kotlin_defaults_use_chart_service_names() {
        val c = UserServiceConfig()
        assertEquals("http://radar-keto-read:4466", c.keto.readUrl)
        assertEquals("http://radar-kratos-admin", c.kratos.baseUrl)
        assertEquals("/admin/identities", c.kratos.endpoints.identities)
        assertEquals("/admin/identities/{id}", c.kratos.endpoints.identity)
        assertEquals("/admin/health/ready", c.kratos.endpoints.health)
    }
}
