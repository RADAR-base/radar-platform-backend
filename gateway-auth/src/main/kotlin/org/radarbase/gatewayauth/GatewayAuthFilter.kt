package org.radarbase.gatewayauth

import jakarta.annotation.Priority
import jakarta.ws.rs.NotAuthorizedException
import jakarta.ws.rs.Priorities
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerRequestFilter
import jakarta.ws.rs.container.PreMatching
import jakarta.ws.rs.core.HttpHeaders

/**
 * Requires the `Authorization: Bearer <id_token>` header set by Oathkeeper's `id_token` mutator on every
 * path except [publicPaths], and stores the caller as request property [IDENTITY_PROPERTY].
 * A public path segment written `{name}` matches any single segment, e.g. `projects/{name}/status`.
 * Pre-matching, so unknown paths are 401 rather than revealing which routes exist.
 */
@PreMatching
@Priority(Priorities.AUTHENTICATION)
class GatewayAuthFilter(
    private val verifier: IdTokenVerifier,
    publicPaths: Set<String>,
) : ContainerRequestFilter {
    private val publicPaths = publicPaths.map { it.trim('/').split('/') }

    override fun filter(requestContext: ContainerRequestContext) {
        val path = requestContext.uriInfo.path.trim('/').split('/')
        if (publicPaths.any { matches(it, path) }) return

        val header = requestContext.getHeaderString(HttpHeaders.AUTHORIZATION)
        val identity =
            try {
                if (header == null || !header.startsWith(BEARER, ignoreCase = true)) {
                    throw IdTokenVerifier.unauthorized()
                }
                verifier.verify(header.substring(BEARER.length).trim())
            } catch (e: NotAuthorizedException) {
                requestContext.abortWith(e.response)
                return
            }
        requestContext.setProperty(IDENTITY_PROPERTY, identity)
    }

    private fun matches(
        pattern: List<String>,
        path: List<String>,
    ) = pattern.size == path.size &&
        pattern.indices.all { i ->
            val p = pattern[i]
            if (p.startsWith('{') && p.endsWith('}')) path[i].isNotEmpty() else p == path[i]
        }

    companion object {
        const val IDENTITY_PROPERTY = "gateway.identity"
        private const val BEARER = "Bearer "
    }
}
