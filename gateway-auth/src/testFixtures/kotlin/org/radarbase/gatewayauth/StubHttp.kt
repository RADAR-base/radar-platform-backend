package org.radarbase.gatewayauth

import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * A downstream (MP, Hydra's token endpoint, ...) for the services' tests. [seen] records
 * `"<METHOD> <raw path> <Authorization>"` of every request but token requests, and [requests] their query and body;
 * `/oauth2/token` issues `svc-token`.
 */
class StubHttp(
    private val respond: (method: String, rawPath: String) -> Pair<Int, String>,
) : AutoCloseable {
    val seen: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val tokenForms: MutableList<String> = Collections.synchronizedList(mutableListOf())
    val requests: MutableList<Request> = Collections.synchronizedList(mutableListOf())
    private val executor: ExecutorService = Executors.newCachedThreadPool()
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = this@StubHttp.executor
            createContext("/") { exchange ->
                val path = exchange.requestURI.rawPath
                val (status, body) =
                    if (path == TOKEN_PATH) {
                        tokenForms += exchange.requestBody.readAllBytes().decodeToString()
                        200 to """{"access_token":"svc-token","token_type":"Bearer","expires_in":3600,"scope":""}"""
                    } else {
                        seen += "${exchange.requestMethod} $path ${exchange.requestHeaders.getFirst("Authorization")}"
                        requests +=
                            Request(
                                exchange.requestMethod,
                                path,
                                exchange.requestURI.rawQuery,
                                exchange.requestBody.readAllBytes().decodeToString(),
                            )
                        respond(exchange.requestMethod, path)
                    }
                val bytes = body.toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
            }
            start()
        }
    val baseUrl = "http://127.0.0.1:${server.address.port}"
    val tokenEndpoint = "$baseUrl$TOKEN_PATH"

    override fun close() {
        server.stop(0)
        executor.shutdownNow()
    }

    data class Request(
        val method: String,
        val path: String,
        val query: String?,
        val body: String,
    )

    companion object {
        const val TOKEN_PATH = "/oauth2/token"
    }
}
