package org.radarbase.user.api

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.radarbase.gatewayauth.Namespaces
import org.radarbase.user.model.KratosMetadataPublic
import org.radarbase.user.model.RadarRole
import org.radarbase.user.resource.UserResource.Companion.roleScopes

/** Where a target holds roles, as Keto objects (R34): MP's Kratos metadata and MP's own roles, unioned. */
class UserResourceRoleScopesTest {
    private val platform = Namespaces.PLATFORM to Namespaces.PLATFORM_OBJECT

    private fun kratos(
        roles: List<String>,
        authorities: List<String> = emptyList(),
    ) = UserResourceAuthTest.researcher(
        "k",
        "x",
    ).copy(metadataPublic = KratosMetadataPublic(roles = roles, authorities = authorities, mpLogin = "x"))

    @Test
    fun `kratos metadata roles map to project, organization and platform`() {
        assertEquals(
            setOf(Namespaces.PROJECT to "p1", Namespaces.ORGANIZATION to "org1", platform),
            roleScopes(kratos(listOf("p1:ROLE_PROJECT_ADMIN", "org1:ROLE_ORGANIZATION_ADMIN", "ROLE_SYS_ADMIN")), null),
        )
        assertEquals(setOf(platform), roleScopes(kratos(emptyList(), authorities = listOf("ROLE_SYS_ADMIN")), null))
    }

    @Test
    fun `mp roles map to project, organization and platform`() {
        val radar =
            UserResourceAuthTest.radarUser("x", "k").copy(
                roles =
                    listOf(
                        RadarRole(projectId = 2, projectName = "p2", authorityName = "ROLE_PROJECT_ANALYST"),
                        RadarRole(organizationName = "org1", authorityName = "ROLE_ORGANIZATION_ADMIN"),
                        RadarRole(authorityName = "ROLE_SYS_ADMIN"),
                    ),
            )
        assertEquals(setOf(Namespaces.PROJECT to "p2", Namespaces.ORGANIZATION to "org1", platform), roleScopes(null, radar))
    }

    @Test
    fun `participant roles only, for participants`() {
        val radar =
            UserResourceAuthTest.radarUser(
                "x",
                "k",
            ).copy(roles = listOf(RadarRole(projectName = "p3", authorityName = "ROLE_PARTICIPANT")))
        assertEquals(
            setOf(Namespaces.PROJECT to "p1", Namespaces.PROJECT to "p3"),
            roleScopes(
                kratos(listOf("p1:ROLE_PARTICIPANT", "p2:ROLE_INACTIVE_PARTICIPANT", "p4:ROLE_PROJECT_ADMIN")),
                radar,
                participantOnly = true,
            ),
        )
    }
}
