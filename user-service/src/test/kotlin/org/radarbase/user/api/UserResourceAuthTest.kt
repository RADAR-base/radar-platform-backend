package org.radarbase.user.api

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.coVerifyOrder
import io.mockk.mockk
import io.mockk.slot
import jakarta.ws.rs.ServiceUnavailableException
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.client.Entity
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.glassfish.jersey.client.ClientConfig
import org.glassfish.jersey.server.ResourceConfig
import org.glassfish.jersey.test.JerseyTest
import org.glassfish.jersey.test.TestProperties
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.assertThrows
import org.radarbase.gatewayauth.GatewayIdentity
import org.radarbase.gatewayauth.Namespaces
import org.radarbase.gatewayauth.Permits
import org.radarbase.gatewayauth.RADAR_OPL_URL
import org.radarbase.gatewayauth.TestJwks
import org.radarbase.jersey.config.ConfigLoader
import org.radarbase.user.client.KratosClient
import org.radarbase.user.client.RadarClient
import org.radarbase.user.inject.UserJwtEnhancerFactory
import org.radarbase.user.inject.UserResourceEnhancer
import org.radarbase.user.model.KratosMetadataPublic
import org.radarbase.user.model.KratosProject
import org.radarbase.user.model.KratosTraits
import org.radarbase.user.model.KratosUser
import org.radarbase.user.model.ManagementPortalProxyResponse
import org.radarbase.user.model.RadarAccount
import org.radarbase.user.model.RadarOrganization
import org.radarbase.user.model.RadarProject
import org.radarbase.user.model.RadarRole
import org.radarbase.user.model.RadarUser
import org.slf4j.LoggerFactory
import org.testcontainers.containers.GenericContainer
import org.testcontainers.containers.wait.strategy.Wait
import org.testcontainers.containers.wait.strategy.WaitAllStrategy
import org.testcontainers.images.builder.Transferable
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration

/**
 * user-service behind the gateway (spec §8.1): Oathkeeper id_token, real Keto `v26.2.0` with the RADAR OPL
 * (ManagementPortal radar-auth, [RADAR_OPL_URL]),
 * Kratos and MP mocked.
 *
 * Keto: alice admins p1, bob admins p2, root is SYS_ADMIN; researcher r1 is in p1 (identity k-r1), r2 in p2
 * (k-r2), r3 in p1 and p2 (k-r3), sa is SYS_ADMIN and in p1 (k-sa); participant sub-1 (identity k-s1) is in p1.
 * MP project ids: p1 = 1, p2 = 2; organization org1 = 5.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class UserResourceAuthTest {
    private val keto =
        GenericContainer("oryd/keto:v26.2.0")
            .withCopyToContainer(Transferable.of(KETO_CONFIG), "/home/ory/keto.yml")
            .withCommand("serve", "-c", "/home/ory/keto.yml")
            .withExposedPorts(4466, 4467)
            // Both APIs: tuples are written to 4467 as soon as the container is up.
            .waitingFor(
                WaitAllStrategy().withStrategy(
                    Wait.forHttp("/health/ready").forPort(4466),
                ).withStrategy(Wait.forHttp("/health/ready").forPort(4467)),
            )

    private val jwks = TestJwks()
    private val identities =
        listOf(
            researcher("k-r1", "r1", "p1:ROLE_PROJECT_ADMIN"),
            researcher("k-r2", "r2", "p2:ROLE_PROJECT_ADMIN"),
            researcher("k-r3", "r3", "p1:ROLE_PROJECT_ANALYST", "p2:ROLE_PROJECT_ANALYST"),
            researcher("k-sa", "sa", "ROLE_SYS_ADMIN", "p1:ROLE_PROJECT_ADMIN"),
            // MP never wrote its roles to Kratos, and MP lists it with none: role data incomplete (M-2).
            researcher("k-r4", "r4"),
            researcher("k-org", "orgr", "p1:ROLE_PROJECT_ANALYST", "org1:ROLE_ORGANIZATION_ADMIN"),
            // Kratos knows p1 only; MP also lists a p2 role (M-5).
            researcher("k-mpr", "mpr", "p1:ROLE_PROJECT_ANALYST"),
            // A participant enrolled in p1 and p2 (R49).
            participant("k-s4", "sub-4", "p1", roles = listOf("p1:ROLE_PARTICIPANT", "p2:ROLE_PARTICIPANT")),
            participant("k-s1", "sub-1", "p1", "p0-former"),
            // Enrolled in p1 by Kratos, but no participant role anywhere; Keto links it to p2 only.
            participant("k-s5", "sub-5", "p1"),
            // Traits are the participant's to edit: they claim sub-1, MP linked the identity to sub-2.
            participant("k-s2", "sub-2", "p1", traitsLogin = "sub-1"),
            participant("k-s3", null, "p1"),
        ).associateBy { it.id }
    private lateinit var kratos: KratosClient
    private lateinit var radar: RadarClient
    private lateinit var app: JerseyTest

    private val ketoReadUrl get() = "http://${keto.host}:${keto.getMappedPort(4466)}"

    @BeforeAll
    fun startKeto() {
        keto.start()
        tuple("Project", "p1", "admins", "alice")
        tuple("Project", "p2", "admins", "bob")
        // MP links every project to the platform; SYS_ADMINs reach projects through it
        for (project in listOf("p1", "p2")) tuple("Project", project, "platform", subjectSet = "Platform" to "radar")
        tuple("Platform", "radar", "sys_admins", "root")
        tuple("Platform", "radar", "sys_admins", "sa")
        tuple("User", "r1", "projects", subjectSet = "Project" to "p1")
        tuple("User", "r2", "projects", subjectSet = "Project" to "p2")
        tuple("User", "r3", "projects", subjectSet = "Project" to "p1")
        tuple("User", "r3", "projects", subjectSet = "Project" to "p2")
        tuple("User", "sa", "projects", subjectSet = "Project" to "p1")
        for (user in listOf("r4", "orgr", "mpr")) tuple("User", user, "projects", subjectSet = "Project" to "p1")
        tuple("Organization", "org1", "admins", "carl")
        tuple("Project", "p1", "organization", subjectSet = "Organization" to "org1")
        tuple("Subject", "sub-4", "project", subjectSet = "Project" to "p1")
        tuple("Subject", "sub-4", "self", "sub-4")
        tuple("Subject", "sub-1", "project", subjectSet = "Project" to "p1")
        tuple("Subject", "sub-1", "self", "sub-1")
        tuple("Subject", "sub-5", "project", subjectSet = "Project" to "p2")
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
        coEvery { radar.getOrganizations() } returns listOf(RadarOrganization(5, "org1"))
        coEvery { radar.getUsers("p1") } returns
            listOf(
                radarUser("r1", "k-r1"),
                radarUser("r3", "k-r3"),
                radarUser("sa", "k-sa"),
                radarUser("r4", "k-r4"),
                radarUser("orgr", "k-org"),
                radarUser("mpr", "k-mpr").copy(roles = listOf(RadarRole(projectName = "p2", authorityName = "ROLE_PROJECT_ANALYST"))),
            )
        coEvery { radar.getUsers("p2") } returns listOf(radarUser("r2", "k-r2"), radarUser("r3", "k-r3"))
        coEvery { radar.updateUser(any(), any(), any()) } answers { thirdArg() }
        coEvery { radar.getParticipant(any(), "sub-1") } returns radarUser("sub-1", "k-s1", project = "p1")
        coEvery { radar.getParticipant(any(), "sub-4") } returns radarUser("sub-4", "k-s4", project = "p1")
        coEvery { radar.getParticipant(any(), "sub-5") } returns radarUser("sub-5", "k-s5", project = "p1")
        coEvery { radar.updateParticipant(any(), any(), any()) } answers { thirdArg() }
        coEvery { kratos.getIdentity(any()) } answers { identities[firstArg()] }
        coEvery { kratos.getIdentityByEmail(any()) } answers {
            identities.values.find { it.traits.email == firstArg<String>() }
        }
        coEvery { kratos.patchIdentity(any(), any(), any()) } answers { identities.getValue(firstArg()) }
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
        assertNoWrites()
    }

    @Test
    fun health_boots_and_is_public() {
        // UserHealthMetric is built by HK2: a constructor it cannot satisfy fails the probe (I9).
        val response = get("health", null)
        val body = response.readEntity(String::class.java)
        assertTrue(response.status == 200 || response.status == 503, "status ${response.status}: $body")
        assertTrue("kratos" in body, body)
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
    fun researcher_of_p1_updates_user_in_p1_with_a_json_patch() {
        val response = put("project/p1/user/k-r1", """{"state":"inactive","email":"r1-new@example.org"}""", jwks.user("alice"))
        assertEquals(200, response.status, response.readEntity(String::class.java))
        coVerify { kratos.patchIdentity("k-r1", "r1-new@example.org", "inactive") }
        // Nothing for MP in this request.
        coVerify(exactly = 0) { radar.updateUser(any(), any(), any()) }
    }

    @Test
    fun kratos_is_written_before_mp() {
        assertEquals(200, put("project/p1/user/k-r1", """{"email":"r1-new@example.org","personName":"R"}""", jwks.user("alice")).status)
        coVerifyOrder {
            kratos.patchIdentity("k-r1", "r1-new@example.org", null)
            radar.updateUser("p1", "r1", match { it.personName == "R" })
        }
    }

    @Test
    fun kratos_failure_is_503_and_mp_is_not_written() {
        coEvery { kratos.patchIdentity(any(), any(), any()) } throws ServiceUnavailableException("kratos")
        assertEquals(503, put("project/p1/user/k-r1", """{"email":"r1-new@example.org","personName":"R"}""", jwks.user("alice")).status)
        assertEquals(503, put("project/p1/participants/k-s1", """{"state":"inactive","studyGroup":"g"}""", jwks.user("alice")).status)
        coEvery { kratos.getIdentity(any()) } throws ServiceUnavailableException("kratos")
        assertEquals(503, put("project/p1/user/k-r1", """{"personName":"R"}""", jwks.user("alice")).status)
        assertEquals(503, put("project/p1/participants/k-s1", """{"studyGroup":"g"}""", jwks.user("alice")).status)
        coVerify(exactly = 0) { radar.updateUser(any(), any(), any()) }
        coVerify(exactly = 0) { radar.updateParticipant(any(), any(), any()) }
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
    fun participant_login_comes_from_metadata_public_not_traits() {
        // k-s2's traits claim sub-1 (alice's participant); MP linked it to sub-2, which is in no project.
        assertEquals(403, get("project/p1/participants/k-s2", jwks.user("alice")).status)
        assertEquals(403, get("project/p1/participants/k-s2", jwks.user("sub-1")).status)
        // Not linked by MP yet: not a participant anybody can address.
        assertEquals(404, get("project/p1/participants/k-s3", jwks.user("alice")).status)
        coVerify(exactly = 0) { radar.getParticipant(any(), "sub-1") }
    }

    @Test
    fun participant_of_another_project_via_own_project_path_is_404() {
        // bob is staff of p2 only; sub-1 is in p1. alice (p1) addressing sub-1 under p2 is not sub-1's project.
        assertEquals(404, get("project/p2/participants/k-s1", jwks.user("alice")).status)
        assertEquals(404, put("project/p2/participants/k-s1", """{"studyGroup":"g"}""", jwks.user("alice")).status)
        assertNoWrites()
    }

    @Test
    fun participant_may_change_only_its_own_email() {
        val self = jwks.user("sub-1")
        assertEquals(403, put("project/p1/participants/k-s1", """{"studyGroup":"g"}""", self).status)
        assertEquals(403, put("project/p1/participants/k-s1", """{"status":"DEACTIVATED"}""", self).status)
        assertEquals(403, put("project/p1/participants/k-s1", """{"attributes":{"a":"b"}}""", self).status)
        assertEquals(403, put("project/p1/participants/k-s1", """{"state":"inactive"}""", self).status)
        assertNoWrites()
        assertEquals(200, put("project/p1/participants/k-s1", """{"email":"s1-new@example.org"}""", self).status)
        coVerify { kratos.patchIdentity("k-s1", "s1-new@example.org", null) }
        coVerify(exactly = 0) { radar.updateParticipant(any(), any(), any()) }
    }

    @Test
    fun responses_carry_only_the_path_project_and_no_metadata_admin() {
        val participant = get("project/p1/participants/k-s1", jwks.user("alice")).readEntity(String::class.java)
        assertFalse("p0-former" in participant, participant)
        assertFalse("admin-only" in participant, participant)
        assertTrue("sub-1" in participant, participant)
        val user = get("project/p1/user/k-r3", jwks.user("alice")).readEntity(String::class.java)
        assertFalse("p2:" in user, user)
        assertFalse("admin-only" in user, user)
        val byEmail = get("project/p1/user/email/r3@example.org", jwks.user("alice")).readEntity(String::class.java)
        assertFalse("p2:" in byEmail, byEmail)
        assertFalse("admin-only" in byEmail, byEmail)
        val list = get("project/p1/users", jwks.user("alice")).readEntity(String::class.java)
        assertFalse("p2:" in list, list)
        assertFalse("admin-only" in list, list)
    }

    @Test
    fun email_or_state_change_needs_update_on_every_project_of_the_target() {
        // r3 is also in p2, where alice has no role.
        assertEquals(403, put("project/p1/user/k-r3", """{"email":"r3-new@example.org"}""", jwks.user("alice")).status)
        assertEquals(403, put("project/p1/user/k-r3", """{"state":"inactive"}""", jwks.user("alice")).status)
        assertEquals(403, put("project/p2/user/k-r3", """{"email":"r3-new@example.org"}""", jwks.user("bob")).status)
        assertEquals(403, post("recovery", """{"email":"r3@example.org"}""", jwks.user("alice")).status)
        assertNoWrites()
        coVerify(exactly = 0) { kratos.triggerRecoveryEmail(any(), any()) }
        // Fields that do not move the account stay with the path project.
        assertEquals(200, put("project/p1/user/k-r3", """{"personName":"R3"}""", jwks.user("alice")).status)
        assertEquals(200, put("project/p1/user/k-r3", """{"email":"r3-new@example.org"}""", jwks.user("root")).status)
    }

    @Test
    fun sys_admin_target_is_changed_only_by_a_sys_admin() {
        assertEquals(403, put("project/p1/user/k-sa", """{"email":"sa-new@example.org"}""", jwks.user("alice")).status)
        assertEquals(403, put("project/p1/user/k-sa", """{"state":"inactive"}""", jwks.user("alice")).status)
        assertNoWrites()
        assertEquals(200, put("project/p1/user/k-sa", """{"state":"inactive"}""", jwks.user("root")).status)
    }

    @Test
    fun sys_admin_is_allowed_on_every_project() {
        val root = jwks.user("root")
        assertEquals(200, get("project/p2/users", root).status)
        assertEquals(200, get("project/p2/participants", root).status)
        assertEquals(200, put("project/p1/user/k-r1", """{"personName":"x"}""", root).status)
        assertEquals(200, get("project/p1/participants/k-s1", root).status)
    }

    @Test
    fun service_is_allowed_only_on_delegate_api_routes() {
        val svc = jwks.service("delegate-api")
        assertEquals(200, get("project/p2/users", svc).status)
        assertEquals(200, put("project/p2/user/k-r2", """{"personName":"R2"}""", svc).status)
        assertEquals(200, get("project/p1/participants/k-s1", svc).status)
        assertEquals(200, put("project/p1/participants/k-s1", """{"studyGroup":"g"}""", svc).status)
        assertEquals(403, get("project/p1/user/k-r1", svc).status)
        assertEquals(403, get("project/p1/user/email/r1@example.org", svc).status)
        assertEquals(403, post("recovery", """{"email":"r1@example.org"}""", svc).status)
        // Services obey the body rules too.
        assertEquals(400, put("project/p2/user/k-r2", """{"metadataPublic":{"mpLogin":"x"}}""", svc).status)
    }

    @Test
    fun services_never_change_email_or_state() {
        // delegate-api forwards the user's own token for writes; a service token moving accounts is a stolen secret (M-1).
        val svc = jwks.service("delegate-api")
        assertEquals(403, put("project/p2/user/k-r2", """{"state":"inactive"}""", svc).status)
        assertEquals(403, put("project/p2/user/k-r2", """{"email":"x@example.org"}""", svc).status)
        assertEquals(403, put("project/p1/participants/k-s1", """{"state":"inactive"}""", svc).status)
        assertEquals(403, put("project/p1/participants/k-s1", """{"email":"x@example.org"}""", svc).status)
        assertNoWrites()
    }

    @Test
    fun incomplete_role_data_denies_email_or_state_change() {
        // Neither Kratos nor MP lists r4's p1 role, so its other projects are unknown too: nobody may move it (M-2).
        assertEquals(403, put("project/p1/user/k-r4", """{"email":"r4-new@example.org"}""", jwks.user("alice")).status)
        assertEquals(403, put("project/p1/user/k-r4", """{"state":"inactive"}""", jwks.user("root")).status)
        assertNoWrites()
        assertEquals(200, put("project/p1/user/k-r4", """{"personName":"R4"}""", jwks.user("alice")).status)
    }

    @Test
    fun organization_and_mp_roles_count_toward_every_scope() {
        // orgr is an org1 admin: changing it needs Organization:org1#USER_UPDATE, which carl has and alice has not.
        assertEquals(403, put("project/p1/user/k-org", """{"email":"o-new@example.org"}""", jwks.user("alice")).status)
        // mpr's p2 role is only in MP's roles.
        assertEquals(403, put("project/p1/user/k-mpr", """{"email":"m-new@example.org"}""", jwks.user("alice")).status)
        assertNoWrites()
        assertEquals(200, put("project/p1/user/k-org", """{"email":"o-new@example.org"}""", jwks.user("carl")).status)
    }

    @Test
    fun multi_project_participant_needs_subject_update_on_every_project() {
        // sub-4 holds participant roles in p1 and p2; alice is staff of p1 only (R49).
        assertEquals(403, put("project/p1/participants/k-s4", """{"email":"s4-new@example.org"}""", jwks.user("alice")).status)
        assertEquals(403, put("project/p1/participants/k-s4", """{"state":"inactive"}""", jwks.user("alice")).status)
        assertEquals(403, post("recovery", """{"email":"sub-4@example.org"}""", jwks.user("alice")).status)
        assertNoWrites()
        coVerify(exactly = 0) { kratos.triggerRecoveryEmail(any(), any()) }
        assertEquals(200, put("project/p1/participants/k-s4", """{"studyGroup":"g"}""", jwks.user("alice")).status)
        assertEquals(200, put("project/p1/participants/k-s4", """{"state":"inactive"}""", jwks.user("root")).status)
        // Its own email stays its own to change (R41).
        assertEquals(200, put("project/p1/participants/k-s4", """{"email":"s4-new@example.org"}""", jwks.user("sub-4")).status)
    }

    @Test
    fun participant_moves_are_checked_on_the_path_project_even_without_role_data() {
        // bob holds Subject:sub-5#SUBJECT_UPDATE through p2, but nothing on p1, the path project.
        assertEquals(403, put("project/p1/participants/k-s5", """{"state":"inactive"}""", jwks.user("bob")).status)
        assertNoWrites()
        // No role data is not a deny: p1 staff still edit a participant whose roles are gone (discontinued).
        assertEquals(200, put("project/p1/participants/k-s5", """{"state":"inactive"}""", jwks.user("root")).status)
    }

    @Test
    fun other_client_credentials_callers_are_403() {
        val rogue = jwks.service("rogue-client")
        assertEquals(403, get("project/p1/users", rogue).status)
        assertEquals(403, put("project/p2/user/k-r2", """{"state":"inactive"}""", rogue).status)
        assertEquals(403, get("project/p1/participants", rogue).status)
        assertEquals(403, get("project/p1/participants/k-s1", rogue).status)
        assertEquals(403, put("project/p1/participants/k-s1", """{"state":"inactive"}""", rogue).status)
        assertEquals(403, post("project/p1/users", """{"email":"n@example.org"}""", rogue).status)
        assertEquals(403, post("project/p1/participants", """{"email":"n@example.org","projectUserId":"n"}""", rogue).status)
        assertNoWrites()
    }

    @Test
    fun empty_service_client_list_allows_no_service() {
        val closed = app(ketoReadUrl, serviceClients = emptyList()).apply { setUp() }
        try {
            val response =
                closed.target("user-service/project/p1/users").request()
                    .header(HttpHeaders.AUTHORIZATION, jwks.service("delegate-api"))
                    .get()
            assertEquals(403, response.status)
        } finally {
            closed.tearDown()
        }
    }

    @Test
    fun create_user_rejects_fields_mp_must_not_take_from_callers() {
        for (field in listOf(
            """"authorities":["ROLE_SYS_ADMIN"]""",
            """"activated":true""",
            """"accessToken":"t"""",
            """"identity":"k-r1"""",
            """"login":"root"""",
            """"id":7""",
            """"createdBy":"x"""",
            """"somethingElse":1""",
            """"roles":[{"authorityName":"ROLE_PROJECT_ADMIN"}]""",
            """"roles":[{"projectName":"p1","authorityName":"ROLE_PARTICIPANT"}]""",
            """"roles":[{"projectName":"p1","authorityName":"ROLE_SYS_ADMIN"}]""",
            """"roles":[{"projectName":"p1","organizationName":"org1","authorityName":"ROLE_PROJECT_ADMIN"}]""",
            """"roles":[{"projectId":2,"authorityName":"ROLE_PROJECT_ADMIN"}]""",
        )) {
            val response = post("project/p1/users", """{"email":"n@example.org",$field}""", jwks.user("alice"))
            assertEquals(400, response.status, field)
        }
        coVerify(exactly = 0) { radar.createUserRaw(any(), any()) }
    }

    @Test
    fun create_user_roles_need_role_update_where_they_are_granted() {
        for (role in listOf(
            """{"projectName":"p2","authorityName":"ROLE_PROJECT_ADMIN"}""",
            """{"organizationName":"org1","authorityName":"ROLE_ORGANIZATION_ADMIN"}""",
            """{"authorityName":"ROLE_SYS_ADMIN"}""",
            // No permit on a project that does not exist either; not an existence oracle.
            """{"projectName":"nope","authorityName":"ROLE_PROJECT_ADMIN"}""",
        )) {
            assertEquals(403, post("project/p1/users", """{"email":"n@example.org","roles":[$role]}""", jwks.user("alice")).status, role)
        }
        coVerify(exactly = 0) { radar.createUserRaw(any(), any()) }
    }

    @Test
    fun create_user_forwards_only_what_was_checked() {
        coEvery { radar.createUserRaw(any(), any()) } returns ManagementPortalProxyResponse(201, """{"login":"generated"}""")
        val body = """{"email":"n@example.org","firstName":"N","roles":[{"projectName":"p1","authorityName":"ROLE_PROJECT_ADMIN"}]}"""
        assertEquals(201, post("project/p1/users", body, jwks.user("alice")).status)
        val forwarded = slot<String>()
        coVerify { radar.createUserRaw("p1", capture(forwarded)) }
        val json = Json.parseToJsonElement(forwarded.captured).jsonObject
        assertEquals(setOf("login", "firstName", "lastName", "email", "langKey", "roles"), json.keys)
        assertNotEquals("n@example.org", json.getValue("login").jsonPrimitive.content)
        val role = json.getValue("roles").jsonArray.single().jsonObject
        assertEquals("1", role.getValue("projectId").jsonPrimitive.content)
        assertEquals("ROLE_PROJECT_ADMIN", role.getValue("authorityName").jsonPrimitive.content)
        // root may grant SYS_ADMIN.
        assertEquals(
            201,
            post(
                "project/p1/users",
                """{"email":"m@example.org","roles":[{"authorityName":"ROLE_SYS_ADMIN"}]}""",
                jwks.user("root"),
            ).status,
        )
    }

    @Test
    fun mp_error_bodies_are_not_passed_through() {
        coEvery { radar.createUserRaw(any(), any()) } returns ManagementPortalProxyResponse(400, "org.hibernate.Exception: internal detail")
        val response = post("project/p1/users", """{"email":"n@example.org"}""", jwks.user("alice"))
        val body = response.readEntity(String::class.java)
        assertEquals(400, response.status)
        assertFalse("hibernate" in body, body)
        assertTrue("request_id" in body, body)
    }

    @Test
    fun created_participant_never_shows_another_projects_subject() {
        coEvery { kratos.createIdentity(any()) } returns participant("k-new", null, "p1", traitsLogin = "p2-sub")
        coEvery { radar.callKratosSubjectsWebhook(any()) } returns false
        // MP refused the login (it exists in p2); its subject must not come back as the new participant.
        coEvery { radar.getParticipant(any(), "p2-sub") } returns radarUser("p2-sub", "k-p2", project = "p2")
        coEvery { kratos.deleteIdentity("k-new") } returns Unit
        val response = post("project/p1/participants", """{"email":"new@example.org","projectUserId":"p2-sub"}""", jwks.user("alice"))
        val body = response.readEntity(String::class.java)
        // No MP subject for the new identity: it is removed and the call fails (fix round 1, T12 carry).
        assertEquals(503, response.status, body)
        assertFalse("k-p2" in body, body)
        coVerify(exactly = 1) { kratos.deleteIdentity("k-new") }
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
    fun logs_carry_no_email_addresses() {
        val appender = ListAppender<ILoggingEvent>().apply { start() }
        val root = LoggerFactory.getLogger(Logger.ROOT_LOGGER_NAME) as Logger
        root.addAppender(appender)
        try {
            get("project/p1/user/email/r1@example.org", jwks.user("alice"))
            get("project/p1/user/email/nobody@example.org", jwks.user("alice"))
            get("project/p2/user/email/r2@example.org", jwks.user("alice"))
            post("recovery", """{"email":"r2@example.org"}""", jwks.user("alice"))
        } finally {
            root.detachAppender(appender)
        }
        assertTrue(appender.list.isNotEmpty())
        for (event in appender.list) {
            val text = event.formattedMessage + (event.throwableProxy?.message ?: "")
            assertFalse("@example.org" in text, text)
        }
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
        // A closed checker never allows.
        assertThrows<ServiceUnavailableException> {
            runBlocking { checker.require(Namespaces.PROJECT, "p1", Permits.USER_READ, alice) }
        }
    }

    @Test
    fun account_routes_create_and_find_for_listed_services() {
        val svc = jwks.service("delegate-api")
        coEvery { radar.createAccount("saas-abc", "n@example.org") } returns RadarAccount("saas-abc", "n@example.org", "k-new")
        val created = post("users", """{"login":"saas-abc","email":"n@example.org"}""", svc)
        assertEquals(201, created.status)
        val body = Json.parseToJsonElement(created.readEntity(String::class.java)).jsonObject
        assertEquals("k-new", body.getValue("identity").jsonPrimitive.content)
        // MP's email filter is a LIKE: only the account linked to this very identity is the answer.
        coEvery { radar.findAccountsByEmail("r1@example.org") } returns
            listOf(RadarAccount("other", "r1@example.org", "k-other"), RadarAccount("r1", "r1@example.org", "k-r1"))
        val found = get("users/by-identity/k-r1", svc)
        assertEquals(200, found.status)
        assertEquals("r1", Json.parseToJsonElement(found.readEntity(String::class.java)).jsonObject.getValue("login").jsonPrimitive.content)
        coEvery { radar.findAccountsByEmail("r2@example.org") } returns listOf(RadarAccount("other", "r2@example.org", "k-other"))
        assertEquals(404, get("users/by-identity/k-r2", svc).status)
        assertEquals(404, get("users/by-identity/k-unknown", svc).status)
    }

    @Test
    fun accounts_by_email_are_exact_matches_for_listed_services() {
        val svc = jwks.service("delegate-api")
        // MP's email filter is a LIKE: a_b@x.org also matches aXb@x.org.
        coEvery { radar.findAccountsByEmail("a_b@x.org") } returns
            listOf(RadarAccount("near", "aXb@x.org", "k-near"), RadarAccount("saas-abc", "a_b@x.org", null))
        val found = byEmail("a_b@x.org", svc)
        assertEquals(200, found.status)
        val logins =
            Json.parseToJsonElement(found.readEntity(String::class.java)).jsonArray.map {
                it.jsonObject.getValue("login").jsonPrimitive.content
            }
        assertEquals(listOf("saas-abc"), logins)
        assertEquals(400, byEmail(" ", svc).status)
        for (caller in listOf(jwks.user("alice"), jwks.service("rogue-client"))) assertEquals(403, byEmail("a_b@x.org", caller).status)
    }

    private fun byEmail(
        email: String,
        authorization: String?,
    ): Response =
        app.target("user-service/users").queryParam("email", email).request()
            .apply { authorization?.let { header(HttpHeaders.AUTHORIZATION, it) } }.get()

    @Test
    fun account_create_conflict_is_409() {
        coEvery { radar.createAccount(any(), any()) } throws WebApplicationException(409)
        assertEquals(409, post("users", """{"login":"saas-abc","email":"n@example.org"}""", jwks.service("delegate-api")).status)
    }

    @Test
    fun account_routes_are_403_for_users_and_other_clients() {
        for (caller in listOf(jwks.user("alice"), jwks.user("root"), jwks.service("rogue-client"))) {
            assertEquals(403, post("users", """{"login":"saas-abc","email":"n@example.org"}""", caller).status)
            assertEquals(403, get("users/by-identity/k-r1", caller).status)
        }
        coVerify(exactly = 0) { radar.createAccount(any(), any()) }
        coVerify(exactly = 0) { radar.findAccountsByEmail(any()) }
    }

    private fun assertNoWrites() {
        coVerify(exactly = 0) { kratos.patchIdentity(any(), any(), any()) }
        coVerify(exactly = 0) { radar.updateUser(any(), any(), any()) }
        coVerify(exactly = 0) { radar.updateParticipant(any(), any(), any()) }
    }

    private fun app(
        ketoUrl: String,
        serviceClients: List<String> = listOf("delegate-api"),
    ) = object : JerseyTest() {
        override fun configure(): ResourceConfig {
            forceSet(TestProperties.CONTAINER_PORT, "0")
            return userServiceApp(jwks.config(ketoUrl, serviceClients)) {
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
              location: $RADAR_OPL_URL
            limit:
              max_read_depth: 10
            serve:
              read: { host: 0.0.0.0, port: 4466 }
              write: { host: 0.0.0.0, port: 4467 }
            """.trimIndent()

        fun radarUser(
            login: String,
            identity: String,
            project: String? = null,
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
            project = project?.let { RadarProject(it.removePrefix("p").toLong(), it) },
        )

        fun researcher(
            id: String,
            login: String,
            vararg roles: String,
        ) = identity(
            id,
            "researcher",
            KratosTraits("$login@example.org"),
            KratosMetadataPublic(roles = roles.toList(), mpLogin = login),
        )

        /** [login] is what MP wrote (metadata_public.mp_login); traits carry [traitsLogin] in each of [projects]. */
        fun participant(
            id: String,
            login: String?,
            vararg projects: String,
            traitsLogin: String? = login,
            roles: List<String> = emptyList(),
        ) = identity(
            id,
            "subject",
            KratosTraits("${login ?: id}@example.org", projects.map { KratosProject(it, null, traitsLogin ?: id) }),
            login?.let { KratosMetadataPublic(roles = roles, mpLogin = it) },
        )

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
            metadataPublic = metadataPublic,
            metadataAdmin = buildJsonObject { put("note", "admin-only") },
            createdAt = "",
            updatedAt = "",
            organizationId = null,
        )
    }
}
