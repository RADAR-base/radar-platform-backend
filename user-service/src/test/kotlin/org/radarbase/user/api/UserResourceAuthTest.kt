package org.radarbase.user.api

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import jakarta.ws.rs.client.Entity
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.glassfish.jersey.client.ClientConfig
import org.glassfish.jersey.server.ResourceConfig
import org.glassfish.jersey.test.JerseyTest
import org.glassfish.jersey.test.TestProperties
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.radarbase.gatewayauth.GatewayIdentity
import org.radarbase.gatewayauth.Namespaces
import org.radarbase.gatewayauth.Permits
import org.radarbase.jersey.config.ConfigLoader
import org.radarbase.user.client.KratosClient
import org.radarbase.user.client.RadarClient
import org.radarbase.user.inject.UserJwtEnhancerFactory
import org.radarbase.user.inject.UserResourceEnhancer
import org.radarbase.user.model.KratosMetadataPublic
import org.radarbase.user.model.KratosProject
import org.radarbase.user.model.KratosTraits
import org.radarbase.user.model.KratosUser
import org.radarbase.user.model.RadarProject
import org.radarbase.user.model.RadarUser
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.MountableFile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * user-service behind the gateway (spec §8.1): Oathkeeper id_token, real Keto `v26.2.0` with the RADAR OPL
 * (copied from ManagementPortal `radar-auth/src/main/resources/keto/radar.opl.ts`), Kratos and MP mocked.
 *
 * Keto: alice admins p1, bob admins p2; researcher r1 is in p1 (identity k-r1), r2 in p2 (k-r2);
 * participant sub-1 (identity k-s1) is in p1. MP project ids: p1 = 1, p2 = 2.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserResourceAuthTest {
    private val keto =
        GenericContainer("oryd/keto:v26.2.0")
            .withCopyToContainer(Transferable.of(KETO_CONFIG), "/home/ory/keto.yml")
            .withCopyToContainer(MountableFile.forClasspathResource("keto/radar.opl.ts"), "/home/ory/radar.opl.ts")
            .withCommand("serve", "-c", "/home/ory/keto.yml")
            .withExposedPorts(4466, 4467)
            .waitingFor(Wait.forHttp("/health/ready").forPort(4466))

    private val jwks = TestJwks()
    private lateinit var kratos: KratosClient
    private lateinit var radar: RadarClient
    private lateinit var app: JerseyTest

    private val ketoReadUrl get() = "http://${keto.host}:${keto.getMappedPort(4466)}"

    @BeforeAll
    fun startKeto() {
        keto.start()
        tuple("Project", "p1", "admins", "alice")
        tuple("Project", "p2", "admins", "bob")
        tuple("User", "r1", "projects", subjectSet = "Project" to "p1")
        tuple("User", "r2", "projects", subjectSet = "Project" to "p2")
        tuple("Subject", "sub-1", "project", subjectSet = "Project" to "p1")
        tuple("Subject", "sub-1", "self", "sub-1")
    }

    @AfterAll
    fun stopKeto() {
        keto.stop()
        jwks.close()
    }

    @BeforeEach
    fun setUp() {
        kratos = mockk(relaxed = true)
        radar = mockk(relaxed = true)
        coEvery { radar.getProjects() } returns listOf(RadarProject(1, "p1"), RadarProject(2, "p2"))
        coEvery { radar.getUsers("p1") } returns listOf(radarUser("r1", "k-r1"))
        coEvery { radar.getUsers("p2") } returns listOf(radarUser("r2", "k-r2"))
        coEvery { radar.getUser(any(), any()) } answers { radarUser(secondArg(), "k-${secondArg<String>()}") }
        coEvery { radar.updateUser(any(), any(), any()) } answers { thirdArg() }
        coEvery { radar.getParticipant(any(), any()) } answers { radarUser(secondArg(), "k-${secondArg<String>()}") }
        coEvery { radar.updateParticipant(any(), any(), any()) } answers { thirdArg() }
        coEvery { kratos.getIdentity("k-r1") } returns researcher("k-r1", "r1")
        coEvery { kratos.getIdentity("k-r2") } returns researcher("k-r2", "r2")
        coEvery { kratos.getIdentity("k-s1") } returns participant("k-s1", "p1", "sub-1")
        coEvery { kratos.getIdentityByEmail("r1@example.org") } returns researcher("k-r1", "r1")
        coEvery { kratos.updateIdentity(any(), any()) } answers { secondArg() }
        coEvery { kratos.triggerRecoveryEmail(any(), any()) } returns true
        app = app(ketoReadUrl).apply { setUp() }
    }

    @AfterEach
    fun tearDown() = app.tearDown()

    @Test
    fun bearer_without_valid_id_token_is_401() {
        assertEquals(401, put("project/p1/user/k-r1", """{"email":"new@example.org"}""", "Bearer anything").status)
        assertEquals(401, put("project/p1/user/k-r1", """{"email":"new@example.org"}""", null).status)
        assertEquals(401, get("project/p1/users", "Bearer anything").status)
        coVerify(exactly = 0) { kratos.updateIdentity(any(), any()) }
    }

    @Test
    fun health_is_public() {
        assertNotEquals(401, get("health", null).status)
    }

    @Test
    fun metadata_public_update_is_400() {
        val body = """{"metadataPublic":{"roles":["ROLE_SYS_ADMIN"],"scope":[],"mpLogin":"r1","authorities":["ROLE_SYS_ADMIN"]}}"""
        assertEquals(400, put("project/p1/user/k-r1", body, jwks.user("alice")).status)
        assertEquals(400, put("project/p1/participants/k-s1", body, jwks.user("alice")).status)
        assertNoWrites()
    }

    @Test
    fun traits_projects_change_is_400() {
        val moved = """{"traits":{"email":"s1@example.org","projects":[{"id":"p2","name":null,"userId":"sub-1"}]}}"""
        assertEquals(400, put("project/p1/participants/k-s1", moved, jwks.user("alice")).status)
        // Omitting projects would wipe them: also a change.
        assertEquals(400, put("project/p1/participants/k-s1", """{"traits":{"email":"x@example.org"}}""", jwks.user("alice")).status)
        assertNoWrites()
    }

    @Test
    fun researcher_of_p1_cannot_update_user_in_p2() {
        assertEquals(403, put("project/p2/user/k-r2", """{"state":"inactive"}""", jwks.user("alice")).status)
        assertEquals(403, get("project/p2/users", jwks.user("alice")).status)
        assertEquals(403, get("project/p2/participants", jwks.user("alice")).status)
        assertNoWrites()
    }

    @Test
    fun researcher_of_p1_updates_user_in_p1() {
        val response = put("project/p1/user/k-r1", """{"state":"inactive","email":"r1-new@example.org"}""", jwks.user("alice"))
        assertEquals(200, response.status, response.readEntity(String::class.java))
        coVerify {
            kratos.updateIdentity(
                "k-r1",
                match { it.state == "inactive" && it.traits.email == "r1-new@example.org" && it.metadataPublic?.mpLogin == "r1" },
            )
        }
    }

    @Test
    fun user_of_another_project_via_own_project_path_is_404() {
        // alice may update users of p1, but k-r2 is not a p1 user: the path project must own the target.
        assertEquals(404, put("project/p1/user/k-r2", """{"state":"inactive"}""", jwks.user("alice")).status)
        assertEquals(404, get("project/p1/user/k-r2", jwks.user("alice")).status)
        assertNoWrites()
    }

    @Test
    fun numeric_project_id_is_resolved_to_the_project_name() {
        assertEquals(403, put("project/2/user/k-r2", """{"state":"inactive"}""", jwks.user("alice")).status)
        assertEquals(200, get("project/1/users", jwks.user("alice")).status)
        coVerify { radar.getUsers("p1") }
        assertEquals(404, get("project/99/users", jwks.user("alice")).status)
        assertNoWrites()
    }

    @Test
    fun participant_routes_check_the_subject() {
        assertEquals(200, get("project/p1/participants/k-s1", jwks.user("alice")).status)
        assertEquals(403, get("project/p1/participants/k-s1", jwks.user("bob")).status)
        // The participant itself (Subject#self).
        assertEquals(200, get("project/p1/participants/k-s1", jwks.user("sub-1")).status)
        assertEquals(403, get("project/p1/participants", jwks.user("sub-1")).status)
        assertEquals(403, put("project/p1/participants/k-s1", """{"studyGroup":"g"}""", jwks.user("bob")).status)
        assertNoWrites()
        assertEquals(200, put("project/p1/participants/k-s1", """{"studyGroup":"g"}""", jwks.user("alice")).status)
    }

    @Test
    fun service_is_allowed_only_on_delegate_api_routes() {
        val svc = jwks.service("delegate-api")
        assertEquals(200, get("project/p2/users", svc).status)
        assertEquals(200, put("project/p2/user/k-r2", """{"state":"inactive"}""", svc).status)
        assertEquals(200, get("project/p1/participants/k-s1", svc).status)
        assertEquals(403, get("project/p1/user/k-r1", svc).status)
        assertEquals(403, get("project/p1/user/email/r1@example.org", svc).status)
        assertEquals(403, post("recovery", """{"email":"r1@example.org"}""", svc).status)
        // Services obey the body rules too.
        assertEquals(400, put("project/p2/user/k-r2", """{"metadataPublic":{"mpLogin":"x"}}""", svc).status)
    }

    @Test
    fun recovery_needs_update_on_the_target_user() {
        assertEquals(202, post("recovery", """{"email":"r1@example.org"}""", jwks.user("alice")).status)
        assertEquals(403, post("recovery", """{"email":"r1@example.org"}""", jwks.user("bob")).status)
        // Unknown address: same answer as a deny, so callers cannot probe for accounts.
        assertEquals(403, post("recovery", """{"email":"nobody@example.org"}""", jwks.user("alice")).status)
        coVerify(exactly = 1) { kratos.triggerRecoveryEmail(any(), any()) }
    }

    @Test
    fun keto_down_is_503() {
        val down = app("http://127.0.0.1:1").apply { setUp() }
        try {
            val response =
                down.target("user-service/project/p1/user/k-r1").request()
                    .header(HttpHeaders.AUTHORIZATION, jwks.user("alice"))
                    .put(Entity.json("""{"state":"inactive"}"""))
            assertEquals(503, response.status)
        } finally {
            down.tearDown()
        }
        assertNoWrites()
    }

    @Test
    fun keto_checker_is_closed_on_shutdown() {
        val enhancers = UserJwtEnhancerFactory(jwks.config(ketoReadUrl)).createEnhancers()
        val checker = enhancers.filterIsInstance<UserResourceEnhancer>().single().keto
        val alice = GatewayIdentity("alice", isService = false)
        val shut =
            object : JerseyTest() {
                override fun configure(): ResourceConfig {
                    forceSet(TestProperties.CONTAINER_PORT, "0")
                    return ConfigLoader.createResourceConfig(enhancers)
                }
            }
        shut.setUp()
        runBlocking { checker.require(Namespaces.PROJECT, "p1", Permits.USER_READ, alice) }
        shut.tearDown()
        // A closed Ktor client cancels the call.
        assertThrows<kotlinx.coroutines.CancellationException> {
            runBlocking { checker.require(Namespaces.PROJECT, "p1", Permits.USER_READ, alice) }
        }
    }

    private fun assertNoWrites() {
        coVerify(exactly = 0) { kratos.updateIdentity(any(), any()) }
        coVerify(exactly = 0) { radar.updateUser(any(), any(), any()) }
        coVerify(exactly = 0) { radar.updateParticipant(any(), any(), any()) }
    }

    private fun app(ketoUrl: String) =
        object : JerseyTest() {
            override fun configure(): ResourceConfig {
                forceSet(TestProperties.CONTAINER_PORT, "0")
                return userServiceApp(jwks.config(ketoUrl)) {
                    bind(kratos).to(KratosClient::class.java).ranked(10)
                    bind(radar).to(RadarClient::class.java).ranked(10)
                }
            }

            override fun configureClient(config: ClientConfig) {
                config.withTimeouts()
            }
        }

    private fun request(
        path: String,
        authorization: String?,
    ) = app.target(path.let { if (it == "health") it else "user-service/$it" }).request()
        .apply { authorization?.let { header(HttpHeaders.AUTHORIZATION, it) } }

    private fun get(
        path: String,
        authorization: String?,
    ): Response = request(path, authorization).get()

    private fun put(
        path: String,
        body: String,
        authorization: String?,
    ): Response = request(path, authorization).put(Entity.json(body))

    private fun post(
        path: String,
        body: String,
        authorization: String?,
    ): Response = request(path, authorization).post(Entity.json(body))

    private fun tuple(
        namespace: String,
        obj: String,
        relation: String,
        subjectId: String? = null,
        subjectSet: Pair<String, String>? = null,
    ) {
        val subject =
            subjectId?.let { """"subject_id":"$it"""" }
                ?: """"subject_set":{"namespace":"${subjectSet!!.first}","object":"${subjectSet.second}","relation":""}"""
        val body = """{"namespace":"$namespace","object":"$obj","relation":"$relation",$subject}"""
        val request =
            HttpRequest.newBuilder(URI("http://${keto.host}:${keto.getMappedPort(4467)}/admin/relation-tuples"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build()
        val response =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()
                .send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() in 200..299) { "tuple write failed: ${response.statusCode()} ${response.body()}" }
    }

    companion object {
        val KETO_CONFIG =
            """
            dsn: memory
            namespaces:
              location: file:///home/ory/radar.opl.ts
            limit:
              max_read_depth: 10
            serve:
              read: { host: 0.0.0.0, port: 4466 }
              write: { host: 0.0.0.0, port: 4467 }
            """.trimIndent()

        fun radarUser(
            login: String,
            identity: String,
        ) = RadarUser(
            id = 1,
            externalLink = null,
            externalId = null,
            status = "ACTIVATED",
            group = null,
            dateOfBirth = null,
            enrollmentDate = "2026-01-01",
            personName = null,
            roles = emptyList(),
            sources = emptyList(),
            attributes = emptyMap(),
            login = login,
            identity = identity,
        )

        fun researcher(
            id: String,
            login: String,
        ) = identity(id, "researcher", KratosTraits("$login@example.org"), KratosMetadataPublic(mpLogin = login))

        fun participant(
            id: String,
            project: String,
            login: String,
        ) = identity(id, "subject", KratosTraits("$login@example.org", listOf(KratosProject(project, null, login))), null)

        private fun identity(
            id: String,
            schema: String,
            traits: KratosTraits,
            metadataPublic: KratosMetadataPublic?,
        ) = KratosUser(
            id = id,
            schemaId = schema,
            schemaUrl = "",
            state = "active",
            traits = traits,
            verifiableAddresses = emptyList(),
            recoveryAddresses = emptyList(),
            metadataPublic = metadataPublic,
            metadataAdmin = null,
            createdAt = "",
            updatedAt = "",
            organizationId = null,
        )
    }
}
