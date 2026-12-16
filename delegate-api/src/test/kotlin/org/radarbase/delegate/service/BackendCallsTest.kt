package org.radarbase.delegate.service

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.radarbase.delegate.config.ConfigServiceConfig
import org.radarbase.delegate.config.DataSourcesServiceConfig
import org.radarbase.delegate.config.DelegateConfig
import org.radarbase.delegate.config.ProjectServiceConfig
import java.net.InetSocketAddress
import java.util.Collections
import java.util.concurrent.Executors

/**
 * R75: project-, config- and data-sources-service are called as delegate-api (its client-credentials token for
 * Oathkeeper's audience), never with the caller's token; ids are one encoded path segment each (R76).
 */
class BackendCallsTest {
    private val seen = Collections.synchronizedList(mutableListOf<String>())
    private val server =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            executor = Executors.newCachedThreadPool()
            createContext("/oauth2/token") { exchange ->
                val form = exchange.requestBody.readAllBytes().decodeToString()
                seen += "token $form"
                val body = """{"access_token":"svc-token","expires_in":3600}""".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            createContext("/") { exchange ->
                seen += "${exchange.requestURI.rawPath} ${exchange.requestHeaders.getFirst("Authorization")}"
                val body = "[]".toByteArray()
                exchange.sendResponseHeaders(200, body.size.toLong())
                exchange.responseBody.use { it.write(body) }
            }
            start()
        }
    private val base = "http://127.0.0.1:${server.address.port}"
    private val config =
        DelegateConfig(
            managementPortal =
                DelegateConfig.ManagementPortalConfig(clientId = "delegate-api", clientSecret = "s", tokenEndpoint = "$base/oauth2/token"),
            projectService = ProjectServiceConfig("$base/project-service"),
            configService = ConfigServiceConfig("$base/config-service"),
            dataSourcesService = DataSourcesServiceConfig("$base/data-sources-service"),
        )
    private val credentials = ClientCredentials(config)
    private val http = HttpClientService()

    @AfterEach
    fun stop() = server.stop(0)

    @Test
    fun backends_get_delegate_apis_own_token() {
        runBlocking {
            ProjectServiceImpl(http, config, credentials).getProjectParticipants("1")
            ConfigServiceImpl(http, config, credentials).getStudyConfig("my study's 2")
            DataSourcesServiceImpl(http, config, credentials).getParticipantSources("p1", "victim?projection=full#")
        }
        assertEquals(
            listOf(
                "token grant_type=client_credentials&audience=platform-backend",
                "/project-service/projects/1/participants Bearer svc-token",
                "/config-service/projects/my%20study%27s%202 Bearer svc-token",
                "/data-sources-service/projects/p1/participants/victim%3Fprojection%3Dfull%23/sources Bearer svc-token",
            ),
            seen.toList(),
        )
    }
}
