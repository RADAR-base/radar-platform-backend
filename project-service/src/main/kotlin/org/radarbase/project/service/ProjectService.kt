package org.radarbase.project.service

import org.radarbase.project.model.CreateGroupRequest
import org.radarbase.project.model.CreateOrganizationRequest
import org.radarbase.project.model.CreateProjectRequest
import org.radarbase.project.model.Group
import org.radarbase.project.model.ParticipantCount
import org.radarbase.project.model.Project
import org.radarbase.project.model.ProjectParticipant
import org.radarbase.project.model.OrganizationSummary
import org.radarbase.project.model.ProjectSummary
import org.radarbase.project.model.RadarProject

interface ProjectService {
    suspend fun getProjects(): List<Project>

    suspend fun getProject(projectId: Long): Project?

    suspend fun getProjectParticipants(projectId: Long): List<ProjectParticipant>

    suspend fun getProjectParticipant(
        projectId: Long,
        participantId: String,
    ): ProjectParticipant?

    suspend fun listGroups(projectName: String): List<Group>

    suspend fun createGroup(
        projectName: String,
        request: CreateGroupRequest,
    ): Group

    suspend fun deleteGroup(
        projectName: String,
        groupName: String,
        unlinkSubjects: Boolean = false,
    )

    suspend fun createOrganization(request: CreateOrganizationRequest)

    suspend fun createProject(request: CreateProjectRequest)

    suspend fun getProjectByName(projectName: String): ProjectSummary?

    /** @return null when the organization does not exist. */
    suspend fun getOrganizationByName(name: String): OrganizationSummary?

    /** @return false when the project does not exist. */
    suspend fun updateProjectStatus(
        projectName: String,
        status: String,
    ): Boolean

    suspend fun countActiveParticipants(projectName: String): ParticipantCount
}

data class CombinedProject(
    val id: String,
    val radarInfo: RadarProject,
    val project: Project,
)
