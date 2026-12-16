package org.radarbase.gatewayauth

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import jakarta.ws.rs.NotAuthorizedException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Instant

class IdTokenVerifierTest {
    private val jwks = TestJwks()
    private val verifier = jwks.verifier()

    @AfterEach
    fun tearDown() = jwks.close()

    @Test
    fun valid_id_token_yields_user_name() {
        val token = jwks.token { withSubject("kratos-id").withClaim("user_name", "alice") }
        assertEquals(GatewayIdentity("alice", isService = false), verifier.verify(token))
    }

    @Test
    fun falls_back_to_sub() {
        val token = jwks.token { withSubject("participant-1") }
        assertEquals(GatewayIdentity("participant-1", isService = false), verifier.verify(token))
    }

    @Test
    fun client_credentials_token_is_service() {
        val token = jwks.token { withSubject("delegate-api").withClaim("client_id", "delegate-api") }
        assertEquals(GatewayIdentity("delegate-api", isService = true), verifier.verify(token))
    }

    @Test
    fun wrong_audience_is_401() {
        val token = jwks.token(audience = "other-service") { withSubject("kratos-id").withClaim("user_name", "alice") }
        assertUnauthorized { verifier.verify(token) }
    }

    @Test
    fun wrong_issuer_is_401() {
        val token = jwks.token { withSubject("alice").withIssuer("http://evil.test/") }
        assertUnauthorized { verifier.verify(token) }
    }

    @Test
    fun expired_token_is_401() {
        val token = jwks.token { withSubject("alice").withExpiresAt(Instant.now().minusSeconds(120)) }
        assertUnauthorized { verifier.verify(token) }
    }

    @Test
    fun hs256_token_is_401() {
        val token =
            JWT.create()
                .withKeyId(TestJwks.KID)
                .withIssuer(TestJwks.ISSUER)
                .withAudience(TestJwks.AUDIENCE)
                .withSubject("alice")
                .sign(Algorithm.HMAC256("secret"))
        assertUnauthorized { verifier.verify(token) }
    }

    @Test
    fun unknown_key_id_is_401() {
        val token = jwks.token { withSubject("alice").withKeyId("other-key") }
        assertUnauthorized { verifier.verify(token) }
    }

    @Test
    fun garbage_is_401() = assertUnauthorized { verifier.verify("not-a-jwt") }

    private fun assertUnauthorized(block: () -> Unit) {
        val e = assertThrows<NotAuthorizedException> { block() }
        assertEquals(401, e.response.status)
    }
}
