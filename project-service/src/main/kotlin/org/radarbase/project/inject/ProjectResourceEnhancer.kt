package org.radarbase.project.inject

import jakarta.inject.Singleton
import org.glassfish.jersey.internal.inject.AbstractBinder
import org.glassfish.jersey.process.internal.RequestScoped
import org.glassfish.jersey.server.ResourceConfig
import org.radarbase.jersey.enhancer.JerseyResourceEnhancer
import org.radarbase.jersey.filter.Filters
import org.radarbase.jersey.service.AsyncCoroutineService
import org.radarbase.jersey.service.HealthService.Metric
import org.radarbase.jersey.service.ScopedAsyncCoroutineService
import org.radarbase.project.client.KtorClientFactory
import org.radarbase.project.client.RadarProjectClient
import org.radarbase.project.config.ProjectServiceConfiguration
import org.radarbase.project.service.ProjectHealthMetric
import org.radarbase.project.service.ProjectService
import org.radarbase.project.service.ProjectServiceImpl
import org.radarbase.project.service.ServiceTokenProvider

class ProjectResourceEnhancer(
    private val config: ProjectServiceConfiguration,
) : JerseyResourceEnhancer {
    override val packages: Array<String> =
        arrayOf(
            "org.radarbase.project.resource",
        )

    override val classes: Array<Class<*>> =
        arrayOf(
            Filters.logResponse,
        )

    /** R75: Oathkeeper's id_token for delegate-api's client on every route but health. */
    override fun ResourceConfig.enhance() = config.gateway.register(this, setOf("GET /health"))

    override fun AbstractBinder.enhance() {
        // Bind configuration
        bind(config)
            .to(ProjectServiceConfiguration::class.java)
            .`in`(Singleton::class.java)

        // Bind services
        bind(ProjectServiceImpl::class.java)
            .to(ProjectService::class.java)
            .`in`(Singleton::class.java)

        // Bind clients
        bind(RadarProjectClient::class.java)
            .to(RadarProjectClient::class.java)
            .`in`(Singleton::class.java)

        bind(KtorClientFactory::class.java)
            .to(KtorClientFactory::class.java)
            .`in`(Singleton::class.java)

        bind(ProjectHealthMetric::class.java)
            .named("project-service")
            .to(Metric::class.java)
            .`in`(Singleton::class.java)

        bind(ScopedAsyncCoroutineService::class.java)
            .to(AsyncCoroutineService::class.java)
            .`in`(RequestScoped::class.java)

        bind(ServiceTokenProvider::class.java)
            .to(ServiceTokenProvider::class.java)
            .`in`(Singleton::class.java)
    }
}
