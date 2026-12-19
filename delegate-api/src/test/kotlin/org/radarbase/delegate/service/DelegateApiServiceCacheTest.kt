package org.radarbase.delegate.service

import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.radarbase.delegate.model.Participant

/** Spec §8.2: participants were cached under the literal key "projectId", so one project's list served every project. */
class DelegateApiServiceCacheTest {
    private val participants = mockk<ParticipantService>(relaxed = true)
    private val service =
        DelegateApiService(mockk(relaxed = true), mockk(relaxed = true), participants, mockk(relaxed = true), mockk(relaxed = true))

    @Test
    fun participants_cache_is_per_project() {
        coEvery { participants.getParticipants("p1", any()) } returns listOf(participant("a", "p1"))
        coEvery { participants.getParticipants("p2", any()) } returns listOf(participant("b", "p2"))
        runBlocking {
            assertEquals(listOf("a"), service.getParticipants("p1", "t").map { it.id })
            assertEquals(listOf("b"), service.getParticipants("p2", "t").map { it.id })
            assertEquals(listOf("a"), service.getParticipants("p1", "t").map { it.id })
            assertEquals("b", service.getParticipant("p2", "b", "t")?.id)
            assertEquals(null, service.getParticipant("p2", "a", "t"))
        }
        coVerify(exactly = 1) { participants.getParticipants("p1", any()) }
        coVerify(exactly = 1) { participants.getParticipants("p2", any()) }
    }

    @Test
    fun a_write_clears_only_its_projects_cache() {
        coEvery { participants.getParticipants(any(), any()) } returns emptyList()
        runBlocking {
            service.getParticipants("p1", "t")
            service.getParticipants("p2", "t")
            service.createParticipant("p1", """{"email":"e@example.org","projectUserId":"s"}""", "t")
            service.getParticipants("p1", "t")
            service.getParticipants("p2", "t")
        }
        coVerify(exactly = 2) { participants.getParticipants("p1", any()) }
        coVerify(exactly = 1) { participants.getParticipants("p2", any()) }
    }

    @Test
    fun a_slow_fetch_for_one_project_does_not_block_another() {
        // R73: one lock per key; a slow user-service read for p1 used to hold every project's reads.
        val release = CompletableDeferred<Unit>()
        coEvery { participants.getParticipants("p1", any()) } coAnswers {
            release.await()
            emptyList()
        }
        coEvery { participants.getParticipants("p2", any()) } returns listOf(participant("b", "p2"))
        runBlocking {
            val slow = async(Dispatchers.Default) { service.getParticipants("p1", "t") }
            delay(200)
            assertEquals(listOf("b"), withTimeout(2_000) { service.getParticipants("p2", "t") }.map { it.id })
            release.complete(Unit)
            slow.await()
        }
    }

    private fun participant(
        id: String,
        project: String,
    ) = Participant(
        id = id,
        projectId = project,
        name = id,
        email = "$id@example.org",
        status = "ACTIVATED",
        studyGroup = "",
        enrollmentDate = "",
        dateOfBirth = null,
        personName = null,
    )
}
