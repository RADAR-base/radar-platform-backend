package org.radarbase.user.service

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.radarbase.user.client.KratosClient
import org.radarbase.user.client.RadarClient
import org.radarbase.user.model.ManagementPortalProxyResponse
import org.radarbase.user.model.NewRole
import org.radarbase.user.model.NewUser
import org.radarbase.user.model.RadarOrganization
import org.radarbase.user.model.RadarProject

class UserServiceImplCreateUserTest {
    private val kratosClient: KratosClient = mockk()
    private val radarClient: RadarClient = mockk()
    private val userService = UserServiceImpl(kratosClient, radarClient)

    @Test
    fun `createUser sends a generated login and role ids resolved from names`() =
        runBlocking {
            coEvery { radarClient.getProjects() } returns listOf(RadarProject(1, "p1"))
            coEvery { radarClient.getOrganizations() } returns listOf(RadarOrganization(5, "org1"))
            val body = slot<String>()
            coEvery { radarClient.createUserRaw("p1", capture(body)) } returns ManagementPortalProxyResponse(201, "{}")

            val user =
                NewUser(
                    email = "n@example.org",
                    roles =
                        listOf(
                            NewRole(projectName = "p1", authorityName = "ROLE_PROJECT_ADMIN"),
                            NewRole(organizationName = "org1", authorityName = "ROLE_ORGANIZATION_ADMIN"),
                        ),
                )
            assertEquals(201, userService.createUser("p1", user).status)

            val json = Json.parseToJsonElement(body.captured).jsonObject
            assertNotEquals("n@example.org", json.getValue("login").jsonPrimitive.content)
            val roles = json.getValue("roles").jsonArray.map { it.jsonObject }
            assertEquals("1", roles[0].getValue("projectId").jsonPrimitive.content)
            assertEquals("5", roles[1].getValue("organizationId").jsonPrimitive.content)
            coVerify(exactly = 0) { kratosClient.createIdentity(any()) }
        }

    @Test
    fun `only an allowlist of MP's created User comes back`() =
        runBlocking {
            // Upstream MP answers with its User entity, which serializes resetKey (N-2).
            val mpUser =
                """{"id":7,"login":"l","firstName":"F","lastName":"L","email":"n@example.org","activated":false,"langKey":"en",
                "resetKey":"secret-reset","resetDate":"2026-12-16T00:00:00Z","activationKey":"secret-act","password":"hash",
                "passwordHash":"h","identity":"k-7","authorities":[],"roles":[{"id":1}],"createdBy":"admin"}"""
            coEvery { radarClient.createUserRaw(any(), any()) } returns ManagementPortalProxyResponse(201, mpUser)
            val response = userService.createUser("p1", NewUser(email = "n@example.org"))
            assertEquals(201, response.status)
            val json = Json.parseToJsonElement(response.body!!).jsonObject
            assertEquals(setOf("id", "login", "firstName", "lastName", "email", "activated", "langKey", "roles", "identity"), json.keys)
            assertTrue(json.keys.none { it == "resetKey" || it == "activationKey" || it.startsWith("password") })
            assertFalse("secret" in response.body!!)
        }

    @Test
    fun `MP errors come back without MP's body`() =
        runBlocking {
            coEvery { radarClient.createUserRaw(any(), any()) } returns ManagementPortalProxyResponse(500, "stack trace")
            val response = userService.createUser("p1", NewUser(email = "n@example.org"))
            assertEquals(502, response.status)
            assertFalse("stack trace" in response.body.orEmpty())
        }
}
