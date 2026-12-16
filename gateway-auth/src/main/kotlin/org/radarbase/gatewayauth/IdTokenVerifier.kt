package org.radarbase.gatewayauth

import com.auth0.jwk.JwkException
import com.auth0.jwk.JwkProviderBuilder
import com.auth0.jwk.NetworkException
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

/**
 * Verifies the RS256 id_token Oathkeeper's `id_token` mutator signs, against its JWKS.
 * `iss`, `aud` and `exp` are required. See [GatewayIdentity] for how the caller is derived.
 */
class IdTokenVerifier(jwksUrl: String, issuer: String, audience: String) {
    private val jwks =
        JwkProviderBuilder(URI(jwksUrl).toURL())
            .timeouts(1_000, 2_000)
            .cached(10, 10, TimeUnit.MINUTES)
            .rateLimited(10, 1, TimeUnit.MINUTES)
            .build()

    private val keyProvider =
        object : RSAKeyProvider {
            // null makes java-jwt fail verification, so an unknown kid or unreachable JWKS is a 401.
            override fun getPublicKeyById(keyId: String?): RSAPublicKey? =
                try {
                    jwks.get(keyId).publicKey as? RSAPublicKey
                } catch (e: NetworkException) {
                    logger.warn("id_token JWKS unreachable: {}", e.cause?.javaClass?.simpleName)
                    null
                } catch (e: JwkException) {
                    // The kid is unverified caller input: never logged, and only at debug (log-flood lever).
                    logger.debug("id_token key not found: {}", e.javaClass.simpleName)
                    null
                }

            override fun getPrivateKey(): RSAPrivateKey? = null

            override fun getPrivateKeyId(): String? = null
        }

    private val verifier =
        JWT.require(Algorithm.RSA256(keyProvider))
            .withIssuer(issuer)
            .withAudience(audience)
            .withClaimPresence("exp")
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
        val userNameClaim = jwt.getClaim("user_name")
        val userName =
            if (userNameClaim.isMissing) {
                null
            } else {
                // Present but not a non-blank string: refuse rather than silently switch to `sub`.
                userNameClaim.asString()?.takeIf { it.isNotBlank() } ?: throw unauthorized()
            }
        if (userName != null) return GatewayIdentity(userName, isService = false)

        val subject = jwt.subject?.takeIf { it.isNotBlank() } ?: throw unauthorized()
        // Hydra puts client_id in every token; only client-credentials tokens have sub == client_id.
        return if (jwt.getClaim("client_id").asString() == subject) {
            GatewayIdentity("client:$subject", isService = true)
        } else {
            GatewayIdentity(subject, isService = false)
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(IdTokenVerifier::class.java)
        private const val CLOCK_SKEW_SECONDS = 10L

        internal fun unauthorized() = NotAuthorizedException("Bearer")
    }
}
