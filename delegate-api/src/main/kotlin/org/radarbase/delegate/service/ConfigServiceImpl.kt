package org.radarbase.delegate.service

import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.radarbase.delegate.config.DelegateConfig
import org.slf4j.LoggerFactory

@Singleton
class ConfigServiceImpl
    @Inject
    constructor(
        private val httpClient: HttpClientService,
        private val config: DelegateConfig,
        private val credentials: ClientCredentials,
    ) : ConfigService {
        private val logger = LoggerFactory.getLogger(ConfigServiceImpl::class.java)
        private val baseUrl = config.configService.baseUrl

        /** delegate-api calls this service through Oathkeeper as itself (client credentials), after its own Keto check. */
        private suspend fun token() = credentials.serviceToken()

        override suspend fun getStudyConfig(projectId: String): String {
            logger.debug("Fetching study config for project $projectId")
            return httpClient.getText("$baseUrl/projects/${pathSegment(projectId)}", token())
        }

        override suspend fun getProtocol(projectId: String): String {
            logger.debug("Fetching protocol for project $projectId")
            return httpClient.getText("$baseUrl/projects/${pathSegment(projectId)}/sources/protocol", token())
        }

        override suspend fun getEnrolmentSource(projectId: String): String {
            logger.debug("Fetching enrolment source for project $projectId")
            return httpClient.getText("$baseUrl/projects/${pathSegment(projectId)}/sources/enrolment", token())
        }

        override suspend fun getEnrolmentLanding(projectId: String): String {
            logger.debug("Fetching enrolment landing for project $projectId")
            return httpClient.getText("$baseUrl/projects/${pathSegment(projectId)}/enrolment/landing", token())
        }

        override suspend fun getEnrolmentProtocol(projectId: String): String {
            logger.debug("Fetching enrolment protocol for project $projectId")
            return httpClient.getText("$baseUrl/projects/${pathSegment(projectId)}/enrolment/protocol", token())
        }

        override suspend fun getQuestionnaires(projectId: String): String {
            logger.debug("Fetching questionnaires for project $projectId")
            return httpClient.getText("$baseUrl/projects/${pathSegment(projectId)}/questionnaires", token())
        }

        override suspend fun getQuestionnaire(
            projectId: String,
            questionnaireId: String,
        ): String {
            logger.debug("Fetching questionnaire $questionnaireId for project $projectId")
            return httpClient.getText("$baseUrl/projects/${pathSegment(projectId)}/questionnaires/${pathSegment(questionnaireId)}", token())
        }

        override suspend fun updateStudyConfig(
            projectId: String,
            body: String,
        ): Pair<Int, String> {
            logger.info("PUT config/projects/$projectId -> config-service")
            val result = httpClient.putWithBody("$baseUrl/projects/${pathSegment(projectId)}", body, token())
            logger.info("PUT config/projects/$projectId response: status={}", result.first)
            return result
        }

        override suspend fun updateQuestionnaires(
            projectId: String,
            body: String,
        ): Pair<Int, String> {
            logger.info("PUT config/projects/$projectId/questionnaires -> config-service")
            val result = httpClient.putWithBody("$baseUrl/projects/${pathSegment(projectId)}/questionnaires", body, token())
            logger.info("PUT questionnaires response: status={}", result.first)
            return result
        }

        override suspend fun createQuestionnaire(
            projectId: String,
            body: String,
        ): Pair<Int, String> {
            logger.info("POST config/projects/$projectId/questionnaires -> config-service")
            val result = httpClient.postWithBody("$baseUrl/projects/${pathSegment(projectId)}/questionnaires", body, token())
            logger.info("POST questionnaire response: status={}", result.first)
            return result
        }

        override suspend fun updateQuestionnaire(
            projectId: String,
            questionnaireId: String,
            body: String,
        ): Pair<Int, String> {
            logger.info("PUT config/projects/$projectId/questionnaires/$questionnaireId -> config-service")
            val result =
                httpClient.putWithBody(
                    "$baseUrl/projects/${pathSegment(projectId)}/questionnaires/${pathSegment(questionnaireId)}",
                    body,
                    token(),
                )
            logger.info("PUT questionnaire response: status={}", result.first)
            return result
        }

        override suspend fun deleteQuestionnaire(
            projectId: String,
            questionnaireId: String,
        ): Pair<Int, String> {
            logger.info("DELETE config/projects/$projectId/questionnaires/$questionnaireId -> config-service")
            val result =
                httpClient.delete(
                    "$baseUrl/projects/${pathSegment(projectId)}/questionnaires/${pathSegment(questionnaireId)}",
                    token(),
                )
            logger.info("DELETE questionnaire response: status={}", result.first)
            return result
        }

        override suspend fun updateProtocolSource(
            projectId: String,
            body: String,
        ): Pair<Int, String> {
            logger.info("PUT config/projects/$projectId/sources/protocol -> config-service")
            val result =
                httpClient.putWithBody(
                    "$baseUrl/projects/${pathSegment(projectId)}/sources/protocol",
                    body,
                    token(),
                )
            logger.info("PUT protocol source response: status={}", result.first)
            return result
        }

        override suspend fun updateProtocolBody(
            projectId: String,
            body: String,
        ): Pair<Int, String> {
            logger.info("PUT config/projects/$projectId/protocol -> config-service")
            val result = httpClient.putWithBody("$baseUrl/projects/${pathSegment(projectId)}/protocol", body, token())
            logger.info("PUT protocol body response: status={}", result.first)
            return result
        }

        override suspend fun updateEnrolmentSource(
            projectId: String,
            body: String,
        ): Pair<Int, String> {
            logger.info("PUT config/projects/$projectId/sources/enrolment -> config-service")
            val result =
                httpClient.putWithBody(
                    "$baseUrl/projects/${pathSegment(projectId)}/sources/enrolment",
                    body,
                    token(),
                )
            logger.info("PUT enrolment source response: status={}", result.first)
            return result
        }

        override suspend fun updateEnrolmentLandingBody(
            projectId: String,
            body: String,
        ): Pair<Int, String> {
            logger.info("PUT config/projects/$projectId/enrolment/landing -> config-service")
            val result =
                httpClient.putWithBody(
                    "$baseUrl/projects/${pathSegment(projectId)}/enrolment/landing",
                    body,
                    token(),
                )
            logger.info("PUT enrolment landing response: status={}", result.first)
            return result
        }

        override suspend fun updateEnrolmentProtocolBody(
            projectId: String,
            body: String,
        ): Pair<Int, String> {
            logger.info("PUT config/projects/$projectId/enrolment/protocol -> config-service")
            val result =
                httpClient.putWithBody(
                    "$baseUrl/projects/${pathSegment(projectId)}/enrolment/protocol",
                    body,
                    token(),
                )
            logger.info("PUT enrolment protocol response: status={}", result.first)
            return result
        }
    }
