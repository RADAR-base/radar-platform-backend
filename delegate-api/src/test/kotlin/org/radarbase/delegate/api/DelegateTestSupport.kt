package org.radarbase.delegate.api

import com.sun.net.httpserver.HttpServer
import org.glassfish.jersey.client.ClientConfig
import org.glassfish.jersey.client.ClientProperties
import org.glassfish.jersey.internal.inject.AbstractBinder
import org.glassfish.jersey.server.ResourceConfig
import org.radarbase.delegate.config.DelegateConfig
import org.radarbase.delegate.inject.DelegateJwtEnhancerFactory
import org.radarbase.gatewayauth.TestJwks
import org.radarbase.jersey.config.ConfigLoader
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

const val DELEGATE_AUDIENCE = "delegate-api"

/** Oathkeeper's id_token for a researcher: `user_name` is the MP login. */
fun TestJwks.user(login: String) =
    "Bearer " +
        token(audience = DELEGATE_AUDIENCE) {
            withSubject("kratos-$login").withClaim("user_name", login).withClaim("client_id", "web")
        }

fun delegateConfig(
    jwks: TestJwks,
    ketoReadUrl: String,
    mp: MpStub,
) = DelegateConfig(
    gateway = DelegateConfig.GatewayConfig(jwksUrl = jwks.jwksUrl, issuer = TestJwks.ISSUER, audience = DELEGATE_AUDIENCE),
    keto = DelegateConfig.KetoConfig(readUrl = ketoReadUrl),
    managementPortal =
        DelegateConfig.ManagementPortalConfig(
            url = mp.url,
            clientId = "delegate-api",
            clientSecret = "secret",
            tokenEndpoint = "${mp.url}/oauth2/token",
        ),
)

/** The production resource config of delegate-api, with [overrides] ranked above its own bindings. */
fun delegateApp(
    config: DelegateConfig,
    overrides: AbstractBinder.() -> Unit = {},
): ResourceConfig =
    ConfigLoader.createResourceConfig(DelegateJwtEnhancerFactory(config).createEnhancers())
        .register(
            object : AbstractBinder() {
                override fun configure() = overrides()
            },
        )

fun ClientConfig.withTimeouts(): ClientConfig =
    property(
        ClientProperties.CONNECT_TIMEOUT,
        5_000,
    ).property(ClientProperties.READ_TIMEOUT, 15_000)

/** Management Portal: a client-credentials token endpoint and `GET /api/projects` answering [projectsJson]. */
class MpStub(
    @Volatile var projectsJson: String = "[]",
) : AutoCloseable {
    /** HTTP status of `GET /api/projects`; anything but 200 is an MP failure. */
    @Volatile var projectsStatus = 200

    /** How long `GET /api/projects` waits before answering: MP hanging. */
    @Volatile var hangMillis = 0L
    val projectCalls = AtomicInteger()
    val tokenCalls = AtomicInteger()

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/oauth2/token") { exchange ->
                tokenCalls.incrementAndGet()
                val body = """{"access_token":"mp-token","token_type":"bearer","expires_in":3600}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            createContext("/api/projects") { exchange ->
                projectCalls.incrementAndGet()
                if (hangMillis > 0) runCatching { Thread.sleep(hangMillis) }
                val authorized = exchange.requestHeaders.getFirst("Authorization") == "Bearer mp-token"
                val status = if (authorized) projectsStatus else 401
                val body = (if (status == 200) projectsJson else "{}").toByteArray()
                exchange.sendResponseHeaders(status, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            // Concurrent callers, so one hanging request does not block the token endpoint.
            executor = Executors.newCachedThreadPool()
            start()
        }

    val url = "http://127.0.0.1:${server.address.port}"

    override fun close() {
        server.stop(0)
        (server.executor as? java.util.concurrent.ExecutorService)?.shutdownNow()
    }

    companion object {
        /** MP's ProjectDTO as `GET /api/projects` returns it, with fields delegate-api ignores. */
        fun project(
            id: Long,
            name: String,
            status: String?,
            attributes: Map<String, String>? = null,
        ): String {
            val statusJson = status?.let { "\"$it\"" } ?: "null"
            val attributesJson = attributes?.entries?.joinToString(",", "{", "}") { (k, v) -> "\"$k\":\"$v\"" } ?: "null"
            return """{"id":$id,"projectName":"$name","description":"d","location":"l","projectStatus":$statusJson,""" +
                """"attributes":$attributesJson,"sourceTypes":[],"organizationName":"org1"}"""
        }
    }
}
