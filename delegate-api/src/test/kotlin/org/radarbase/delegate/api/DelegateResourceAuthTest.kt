package org.radarbase.delegate.api

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import io.mockk.slot
import jakarta.ws.rs.client.Entity
import jakarta.ws.rs.core.Response
import kotlinx.serialization.json.Json
import org.glassfish.jersey.client.ClientConfig
import org.glassfish.jersey.server.ResourceConfig
import org.glassfish.jersey.test.JerseyTest
import org.glassfish.jersey.test.TestProperties
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.radarbase.delegate.service.ConfigService
import org.radarbase.delegate.service.DataSourcesService
import org.radarbase.delegate.service.ParticipantService
import org.radarbase.delegate.service.ProjectService
import org.radarbase.delegate.service.UserService
import org.radarbase.gatewayauth.TestJwks
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.containers.wait.strategy.WaitAllStrategy
import org.testcontainers.images.builder.Transferable
import org.testcontainers.utility.MountableFile
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * delegate-api behind the gateway (spec §8.2): Oathkeeper id_token, real Keto `v26.2.0` with the RADAR OPL
 * (gateway-auth test fixtures), MP stubbed, the platform-backend services it forwards to mocked.
 *
 * Keto: alice admins p1, bob admins p2, root is SYS_ADMIN. MP project ids: p1 = 1, p2 = 2.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DelegateResourceAuthTest {
    private val keto =
        GenericContainer("oryd/keto:v26.2.0")
            .withCopyToContainer(Transferable.of(KETO_CONFIG), "/home/ory/keto.yml")
            .withCopyToContainer(MountableFile.forClasspathResource("keto/radar.opl.ts"), "/home/ory/radar.opl.ts")
            .withCommand("serve", "-c", "/home/ory/keto.yml")
            .withExposedPorts(4466, 4467)
            .waitingFor(
                WaitAllStrategy()
                    .withStrategy(Wait.forHttp("/health/ready").forPort(4466))
                    .withStrategy(Wait.forHttp("/health/ready").forPort(4467)),
            )
    private val jwks = TestJwks()
    private val mp = MpStub(listOf(MpStub.project(1, "p1", "ONGOING"), MpStub.project(2, "p2", "ONGOING")).joinToString(",", "[", "]"))
    private lateinit var users: UserService
    private lateinit var participants: ParticipantService
    private lateinit var projects: ProjectService
    private lateinit var configs: ConfigService
    private lateinit var sources: DataSourcesService
    private lateinit var app: JerseyTest

    @BeforeAll
    fun startKeto() {
        keto.start()
        tuple("Project", "p1", "admins", "alice")
        tuple("Project", "p2", "admins", "bob")
        // MP links every project to the platform; SYS_ADMINs reach projects through it
        for (project in listOf("p1", "p2")) tuple("Project", project, "platform", subjectSet = "Platform" to "radar")
        tuple("Platform", "radar", "sys_admins", "root")
        // Participants: s1 is in p1, s2 in p2, s-old left p1 (read access stays, R72).
        tuple("Subject", "s1", "project", subjectSet = "Project" to "p1")
        tuple("Subject", "s2", "project", subjectSet = "Project" to "p2")
        tuple("Subject", "s-old", "former_projects", subjectSet = "Project" to "p1")
    }

    @AfterAll
    fun stop() {
        keto.stop()
        jwks.close()
        mp.close()
    }

    @BeforeEach
    fun setUp() {
        users = mockk(relaxed = true)
        participants = mockk(relaxed = true)
        projects = mockk(relaxed = true)
        configs = mockk(relaxed = true)
        sources = mockk(relaxed = true)
        coEvery { sources.getParticipantSources(any(), any()) } returns "[]"
        coEvery { projects.getProjectParticipant(any(), any()) } returns null
        coEvery { participants.getParticipants(any(), any()) } returns emptyList()
        coEvery { users.getUsers(any(), any()) } returns emptyList()
        coEvery { users.createUser(any(), any(), any()) } returns (201 to "{}")
        coEvery { projects.getProjectParticipants(any()) } returns emptyList()
        coEvery { projects.listGroups(any()) } returns emptyList()
        coEvery { configs.getStudyConfig(any()) } returns "{}"
        app =
            object : JerseyTest() {
                override fun configure(): ResourceConfig {
                    forceSet(TestProperties.CONTAINER_PORT, "0")
                    return delegateApp(delegateConfig(jwks, "http://${keto.host}:${keto.getMappedPort(4466)}", mp)) {
                        bind(users).to(UserService::class.java).ranked(10)
                        bind(participants).to(ParticipantService::class.java).ranked(10)
                        bind(projects).to(ProjectService::class.java).ranked(10)
                        bind(configs).to(ConfigService::class.java).ranked(10)
                        bind(sources).to(DataSourcesService::class.java).ranked(10)
                    }
                }

                override fun configureClient(config: ClientConfig) {
                    config.withTimeouts()
                }
            }.apply { setUp() }
    }

    @AfterEach
    fun tearDown() = app.tearDown()

    @Test
    fun researcher_of_p1_gets_403_on_p2_via_query_param() {
        val alice = jwks.user("alice")
        assertEquals(200, get("participants?projectId=p1", alice).status)
        assertEquals(403, get("participants?projectId=p2", alice).status)
        assertEquals(403, get("participants/x?projectId=p2", alice).status)
        assertEquals(403, get("users?projectId=p2", alice).status)
        assertEquals(403, get("users/x?projectId=p2", alice).status)
        assertEquals(403, post("users?projectId=p2", """{"email":"a@example.org"}""", alice).status)
        assertEquals(403, put("users/x?projectId=p2", """{"personName":"x"}""", alice).status)
        assertEquals(403, post("participants?projectId=p2", """{"email":"a@example.org","projectUserId":"s"}""", alice).status)
        assertEquals(403, put("participants/x?projectId=p2", """{"personName":"x"}""", alice).status)
        coVerify(exactly = 0) { participants.getParticipants("p2", any()) }
        coVerify(exactly = 0) { users.getUsers("p2", any()) }
        coVerify(exactly = 0) { users.createUser(any(), any(), any()) }
        coVerify(exactly = 0) { users.updateUser(any(), any(), any(), any()) }
        coVerify(exactly = 0) { participants.createParticipant(any(), any(), any()) }
        coVerify(exactly = 0) { participants.updateParticipant(any(), any(), any(), any()) }
    }

    @Test
    fun researcher_of_p1_gets_403_on_p2_via_numeric_id() {
        val alice = jwks.user("alice")
        assertEquals(200, get("projects/1/participants", alice).status)
        assertEquals(403, get("projects/2", alice).status)
        assertEquals(403, get("projects/2/participants", alice).status)
        assertEquals(403, get("projects/2/participants/x", alice).status)
        assertEquals(403, get("participants?projectId=2", alice).status)
        assertEquals(200, get("participants?projectId=1", alice).status)
        coVerify(exactly = 0) { projects.getProjectParticipants("2") }
        coVerify(exactly = 0) { participants.getParticipants("p2", any()) }
        // Downstream gets the project name the check was made on.
        coVerify { participants.getParticipants("p1", any()) }
    }

    @Test
    fun unknown_numeric_project_is_the_same_403_as_inaccessible() {
        // R58/R70: MP project ids cannot be enumerated; only SYS_ADMINs learn that an id does not exist.
        val alice = jwks.user("alice")
        val foreign = get("projects/2/participants", alice)
        val unknown = get("projects/99/participants", alice)
        assertEquals(403, foreign.status)
        assertEquals(403, unknown.status)
        assertEquals(foreign.readEntity(String::class.java), unknown.readEntity(String::class.java))
        assertEquals(403, get("participants?projectId=99", alice).status)
        assertEquals(404, get("projects/99/participants", jwks.user("root")).status)
        assertEquals(404, get("participants?projectId=99", jwks.user("root")).status)
    }

    @Test
    fun unknown_project_name_is_403_for_everyone() {
        // An unknown project has no platform link in Keto, so a SYS_ADMIN is denied like anyone else.
        val root = jwks.user("root")
        assertEquals(403, get("participants?projectId=nope", root).status)
        assertEquals(403, get("projects/nope/groups", root).status)
        assertEquals(403, get("config/projects/nope", root).status)
        assertEquals(403, get("participants?projectId=nope", jwks.user("alice")).status)
        coVerify(exactly = 0) { participants.getParticipants("nope", any()) }
    }

    @Test
    fun names_mp_cannot_hold_are_400() {
        // MP project names and logins match ^[_'.@A-Za-z0-9- ]*$; anything else cannot exist (and broke URLs).
        val root = jwks.user("root")
        for (query in listOf("50%25", "50%2525", "a%2Fb", "x%01y", "%C3%A9", "a%3Fb", "a%23b")) {
            val response =
                app.target("api/v2/delegate/participants").queryParam("projectId", "{v}").resolveTemplateFromEncoded("v", query)
                    .request().header("Authorization", root).get()
            assertEquals(400, response.status, query)
        }
        assertEquals(400, get("sources/projects/p1/participants/victim%3Fprojection%3Dfull%23", root).status)
        coVerify(exactly = 0) { participants.getParticipants(any(), any()) }
        coVerify(exactly = 0) { sources.getParticipantSources(any(), any()) }
    }

    @Test
    fun participant_routes_need_the_participant_in_the_path_project() {
        val alice = jwks.user("alice")
        assertEquals(200, get("sources/projects/p1/participants/s1", alice).status)
        assertEquals(200, get("sources/projects/p1/participants/s-old", alice).status)
        // s2 is p2's: the p1 path does not reach it, for anyone (R72).
        assertEquals(403, get("sources/projects/p1/participants/s2", alice).status)
        assertEquals(403, get("sources/projects/1/participants/s2", alice).status)
        assertEquals(403, get("projects/1/participants/s2", alice).status)
        assertEquals(403, get("projects/p1/participants/unknown", alice).status)
        assertEquals(403, get("sources/projects/p1/participants/s2", jwks.user("root")).status)
        coVerify(exactly = 0) { sources.getParticipantSources(any(), "s2") }
        coVerify(exactly = 0) { projects.getProjectParticipant(any(), "s2") }
    }

    @Test
    fun project_name_routes_check_the_project() {
        val alice = jwks.user("alice")
        assertEquals(200, get("projects/p1/groups", alice).status)
        assertEquals(403, get("projects/p2/groups", alice).status)
        assertEquals(403, post("projects/p2/groups", """{"name":"g"}""", alice).status)
        assertEquals(403, app.target("api/v2/delegate/projects/p2/groups/g").request().header("Authorization", alice).delete().status)
        assertEquals(200, get("config/projects/p1", alice).status)
        assertEquals(403, get("config/projects/p2", alice).status)
        assertEquals(403, put("config/projects/p2", "{}", alice).status)
        assertEquals(403, get("sources/projects/p2/participants/x", alice).status)
        coVerify(exactly = 0) { projects.createGroup(any(), any()) }
        coVerify(exactly = 0) { projects.deleteGroup(any(), any(), any()) }
        coVerify(exactly = 0) { configs.updateStudyConfig(any(), any()) }
    }

    @Test
    fun sys_admin_passes_on_any_project() {
        assertEquals(200, get("participants?projectId=p2", jwks.user("root")).status)
        assertEquals(200, get("projects/p2/groups", jwks.user("root")).status)
    }

    @Test
    fun health_is_public() {
        assertEquals(200, get("health", null).status)
    }

    @Test
    fun without_valid_id_token_is_401() {
        assertEquals(401, get("participants?projectId=p1", null).status)
        assertEquals(401, get("participants?projectId=p1", "Bearer junk").status)
        assertEquals(401, get("projects", null).status)
        assertEquals(401, get("sources", null).status)
        // An id_token for another service is not one for delegate-api.
        val userServiceToken = "Bearer " + jwks.token(audience = "user-service") { withSubject("k").withClaim("user_name", "alice") }
        assertEquals(401, get("participants?projectId=p1", userServiceToken).status)
    }

    @Test
    fun projects_list_shows_only_readable_projects() {
        coEvery { projects.getProjects() } returns listOf(listedProject("1"), listedProject("2"))
        val response = get("projects", jwks.user("alice"))
        val body = response.readEntity(String::class.java)
        assertEquals(200, response.status, body)
        assertEquals(listOf("1"), Regex("\"projectId\":\"(\\d+)\"").findAll(body).map { it.groupValues[1] }.toList())
    }

    @Test
    fun forwards_the_callers_own_token_and_only_allowed_user_fields() {
        val body = slot<String>()
        val token = mutableListOf<String?>()
        coEvery { users.createUser("p1", capture(body), captureNullable(token)) } returns (201 to "{}")
        val response =
            app.target("api/v2/delegate/users").queryParam("projectId", "p1").request()
                .header("Authorization", jwks.user("alice"))
                .header(FORWARDED_TOKEN, "Bearer hydra-access-token")
                .post(
                    Entity.json(
                        """{"email":"n@example.org","firstName":"N","login":"evil","authorities":["ROLE_SYS_ADMIN"],"activated":true,
                        |"roles":["ROLE_PROJECT_ADMIN",{"authorityName":"ROLE_PROJECT_ANALYST","projectName":"p1","id":7}]}
                        """.trimMargin(),
                    ),
                )
        assertEquals(201, response.status)
        assertEquals(listOf("hydra-access-token"), token)
        assertEquals(
            Json.parseToJsonElement(
                """{"email":"n@example.org","firstName":"N","roles":[{"authorityName":"ROLE_PROJECT_ADMIN","projectName":"p1"},""" +
                    """{"authorityName":"ROLE_PROJECT_ANALYST","projectName":"p1"}]}""",
            ),
            Json.parseToJsonElement(body.captured),
        )
        // RFC 7235: the scheme is case-insensitive, and Oathkeeper forwards it as the client sent it.
        app.target("api/v2/delegate/users").queryParam("projectId", "p1").request()
            .header("Authorization", jwks.user("alice"))
            .header(FORWARDED_TOKEN, "bearer hydra-access-token")
            .post(Entity.json("""{"email":"n@example.org"}"""))
        assertEquals(listOf("hydra-access-token", "hydra-access-token"), token)
    }

    @Test
    fun update_bodies_never_carry_metadata_public() {
        val body = slot<String>()
        coEvery { participants.updateParticipant("p1", "x", capture(body), any()) } returns (200 to "{}")
        put(
            "participants/x?projectId=p1",
            """{"personName":"P","metadataPublic":{"roles":["ROLE_SYS_ADMIN"]},"login":"y"}""",
            jwks.user("alice"),
        )
        assertEquals(Json.parseToJsonElement("""{"personName":"P"}"""), Json.parseToJsonElement(body.captured))
    }

    @Test
    fun malformed_body_is_400() {
        assertEquals(400, post("users?projectId=p1", "not json", jwks.user("alice")).status)
        assertEquals(400, post("users?projectId=p1", "[]", jwks.user("alice")).status)
        coVerify(exactly = 0) { users.createUser(any(), any(), any()) }
    }

    private fun listedProject(id: String) =
        Json.decodeFromString<org.radarbase.delegate.model.Project>(
            """{"projectId":"$id","name":"n$id","description":"","status":"","startDate":"","endDate":"","location":"",
            |"population":{"ageRange":{"min":0,"max":0},"maxParticipants":0},"domain":{"area":"","keywords":[]},
            |"eligibility":{"inclusion":[],"exclusion":[]},"design":{"phases":[],"measurements":[],
            |"intervention":{"description":"","deliveryModes":[]},"outcomes":{"primary":[],"secondary":[]}},
            |"technology":{"devices":[],"dataTypes":[],"frequency":"","notes":null},"analysis":{"features":[],"visualizations":[]},
            |"contact":{"email":"","resources":[]}}
            """.trimMargin(),
        )

    private fun request(
        path: String,
        authorization: String?,
    ) = app.target("api/v2/delegate/${path.substringBefore('?')}")
        .let { target ->
            path.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.fold(target) { t, q ->
                t.queryParam(q.substringBefore('='), q.substringAfter('='))
            }
        }
        .request()
        .apply { authorization?.let { header("Authorization", it) } }

    private fun get(
        path: String,
        authorization: String?,
    ): Response = request(path, authorization).get()

    private fun post(
        path: String,
        body: String,
        authorization: String?,
    ): Response = request(path, authorization).post(Entity.json(body))

    private fun put(
        path: String,
        body: String,
        authorization: String?,
    ): Response = request(path, authorization).put(Entity.json(body))

    private fun tuple(
        namespace: String,
        obj: String,
        relation: String,
        subjectId: String? = null,
        subjectSet: Pair<String, String>? = null,
    ) {
        val subject =
            subjectId?.let { "\"subject_id\":\"$it\"" }
                ?: """"subject_set":{"namespace":"${subjectSet!!.first}","object":"${subjectSet.second}","relation":""}"""
        val body = """{"namespace":"$namespace","object":"$obj","relation":"$relation",$subject}"""
        val request =
            HttpRequest.newBuilder(URI("http://${keto.host}:${keto.getMappedPort(4467)}/admin/relation-tuples"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .PUT(HttpRequest.BodyPublishers.ofString(body))
                .build()
        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
        check(response.statusCode() in 200..299) { "tuple write failed: ${response.statusCode()} ${response.body()}" }
    }

    companion object {
        const val FORWARDED_TOKEN = "X-Forwarded-Access-Token"
        val KETO_CONFIG =
            """
            dsn: memory
            namespaces:
              location: file:///home/ory/radar.opl.ts
            limit:
              max_read_depth: 10
            serve:
              read: {host: 0.0.0.0, port: 4466}
              write: {host: 0.0.0.0, port: 4467}
            """.trimIndent()
    }
}
