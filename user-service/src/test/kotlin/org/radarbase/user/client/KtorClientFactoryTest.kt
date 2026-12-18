package org.radarbase.user.client

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.mockk.mockk
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.radarbase.user.config.UserServiceConfig
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class KtorClientFactoryTest {
    private val calls = AtomicInteger()
    private val release = java.util.concurrent.CountDownLatch(1)

    /** Answers nothing for 30 s: every request times out. */
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                calls.incrementAndGet()
                release.await(30, java.util.concurrent.TimeUnit.SECONDS)
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
            }
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            start()
        }

    @AfterEach
    fun stop() {
        release.countDown()
        server.stop(0)
    }

    private val url = "http://127.0.0.1:${server.address.port}"
    private val client = KtorClientFactory().createClient(url, 1, 2)

    @Test
    fun `a POST that times out is not sent again`() {
        runBlocking { runCatching { client.post("/x") } }
        assertEquals(1, calls.get())
    }

    @Test
    fun `a timed out call is a 503`() {
        assertThrows<ServiceUnavailableException> {
            runBlocking { upstream(LoggerFactory.getLogger("test"), "Test", "get") { client.post("/x") } }
        }
    }

    @Test
    fun `a GET that times out is retried once`() {
        val start = System.nanoTime()
        runBlocking { runCatching { client.get("/x") } }
        // 2 x 1 s + a fixed 200 ms delay; Ktor's default jitter adds up to 1 s more (N-1).
        val seconds = (System.nanoTime() - start) / 1e9
        assertTrue(seconds < 2.7, "took $seconds s")
        // At most one retry, whatever is configured (R47).
        assertEquals(2, calls.get())
    }

    @Test
    fun `a hung Kratos is a 503 in under 12 s, whatever the configured timeout`() {
        val config =
            UserServiceConfig(
                kratos =
                    UserServiceConfig.KratosConfig(
                        baseUrl = url,
                        timeoutSeconds = 60,
                        maxRetries = 5,
                        endpoints = UserServiceConfig.KratosConfig.KratosEndpoints(identity = "/{id}"),
                    ),
            )
        val kratos = KratosClient(config, KtorClientFactory(), mockk(relaxed = true))
        val start = System.nanoTime()
        assertThrows<ServiceUnavailableException> { runBlocking { kratos.getIdentity("k-1") } }
        val seconds = (System.nanoTime() - start) / 1e9
        assertTrue(seconds < 12, "took $seconds s")
    }
}
