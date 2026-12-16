package org.radarbase.project.config

import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.radarbase.gatewayauth.InternalGatewayConfig
import org.radarbase.jersey.enhancer.EnhancerFactory
import org.radarbase.project.inject.ProjectJwtEnhancerFactory

@Singleton
data class ProjectServiceConfiguration
    @Inject
    constructor(
        override val radar: RadarConfiguration,
        override val server: ServerConfiguration,
        override val logging: LoggingConfiguration,
        val serviceAuth: ServiceAuthConfig = ServiceAuthConfig(),
        val gateway: InternalGatewayConfig = InternalGatewayConfig(audience = "project-service"),
    ) : BaseConfiguration {
        val resourceConfig: Class<out EnhancerFactory> = ProjectJwtEnhancerFactory::class.java

        /** Fails at startup without the gateway settings or project-service's own Hydra client (no defaults, R76). */
        fun validate() {
            gateway.validate()
            check(serviceAuth.clientId.isNotBlank() && serviceAuth.clientSecret.isNotBlank() && serviceAuth.tokenEndpoint.isNotBlank()) {
                "serviceAuth.clientId, clientSecret and tokenEndpoint are required"
            }
        }

        data class ServiceAuthConfig(
            val clientId: String = "",
            val clientSecret: String = "",
            val tokenEndpoint: String = "",
            val scope: String? = null,
        )
    }
