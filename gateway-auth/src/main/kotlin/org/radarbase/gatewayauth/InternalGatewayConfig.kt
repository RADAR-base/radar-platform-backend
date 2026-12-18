package org.radarbase.gatewayauth

import org.glassfish.jersey.server.ResourceConfig

/**
 * Oathkeeper's `id_token` for an internal platform-backend service (project-, config- and data-sources-service),
 * which only the listed service [clients] may call (R75): users reach them through delegate-api, which checks Keto
 * first. A call without a valid id_token is 401, one from anyone else 403.
 */
data class InternalGatewayConfig(
    val jwksUrl: String = "",
    val issuer: String = "",
    /** The audience Oathkeeper's `id_token` mutator signs for this service, its own name. */
    val audience: String = "",
    val clients: Set<String> = setOf("delegate-api"),
) {
    fun validate() {
        check(jwksUrl.isNotBlank() && issuer.isNotBlank() && audience.isNotBlank()) {
            "gateway.jwksUrl, gateway.issuer and gateway.audience are required"
        }
        check(clients.isNotEmpty()) { "gateway.clients must name the services that may call this one" }
    }

    /** Registers [GatewayAuthFilter] (every request but [publicPaths] needs an id_token) and [ServiceClientFilter]. */
    fun register(
        resourceConfig: ResourceConfig,
        publicPaths: Set<String>,
    ) {
        validate()
        resourceConfig.register(GatewayAuthFilter(IdTokenVerifier(jwksUrl, issuer, audience), publicPaths))
        resourceConfig.register(ServiceClientFilter(clients))
    }
}
