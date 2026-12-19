package org.radarbase.project.service

import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.radarbase.project.client.RadarProjectClient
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

@Singleton
class ProjectServiceImpl
    @Inject
    constructor(
        private val radarProjectClient: RadarProjectClient,
    ) : ProjectService {
        // TODO: Combine with project data from SEP protocol json on github

        private fun RadarProject.toProject(): Project =
            Project(
                projectId = attributes["External-project-id"] ?: id.toString(),
                name = humanReadableProjectName ?: projectName,
                description = description ?: "",
                status = projectStatus ?: "UNKNOWN",
                startDate = startDate ?: "",
                endDate = endDate ?: "",
                location = location ?: "",
                population =
                    org.radarbase.project.model.Population(
                        ageRange =
                            org.radarbase.project.model.AgeRange(
                                min = 0,
                                max = 0,
                            ),
                        maxParticipants = 0,
                    ),
                domain =
                    org.radarbase.project.model.Domain(
                        area = "",
                        keywords = emptyList(),
                    ),
                eligibility =
                    org.radarbase.project.model.Eligibility(
                        inclusion = emptyList(),
                        exclusion = emptyList(),
                    ),
                design =
                    org.radarbase.project.model.Design(
                        phases = emptyList(),
                        measurements = emptyList(),
                        intervention =
                            org.radarbase.project.model.Intervention(
                                description = "",
                                deliveryModes = emptyList(),
                            ),
                        outcomes =
                            org.radarbase.project.model.Outcomes(
                                primary = emptyList(),
                                secondary = emptyList(),
                            ),
                    ),
                technology =
                    org.radarbase.project.model.Technology(
                        devices = emptyList(),
                        dataTypes = emptyList(),
                        frequency = "",
                        notes = null,
                    ),
                analysis =
                    org.radarbase.project.model.Analysis(
                        features = emptyList(),
                        visualizations = emptyList(),
                    ),
                contact =
                    org.radarbase.project.model.Contact(
                        email = "",
                        resources = emptyList(),
                    ),
            )

        override suspend fun getProjects(): List<Project> = radarProjectClient.getProjects().map { it.toProject() }

        override suspend fun getProject(projectId: Long): Project? = radarProjectClient.getProject(projectId)?.toProject()

        override suspend fun getProjectParticipants(projectId: Long): List<ProjectParticipant> =
            radarProjectClient.getProjectParticipants(projectId)

        override suspend fun getProjectParticipant(
            projectId: Long,
            participantId: String,
        ): ProjectParticipant? = radarProjectClient.getProjectParticipant(projectId, participantId)

        override suspend fun listGroups(projectName: String): List<Group> = radarProjectClient.listGroups(projectName)

        override suspend fun createGroup(
            projectName: String,
            request: CreateGroupRequest,
        ): Group = radarProjectClient.createGroup(projectName, request)

        override suspend fun deleteGroup(
            projectName: String,
            groupName: String,
            unlinkSubjects: Boolean,
        ) = radarProjectClient.deleteGroup(projectName, groupName, unlinkSubjects)

        override suspend fun createOrganization(request: CreateOrganizationRequest) = radarProjectClient.createOrganization(request)

        override suspend fun createProject(request: CreateProjectRequest) = radarProjectClient.createProject(request)

        override suspend fun getProjectByName(projectName: String): ProjectSummary? = radarProjectClient.getProjectByName(projectName)

        override suspend fun getOrganizationByName(name: String): OrganizationSummary? =
            if (radarProjectClient.organizationExists(name)) OrganizationSummary(name) else null

        override suspend fun updateProjectStatus(
            projectName: String,
            status: String,
        ): Boolean = radarProjectClient.updateProjectStatus(projectName, status)

        override suspend fun countActiveParticipants(projectName: String): ParticipantCount =
            ParticipantCount(radarProjectClient.countActiveParticipants(projectName))
    }
