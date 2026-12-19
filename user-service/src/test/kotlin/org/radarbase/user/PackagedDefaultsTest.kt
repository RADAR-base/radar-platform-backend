package org.radarbase.user

import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/** The packaged defaults name the radar-helm-charts services, not the bare upstream names. */
class PackagedDefaultsTest {
    private val yaml = javaClass.getResource("/config.yaml")!!.readText()

    @Test
    fun packaged_config_uses_chart_service_names() {
        val bare = Regex("(?<![\\w-])(oathkeeper-api|oathkeeper-proxy|keto-read|hydra-public|rest-sources-backend)\\b|//kratos[:/]")
        assertFalse(bare.containsMatchIn(yaml), "bare service name in config.yaml: ${bare.find(yaml)?.value}")
        assertTrue("radar-oathkeeper-api:4456" in yaml, "config.yaml should mention radar-oathkeeper-api:4456")
        assertTrue("radar-hydra-public:4444" in yaml, "config.yaml should mention radar-hydra-public:4444")
        assertTrue("radar-keto-read:4466" in yaml, "config.yaml should mention radar-keto-read:4466")
        assertTrue("http://radar-kratos-admin" in yaml, "config.yaml should mention http://radar-kratos-admin")
        assertTrue("/admin/identities/{id}" in yaml && "/admin/kratos" !in yaml)
    }
}
