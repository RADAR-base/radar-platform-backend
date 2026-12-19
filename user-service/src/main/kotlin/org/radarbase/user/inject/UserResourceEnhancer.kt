package org.radarbase.user.inject

import jakarta.inject.Singleton
import org.glassfish.jersey.internal.inject.AbstractBinder
import org.glassfish.jersey.process.internal.RequestScoped
import org.glassfish.jersey.server.ResourceConfig
import org.glassfish.jersey.server.spi.Container
import org.glassfish.jersey.server.spi.ContainerLifecycleListener
import org.radarbase.gatewayauth.GatewayAuthFilter
import org.radarbase.gatewayauth.IdTokenVerifier
import org.radarbase.gatewayauth.KetoChecker
import org.radarbase.jersey.enhancer.JerseyResourceEnhancer
import org.radarbase.jersey.service.AsyncCoroutineService
import org.radarbase.jersey.service.HealthService.Metric
import org.radarbase.jersey.service.ScopedAsyncCoroutineService
import org.radarbase.user.client.KratosClient
import org.radarbase.user.client.KtorClientFactory
import org.radarbase.user.client.RadarClient
import org.radarbase.user.config.UserServiceConfig
import org.radarbase.user.resource.IdOnlyExceptionMapper
import org.radarbase.user.resource.IdOnlyRequestLogger
import org.radarbase.user.service.ServiceTokenProvider
import org.radarbase.user.service.UserHealthMetric
import org.radarbase.user.service.UserService
import org.radarbase.user.service.UserServiceImpl

class UserResourceEnhancer(
    private val config: UserServiceConfig,
) : JerseyResourceEnhancer {
    /** One Keto client for the service, closed when the application shuts down. */
    val keto = KetoChecker(config.keto.readUrl)

    override val packages: Array<String> =
        arrayOf(
            "org.radarbase.user.resource",
        )

    /** Not radar-jersey's response logger or exception mappers: they log request paths, which carry emails. */
    override val classes: Array<Class<*>> =
        arrayOf(
            IdOnlyRequestLogger::class.java,
            IdOnlyExceptionMapper::class.java,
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
        bind(keto).to(KetoChecker::class.java)

        // Bind configuration
        bind(config)
            .to(UserServiceConfig::class.java)
            .`in`(Singleton::class.java)

        // Bind services
        bind(UserServiceImpl::class.java)
            .to(UserService::class.java)
            .`in`(Singleton::class.java)

        // Bind clients
        bind(KratosClient::class.java)
            .to(KratosClient::class.java)
            .`in`(Singleton::class.java)

        bind(RadarClient::class.java)
            .to(RadarClient::class.java)
            .`in`(Singleton::class.java)

        bind(KtorClientFactory::class.java)
            .to(KtorClientFactory::class.java)
            .`in`(Singleton::class.java)

        bind(UserHealthMetric::class.java)
            .named("user-service")
            .to(Metric::class.java)
            .`in`(Singleton::class.java)

        bind(ScopedAsyncCoroutineService::class.java)
            .to(AsyncCoroutineService::class.java)
            .`in`(RequestScoped::class.java)

        bind(ServiceTokenProvider::class.java)
            .to(ServiceTokenProvider::class.java)
            .`in`(Singleton::class.java)
    }

    companion object {
        /** Only the health probe reaches the service without an id_token. */
        val PUBLIC_PATHS = setOf("GET /health")
    }
}
