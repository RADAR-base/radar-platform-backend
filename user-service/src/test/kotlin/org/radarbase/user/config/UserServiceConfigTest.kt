package org.radarbase.user.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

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
}
