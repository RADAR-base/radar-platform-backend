package org.radarbase.delegate.service

import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.radarbase.delegate.config.DelegateConfig
import org.radarbase.delegate.model.Group
import org.radarbase.delegate.model.Project
import org.radarbase.delegate.model.ProjectParticipant
import org.slf4j.LoggerFactory

@Singleton
class ProjectServiceImpl
    @Inject
    constructor(
        private val httpClient: HttpClientService,
        private val config: DelegateConfig,
        private val credentials: ClientCredentials,
    ) : ProjectService {
        private val logger = LoggerFactory.getLogger(ProjectServiceImpl::class.java)
        private val baseUrl = config.projectService.baseUrl

        /** delegate-api calls this service through Oathkeeper as itself (client credentials), after its own Keto check. */
        private suspend fun token() = credentials.serviceToken()

        override suspend fun getProjects(): List<Project> {
            logger.debug("Fetching all projects")
            return httpClient.getJson("$baseUrl/projects", token())
        }

        override suspend fun getProject(projectId: String): Project? {
            logger.debug("Fetching project $projectId")
            return httpClient.getJson("$baseUrl/projects/${pathSegment(projectId)}", token())
        }

        override suspend fun getProjectParticipants(projectId: String): List<ProjectParticipant> {
            logger.debug("Fetching participants for project $projectId")
            return httpClient.getJson("$baseUrl/projects/${pathSegment(projectId)}/participants", token())
        }

        override suspend fun getProjectParticipant(
            projectId: String,
            participantId: String,
        ): ProjectParticipant? {
            logger.debug("Fetching participant $participantId for project $projectId")
            return httpClient.getJson("$baseUrl/projects/${pathSegment(projectId)}/participants/${pathSegment(participantId)}", token())
        }

        override suspend fun listGroups(projectName: String): List<Group> {
            logger.debug("Listing groups for project $projectName")
            return httpClient.getJson("$baseUrl/projects/${pathSegment(projectName)}/groups", token())
        }

        override suspend fun createGroup(
            projectName: String,
            body: String,
        ): Pair<Int, String> {
            logger.debug("Creating group for project $projectName")
            return httpClient.postWithBody("$baseUrl/projects/${pathSegment(projectName)}/groups", body, token())
        }

        override suspend fun deleteGroup(
            projectName: String,
            groupName: String,
            unlinkSubjects: Boolean,
        ): Pair<Int, String> {
            logger.debug("Deleting group $groupName for project $projectName")
            val url =
                if (unlinkSubjects) {
                    "$baseUrl/projects/${pathSegment(projectName)}/groups/${pathSegment(groupName)}?unlinkSubjects=true"
                } else {
                    "$baseUrl/projects/${pathSegment(projectName)}/groups/${pathSegment(groupName)}"
                }
            return httpClient.delete(url, token())
        }
    }
