package org.radarbase.project

import jakarta.ws.rs.client.Entity
import jakarta.ws.rs.core.Application
import jakarta.ws.rs.core.HttpHeaders
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.glassfish.jersey.test.JerseyTest
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.radarbase.gatewayauth.InternalGatewayConfig
import org.radarbase.gatewayauth.StubHttp
import org.radarbase.gatewayauth.TestJwks
import org.radarbase.jersey.config.ConfigLoader
import org.radarbase.project.config.LoggingConfiguration
import org.radarbase.project.config.ProjectServiceConfiguration
import org.radarbase.project.config.RadarConfiguration
import org.radarbase.project.config.ServerConfiguration

/**
 * R75: only delegate-api's client reaches project-service, which calls MP as itself (never with the caller's
 * token), with ids as encoded path segments (R76); MP failures are 503, never an empty answer (fix round 1, item 6).
 */
class ProjectServiceAuthTest {
    private val jwks = TestJwks()
    private val subjectPages = ArrayDeque<String>()
    private val mp =
        StubHttp { method, path ->
            when ("$method $path") {
                "POST /api/organizations" -> 201 to """{"id":2,"name":"beta","description":"Beta","location":""}"""
                "GET /api/organizations/acme" -> 200 to """{"id":1,"name":"acme","description":"Acme","location":""}"""
                "GET /api/organizations/beta" -> 404 to """{"error":"not found"}"""
                "GET /api/projects/acme_study", "PUT /api/projects" -> 200 to PROJECT_JSON
                "GET /api/projects/acme_new", "GET /api/projects/acme_gone" -> 404 to """{"error":"not found"}"""
                "POST /api/projects" -> 201 to """{"id":9,"projectName":"acme_new"}"""
                "GET /api/projects/acme_study/subjects" -> 200 to subjectPages.removeFirst()
                else -> fallback(path)
            }
        }

    private fun fallback(path: String) =
        when (path) {
            "/api/projects/1/participants" -> 200 to "[]"
            "/api/projects/my%20study%27s/groups" -> 200 to "[]"
            "/api/projects/1/participants/a%3Fb%23" -> 404 to """{"error":"not found"}"""
            else -> 500 to """{"error":"boom"}"""
        }

    private val config =
        ProjectServiceConfiguration(
            radar =
                RadarConfiguration(
                    "${mp.baseUrl}/api",
                    2,
                    1,
                    RadarConfiguration.RadarAuthConfiguration(true, "Authorization", "Bearer"),
                ),
            server =
                ServerConfiguration(
                    0,
                    "127.0.0.1",
                    ServerConfiguration.CorsConfiguration(false, emptyList(), emptyList(), emptyList()),
                ),
            logging = LoggingConfiguration(),
            serviceAuth = ProjectServiceConfiguration.ServiceAuthConfig("project-service", "s", mp.tokenEndpoint),
            gateway = InternalGatewayConfig(jwks.jwksUrl, TestJwks.ISSUER, AUDIENCE),
        )
    private val jersey =
        object : JerseyTest() {
            override fun configure(): Application = ConfigLoader.loadResources(config.resourceConfig, config)
        }

    @BeforeEach
    fun setUp() = jersey.setUp()

    @AfterEach
    fun tearDown() {
        jersey.tearDown()
        mp.close()
        jwks.close()
    }

    private fun get(
        path: String,
        token: String? = null,
    ) = jersey.target(path).request().apply { token?.let { header(HttpHeaders.AUTHORIZATION, "Bearer $it") } }.get()

    private fun send(
        method: String,
        path: String,
        body: String,
        token: String,
    ) = jersey.target(path).request().header(HttpHeaders.AUTHORIZATION, "Bearer $token").method(method, Entity.json(body))

    private fun mpBody(
        method: String,
        path: String,
    ) = Json.parseToJsonElement(mp.requests.single { it.method == method && it.path == path }.body).jsonObject

    private fun client(id: String) = jwks.token(AUDIENCE) { withSubject(id).withClaim("client_id", id) }

    @Test
    fun only_delegate_api_may_call() {
        assertEquals(401, get("project-service/projects/1/participants").status)
        assertEquals(
            401,
            get(
                "project-service/projects/1/participants",
                jwks.token {
                    withSubject("delegate-api").withClaim("client_id", "delegate-api")
                },
            ).status,
        )
        assertEquals(403, get("project-service/projects/1/participants", jwks.token(AUDIENCE) { withSubject("kratos-id") }).status)
        assertEquals(403, get("project-service/projects/1/participants", client("agent")).status)
        assertEquals(200, get("project-service/projects/1/participants", client("delegate-api")).status)
        assertEquals(200, get("health").status)
    }

    @Test
    fun mp_is_called_as_project_service_with_encoded_ids() {
        val delegate = client("delegate-api")
        assertEquals(200, get("project-service/projects/my%20study's/groups", delegate).status)
        assertEquals(404, get("project-service/projects/1/participants/a%3Fb%23", delegate).status)
        assertEquals(
            listOf(
                "GET /api/projects/my%20study%27s/groups Bearer svc-token",
                "GET /api/projects/1/participants/a%3Fb%23 Bearer svc-token",
            ),
            mp.seen.toList(),
        )
        assertTrue(mp.tokenForms.single().contains("grant_type=client_credentials"))
    }

    @Test
    fun mp_failures_are_503_not_empty_answers() {
        val delegate = client("delegate-api")
        assertEquals(503, get("project-service/projects/2/participants", delegate).status)
        assertEquals(503, get("project-service/projects", delegate).status)
        assertEquals(503, get("project-service/projects/2", delegate).status)
        // Only GET is retried, once.
        assertEquals(2, mp.seen.count { it.startsWith("GET /api/projects/2/participants ") })
    }

    @Test
    fun creates_organizations_in_mp_and_a_taken_name_is_409() {
        val delegate = client("delegate-api")
        assertEquals(201, send("POST", "project-service/organizations", """{"name":"beta","description":"Beta"}""", delegate).status)
        val sent = mpBody("POST", "/api/organizations")
        assertEquals("beta", sent["name"]?.jsonPrimitive?.content)
        assertEquals("Beta", sent["description"]?.jsonPrimitive?.content)
        assertEquals("", sent["location"]?.jsonPrimitive?.content)

        // MP answers a taken name with 400, so project-service looks first and says 409 itself.
        assertEquals(409, send("POST", "project-service/organizations", """{"name":"acme","description":"Acme"}""", delegate).status)
        assertEquals(1, mp.requests.count { it.method == "POST" && it.path == "/api/organizations" })
    }

    @Test
    fun reads_an_organization_by_name() {
        val delegate = client("delegate-api")
        val response = get("project-service/organizations/by-name/acme", delegate)
        assertEquals(200, response.status)
        assertEquals(Json.parseToJsonElement("""{"name":"acme"}"""), Json.parseToJsonElement(response.readEntity(String::class.java)))
        assertEquals(404, get("project-service/organizations/by-name/beta", delegate).status)
    }

    @Test
    fun creates_projects_in_mp_and_a_taken_name_is_409() {
        val delegate = client("delegate-api")
        val body = """{"projectName":"acme_new","humanReadableProjectName":"New","organizationName":"acme","status":"ONGOING"}"""
        assertEquals(201, send("POST", "project-service/projects", body, delegate).status)
        val sent = mpBody("POST", "/api/projects")
        assertEquals("acme_new", sent["projectName"]?.jsonPrimitive?.content)
        assertEquals("New", sent["humanReadableProjectName"]?.jsonPrimitive?.content)
        assertEquals("New", sent["description"]?.jsonPrimitive?.content)
        assertEquals("", sent["location"]?.jsonPrimitive?.content)
        assertEquals("acme", sent["organizationName"]?.jsonPrimitive?.content)
        assertEquals("acme", sent["organization"]?.jsonObject?.get("name")?.jsonPrimitive?.content)
        assertEquals("ONGOING", sent["projectStatus"]?.jsonPrimitive?.content)

        // MP answers a taken name with 400, so project-service looks first and says 409 itself.
        val taken = body.replace("acme_new", "acme_study")
        assertEquals(409, send("POST", "project-service/projects", taken, delegate).status)
        assertEquals(1, mp.requests.count { it.method == "POST" && it.path == "/api/projects" })
    }

    @Test
    fun reads_a_project_by_name() {
        val delegate = client("delegate-api")
        val response = get("project-service/projects/by-name/acme_study", delegate)
        assertEquals(200, response.status)
        assertEquals(
            Json.parseToJsonElement("""{"projectName":"acme_study","organizationName":"acme","status":"ONGOING"}"""),
            Json.parseToJsonElement(response.readEntity(String::class.java)),
        )
        assertEquals(404, get("project-service/projects/by-name/acme_gone", delegate).status)
    }

    @Test
    fun a_status_change_keeps_every_other_project_field() {
        val delegate = client("delegate-api")
        assertEquals(204, send("PUT", "project-service/projects/by-name/acme_study/status", """{"status":"ENDED"}""", delegate).status)
        val expected = JsonObject(Json.parseToJsonElement(PROJECT_JSON).jsonObject + ("projectStatus" to JsonPrimitive("ENDED")))
        assertEquals(expected, mpBody("PUT", "/api/projects"))

        assertEquals(404, send("PUT", "project-service/projects/by-name/acme_gone/status", """{"status":"ENDED"}""", delegate).status)
    }

    @Test
    fun counts_activated_participants_across_pages() {
        val full = List(SUBJECT_PAGE) { i -> subject(i, if (i == 0) "DEACTIVATED" else "ACTIVATED") }
        subjectPages += full.joinToString(",", "[", "]")
        subjectPages += listOf(subject(900, "ACTIVATED"), subject(901, "DISCONTINUED")).joinToString(",", "[", "]")

        val response = get("project-service/projects/by-name/acme_study/participants/count", client("delegate-api"))
        assertEquals(200, response.status)
        assertEquals(
            Json.parseToJsonElement("""{"active":$SUBJECT_PAGE}"""),
            Json.parseToJsonElement(response.readEntity(String::class.java)),
        )
        val queries = mp.requests.filter { it.path == "/api/projects/acme_study/subjects" }.map { it.query.orEmpty() }
        assertEquals(2, queries.size)
        assertTrue(queries[0].contains("page=0") && queries[0].contains("size=$SUBJECT_PAGE"))
        assertTrue(queries[1].contains("page=1"))
    }

    @Test
    fun the_new_routes_need_a_listed_client() {
        val user = jwks.token(AUDIENCE) { withSubject("kratos-id") }
        val org = """{"name":"acme","description":"Acme"}"""
        assertEquals(403, send("POST", "project-service/organizations", org, user).status)
        assertEquals(403, send("POST", "project-service/organizations", org, client("agent")).status)
        assertEquals(403, get("project-service/projects/by-name/acme_study", user).status)
        assertEquals(403, get("project-service/organizations/by-name/acme", user).status)
        assertEquals(403, send("PUT", "project-service/projects/by-name/acme_study/status", """{"status":"ENDED"}""", user).status)
        assertEquals(403, get("project-service/projects/by-name/acme_study/participants/count", user).status)
        assertTrue(mp.requests.isEmpty())
    }

    private fun subject(
        id: Int,
        status: String,
    ) = """{"id":$id,"login":"s$id","status":"$status","project":{"id":7,"projectName":"acme_study"}}"""

    private companion object {
        const val AUDIENCE = "project-service"
        const val SUBJECT_PAGE = 500
        val PROJECT_JSON =
            """{"id":7,"projectName":"acme_study","humanReadableProjectName":"Study","description":"d","location":"here",""" +
                """"organization":{"id":1,"name":"acme","description":"Acme","location":""},"organizationName":"acme",""" +
                """"projectStatus":"ONGOING","attributes":{"k":"v"},"persistentTokenTimeout":5,"startDate":"2026-01-01T00:00:00Z"}"""
    }
}
