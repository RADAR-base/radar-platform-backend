package org.radarbase.project.inject

import org.radarbase.jersey.enhancer.EnhancerFactory
import org.radarbase.jersey.enhancer.Enhancers
import org.radarbase.jersey.enhancer.JerseyResourceEnhancer
import org.radarbase.project.config.ProjectServiceConfiguration

/** No radar-auth (Enhancers.ecdsa): callers are authenticated by Oathkeeper's id_token (ProjectResourceEnhancer). */
class ProjectJwtEnhancerFactory(
    private val config: ProjectServiceConfiguration,
) : EnhancerFactory {
    override fun createEnhancers(): List<JerseyResourceEnhancer> =
        listOf(
            ProjectResourceEnhancer(config),
            Enhancers.exception,
            Enhancers.health,
        )
}
