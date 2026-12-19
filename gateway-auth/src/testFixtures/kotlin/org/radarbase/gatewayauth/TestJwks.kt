package org.radarbase.gatewayauth

import com.auth0.jwt.JWT
import com.auth0.jwt.JWTCreator
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpServer
import java.net.InetSocketAddress
import java.security.KeyPairGenerator
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.time.Instant
import java.util.Base64

/** Stands in for Oathkeeper: serves a JWKS on a random local port and signs id_tokens. */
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

    fun verifier() = IdTokenVerifier(jwksUrl, ISSUER, AUDIENCE)

    fun token(
        audience: String = AUDIENCE,
        expiresAt: Instant? = Instant.now().plusSeconds(60),
        claims: JWTCreator.Builder.() -> Unit,
    ): String =
        JWT.create()
            .withKeyId(KID)
            .withIssuer(ISSUER)
            .withAudience(audience)
            .withIssuedAt(Instant.now())
            .apply { expiresAt?.let { withExpiresAt(it) } }
            .apply(claims)
            .sign(algorithm)

    private fun jwksJson(): String {
        fun b64(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

        // BigInteger.toByteArray() may add a sign byte; JWK wants the unsigned big-endian value.
        val n = publicKey.modulus.toByteArray().dropWhile { it == 0.toByte() }.toByteArray()
        val e = publicKey.publicExponent.toByteArray()
        return """{"keys":[{"kty":"RSA","kid":"$KID","use":"sig","alg":"RS256","n":"${b64(n)}","e":"${b64(e)}"}]}"""
    }

    override fun close() = server.stop(0)

    companion object {
        const val KID = "test-key"
        const val ISSUER = "http://oathkeeper.test/"
        const val AUDIENCE = "user-service"
    }
}
