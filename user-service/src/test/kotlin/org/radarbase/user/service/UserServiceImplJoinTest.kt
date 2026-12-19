package org.radarbase.user.service

import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.radarbase.user.client.KratosClient
import org.radarbase.user.client.RadarClient
import org.radarbase.user.model.KratosMetadataPublic
import org.radarbase.user.model.KratosTraits
import org.radarbase.user.model.KratosUser
import org.radarbase.user.model.RadarUser

/** Lists join MP and Kratos by identity id or metadata_public.mp_login only (R39). */
class UserServiceImplJoinTest {
    private val kratosClient: KratosClient = mockk()
    private val radarClient: RadarClient = mockk()
    private val userService = UserServiceImpl(kratosClient, radarClient)

    private fun mp(
        login: String,
        identity: String? = null,
        externalId: String? = null,
    ) = RadarUser(1, null, externalId, "ACTIVATED", null, null, "", null, emptyList(), emptyList(), emptyMap(), login, identity)

    private fun kratos(
        id: String,
        email: String,
        mpLogin: String? = null,
    ) = KratosUser(
        id = id,
        schemaId = "subject",
        schemaUrl = "",
        state = "active",
        traits = KratosTraits(email),
        metadataPublic = mpLogin?.let { KratosMetadataPublic(mpLogin = it) },
        metadataAdmin = null,
        createdAt = "",
        updatedAt = "",
        organizationId = null,
    )

    @Test
    fun `identities are joined by id or mp_login, never by email`() =
        runBlocking {
            coEvery { radarClient.getParticipants("p1") } returns
                listOf(
                    mp("a", identity = "k-a"),
                    mp("b"),
                    // Another person's address as login or external id must not attach their identity.
                    mp("victim@example.org"),
                    mp("c", externalId = "victim@example.org"),
                )
            coEvery { kratosClient.getIdentities() } returns
                listOf(kratos("k-a", "a@example.org"), kratos("k-b", "b@example.org", mpLogin = "b"), kratos("k-v", "victim@example.org"))

            val joined = userService.getParticipants("p1").associate { it.radarMpId to it.kratosInfo?.id }
            assertEquals("k-a", joined["a"])
            assertEquals("k-b", joined["b"])
            assertNull(joined["victim@example.org"])
            assertNull(joined["c"])
        }
}
