package org.radarbase.gatewayauth

import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Application
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.HttpHeaders
import org.glassfish.jersey.server.ResourceConfig
import org.glassfish.jersey.test.JerseyTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows

class GatewayAuthFilterTest {
    private val jwks = TestJwks()

    @Path("/")
    class TestResource {
        @GET
        @Path("health")
        fun health() = "ok"

        @GET
        @Path("projects/{name}/status")
        fun status(
            @PathParam("name") name: String,
        ) = name

        // Private handlers sharing the public shape: they must never run without an identity.
        @POST
        @Path("projects/{name}/status")
        fun setStatus(
            @Context request: ContainerRequestContext,
        ) = whoami(request)

        @GET
        @Path("projects/{id}")
        fun project(
            @Context request: ContainerRequestContext,
        ) = whoami(request)

        @DELETE
        @Path("projects/{id}")
        fun deleteProject(
            @Context request: ContainerRequestContext,
        ) = whoami(request)

        @GET
        @Path("whoami")
        fun whoami(
            @Context request: ContainerRequestContext,
        ): String {
            val identity = request.getProperty(GatewayAuthFilter.IDENTITY_PROPERTY) as GatewayIdentity
            return "${identity.ketoSubjectId} ${identity.isService}"
        }
    }

    private val jersey =
        object : JerseyTest() {
            override fun configure(): Application =
                ResourceConfig(TestResource::class.java)
                    .register(GatewayAuthFilter(jwks.verifier(), setOf("GET /health", "GET projects/{name}/status")))
        }

    @BeforeEach
    fun setUp() = jersey.setUp()

    @AfterEach
    fun tearDown() {
        jersey.tearDown()
        jwks.close()
    }

    private fun call(
        method: String,
        path: String,
        authorization: String? = null,
    ) = jersey.target(path).request().apply { authorization?.let { header(HttpHeaders.AUTHORIZATION, it) } }
        .method(method)

    private fun get(
        path: String,
        authorization: String? = null,
    ) = call("GET", path, authorization)

    @Test
    fun missing_header_is_401_except_public_paths() {
        assertEquals(401, get("whoami").status)
        assertEquals(200, get("health").status)
        assertEquals(200, get("projects/O'Brien study/status").status)
        assertEquals(401, get("projects/p/other").status)
    }

    @Test
    fun public_paths_are_method_qualified() {
        assertEquals(401, call("POST", "projects/p/status").status)
        assertEquals(401, call("HEAD", "projects/p/status").status)
        assertEquals(401, call("OPTIONS", "projects/p/status").status)
        assertEquals(401, call("DELETE", "health").status)
    }

    @Test
    fun encoded_slash_or_backslash_is_400() {
        for (path in listOf("projects/X%2Fstatus", "projects/X%2fstatus", "projects/X%5Cstatus", "projects/X%5cstatus")) {
            assertEquals(400, get(path).status, path)
            assertEquals(400, call("DELETE", path).status, path)
        }
    }

    @Test
    fun public_path_entry_without_method_is_rejected() {
        assertThrows<IllegalArgumentException> { GatewayAuthFilter(jwks.verifier(), setOf("projects/{name}/status")) }
        assertThrows<IllegalArgumentException> { GatewayAuthFilter(jwks.verifier(), setOf("get /health")) }
    }

    @Test
    fun invalid_token_is_401() {
        assertEquals(401, get("whoami", "Bearer anything").status)
        assertEquals(401, get("whoami", "Basic abc").status)
    }

    @Test
    fun valid_token_stores_identity() {
        val token = jwks.token { withSubject("kratos-id").withClaim("user_name", "alice") }
        val response = get("whoami", "Bearer $token")
        assertEquals(200, response.status)
        assertEquals("alice false", response.readEntity(String::class.java))
    }
}
