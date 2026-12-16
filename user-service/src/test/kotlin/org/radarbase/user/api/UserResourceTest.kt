package org.radarbase.user.api

import io.mockk.coEvery
import io.mockk.mockk
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response
import org.glassfish.jersey.client.ClientConfig
import org.glassfish.jersey.server.ResourceConfig
import org.glassfish.jersey.test.JerseyTest
import org.glassfish.jersey.test.TestProperties
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.radarbase.user.service.CombinedUser
import org.radarbase.user.service.UserService

/**
 * Response mapping of [org.radarbase.user.resource.UserResource], on the production wiring (gateway-auth filter,
 * radar-jersey's async coroutine service) with the service mocked and a Keto that allows everything.
 * Authorization itself is covered by [UserResourceAuthTest].
 */
class UserResourceTest {
    private val jwks = TestJwks()
    private val keto = KetoStub(allowed = true)
    private val userService = mockk<UserService>(relaxed = true)
    private val authToken = jwks.user("alice")
    private val projectId = "test-project"

    private val jersey =
        object : JerseyTest() {
            override fun configure(): ResourceConfig {
                forceSet(TestProperties.CONTAINER_PORT, "0")
                return userServiceApp(jwks.config(keto.url)) {
                    bind(userService).to(UserService::class.java).ranked(10)
                }
            }

            override fun configureClient(config: ClientConfig) {
                config.withTimeouts()
            }
        }

    @BeforeEach
    fun setUp() {
        coEvery { userService.resolveProjectName(any()) } answers { firstArg() }
        jersey.setUp()
    }

    @AfterEach
    fun tearDown() {
        jersey.tearDown()
        keto.close()
        jwks.close()
    }

    private fun get(
        path: String,
        authorization: String? = authToken,
    ): Response =
        jersey.target("/user-service/$path").request()
            .apply { authorization?.let { header(HttpHeaders.AUTHORIZATION, it) } }
            .get()

    private fun combinedUser(
        id: String,
        email: String,
    ) = CombinedUser(id = id, email = email, radarMpId = "mp1", radarInfo = null, kratosInfo = null, projectId = projectId)

    @Test
    fun `test getUsers returns OK with users list`() {
        coEvery { userService.getUsers(projectId, authToken) } returns listOf(combinedUser("user1", "user1@test.com"))

        val response = get("project/$projectId/users")

        assertEquals(Response.Status.OK.statusCode, response.status)
        assertEquals(1, response.readEntity(List::class.java).size)
    }

    @Test
    fun `test getUser returns OK with user details`() {
        coEvery { userService.getUser(projectId, "user1", authToken) } returns combinedUser("user1", "user1@test.com")

        val response = get("project/$projectId/user/user1")

        assertEquals(Response.Status.OK.statusCode, response.status)
        assertEquals("user1", response.readEntity(Map::class.java)["id"])
    }

    @Test
    fun `test getUser returns NOT_FOUND when user doesn't exist`() {
        coEvery { userService.getUser(projectId, "non-existent", authToken) } returns null

        assertEquals(Response.Status.NOT_FOUND.statusCode, get("project/$projectId/user/non-existent").status)
    }

    @Test
    fun `test getUserByEmail returns OK with user details`() {
        val email = "user1@test.com"
        coEvery { userService.getUserByEmail(projectId, email, authToken) } returns combinedUser("user1", email)

        val response = get("project/$projectId/user/email/$email")

        assertEquals(Response.Status.OK.statusCode, response.status)
        assertEquals(email, response.readEntity(Map::class.java)["email"])
    }

    @Test
    fun `test getParticipants returns OK with participants list`() {
        coEvery { userService.getParticipants(projectId, authToken) } returns
            listOf(combinedUser("participant1", "participant1@test.com"))

        val response = get("project/$projectId/participants")

        assertEquals(Response.Status.OK.statusCode, response.status)
        assertEquals(1, response.readEntity(List::class.java).size)
    }

    @Test
    fun `test getParticipant returns OK with participant details`() {
        coEvery { userService.getParticipantLogin(projectId, "participant1") } returns "sub-1"
        coEvery { userService.getParticipant(projectId, "participant1", authToken) } returns
            combinedUser("participant1", "participant1@test.com")

        val response = get("project/$projectId/participants/participant1")

        assertEquals(Response.Status.OK.statusCode, response.status)
        assertEquals("participant1", response.readEntity(Map::class.java)["id"])
    }

    @Test
    fun `test getParticipant returns NOT_FOUND when participant doesn't exist`() {
        coEvery { userService.getParticipantLogin(projectId, "non-existent") } returns null

        assertEquals(Response.Status.NOT_FOUND.statusCode, get("project/$projectId/participants/non-existent").status)
    }

    @Test
    fun `test endpoints return UNAUTHORIZED when auth token is missing`() {
        for (path in listOf("users", "user/user1", "participants", "participants/participant1")) {
            assertEquals(Response.Status.UNAUTHORIZED.statusCode, get("project/$projectId/$path", null).status, path)
        }
    }
}
