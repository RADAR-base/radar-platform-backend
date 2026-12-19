package org.radarbase.gatewayauth

import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.core.Application
import jakarta.ws.rs.core.HttpHeaders
import org.glassfish.jersey.server.ResourceConfig
import org.glassfish.jersey.test.JerseyTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test

/** Internal services: an id_token is not enough, the caller must be a listed client (R75). */
class ServiceClientFilterTest {
    private val jwks = TestJwks()

    @Path("/")
    class TestResource {
        @GET
        @Path("health")
        fun health() = "ok"

        @GET
        @Path("data")
        fun data() = "data"
    }

    private val jersey =
        object : JerseyTest() {
            override fun configure(): Application =
                ResourceConfig(TestResource::class.java)
                    .register(GatewayAuthFilter(jwks.verifier(), setOf("GET /health")))
                    .register(ServiceClientFilter(setOf("delegate-api")))
        }

    @BeforeEach
    fun setUp() = jersey.setUp()

    @AfterEach
    fun tearDown() {
        jersey.tearDown()
        jwks.close()
    }

    private fun get(
        path: String,
        token: String? = null,
    ) = jersey.target(path).request().apply { token?.let { header(HttpHeaders.AUTHORIZATION, "Bearer $it") } }.get()

    private fun client(id: String) = jwks.token { withSubject(id).withClaim("client_id", id) }

    @Test
    fun listed_client_passes() {
        assertEquals(200, get("data", client("delegate-api")).status)
    }

    @Test
    fun users_and_other_clients_are_403_and_no_token_is_401() {
        assertEquals(401, get("data").status)
        assertEquals(403, get("data", jwks.token { withSubject("kratos-id").withClaim("user_name", "root") }).status)
        assertEquals(403, get("data", client("agent")).status)
        // A user token carries client_id too; client_id != sub, so it is a user, not the listed client.
        assertEquals(403, get("data", jwks.token { withSubject("kratos-id").withClaim("client_id", "delegate-api") }).status)
    }

    @Test
    fun public_paths_need_no_client() {
        assertEquals(200, get("health").status)
    }
}
