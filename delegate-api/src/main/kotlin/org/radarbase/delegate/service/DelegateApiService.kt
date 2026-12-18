package org.radarbase.delegate.service

import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.radarbase.delegate.model.Group
import org.radarbase.delegate.model.Participant
import org.radarbase.delegate.model.Project
import org.radarbase.delegate.model.ProjectParticipant
import org.radarbase.delegate.model.User
import org.slf4j.LoggerFactory

/**
 * Calls the platform-backend services for [org.radarbase.delegate.api.DelegateResource], which has already checked
 * Keto for the caller. Project-scoped calls get the project name; caches are per project name, and only hold what
 * any caller allowed on that project may see.
 */
@Singleton
class DelegateApiService
    @Inject
    constructor(
        private val delegateProjectService: ProjectService,
        private val userService: UserService,
        private val participantService: ParticipantService,
        private val configService: ConfigService,
        private val dataSourcesService: DataSourcesService,
    ) {
        private val logger = LoggerFactory.getLogger(DelegateApiService::class.java)
        private val userCache = Cache<List<User>>(10L)
        private val participantCache = Cache<List<Participant>>(10L)

        suspend fun getUsers(
            projectId: String,
            authToken: String?,
        ): List<User> {
            return userCache.withCache(
                cacheKey = "users:$projectId",
                fetchData = { userService.getUsers(projectId, authToken) },
                logMessage = "Returning cached users for project $projectId",
            )
        }

        suspend fun getUser(
            projectId: String,
            userId: String,
            authToken: String?,
        ): User? {
            return getUsers(projectId, authToken).find { it.id == userId }
        }

        suspend fun createUser(
            projectId: String,
            body: String,
            authToken: String?,
        ): Pair<Int, String> {
            val result = userService.createUser(projectId, ForwardedBodies.newUser(body, projectId), authToken)
            userCache.clearCache("users:$projectId")
            return result
        }

        suspend fun updateUser(
            projectId: String,
            userId: String,
            body: String,
            authToken: String?,
        ): Pair<Int, String> {
            val result = userService.updateUser(projectId, userId, ForwardedBodies.update(body), authToken)
            userCache.clearCache("users:$projectId")
            return result
        }

        suspend fun getParticipants(
            projectId: String,
            authToken: String?,
        ): List<Participant> {
            return participantCache.withCache(
                cacheKey = "participants:$projectId",
                fetchData = { participantService.getParticipants(projectId, authToken) },
                logMessage = "Returning cached participants for project $projectId",
            )
        }

        suspend fun getParticipant(
            projectId: String,
            participantId: String,
            authToken: String?,
        ): Participant? {
            return getParticipants(projectId, authToken).find { it.id == participantId }
        }

        suspend fun createParticipant(
            projectId: String,
            body: String,
            authToken: String?,
        ): Pair<Int, String> {
            val result = participantService.createParticipant(projectId, ForwardedBodies.newParticipant(body), authToken)
            participantCache.clearCache("participants:$projectId")
            return result
        }

        suspend fun updateParticipant(
            projectId: String,
            participantId: String,
            body: String,
            authToken: String?,
        ): Pair<Int, String> {
            val result = participantService.updateParticipant(projectId, participantId, ForwardedBodies.update(body), authToken)
            participantCache.clearCache("participants:$projectId")
            return result
        }

        suspend fun getProjects(): List<Project> = delegateProjectService.getProjects()

        suspend fun getProject(projectId: String): Project? = delegateProjectService.getProject(projectId)

        suspend fun getProjectParticipants(projectId: String): List<ProjectParticipant> =
            delegateProjectService.getProjectParticipants(projectId)

        suspend fun getProjectParticipant(
            projectId: String,
            participantId: String,
        ): ProjectParticipant? = delegateProjectService.getProjectParticipant(projectId, participantId)

        suspend fun listGroups(projectName: String): List<Group> {
            return delegateProjectService.listGroups(projectName)
        }

        suspend fun createGroup(
            projectName: String,
            body: String,
        ): Pair<Int, String> {
            return delegateProjectService.createGroup(projectName, body)
        }

        suspend fun deleteGroup(
            projectName: String,
            groupName: String,
            unlinkSubjects: Boolean,
        ): Pair<Int, String> {
            return delegateProjectService.deleteGroup(projectName, groupName, unlinkSubjects)
        }

        suspend fun getStudyConfig(projectId: String): String = configService.getStudyConfig(projectId)

        suspend fun getProtocol(projectId: String): String = configService.getProtocol(projectId)

        suspend fun getEnrolmentSource(projectId: String): String = configService.getEnrolmentSource(projectId)

        suspend fun getEnrolmentLanding(projectId: String): String = configService.getEnrolmentLanding(projectId)

        suspend fun getEnrolmentProtocol(projectId: String): String = configService.getEnrolmentProtocol(projectId)

        suspend fun getQuestionnaires(projectId: String): String = configService.getQuestionnaires(projectId)

        suspend fun getQuestionnaire(
            projectId: String,
            questionnaireId: String,
        ): String = configService.getQuestionnaire(projectId, questionnaireId)

        suspend fun updateStudyConfig(
            projectId: String,
            body: String,
        ): Pair<Int, String> = configService.updateStudyConfig(projectId, body)

        suspend fun updateQuestionnaires(
            projectId: String,
            body: String,
        ): Pair<Int, String> = configService.updateQuestionnaires(projectId, body)

        suspend fun createQuestionnaire(
            projectId: String,
            body: String,
        ): Pair<Int, String> = configService.createQuestionnaire(projectId, body)

        suspend fun updateQuestionnaire(
            projectId: String,
            questionnaireId: String,
            body: String,
        ): Pair<Int, String> = configService.updateQuestionnaire(projectId, questionnaireId, body)

        suspend fun deleteQuestionnaire(
            projectId: String,
            questionnaireId: String,
        ): Pair<Int, String> = configService.deleteQuestionnaire(projectId, questionnaireId)

        suspend fun updateProtocolSource(
            projectId: String,
            body: String,
        ): Pair<Int, String> = configService.updateProtocolSource(projectId, body)

        suspend fun updateProtocolBody(
            projectId: String,
            body: String,
        ): Pair<Int, String> = configService.updateProtocolBody(projectId, body)

        suspend fun updateEnrolmentSource(
            projectId: String,
            body: String,
        ): Pair<Int, String> = configService.updateEnrolmentSource(projectId, body)

        suspend fun updateEnrolmentLandingBody(
            projectId: String,
            body: String,
        ): Pair<Int, String> = configService.updateEnrolmentLandingBody(projectId, body)

        suspend fun updateEnrolmentProtocolBody(
            projectId: String,
            body: String,
        ): Pair<Int, String> = configService.updateEnrolmentProtocolBody(projectId, body)

        suspend fun getSourceCatalog(): String = dataSourcesService.getSourceCatalog()

        suspend fun getParticipantSources(
            projectId: String,
            participantId: String,
        ): String = dataSourcesService.getParticipantSources(projectId, participantId)
    }
