package org.radarbase.user.service

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.radarbase.user.config.UserServiceConfig
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

class ServiceTokenProviderTest {
    private val release = CountDownLatch(1)

    /** A token endpoint that never answers. */
    private val hydra =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/oauth2/token") { release.await() }
            start()
        }

    @AfterEach
    fun stop() {
        release.countDown()
        hydra.stop(0)
    }

    @Test
    fun `a hung token endpoint fails the call instead of holding it`() {
        val config =
            UserServiceConfig(
                serviceAuth = UserServiceConfig.ServiceAuthConfig(tokenEndpoint = "http://127.0.0.1:${hydra.address.port}/oauth2/token"),
            )
        assertTimeoutPreemptively(Duration.ofSeconds(8)) {
            assertThrows<Exception> { runBlocking { ServiceTokenProvider(config).getToken() } }
        }
    }
}
