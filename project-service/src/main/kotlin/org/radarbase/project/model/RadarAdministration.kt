package org.radarbase.project.model

import kotlinx.serialization.Serializable

/** Request body for creating an organization in RADAR. */
@Serializable
data class CreateOrganizationRequest(
    val name: String,
    val description: String,
)

/** Request body for creating a project in RADAR; [status] is a RADAR project status such as `ONGOING`. */
@Serializable
data class CreateProjectRequest(
    val projectName: String,
    val humanReadableProjectName: String,
    val organizationName: String,
    val status: String,
)

/** Request body for changing a project's status. */
@Serializable
data class ProjectStatusRequest(
    val status: String,
)

/** An organization as found by its name. */
@Serializable
data class OrganizationSummary(
    val name: String,
)

/** A project as found by its name. */
@Serializable
data class ProjectSummary(
    val projectName: String,
    val organizationName: String?,
    val status: String?,
)

/** How many participants of a project are active: activated and not removed. */
@Serializable
data class ParticipantCount(
    val active: Int,
)
