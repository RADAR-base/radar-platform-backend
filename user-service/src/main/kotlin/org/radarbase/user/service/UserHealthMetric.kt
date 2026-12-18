package org.radarbase.user.service

import jakarta.inject.Inject
import org.radarbase.jersey.service.HealthService
import org.radarbase.user.client.KratosClient
import org.radarbase.user.client.RadarClient
import org.slf4j.LoggerFactory

// HK2 needs one @Inject constructor whose parameters it can all supply (no defaulted name).
class UserHealthMetric
    @Inject
    constructor(
        private val kratosClient: KratosClient,
        private val radarClient: RadarClient,
    ) : HealthService.Metric("user-service") {
        private val logger = LoggerFactory.getLogger(UserHealthMetric::class.java)

        override suspend fun computeMetrics(): Map<String, Any> {
            val kratosStatus =
                try {
                    if (kratosClient.checkHealth()) {
                        "connected"
                    } else {
                        "disconnected"
                    }
                } catch (e: Exception) {
                    logger.error("kratos_health_error error={}", e.javaClass.simpleName)
                    "disconnected"
                }

            val radarStatus =
                try {
                    if (radarClient.checkHealth()) {
                        "connected"
                    } else {
                        "disconnected"
                    }
                } catch (e: Exception) {
                    logger.error("mp_health_error error={}", e.javaClass.simpleName)
                    "disconnected"
                }

            return mapOf(
                "status" to "ok",
                "kratos" to kratosStatus,
                "radar" to radarStatus,
                "version" to "1.0.0",
            )
        }

        override suspend fun computeStatus(): HealthService.Status {
            val metrics = computeMetrics()

            return when {
                metrics["kratos"] == "disconnected" || metrics["radar"] == "disconnected" -> {
                    logger.warn(
                        "Service dependencies are not healthy: kratos=${metrics["kratos"]}, radar=${metrics["radar"]}",
                    )
                    HealthService.Status.DOWN
                }

                else -> HealthService.Status.UP
            }
        }
    }
