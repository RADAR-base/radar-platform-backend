package org.radarbase.user.client

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.request.HttpRequestData
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import io.ktor.serialization.kotlinx.json.json
import io.ktor.utils.io.ByteReadChannel
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import jakarta.ws.rs.ServiceUnavailableException
import jakarta.ws.rs.WebApplicationException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.radarbase.user.config.UserServiceConfig
import org.radarbase.user.model.RadarUser
import org.radarbase.user.service.ServiceTokenProvider

class RadarClientTest {
    private lateinit var config: UserServiceConfig
    private lateinit var ktorClientFactory: KtorClientFactory
    private lateinit var tokenProvider: ServiceTokenProvider
    private lateinit var client: RadarClient
    private lateinit var mockEngine: MockEngine
    private lateinit var mockClient: HttpClient

    @BeforeEach
    fun setup() {
        config =
            mockk<UserServiceConfig>().apply {
                every { managementPortal } returns
                    UserServiceConfig.ManagementPortalConfig(
                        baseUrl = "http://management-portal:8080/api",
                        timeoutSeconds = 5,
                        maxRetries = 3,
                    )
            }

        // MP shapes: a list for .../users, one object for .../users/{login}.
        val user = """{
                        "id": 1,
                        "externalLink": "https://example.com/user/1",
                        "externalId": "ext-123",
                        "status": "ACTIVE",
                        "group": "test-group",
                        "dateOfBirth": "1990-01-01",
                        "enrollmentDate": "2024-01-01",
                        "personName": "Test User",
                        "roles": [
                            {
                                "id": 1,
                                "projectId": 1,
                                "projectName": "Test Project",
                                "authorityName": "RESEARCHER"
                            }
                        ],
                        "sources": [
                            {
                                "id": 1,
                                "sourceTypeId": 1,
                                "sourceTypeProducer": "Test Producer",
                                "sourceTypeModel": "Test Model",
                                "sourceTypeCatalogVersion": "1.0",
                                "expectedSourceName": "Test Source",
                                "sourceId": "src-123",
                                "sourceName": "Test Source Name",
                                "attributes": {
                                    "key1": "value1"
                                },
                                "assigned": true
                            }
                        ],
                        "attributes": {
                            "key1": "value1",
                            "key2": "value2"
                        },
                        "login": "testuser",
                        "identity": "test-identity"
                    }"""
        mockEngine =
            MockEngine { request: HttpRequestData ->
                val list = request.url.encodedPath.endsWith("/users")
                respond(
                    content = ByteReadChannel(if (list) "[$user]" else user),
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

        client = RadarClient(config, ktorClientFactory, tokenProvider)
    }

    @Test
    fun `test getUsers returns list of users`() =
        runBlocking {
            val users = client.getUsers("project-1")

            assertNotNull(users)
            assertEquals(1, users.size)

            val user = users[0]
            assertEquals(1L, user.id)
            assertEquals("https://example.com/user/1", user.externalLink)
            assertEquals("ext-123", user.externalId)
            assertEquals("ACTIVE", user.status)
            assertEquals("test-group", user.group)
            assertEquals("1990-01-01", user.dateOfBirth)
            assertEquals("2024-01-01", user.enrollmentDate)
            assertEquals("Test User", user.personName)
            assertEquals("testuser", user.login)
            assertEquals("test-identity", user.identity)

            // Test roles
            assertEquals(1, user.roles.size)
            val role = user.roles[0]
            assertEquals(1L, role.id)
            assertEquals(1L, role.projectId)
            assertEquals("Test Project", role.projectName)
            assertEquals("RESEARCHER", role.authorityName)

            // Test sources
            assertEquals(1, user.sources.size)
            val source = user.sources[0]
            assertEquals(1L, source.id)
            assertEquals(1L, source.sourceTypeId)
            assertEquals("Test Producer", source.sourceTypeProducer)
            assertEquals("Test Model", source.sourceTypeModel)
            assertEquals("1.0", source.sourceTypeCatalogVersion)
            assertEquals("Test Source", source.expectedSourceName)
            assertEquals("src-123", source.sourceId)
            assertEquals("Test Source Name", source.sourceName)
            assertEquals(mapOf("key1" to "value1"), source.attributes)
            assertTrue(source.assigned)

            // Test attributes
            assertEquals(mapOf("key1" to "value1", "key2" to "value2"), user.attributes)
        }

    @Test
    fun `test getParticipant returns one subject`() =
        runBlocking {
            val user = client.getParticipant("project-1", "testuser")

            assertNotNull(user)
            assertEquals(1L, user?.id)
            assertEquals("https://example.com/user/1", user?.externalLink)
            assertEquals("ext-123", user?.externalId)
            assertEquals("ACTIVE", user?.status)
            assertEquals("test-group", user?.group)
            assertEquals("1990-01-01", user?.dateOfBirth)
            assertEquals("2024-01-01", user?.enrollmentDate)
            assertEquals("Test User", user?.personName)
            assertEquals("testuser", user?.login)
            assertEquals("test-identity", user?.identity)

            // Test roles
            assertEquals(1, user?.roles?.size)
            val role = user?.roles?.get(0)
            assertEquals(1L, role?.id)
            assertEquals(1L, role?.projectId)
            assertEquals("Test Project", role?.projectName)
            assertEquals("RESEARCHER", role?.authorityName)

            // Test sources
            assertEquals(1, user?.sources?.size)
            val source = user?.sources?.get(0)
            assertEquals(1L, source?.id)
            assertEquals(1L, source?.sourceTypeId)
            assertEquals("Test Producer", source?.sourceTypeProducer)
            assertEquals("Test Model", source?.sourceTypeModel)
            assertEquals("1.0", source?.sourceTypeCatalogVersion)
            assertEquals("Test Source", source?.expectedSourceName)
            assertEquals("src-123", source?.sourceId)
            assertEquals("Test Source Name", source?.sourceName)
            assertEquals(mapOf("key1" to "value1"), source?.attributes)
            assertTrue(source?.assigned ?: false)

            // Test attributes
            assertEquals(mapOf("key1" to "value1", "key2" to "value2"), user?.attributes)
        }

    @Test
    fun `test getParticipant returns null for an unknown subject`() =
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

            val client = RadarClient(config, ktorClientFactory, testTokenProvider)
            val user = client.getParticipant("project-1", "non-existent")

            assertNull(user)
        }

    /**
     * Fix round 1, item 9: ids are encoded strictly, `%` included. Ktor's `encodeURLPathPart` keeps `%XX` as if
     * already encoded, so a login or project `50%25` reached MP as `50%`, a different name (MP 404, then a 500).
     */
    @Test
    fun `ids reach MP as exactly one segment, percent signs included`() {
        val paths = mutableListOf<String>()
        mockClient =
            HttpClient(
                MockEngine { request ->
                    paths += request.url.encodedPath
                    respond("", HttpStatusCode.NotFound)
                },
            ) {
                install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
            }
        every { ktorClientFactory.createClient(any(), any(), any()) } returns mockClient
        val client = RadarClient(config, ktorClientFactory, tokenProvider)
        runBlocking {
            client.getParticipant("p", "50%25")
            client.getParticipant("p", "a/b?c#d")
            runCatching { client.getParticipants("my study's 50%") }
        }
        assertEquals("/api/api/subjects/50%2525", paths[0])
        assertEquals("/api/api/subjects/a%2Fb%3Fc%23d", paths[1])
        assertTrue(paths[2].contains("my%20study%27s%2050%25"), paths[2])
    }

    /**
     * Upstream MP's `GET /api/users` answers with `UserDTO`s (ManagementPortal
     * `src/main/java/org/radarbase/management/service/dto/UserDTO.kt` and `RoleDTO.kt`, as Jackson writes them:
     * `isActivated` as `activated`, dates as ISO strings, RoleDTO without nulls). They have no subject fields.
     */
    @Test
    fun `upstream MP UserDTO decodes`() {
        val users = KtorClientFactory.json.decodeFromString<List<RadarUser>>(javaClass.getResource("/mp/user-dto.json")!!.readText())
        val user = users.single()
        assertEquals("jdoe", user.login)
        assertEquals("8c0a5f6e-0000-4000-8000-000000000007", user.identity)
        assertEquals(listOf("p1", null, null), user.roles.map { it.projectName })
        assertEquals("org1", user.roles[1].organizationName)
        assertEquals("ROLE_SYS_ADMIN", user.roles[2].authorityName)
    }

    private fun recordingClient(paths: MutableList<String>) =
        HttpClient(
            MockEngine { request ->
                paths += "${request.method.value} ${request.url.encodedPath}"
                respond(ByteReadChannel("{}"), HttpStatusCode.Created, headersOf(HttpHeaders.ContentType, "application/json"))
            },
        ) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }

    @Test
    fun `create user goes to upstream POST api users by default`() =
        runBlocking {
            val paths = mutableListOf<String>()
            every { ktorClientFactory.createClient(any(), any(), any()) } returns recordingClient(paths)
            val upstream = UserServiceConfig(managementPortal = UserServiceConfig.ManagementPortalConfig(baseUrl = "http://mp"))
            assertEquals(201, RadarClient(upstream, ktorClientFactory, mockk(relaxed = true)).createUserRaw("p1", "{}").status)
            val fork =
                UserServiceConfig(
                    managementPortal =
                        UserServiceConfig.ManagementPortalConfig(
                            baseUrl = "http://mp",
                            endpoints =
                                UserServiceConfig.ManagementPortalConfig.ManagementPortalEndpoints(
                                    createUser = "/api/projects/{projectId}/users",
                                ),
                        ),
                )
            RadarClient(fork, ktorClientFactory, mockk(relaxed = true)).createUserRaw("p1", "{}")
            assertEquals(listOf("POST /api/users", "POST /api/projects/p1/users"), paths)
        }

    @Test
    fun `MP errors are 503, never an empty list`() =
        runBlocking<Unit> {
            every { ktorClientFactory.createClient(any(), any(), any()) } returns
                HttpClient(MockEngine { respond(ByteReadChannel("{}"), HttpStatusCode.BadGateway) }) {
                    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                }
            val failing = RadarClient(config, ktorClientFactory, mockk(relaxed = true))
            assertThrows<ServiceUnavailableException> { failing.getUsers("p1") }
            assertThrows<ServiceUnavailableException> { failing.getParticipants("p1") }
            assertThrows<ServiceUnavailableException> { failing.getParticipant("p1", "s") }
            assertThrows<ServiceUnavailableException> { failing.getProjects() }
        }

    @Test
    fun `an MP user without roles is a 503, not a user with no roles`() =
        runBlocking<Unit> {
            // N-3: the role-scope checks (R34, R49) must never read missing role data as "no roles".
            val fixture = KtorClientFactory.json.parseToJsonElement(javaClass.getResource("/mp/user-dto.json")!!.readText()).jsonArray
            val noRoles = JsonArray(fixture.map { JsonObject(it.jsonObject - "roles") }).toString()
            every { ktorClientFactory.createClient(any(), any(), any()) } returns
                HttpClient(
                    MockEngine {
                        respond(ByteReadChannel(noRoles), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "application/json"))
                    },
                ) {
                    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                }
            val client = RadarClient(config, ktorClientFactory, mockk(relaxed = true))
            assertThrows<ServiceUnavailableException> { client.getUsers("p1") }
            assertThrows<ServiceUnavailableException> { client.getParticipants("p1") }
        }

    @Test
    fun `MP error bodies are not kept`() =
        runBlocking {
            every { ktorClientFactory.createClient(any(), any(), any()) } returns
                HttpClient(MockEngine { respond(ByteReadChannel("internal detail"), HttpStatusCode.Conflict) }) {
                    install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) }
                }
            val response = RadarClient(config, ktorClientFactory, mockk(relaxed = true)).createUserRaw("p1", "{}")
            assertEquals(409, response.status)
            assertNull(response.body)
        }

    private fun clientFor(engine: MockEngine) =
        RadarClient(
            config,
            mockk<KtorClientFactory>().apply {
                every { createClient(any(), any(), any()) } returns
                    HttpClient(engine) { install(ContentNegotiation) { json(Json { ignoreUnknownKeys = true }) } }
            },
            mockk(relaxed = true),
        )

    @Test
    fun `createAccount posts login and email with no roles to api users`() =
        runBlocking {
            var seen: HttpRequestData? = null
            val account =
                clientFor(
                    MockEngine { request ->
                        seen = request
                        respond(
                            ByteReadChannel("""{"id":9,"login":"saas-abc","email":"n@example.org","identity":"k-1","activated":false}"""),
                            HttpStatusCode.Created,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    },
                ).createAccount("saas-abc", "n@example.org")
            assertEquals("k-1", account.identity)
            assertEquals(HttpMethod.Post, seen!!.method)
            assertTrue(seen!!.url.encodedPath.endsWith("/api/users"), seen!!.url.encodedPath)
            val body = Json.parseToJsonElement((seen!!.body as TextContent).text).jsonObject
            assertEquals(setOf("login", "email", "roles"), body.keys)
            assertTrue(body.getValue("roles").jsonArray.isEmpty())
        }

    @Test
    fun `createAccount maps MP user or email exists to 409`() =
        runBlocking<Unit> {
            for (error in listOf("error.userexists", "error.emailexists")) {
                val client =
                    clientFor(
                        MockEngine {
                            respond(ByteReadChannel("{}"), HttpStatusCode.BadRequest, headersOf("X-managementPortalApp-error", error))
                        },
                    )
                assertEquals(
                    409,
                    assertThrows<WebApplicationException> { client.createAccount("saas-abc", "n@example.org") }.response.status,
                )
            }
            val other = clientFor(MockEngine { respond(ByteReadChannel("{}"), HttpStatusCode.BadRequest) })
            assertThrows<ServiceUnavailableException> { other.createAccount("saas-abc", "n@example.org") }
        }

    @Test
    fun `findAccountsByEmail asks MP for that email`() =
        runBlocking {
            var seen: HttpRequestData? = null
            val accounts =
                clientFor(
                    MockEngine { request ->
                        seen = request
                        respond(
                            ByteReadChannel(
                                """[{"login":"a","email":"a_b@x.org","identity":"k-1","roles":[]},{"login":"b","email":"axb@x.org"}]""",
                            ),
                            HttpStatusCode.OK,
                            headersOf(HttpHeaders.ContentType, "application/json"),
                        )
                    },
                ).findAccountsByEmail("a_b@x.org")
            assertEquals(listOf("k-1", null), accounts.map { it.identity })
            assertEquals(HttpMethod.Get, seen!!.method)
            assertTrue(seen!!.url.encodedPath.endsWith("/api/users"), seen!!.url.encodedPath)
            assertEquals("a_b@x.org", seen!!.url.parameters["email"])
        }

    @Test
    fun `test getUsers handles empty response`() =
        runBlocking {
            mockEngine =
                MockEngine { _: HttpRequestData ->
                    respond(
                        content = ByteReadChannel("[]"),
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "application/json"),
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

            val client = RadarClient(config, ktorClientFactory, testTokenProvider)
            val users = client.getUsers("project-1")

            assertNotNull(users)
            assertTrue(users.isEmpty())
        }
}
