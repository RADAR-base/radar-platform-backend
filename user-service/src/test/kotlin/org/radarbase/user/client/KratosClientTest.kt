package org.radarbase.user.client

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.radarbase.user.config.UserServiceConfig
import org.radarbase.user.service.ServiceTokenProvider

class KratosClientTest {
    private lateinit var config: UserServiceConfig
    private lateinit var ktorClientFactory: KtorClientFactory
    private lateinit var tokenProvider: ServiceTokenProvider
    private lateinit var client: KratosClient
    private lateinit var mockEngine: MockEngine
    private lateinit var mockClient: HttpClient

    @BeforeEach
    fun setup() {
        config =
            mockk<UserServiceConfig>().apply {
                every { kratos } returns
                    UserServiceConfig.KratosConfig(
                        baseUrl = "http://kratos:4434",
                        timeoutSeconds = 5,
                        maxRetries = 3,
                    )
            }

        // Kratos admin API shapes: a list for /identities, one object for /identities/{id}.
        val identity = """{
                        "id": "test-id",
                        "schema_id": "default",
                        "schema_url": "http://kratos:4434/schemas/default",
                        "state": "active",
                        "state_changed_at": "2024-01-01T00:00:00Z",
                        "traits": {
                            "email": "test@example.com",
                            "projects": [
                                {
                                    "id": "project-1",
                                    "name": "Test Project 1",
                                    "userId": "test-id",
                                    "consent": {
                                        "accepted": true,
                                        "timestamp": "2024-01-01T00:00:00Z"
                                    },
                                    "additional": {
                                        "role": "participant"
                                    },
                                    "eligibility": {
                                        "status": "eligible",
                                        "reason": "meets_criteria"
                                    }
                                }
                            ]
                        },
                        "verifiable_addresses": [],
                        "recovery_addresses": [],
                        "metadata_public": {
                            "roles": ["user"],
                            "scope": ["read"],
                            "mp_login": "test@example.com",
                            "authorities": ["ROLE_USER"]
                        },
                        "metadata_admin": {
                            "study": {}
                        },
                        "created_at": "2024-01-01T00:00:00Z",
                        "updated_at": "2024-01-01T00:00:00Z",
                        "organization_id": null
                    }"""
        mockEngine =
            MockEngine { request: HttpRequestData ->
                val list = request.url.encodedPath.endsWith("/identities")
                respond(
                    content = ByteReadChannel(if (list) "[$identity]" else identity),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "application/json"),
                )
            }

        mockClient =
            HttpClient(mockEngine) {
                // As KtorClientFactory does: without it no body can be read.
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            }
        ktorClientFactory =
            mockk<KtorClientFactory>().apply {
                every { createClient(any(), any(), any()) } returns mockClient
            }

        tokenProvider =
            mockk<ServiceTokenProvider>(relaxed = true).apply {
                coEvery { getToken() } returns "test-token"
            }

        client = KratosClient(config, ktorClientFactory, tokenProvider)
    }

    @Test
    fun `test getIdentities returns list of users`() =
        runBlocking {
            val users = client.getIdentities()

            assertNotNull(users)
            assertEquals(1, users.size)
            assertEquals("test-id", users[0].id)
            assertEquals("test@example.com", users[0].traits.email)
            assertEquals(1, users[0].traits.projects.size)

            val project = users[0].traits.projects[0]
            assertEquals("project-1", project.id)
            assertEquals("Test Project 1", project.name)
            assertEquals("test-id", project.userId)
            assertNotNull(project.consent)
            assertNotNull(project.additional)
            assertNotNull(project.eligibility)
        }

    @Test
    fun `test getIdentityByEmail never returns another identity`() =
        runBlocking {
            assertEquals("test-id", client.getIdentityByEmail("Test@Example.com")?.id)
            // A Kratos that ignores the filter lists everyone: the first identity is not the one asked for.
            assertNull(client.getIdentityByEmail("someone.else@example.org"))
        }

    @Test
    fun `test getIdentity returns single user`() =
        runBlocking {
            val user = client.getIdentity("test-id")

            assertNotNull(user)
            assertEquals("test-id", user?.id)
            assertEquals("test@example.com", user?.traits?.email)
            assertEquals(1, user?.traits?.projects?.size)

            val project = user?.traits?.projects?.get(0)
            assertEquals("project-1", project?.id)
            assertEquals("Test Project 1", project?.name)
            assertEquals("test-id", project?.userId)
            assertNotNull(project?.consent)
            assertNotNull(project?.additional)
            assertNotNull(project?.eligibility)
        }

    @Test
    fun `test getIdentity returns null for non-existent user`() =
        runBlocking {
            mockEngine =
                MockEngine { _: HttpRequestData ->
                    respond(
                        content = ByteReadChannel(""),
                        status = HttpStatusCode.NotFound,
                    )
                }
            mockClient =
                HttpClient(mockEngine) {
                    // As KtorClientFactory does: without it no body can be read.
                    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                }
            every { ktorClientFactory.createClient(any(), any(), any()) } returns mockClient

            val testTokenProvider =
                mockk<ServiceTokenProvider>(relaxed = true).apply {
                    coEvery { getToken() } returns "test-token"
                }

            val client = KratosClient(config, ktorClientFactory, testTokenProvider)
            val user = client.getIdentity("non-existent")

            assertNull(user)
        }
}
