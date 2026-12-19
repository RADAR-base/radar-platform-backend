package org.radarbase.user.model

import kotlinx.serialization.Serializable

@Serializable
// MP's SubjectDTO, or its UserDTO, which has none of the subject fields (status, enrollment, sources...).
data class RadarUser(
    val id: Long,
    val externalLink: String? = null,
    val externalId: String? = null,
    val status: String? = null,
    val group: String? = null,
    val dateOfBirth: String? = null,
    val enrollmentDate: String? = null,
    val personName: String? = null,
    // No default: missing role data must fail the call, never read as "no roles" (R34, R49).
    val roles: List<RadarRole>,
    val sources: List<RadarSource> = emptyList(),
    val attributes: Map<String, String> = emptyMap(),
    val login: String,
    val identity: String? = null,
    val project: RadarProject? = null,
)

@Serializable
data class RadarProject(
    val id: Long,
    val projectName: String,
    val description: String? = null,
    val organization: RadarOrganization? = null,
    val organizationName: String? = null,
    val location: String? = null,
    val sourceTypes: List<RadarSourceType> = emptyList(),
    val attributes: Map<String, String> = emptyMap(),
    val groups: List<RadarProjectGroup> = emptyList(),
)

@Serializable
data class RadarOrganization(
    val id: Long,
    val name: String,
    val description: String? = null,
    val location: String? = null,
    val projects: List<RadarProject> = emptyList(),
)

@Serializable
data class RadarSourceType(
    val id: Long,
    val producer: String,
    val model: String,
    val catalogVersion: String,
    val sourceTypeScope: String? = null,
    val canRegisterDynamically: Boolean? = null,
)

@Serializable
data class RadarProjectGroup(
    val name: String,
)

@Serializable
data class RadarRole(
    val id: Long? = null,
    // Null for global (SYS_ADMIN) and organization roles.
    val projectId: Long? = null,
    val projectName: String? = null,
    val organizationName: String? = null,
    val authorityName: String,
)

@Serializable
data class RadarSource(
    val id: Long,
    val sourceTypeId: Long,
    val sourceTypeProducer: String,
    val sourceTypeModel: String,
    val sourceTypeCatalogVersion: String,
    val expectedSourceName: String?,
    val sourceId: String,
    val sourceName: String,
    val attributes: Map<String, String>,
    val assigned: Boolean,
)
