package org.radarbase.delegate.service

import jakarta.inject.Inject
import jakarta.inject.Singleton
import org.radarbase.delegate.config.DelegateConfig
import org.slf4j.LoggerFactory

@Singleton
class DataSourcesServiceImpl
    @Inject
    constructor(
        private val httpClient: HttpClientService,
        private val config: DelegateConfig,
        private val credentials: ClientCredentials,
    ) : DataSourcesService {
        private val logger = LoggerFactory.getLogger(DataSourcesServiceImpl::class.java)
        private val baseUrl = config.dataSourcesService.baseUrl

        /** delegate-api calls this service through Oathkeeper as itself (client credentials), after its own Keto check. */
        private suspend fun token() = credentials.serviceToken()

        override suspend fun getSourceCatalog(): String {
            logger.debug("Fetching source catalog from data-sources-service")
            return httpClient.getText("$baseUrl/sources", token())
        }

        override suspend fun getParticipantSources(
            projectId: String,
            participantId: String,
        ): String {
            logger.debug("Fetching participant sources for project {} and participant {}", projectId, participantId)

            return httpClient.getText(
                "$baseUrl/projects/${pathSegment(projectId)}/participants/${pathSegment(participantId)}/sources",
                token(),
            )
        }
    }
