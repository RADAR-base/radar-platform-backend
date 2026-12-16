package org.radarbase.gatewayauth

import com.auth0.jwk.JwkException
import com.auth0.jwk.JwkProviderBuilder
import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.auth0.jwt.exceptions.JWTVerificationException
import com.auth0.jwt.interfaces.RSAKeyProvider
import jakarta.ws.rs.NotAuthorizedException
import org.slf4j.LoggerFactory
import java.net.URI
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.util.concurrent.TimeUnit

/** Verifies the RS256 id_token Oathkeeper's `id_token` mutator signs, against its JWKS. */
class IdTokenVerifier(jwksUrl: String, issuer: String, audience: String) {
    private val jwks =
        JwkProviderBuilder(URI(jwksUrl).toURL())
            .cached(10, 1, TimeUnit.HOURS)
            .rateLimited(10, 1, TimeUnit.MINUTES)
            .build()

    private val keyProvider =
        object : RSAKeyProvider {
            // null makes java-jwt fail verification, so an unknown kid or unreachable JWKS is a 401.
            override fun getPublicKeyById(keyId: String?): RSAPublicKey? =
                try {
                    jwks.get(keyId).publicKey as? RSAPublicKey
                } catch (e: JwkException) {
                    logger.warn("id_token key unavailable: kid={} error={}", keyId, e.javaClass.simpleName)
                    null
                }

            override fun getPrivateKey(): RSAPrivateKey? = null

            override fun getPrivateKeyId(): String? = null
        }

    private val verifier =
        JWT.require(Algorithm.RSA256(keyProvider))
            .withIssuer(issuer)
            .withAudience(audience)
            .acceptLeeway(CLOCK_SKEW_SECONDS)
            .build()

    /** @throws NotAuthorizedException when the token is not a valid id_token for this service. */
    fun verify(token: String): GatewayIdentity {
        val jwt =
            try {
                verifier.verify(token)
            } catch (e: JWTVerificationException) {
                logger.debug("id_token rejected: {}", e.javaClass.simpleName)
                throw unauthorized()
            }
        val userName = jwt.getClaim("user_name").asString()?.takeIf { it.isNotBlank() }
        val subjectId = userName ?: jwt.subject?.takeIf { it.isNotBlank() } ?: throw unauthorized()
        val isService = userName == null && !jwt.getClaim("client_id").isMissing
        return GatewayIdentity(subjectId, isService)
    }

    companion object {
        private val logger = LoggerFactory.getLogger(IdTokenVerifier::class.java)
        private const val CLOCK_SKEW_SECONDS = 10L

        internal fun unauthorized() = NotAuthorizedException("Bearer")
    }
}
