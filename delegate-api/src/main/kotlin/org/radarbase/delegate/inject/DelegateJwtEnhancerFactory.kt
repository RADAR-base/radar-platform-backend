package org.radarbase.delegate.inject

import org.radarbase.delegate.config.DelegateConfig
import org.radarbase.jersey.enhancer.EnhancerFactory
import org.radarbase.jersey.enhancer.Enhancers
import org.radarbase.jersey.enhancer.JerseyResourceEnhancer

class DelegateJwtEnhancerFactory(
    private val config: DelegateConfig,
) : EnhancerFactory {
    override fun createEnhancers(): List<JerseyResourceEnhancer> =
        listOf(
            // Authentication and authorization: gateway-auth (in DelegateResourceEnhancer), not radar-auth.
            DelegateResourceEnhancer(config),
            Enhancers.mapper,
            Enhancers.exception,
        )
}
