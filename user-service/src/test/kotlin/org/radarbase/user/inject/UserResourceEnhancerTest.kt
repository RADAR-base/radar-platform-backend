package org.radarbase.user.inject

import jakarta.inject.Singleton
import org.glassfish.jersey.internal.inject.AbstractBinder
import org.glassfish.jersey.internal.inject.Binding
import org.glassfish.jersey.internal.inject.ClassBinding
import org.glassfish.jersey.internal.inject.InstanceBinding
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.radarbase.gatewayauth.KetoChecker
import org.radarbase.jersey.filter.Filters
import org.radarbase.jersey.service.HealthService
import org.radarbase.user.client.KratosClient
import org.radarbase.user.client.KtorClientFactory
import org.radarbase.user.client.RadarClient
import org.radarbase.user.config.UserServiceConfig
import org.radarbase.user.resource.IdOnlyExceptionMapper
import org.radarbase.user.resource.IdOnlyRequestLogger
import org.radarbase.user.service.UserHealthMetric
import org.radarbase.user.service.UserService
import org.radarbase.user.service.UserServiceImpl

class UserResourceEnhancerTest {
    private val config = UserServiceConfig()
    private val enhancer = UserResourceEnhancer(config)

    // A real binder: the bindings the enhancer makes, as HK2 would receive them.
    private val bindings: Collection<Binding<*, *>> =
        object : AbstractBinder() {
            override fun configure() = enhancer.enhanceBinder(this)
        }.bindings

    @AfterEach
    fun tearDown() = enhancer.keto.close()

    private fun classBinding(service: Class<*>) = bindings.filterIsInstance<ClassBinding<*>>().single { it.service == service }

    @Test
    fun `test packages contain expected values`() {
        assertTrue(enhancer.packages.contains("org.radarbase.user.resource"))
        // The old Bearer-prefix filter package is gone: gateway-auth's filter is registered instead.
        assertFalse(enhancer.packages.contains("org.radarbase.user.filter"))
    }

    @Test
    fun `test classes contain expected values`() {
        // radar-jersey's response logger and exception mappers log request paths, which carry emails (R40).
        assertFalse(enhancer.classes.contains(Filters.logResponse))
        assertTrue(enhancer.classes.contains(IdOnlyRequestLogger::class.java))
        assertTrue(enhancer.classes.contains(IdOnlyExceptionMapper::class.java))
    }

    @Test
    fun `test enhance binds configuration and keto`() {
        val instances = bindings.filterIsInstance<InstanceBinding<*>>().associateBy { it.service }
        assertEquals(setOf(UserServiceConfig::class.java), instances.getValue(config).contracts)
        assertEquals(setOf(KetoChecker::class.java), instances.getValue(enhancer.keto).contracts)
    }

    @Test
    fun `test enhance binds services`() {
        val binding = classBinding(UserServiceImpl::class.java)
        assertEquals(setOf(UserService::class.java), binding.contracts)
        assertEquals(Singleton::class.java, binding.scope)
    }

    @Test
    fun `test enhance binds clients`() {
        for (client in listOf(KratosClient::class.java, RadarClient::class.java, KtorClientFactory::class.java)) {
            val binding = classBinding(client)
            assertEquals(setOf(client), binding.contracts)
            assertEquals(Singleton::class.java, binding.scope)
        }
    }

    @Test
    fun `test enhance binds health metrics`() {
        val binding = classBinding(UserHealthMetric::class.java)
        assertEquals("user-service", binding.name)
        assertEquals(setOf(HealthService.Metric::class.java), binding.contracts)
    }
}
