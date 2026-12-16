package org.radarbase.gatewayauth

import com.auth0.jwt.JWT
import com.auth0.jwt.algorithms.Algorithm
import com.sun.net.httpserver.HttpServer
import jakarta.ws.rs.NotAuthorizedException
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.net.InetSocketAddress
import java.time.Duration
import java.time.Instant
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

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
        // Hydra client-credentials tokens have sub == client_id; the Keto subject is namespaced away from MP logins.
        val token = jwks.token { withSubject("delegate-api").withClaim("client_id", "delegate-api") }
        assertEquals(GatewayIdentity("client:delegate-api", isService = true), verifier.verify(token))
    }

    @Test
    fun user_token_with_client_id_is_not_service() {
        // Hydra puts client_id in every token, also authorization-code ones.
        val token = jwks.token { withSubject("participant-1").withClaim("client_id", "sep-ui") }
        assertEquals(GatewayIdentity("participant-1", isService = false), verifier.verify(token))
    }

    @Test
    fun blank_client_id_is_not_service() {
        val empty = jwks.token { withSubject("participant-1").withClaim("client_id", "") }
        assertEquals(GatewayIdentity("participant-1", isService = false), verifier.verify(empty))
        val nul = jwks.token { withSubject("participant-1").withNullClaim("client_id") }
        assertEquals(GatewayIdentity("participant-1", isService = false), verifier.verify(nul))
    }

    @Test
    fun user_name_wins_over_matching_client_id() {
        val token = jwks.token { withSubject("alice").withClaim("client_id", "alice").withClaim("user_name", "alice") }
        assertEquals(GatewayIdentity("alice", isService = false), verifier.verify(token))
    }

    @Test
    fun user_name_that_is_not_a_string_is_401() {
        assertUnauthorized { verifier.verify(jwks.token { withSubject("kratos-id").withClaim("user_name", 42) }) }
        assertUnauthorized { verifier.verify(jwks.token { withSubject("kratos-id").withNullClaim("user_name") }) }
    }

    @Test
    fun blank_user_name_is_401() {
        assertUnauthorized { verifier.verify(jwks.token { withSubject("kratos-id").withClaim("user_name", " ") }) }
    }

    @Test
    fun missing_exp_is_401() {
        val token = jwks.token(expiresAt = null) { withSubject("alice") }
        assertUnauthorized { verifier.verify(token) }
    }

    @Test
    fun stalled_jwks_is_401_not_a_hang() {
        val release = CountDownLatch(1)
        val stalled =
            HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
                executor = Executors.newCachedThreadPool()
                createContext("/") { release.await() }
                start()
            }
        try {
            val verifier = IdTokenVerifier("http://127.0.0.1:${stalled.address.port}/jwks.json", TestJwks.ISSUER, TestJwks.AUDIENCE)
            val token = jwks.token { withSubject("alice") }
            // Without fetch timeouts this blocks until the server is released; the bound is far above the 3 s budget.
            assertTimeoutPreemptively(Duration.ofSeconds(20)) { assertUnauthorized { verifier.verify(token) } }
        } finally {
            release.countDown()
            stalled.stop(0)
        }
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
