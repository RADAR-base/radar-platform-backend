package org.radarbase.gatewayauth

import jakarta.annotation.Priority
import jakarta.ws.rs.Priorities
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerRequestFilter
import jakarta.ws.rs.container.PreMatching
import jakarta.ws.rs.core.Response

/**
 * For services that only other services call (spec §5.8, R75): after [GatewayAuthFilter], every request that carries
 * an identity must come from a client-credentials token of one of [clients]; users and other clients get 403.
 * Requests on [GatewayAuthFilter]'s public paths carry no identity and pass.
 */
@PreMatching
@Priority(Priorities.AUTHORIZATION)
class ServiceClientFilter(
    private val clients: Set<String>,
) : ContainerRequestFilter {
    override fun filter(requestContext: ContainerRequestContext) {
        val identity = requestContext.getProperty(GatewayAuthFilter.IDENTITY_PROPERTY) as? GatewayIdentity ?: return
        if (!identity.isService || identity.ketoSubjectId.removePrefix(CLIENT_PREFIX) !in clients) {
            requestContext.abortWith(Response.status(Response.Status.FORBIDDEN).build())
        }
    }

    private companion object {
        const val CLIENT_PREFIX = "client:"
    }
}
