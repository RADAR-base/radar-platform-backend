package org.radarbase.user.inject

import org.radarbase.jersey.enhancer.EnhancerFactory
import org.radarbase.jersey.enhancer.Enhancers
import org.radarbase.jersey.enhancer.JerseyResourceEnhancer
import org.radarbase.user.config.UserServiceConfig

class UserJwtEnhancerFactory(
    private val config: UserServiceConfig,
) : EnhancerFactory {
    override fun createEnhancers(): List<JerseyResourceEnhancer> =
        listOf(
            // Authentication and authorization: gateway-auth (in UserResourceEnhancer), not radar-auth.
            // Its own exception mapper too: radar-jersey's (Enhancers.exception) log request paths, which carry emails.
            UserResourceEnhancer(config),
            Enhancers.health,
        )
}
