package org.radarbase.user.api

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpServer
import org.glassfish.jersey.client.ClientConfig
import org.glassfish.jersey.client.ClientProperties
import org.glassfish.jersey.internal.inject.AbstractBinder
import org.glassfish.jersey.server.ResourceConfig
import org.radarbase.jersey.config.ConfigLoader
import org.radarbase.user.config.UserServiceConfig
import org.radarbase.user.inject.UserJwtEnhancerFactory
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64

/** Stands in for Oathkeeper's id_token mutator: serves a JWKS on a random local port and signs id_tokens. */
class TestJwks : AutoCloseable {
    private val keyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
    private val publicKey = keyPair.public as RSAPublicKey
    private val algorithm = Algorithm.RSA256(publicKey, keyPair.private as RSAPrivateKey)

    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/.well-known/jwks.json") { exchange ->
                val body = jwksJson().toByteArray()
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }

    val jwksUrl = "http://127.0.0.1:${server.address.port}/.well-known/jwks.json"

    /** A researcher or participant: `user_name` is the MP login. */
    fun user(login: String) = "Bearer " + sign { withSubject("kratos-$login").withClaim("user_name", login).withClaim("client_id", "web") }

    /** A Hydra client-credentials caller: `sub == client_id`, no `user_name`. */
    fun service(clientId: String) = "Bearer " + sign { withSubject(clientId).withClaim("client_id", clientId) }

    private fun sign(claims: com.auth0.jwt.JWTCreator.Builder.() -> Unit): String =
        JWT.create()
            .withKeyId("test-key")
            .withIssuer(ISSUER)
            .withAudience(AUDIENCE)
            .withIssuedAt(Instant.now())
            .withExpiresAt(Instant.now().plusSeconds(60))
            .apply(claims)
            .sign(algorithm)

    private fun jwksJson(): String {
        fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        val n = publicKey.modulus.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        val e = publicKey.publicExponent.toByteArray()
        return """{"keys":[{"kty":"RSA","kid":"test-key","use":"sig","alg":"RS256","n":"${b64(n)}","e":"${b64(e)}"}]}"""
    }

    fun config(ketoReadUrl: String) =
        UserServiceConfig(
            gateway = UserServiceConfig.GatewayConfig(jwksUrl = jwksUrl, issuer = ISSUER, audience = AUDIENCE),
            keto = UserServiceConfig.KetoConfig(readUrl = ketoReadUrl),
        )

    override fun close() = server.stop(0)

    companion object {
        const val ISSUER = "http://oathkeeper.test/"
        const val AUDIENCE = "user-service"
    }
}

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
