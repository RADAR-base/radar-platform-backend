package org.radarbase.user.client

import com.sun.net.httpserver.HttpServer
import io.ktor.client.request.get
import io.ktor.client.request.post
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.slf4j.LoggerFactory
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class KtorClientFactoryTest {
    private val calls = AtomicInteger()

    /** Answers nothing for 3 s: every request times out. */
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                calls.incrementAndGet()
                Thread.sleep(3_000)
                exchange.sendResponseHeaders(204, -1)
                exchange.close()
            }
            executor = java.util.concurrent.Executors.newCachedThreadPool()
            start()
        }

    @AfterEach
    fun stop() = server.stop(0)

    private val client = KtorClientFactory().createClient("http://127.0.0.1:${server.address.port}", 1, 2)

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
    fun `a GET that times out is retried`() {
        runBlocking { runCatching { client.get("/x") } }
        assertEquals(3, calls.get())
    }
}
