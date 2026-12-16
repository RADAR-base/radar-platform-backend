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

    /** Oathkeeper's `id_token` mutator: its JWKS, issuer and the audience it signs for delegate-api. */
    data class GatewayConfig(
        val jwksUrl: String = "",
        val issuer: String = "",
        val audience: String = "delegate-api",
    )

    data class KetoConfig(
        val readUrl: String = "http://keto-read:4466",
    )

    /**
     * MP, read with delegate-api's own client-credentials token (needs `PROJECT.READ` on all projects): project
     * status for the anonymous status endpoint, and MP's numeric project ids to names.
     */
    data class ManagementPortalConfig(
        val url: String = "http://management-portal:8080/managementportal",
        val clientId: String = "",
        val clientSecret: String = "",
        val tokenEndpoint: String = "",
        val scope: String = "PROJECT.READ",
        val audience: String = "res_ManagementPortal",
    )
}

data class UserServiceConfig(
    val baseUrl: String = "http://oathkeeper-proxy:4455/user-service",
)

data class ParticipantServiceConfig(
    val baseUrl: String = "http://oathkeeper-proxy:4455/user-service",
)

data class ProjectServiceConfig(
    val baseUrl: String = "http://project-service:8082/project-service",
)

data class ConfigServiceConfig(
    val baseUrl: String = "http://config-service:8083/config-service",
)

data class DataSourcesServiceConfig(
    val baseUrl: String = "http://data-sources-service:8084/data-sources-service",
)
