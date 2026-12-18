package org.radarbase.delegate

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertDoesNotThrow
import org.junit.jupiter.api.assertThrows
import org.radarbase.delegate.config.DelegateConfig
import org.radarbase.delegate.inject.DelegateJwtEnhancerFactory

/** No working credentials are committed: delegate-api refuses to start without its client secret (R76). */
class DelegateConfigTest {
    private val gateway = DelegateConfig.GatewayConfig(jwksUrl = "http://oathkeeper-api:4456/.well-known/jwks.json", issuer = "http://x/")
    private val client =
        DelegateConfig.ManagementPortalConfig(
            clientId = "delegate-api",
            clientSecret = "s",
            tokenEndpoint = "http://hydra/token",
        )

    @Test
    fun missing_client_secret_fails_at_startup() {
        val config = DelegateConfig(gateway = gateway, managementPortal = client.copy(clientSecret = ""))
        assertThrows<IllegalArgumentException> { DelegateJwtEnhancerFactory(config).createEnhancers() }
        assertThrows<IllegalArgumentException> { DelegateConfig(managementPortal = client).validate() }
    }

    @Test
    fun complete_config_starts() {
        assertDoesNotThrow { DelegateConfig(gateway = gateway, managementPortal = client).validate() }
    }

    @Test
    fun committed_config_has_no_client_secret() {
        val yaml = javaClass.getResource("/config.yaml")!!.readText()
        assertFalse(Regex("^\\s*clientSecret:", RegexOption.MULTILINE).containsMatchIn(yaml), "config.yaml must not ship a client secret")
    }

    @Test
    fun kotlin_defaults_use_chart_service_names() {
        val c = DelegateConfig()
        assertEquals("http://radar-keto-read:4466", c.keto.readUrl)
        assertEquals("http://radar-oathkeeper-proxy:4455/user-service", c.userService.baseUrl)
        assertEquals("http://radar-oathkeeper-proxy:4455/data-sources-service", c.dataSourcesService.baseUrl)
    }
}
