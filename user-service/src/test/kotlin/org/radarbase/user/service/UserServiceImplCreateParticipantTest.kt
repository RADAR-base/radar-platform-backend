package org.radarbase.user.service

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.radarbase.user.client.KratosClient
import org.radarbase.user.client.RadarClient
import org.radarbase.user.model.CreateParticipantRequest
import org.radarbase.user.model.KratosCreateIdentityRequest
import org.radarbase.user.model.KratosProject
import org.radarbase.user.model.KratosSubjectWebhookDTO
import org.radarbase.user.model.KratosTraits
import org.radarbase.user.model.KratosUser

class UserServiceImplCreateParticipantTest {
    private val kratosClient: KratosClient = mockk()
    private val radarClient: RadarClient = mockk()
    private val userService = UserServiceImpl(kratosClient, radarClient)

    @Test
    fun `createParticipant creates kratos identity then calls webhook`() =
        runBlocking {
            val projectId = "test-project"
            val request =
                CreateParticipantRequest(
                    email = "participant@test.com",
                    projectUserId = "subject-login-123",
                    state = "active",
                )

            val createdIdentity =
                KratosUser(
                    id = "kratos-id-1",
                    schemaId = "subject",
                    schemaUrl = "http://kratos/schemas/subject",
                    state = "active",
                    stateChangedAt = null,
                    // Kratos echoes the traits it was given, projects included.
                    traits = KratosTraits(email = request.email, projects = listOf(KratosProject(projectId, null, request.projectUserId))),
                    metadataPublic = null,
                    metadataAdmin = null,
                    createdAt = "2024-01-01T00:00:00Z",
                    updatedAt = "2024-01-01T00:00:00Z",
                    organizationId = null,
                )

            val capturedCreateReq = slot<KratosCreateIdentityRequest>()
            coEvery { kratosClient.createIdentity(capture(capturedCreateReq)) } returns createdIdentity
            coEvery { radarClient.callKratosSubjectsWebhook(any()) } returns true
            coEvery { radarClient.getParticipant(projectId, request.projectUserId) } returns null

            val result = userService.createParticipant(projectId, request)

            assertEquals(createdIdentity.id, result.id)
            assertEquals(projectId, result.projectId)
            assertEquals(request.email, result.email)

            assertEquals("subject", capturedCreateReq.captured.schemaId)
            assertEquals(request.email, capturedCreateReq.captured.traits.email)
            assertEquals(request.state, capturedCreateReq.captured.state)
            assertEquals(null, capturedCreateReq.captured.metadataPublic)
            assertEquals(
                projectId,
                capturedCreateReq.captured.traits.projects
                    .first()
                    .id,
            )
            assertEquals(
                request.projectUserId,
                capturedCreateReq.captured.traits.projects
                    .first()
                    .userId,
            )

            coVerify(exactly = 1) { radarClient.callKratosSubjectsWebhook(any<KratosSubjectWebhookDTO>()) }
        }

    /**
     * T12 carry: a failed MP webhook left a Kratos identity without an MP subject (only logged), which blocks a
     * retry (409 on the email). Now the identity is removed and the call is a 503, unless MP has the subject anyway.
     */
    @Test
    fun `webhook failure removes the orphan identity and is 503`() {
        coEvery { kratosClient.createIdentity(any()) } returns identity
        coEvery { radarClient.callKratosSubjectsWebhook(any()) } returns false
        coEvery { radarClient.getParticipant("p1", "s1") } returns null
        coEvery { kratosClient.deleteIdentity("kratos-id-1") } returns Unit
        assertThrows<ServiceUnavailableException> {
            runBlocking { userService.createParticipant("p1", CreateParticipantRequest(email = "e@example.org", projectUserId = "s1")) }
        }
        coVerify(exactly = 1) { kratosClient.deleteIdentity("kratos-id-1") }
    }

    @Test
    fun `webhook failure with the subject already in MP keeps the identity`() {
        coEvery { kratosClient.createIdentity(any()) } returns identity
        coEvery { radarClient.callKratosSubjectsWebhook(any()) } returns false
        coEvery { radarClient.getParticipant("p1", "s1") } returns
            mockk(relaxed = true) {
                every { this@mockk.identity } returns "kratos-id-1"
                every { project?.projectName } returns "p1"
            }
        val result =
            runBlocking { userService.createParticipant("p1", CreateParticipantRequest(email = "e@example.org", projectUserId = "s1")) }
        assertEquals("kratos-id-1", result.id)
        coVerify(exactly = 0) { kratosClient.deleteIdentity(any()) }
    }

    private val identity =
        KratosUser(
            id = "kratos-id-1",
            schemaId = "subject",
            schemaUrl = "http://kratos/schemas/subject",
            state = "active",
            stateChangedAt = null,
            traits = KratosTraits(email = "e@example.org", projects = listOf(KratosProject("p1", null, "s1"))),
            metadataPublic = null,
            metadataAdmin = null,
            createdAt = "2024-01-01T00:00:00Z",
            updatedAt = "2024-01-01T00:00:00Z",
            organizationId = null,
        )
}
