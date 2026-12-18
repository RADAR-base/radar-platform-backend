package org.radarbase.user.api

import com.sun.net.httpserver.HttpServer
import org.glassfish.jersey.client.ClientConfig
import org.glassfish.jersey.client.ClientProperties
import org.glassfish.jersey.internal.inject.AbstractBinder
import org.glassfish.jersey.server.ResourceConfig
import org.radarbase.gatewayauth.TestJwks
import org.radarbase.jersey.config.ConfigLoader
import org.radarbase.user.config.UserServiceConfig
import org.radarbase.user.inject.UserJwtEnhancerFactory
import java.net.InetSocketAddress

/** A researcher or participant: `user_name` is the MP login. */
fun TestJwks.user(login: String) =
    "Bearer " + token { withSubject("kratos-$login").withClaim("user_name", login).withClaim("client_id", "web") }

/** A Hydra client-credentials caller: `sub == client_id`, no `user_name`. */
fun TestJwks.service(clientId: String) = "Bearer " + token { withSubject(clientId).withClaim("client_id", clientId) }

fun TestJwks.config(
    ketoReadUrl: String,
    serviceClients: List<String> = listOf("delegate-api"),
) = UserServiceConfig(
    gateway = UserServiceConfig.GatewayConfig(jwksUrl = jwksUrl, issuer = TestJwks.ISSUER, audience = TestJwks.AUDIENCE),
    keto = UserServiceConfig.KetoConfig(readUrl = ketoReadUrl),
    serviceClients = serviceClients,
)

/** A Keto read API that answers every check with [allowed]. */
class KetoStub(allowed: Boolean) : AutoCloseable {
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/relation-tuples/check/openapi") { exchange ->
                val body = """{"allowed":$allowed}""".toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }

    val url = "http://127.0.0.1:${server.address.port}"

    override fun close() = server.stop(0)
}

/** The production resource config of user-service, with [overrides] ranked above its own bindings. */
fun userServiceApp(
    config: UserServiceConfig,
    overrides: AbstractBinder.() -> Unit,
): ResourceConfig =
    ConfigLoader.createResourceConfig(UserJwtEnhancerFactory(config).createEnhancers())
        .register(
            object : AbstractBinder() {
                override fun configure() = overrides()
            },
        )

/** Every test HTTP call must end: the server answers async requests, so a lost resume would hang forever. */
fun ClientConfig.withTimeouts(): ClientConfig =
    property(ClientProperties.CONNECT_TIMEOUT, 5_000).property(ClientProperties.READ_TIMEOUT, 15_000)
