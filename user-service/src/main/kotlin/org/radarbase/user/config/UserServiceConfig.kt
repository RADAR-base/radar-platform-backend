package org.radarbase.user.config

import jakarta.inject.Singleton
import org.radarbase.jersey.enhancer.EnhancerFactory
import org.radarbase.user.inject.UserJwtEnhancerFactory
import java.net.URI

@Singleton
data class UserServiceConfig(
    val server: ServerConfig = ServerConfig(),
    val serviceAuth: ServiceAuthConfig = ServiceAuthConfig(),
    val kratos: KratosConfig = KratosConfig(),
    val managementPortal: ManagementPortalConfig = ManagementPortalConfig(),
    val logging: LoggingConfig = LoggingConfig(),
    val gateway: GatewayConfig = GatewayConfig(),
    val keto: KetoConfig = KetoConfig(),
    /**
     * Hydra client ids allowed to call the internal routes as a service (client-credentials tokens).
     * Empty: no service may call. Overridden by `USER_SERVICE_SERVICE_CLIENTS` (comma-separated).
     */
    val serviceClients: List<String> = listOf("delegate-api"),
) {
    fun withEnv(env: Map<String, String> = System.getenv()): UserServiceConfig =
        env["USER_SERVICE_SERVICE_CLIENTS"]
            ?.let { value -> copy(serviceClients = value.split(',').map { it.trim() }.filter { it.isNotEmpty() }) }
            ?: this

    val resourceConfig: Class<out EnhancerFactory> = UserJwtEnhancerFactory::class.java

    fun validate() {
        // No committed defaults (R76): the deployment sets user-service's own Hydra client.
        check(serviceAuth.clientId.isNotBlank() && serviceAuth.clientSecret.isNotBlank() && serviceAuth.tokenEndpoint.isNotBlank()) {
            "serviceAuth.clientId, clientSecret and tokenEndpoint are required"
        }
        check(URI(server.baseUri).host != null) { "Invalid baseUri: ${server.baseUri}" }
        check(URI(kratos.baseUrl).host != null) { "Invalid kratosBaseUrl: ${kratos.baseUrl}" }
        check(
            URI(managementPortal.baseUrl).host != null,
        ) { "Invalid managementPortalBaseUrl: ${managementPortal.baseUrl}" }
        check(URI(gateway.jwksUrl).host != null) { "Invalid gateway.jwksUrl: ${gateway.jwksUrl}" }
        check(gateway.issuer.isNotBlank() && gateway.audience.isNotBlank()) { "gateway.issuer and gateway.audience are required" }
        check(URI(keto.readUrl).host != null) { "Invalid keto.readUrl: ${keto.readUrl}" }
    }

    /** Oathkeeper's `id_token` mutator: its JWKS, issuer and the audience it signs for this service. */
    data class GatewayConfig(
        val jwksUrl: String = "",
        val issuer: String = "",
        val audience: String = "user-service",
    )

    data class KetoConfig(
        val readUrl: String = "http://keto-read:4466",
    )

    data class ServerConfig(
        val baseUri: String = "http://0.0.0.0:8081",
        val isJmxEnabled: Boolean = true,
        val requestTimeout: RequestTimeout = RequestTimeout(),
    )

    class RequestTimeout(
        val seconds: Long = 60,
    )

    data class KratosConfig(
        val baseUrl: String = "http://kratos:4434",
        // At most 5 s and 1 retry (GETs only), whatever is set here (R47).
        val timeoutSeconds: Long = 5,
        val maxRetries: Int = 1,
        val endpoints: KratosEndpoints = KratosEndpoints(),
    ) {
        data class KratosEndpoints(
            val identities: String = "/admin/kratos/identities",
            val identity: String = "/admin/kratos/identities/{id}",
            val health: String = "/kratos/health/ready",
            /**
             * API (non-browser) recovery flow init endpoint.
             * For deployments that are reverse-proxied under `/kratos`, this default should work.
             */
            val recoveryApi: String = "/kratos/self-service/recovery/api",
            /**
             * Recovery submit endpoint. The flow id is passed as `?flow=...`.
             */
            val recovery: String = "/kratos/self-service/recovery",
        )
    }

    data class ManagementPortalConfig(
        val baseUrl: String = "http://management-portal:8080",
        // At most 5 s and 1 retry (GETs only), whatever is set here (R47).
        val timeoutSeconds: Long = 5,
        val maxRetries: Int = 1,
        val endpoints: ManagementPortalEndpoints = ManagementPortalEndpoints(),
    ) {
        data class ManagementPortalEndpoints(
            val users: String = "/api/projects/{projectId}/users",
            /**
             * Where researchers are created: upstream MP's `POST /api/users` (R48). The deployed MP fork's
             * per-project endpoint is `/api/projects/{projectId}/users`.
             */
            val createUser: String = "/api/users",
            val participants: String = "/api/projects/{projectId}/subjects",
            val participant: String = "/api/subjects",
            /**
             * This endpoint is normally called by Kratos webhook handlers.
             * When we create identities via the Kratos admin API, that webhook may not fire,
             * so we call this manually to keep Management Portal in sync.
             */
            val kratosSubjectsWebhook: String = "/api/kratos/subjects",
            // Change to below when MP is migrated
            // val kratosSubjectsWebhook: String = "/api/webhook/kratos/subjects",
            val health: String = "/management/health",
        )
    }

    data class LoggingConfig(
        val level: String = "INFO",
        val file: String = "logs/user-service.log",
        val pattern: String = "%d{yyyy-MM-dd HH:mm:ss} [%thread] %-5level %logger{36} - %msg%n",
    )

    data class ServiceAuthConfig(
        val clientId: String = "",
        val clientSecret: String = "",
        val tokenEndpoint: String = "",
        val scope: String? = null,
    )
}
