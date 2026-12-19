package org.radarbase.delegate.inject

import jakarta.inject.Singleton
import org.glassfish.jersey.internal.inject.AbstractBinder
import org.glassfish.jersey.process.internal.RequestScoped
import org.glassfish.jersey.server.ResourceConfig
import org.glassfish.jersey.server.spi.Container
import org.glassfish.jersey.server.spi.ContainerLifecycleListener
import org.radarbase.delegate.config.DelegateConfig
import org.radarbase.delegate.service.ClientCredentials
import org.radarbase.delegate.service.ConfigService
import org.radarbase.delegate.service.ConfigServiceImpl
import org.radarbase.delegate.service.DataSourcesService
import org.radarbase.delegate.service.DataSourcesServiceImpl
import org.radarbase.delegate.service.DelegateApiService
import org.radarbase.delegate.service.DelegateHealthMetric
import org.radarbase.delegate.service.HttpClientService
import org.radarbase.delegate.service.ManagementPortalClient
import org.radarbase.delegate.service.ParticipantService
import org.radarbase.delegate.service.ParticipantServiceImpl
import org.radarbase.delegate.service.UserService
import org.radarbase.delegate.service.UserServiceImpl
import org.radarbase.gatewayauth.GatewayAuthFilter
import org.radarbase.gatewayauth.IdTokenVerifier
import org.radarbase.gatewayauth.KetoChecker
import org.radarbase.jersey.enhancer.JerseyResourceEnhancer
import org.radarbase.jersey.filter.Filters
import org.radarbase.jersey.service.AsyncCoroutineService
import org.radarbase.jersey.service.HealthService
import org.radarbase.jersey.service.ScopedAsyncCoroutineService
import org.radarbase.delegate.service.ProjectService as DelegateProjectService
import org.radarbase.delegate.service.ProjectServiceImpl as DelegateProjectServiceImpl

class DelegateResourceEnhancer(
    private val config: DelegateConfig,
) : JerseyResourceEnhancer {
    init {
        config.validate()
    }

    /** One Keto client for the service, closed when the application shuts down. */
    val keto = KetoChecker(config.keto.readUrl)

    override val packages: Array<String> =
        arrayOf(
            "org.radarbase.delegate.filter",
            "org.radarbase.delegate.resource",
            "org.radarbase.delegate.api",
            "org.radarbase.delegate.service",
            "org.radarbase.delegate.config",
        )

    override val classes: Array<Class<*>> =
        arrayOf(
            Filters.logResponse,
            QuietWebApplicationExceptionMapper::class.java,
        )

    override fun ResourceConfig.enhance() {
        val verifier = IdTokenVerifier(config.gateway.jwksUrl, config.gateway.issuer, config.gateway.audience)
        register(GatewayAuthFilter(verifier, PUBLIC_PATHS))
        register(
            object : ContainerLifecycleListener {
                override fun onStartup(container: Container) = Unit

                override fun onReload(container: Container) = Unit

                override fun onShutdown(container: Container) = keto.close()
            },
        )
    }

    override fun AbstractBinder.enhance() {
        bind(config)
            .to(DelegateConfig::class.java)

        bind(keto).to(KetoChecker::class.java)

        bind(ScopedAsyncCoroutineService::class.java)
            .to(AsyncCoroutineService::class.java)
            .`in`(RequestScoped::class.java)

        bind(ClientCredentials::class.java)
            .to(ClientCredentials::class.java)
            .`in`(Singleton::class.java)

        bind(ManagementPortalClient::class.java)
            .to(ManagementPortalClient::class.java)
            .`in`(Singleton::class.java)

        bind(DelegateProjectServiceImpl::class.java)
            .to(DelegateProjectService::class.java)
            .`in`(Singleton::class.java)

        bind(UserServiceImpl::class.java)
            .to(UserService::class.java)
            .`in`(Singleton::class.java)

        bind(ParticipantServiceImpl::class.java)
            .to(ParticipantService::class.java)
            .`in`(Singleton::class.java)

        bind(ConfigServiceImpl::class.java)
            .to(ConfigService::class.java)
            .`in`(Singleton::class.java)

        bind(DataSourcesServiceImpl::class.java)
            .to(DataSourcesService::class.java)
            .`in`(Singleton::class.java)

        bind(DelegateHealthMetric::class.java)
            .to(HealthService.Metric::class.java)
            .`in`(Singleton::class.java)

        bind(DelegateHealthMetric::class.java)
            .to(DelegateHealthMetric::class.java)
            .`in`(Singleton::class.java)

        bind(DelegateApiService::class.java)
            .to(DelegateApiService::class.java)
            .`in`(Singleton::class.java)

        bind(HttpClientService::class.java)
            .to(HttpClientService::class.java)
            .`in`(Singleton::class.java)
    }

    companion object {
        /** Health probes and the enrolment status (spec §8.3) are the only routes without an id_token. */
        val PUBLIC_PATHS =
            setOf(
                "GET /api/v2/delegate/health",
                "GET /api/v2/delegate/health/status",
                "GET /api/v2/delegate/projects/{projectName}/status",
            )
    }
}
