package org.radarbase.delegate.config

import org.radarbase.delegate.inject.DelegateJwtEnhancerFactory
import org.radarbase.jersey.enhancer.EnhancerFactory

data class DelegateConfig(
    val baseUri: String = "http://0.0.0.0:8080/",
    val gateway: GatewayConfig = GatewayConfig(),
    val keto: KetoConfig = KetoConfig(),
    val managementPortal: ManagementPortalConfig = ManagementPortalConfig(),
    /** user-service through Oathkeeper's proxy, so it sees the caller's own token (spec §5.8). */
    val userService: UserServiceConfig = UserServiceConfig(),
    val participantService: ParticipantServiceConfig = ParticipantServiceConfig(),
    val projectService: ProjectServiceConfig = ProjectServiceConfig(),
    val configService: ConfigServiceConfig = ConfigServiceConfig(),
    val dataSourcesService: DataSourcesServiceConfig = DataSourcesServiceConfig(),
) {
    val resourceConfig: Class<out EnhancerFactory> = DelegateJwtEnhancerFactory::class.java

    /** Fails at startup when what delegate-api needs to authenticate callers or itself is missing. */
    fun validate() {
        require(gateway.jwksUrl.isNotBlank() && gateway.issuer.isNotBlank()) { "gateway.jwksUrl and gateway.issuer are required" }
        with(managementPortal) {
            require(clientId.isNotBlank() && clientSecret.isNotBlank() && tokenEndpoint.isNotBlank()) {
                "managementPortal.clientId, clientSecret and tokenEndpoint are required (delegate-api's Hydra client)"
            }
        }
    }

    /** Oathkeeper's `id_token` mutator: its JWKS, issuer and the audience it signs for delegate-api. */
    data class GatewayConfig(
        val jwksUrl: String = "",
        val issuer: String = "",
        val audience: String = "delegate-api",
    )

    data class KetoConfig(
        val readUrl: String = "http://radar-keto-read:4466",
    )

    /**
     * delegate-api's own Hydra client (no defaults: [validate]) and MP.
     * - MP is read with a client-credentials token for [audience] (needs `PROJECT.READ` on all projects): project
     *   status for the anonymous status endpoint, MP's numeric project ids to names, and whether a project exists.
     * - project-, config- and data-sources-service are called through Oathkeeper with a token for [serviceAudience]
     *   (Oathkeeper's `jwt` audience); they only accept delegate-api's client (R75).
     */
    data class ManagementPortalConfig(
        val url: String = "http://management-portal:8080/managementportal",
        val clientId: String = "",
        val clientSecret: String = "",
        val tokenEndpoint: String = "",
        val scope: String = "PROJECT.READ",
        val audience: String = "res_ManagementPortal",
        val serviceAudience: String = "platform-backend",
    )
}

data class UserServiceConfig(
    val baseUrl: String = "http://radar-oathkeeper-proxy:4455/user-service",
)

data class ParticipantServiceConfig(
    val baseUrl: String = "http://radar-oathkeeper-proxy:4455/user-service",
)

/** project-, config- and data-sources-service: through Oathkeeper too, which signs delegate-api's id_token (R75). */
data class ProjectServiceConfig(
    val baseUrl: String = "http://radar-oathkeeper-proxy:4455/project-service",
)

data class ConfigServiceConfig(
    val baseUrl: String = "http://radar-oathkeeper-proxy:4455/config-service",
)

data class DataSourcesServiceConfig(
    val baseUrl: String = "http://radar-oathkeeper-proxy:4455/data-sources-service",
)
