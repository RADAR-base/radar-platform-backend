package org.radarbase.delegate.service

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/** Downstream failures are a fast 503, never a 500 from parsing an error body (fix round 1, item 6; R76 retries). */
class HttpClientServiceTest {
    private val calls = ConcurrentHashMap<String, AtomicInteger>()
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/") { exchange ->
                calls.computeIfAbsent("${exchange.requestMethod} ${exchange.requestURI.path}") { AtomicInteger() }.incrementAndGet()
                when (exchange.requestURI.path) {
                    "/list" -> exchange.respond(200, """[{"a":1}]""")
                    "/object" -> exchange.respond(200, """{"error":"not a list"}""")
                    "/error" -> exchange.respond(503, """{"error":"upstream down"}""")
                    "/missing" -> exchange.respond(404, """{"error":"nope"}""")
                    "/denied" -> exchange.respond(403, "{}")
                    "/conflict" -> exchange.respond(409, """{"error":"exists"}""")
                    "/hang" -> runCatching { Thread.sleep(5_000) }
                    else -> exchange.respond(500, "boom")
                }
                exchange.close()
            }
            start()
        }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val http = HttpClientService(Duration.ofMillis(500), Duration.ofMillis(500))

    @AfterEach
    fun stop() {
        server.stop(0)
        (server.executor as java.util.concurrent.ExecutorService).shutdownNow()
    }

    @Test
    fun get_answers_and_errors() {
        runBlocking {
            assertEquals(1, http.getJson<List<Map<String, Int>>>("$base/list", "t").size)
            // An error body or an object where a list belongs is never data.
            assertThrows<ServiceUnavailableException> { http.getJson<List<Map<String, Int>>>("$base/error", "t") }
            assertThrows<ServiceUnavailableException> { http.getJson<List<Map<String, Int>>>("$base/object", "t") }
            assertThrows<ServiceUnavailableException> { http.getText("$base/other", "t") }
            assertThrows<NotFoundException> { http.getText("$base/missing", "t") }
            assertThrows<ForbiddenException> { http.getText("$base/denied", "t") }
            assertThrows<ServiceUnavailableException> { http.getText("http://127.0.0.1:1/x", "t") }
        }
    }

    @Test
    fun slow_downstream_is_a_fast_503_and_only_get_is_retried() {
        runBlocking {
            val started = System.nanoTime()
            assertThrows<ServiceUnavailableException> { http.getText("$base/hang", "t") }
            assertThrows<ServiceUnavailableException> { http.postWithBody("$base/hang", "{}", "t") }
            assertThrows<ServiceUnavailableException> { http.putWithBody("$base/hang", "{}", "t") }
            assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(4))
        }
        assertEquals(2, calls["GET /hang"]?.get())
        assertEquals(1, calls["POST /hang"]?.get())
        assertEquals(1, calls["PUT /hang"]?.get())
    }

    @Test
    fun writes_pass_on_client_errors_only() {
        runBlocking {
            assertEquals(409, http.postWithBody("$base/conflict", "{}", "t").first)
            assertEquals(404, http.delete("$base/missing", "t").first)
            assertThrows<ServiceUnavailableException> { http.putWithBody("$base/error", "{}", "t") }
            assertThrows<ServiceUnavailableException> { http.delete("$base/other", "t") }
        }
    }

    private fun HttpExchange.respond(
        status: Int,
        body: String,
    ) {
        val bytes = body.toByteArray()
        sendResponseHeaders(status, bytes.size.toLong())
        responseBody.use { it.write(bytes) }
    }
}
