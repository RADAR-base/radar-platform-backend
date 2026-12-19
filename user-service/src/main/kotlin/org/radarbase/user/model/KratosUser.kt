package org.radarbase.user.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject

@Serializable
data class KratosUser(
    @SerialName("id") val id: String,
    @SerialName("schema_id") val schemaId: String,
    @SerialName("schema_url") val schemaUrl: String,
    @SerialName("state") val state: String,
    @SerialName("state_changed_at") val stateChangedAt: String? = null,
    @SerialName("traits") val traits: KratosTraits,
    // Kratos omits both for identities without credentials.
    @SerialName("verifiable_addresses") val verifiableAddresses: List<KratosVerifiableAddress> = emptyList(),
    @SerialName("recovery_addresses") val recoveryAddresses: List<KratosRecoveryAddress> = emptyList(),
    @SerialName("metadata_public") val metadataPublic: KratosMetadataPublic? = null,
    @SerialName("metadata_admin") val metadataAdmin: JsonObject? = null,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
    @SerialName("organization_id") val organizationId: String? = null,
) {
    /** What a caller acting in [project] may see: that project's traits entry and roles, no metadata_admin. */
    fun visibleIn(project: String) =
        copy(
            traits = traits.copy(projects = traits.projects.filter { it.id == project }),
            metadataPublic =
                metadataPublic?.let {
                    KratosMetadataPublic(
                        roles =
                            it.roles.filter {
                                    r ->
                                r.startsWith("$project:")
                            },
                        mpLogin = it.mpLogin,
                    )
                },
            metadataAdmin = null,
        )
}

@Serializable
data class KratosTraits(
    @SerialName("email") val email: String?,
    @SerialName("projects") val projects: List<KratosProject> = emptyList(),
)

@Serializable
data class KratosProject(
    @SerialName("id") val id: String?,
    @SerialName("name") val name: String?,
    @SerialName("userId") val userId: String,
    @SerialName("consent") val consent: JsonObject? = null,
    @SerialName("additional") val additional: JsonObject? = null,
    @SerialName("eligibility") val eligibility: JsonObject? = null,
)

@Serializable
data class KratosVerifiableAddress(
    @SerialName("id") val id: String,
    @SerialName("value") val value: String,
    @SerialName("verified") val verified: Boolean,
    @SerialName("via") val via: String,
    @SerialName("status") val status: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class KratosRecoveryAddress(
    @SerialName("id") val id: String,
    @SerialName("value") val value: String,
    @SerialName("via") val via: String,
    @SerialName("created_at") val createdAt: String,
    @SerialName("updated_at") val updatedAt: String,
)

@Serializable
data class KratosMetadataPublic(
    @SerialName("roles") val roles: List<String> = emptyList(),
    @SerialName("scope") val scope: List<String> = emptyList(),
    // Written only by MP: the MP login (Keto subject) of the identity. Traits are user-editable; this is not.
    @SerialName("mp_login") val mpLogin: String? = null,
    @SerialName("authorities") val authorities: List<String> = emptyList(),
)

@Serializable
data class KratosStudyData(
    @SerialName("id") val id: String,
    @SerialName("name") val name: String,
    @SerialName("time") val time: Long,
    @SerialName("answers") val answers: Map<String, String>,
    @SerialName("version") val version: String,
)
