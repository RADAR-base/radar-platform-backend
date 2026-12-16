package org.radarbase.gatewayauth

import jakarta.annotation.Priority
import jakarta.ws.rs.NotAuthorizedException
import jakarta.ws.rs.Priorities
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerRequestFilter
import jakarta.ws.rs.container.PreMatching
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response

/**
 * Requires the `Authorization: Bearer <id_token>` header set by Oathkeeper's `id_token` mutator on every
 * request except [publicPaths], and stores the caller as request property [IDENTITY_PROPERTY].
 *
 * Each public entry is `"<METHOD> <path>"`, e.g. `"GET /projects/{name}/status"`; the path is relative to the
 * application root and a `{name}` segment matches any one non-empty segment. Only the listed method is public:
 * health probes (`GET /health`) and CORS preflight (`OPTIONS ...`) must be listed explicitly if they reach the
 * service without an id_token. Paths are matched encoded, as Jersey routes them, and any path containing an
 * encoded slash or backslash (`%2F`, `%5C`) is refused with 400.
 * Pre-matching, so unknown paths are 401 rather than revealing which routes exist.
 */
@PreMatching
@Priority(Priorities.AUTHENTICATION)
class GatewayAuthFilter(
    private val verifier: IdTokenVerifier,
    publicPaths: Set<String>,
) : ContainerRequestFilter {
    private val publicPaths =
        publicPaths.map { entry ->
            val (method, path) =
                requireNotNull(PUBLIC_ENTRY.matchEntire(entry.trim())) {
                    "public path must be \"<METHOD> <path>\", e.g. \"GET /health\": $entry"
                }.destructured
            method to path.trim('/').split('/')
        }

    override fun filter(requestContext: ContainerRequestContext) {
        if (ENCODED_SEPARATOR.containsMatchIn(requestContext.uriInfo.requestUri.rawPath)) {
            requestContext.abortWith(Response.status(Response.Status.BAD_REQUEST).build())
            return
        }
        val method = requestContext.method
        val path = requestContext.uriInfo.getPath(false).trim('/').split('/')
        if (publicPaths.any { (m, pattern) -> m == method && matches(pattern, path) }) return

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
        private val PUBLIC_ENTRY = Regex("([A-Z]+)\\s+(\\S+)")
        private val ENCODED_SEPARATOR = Regex("%(2f|5c)", RegexOption.IGNORE_CASE)
    }
}
