package org.radarbase.user.resource

import com.fasterxml.jackson.core.JsonProcessingException
import jakarta.inject.Singleton
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.ContainerResponseContext
import jakarta.ws.rs.container.ContainerResponseFilter
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.core.UriInfo
import jakarta.ws.rs.ext.ExceptionMapper
import jakarta.ws.rs.ext.Provider
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.glassfish.jersey.server.ExtendedUriInfo
import org.radarbase.jersey.exception.HttpApplicationException
import org.slf4j.LoggerFactory

/**
 * The route a request matched, with its parameters unfilled (`/user-service/project/{projectId}/user/email/{email}`):
 * paths carry emails, and logs carry ids only (R40). radar-jersey's response logger and exception mappers log
 * the path, so user-service registers these instead.
 */
internal fun UriInfo.route(): String =
    (this as? ExtendedUriInfo)
        ?.matchedTemplates
        ?.reversed()
        ?.joinToString("") { it.template }
        ?.ifEmpty { null }
        ?: "<unmatched>"

@Provider
@Singleton
class IdOnlyRequestLogger : ContainerResponseFilter {
    override fun filter(
        request: ContainerRequestContext,
        response: ContainerResponseContext,
    ) {
        val route = request.uriInfo.route()
        if (route == "/health" && response.status == 200) {
            logger.debug("[{}] {} {}", response.status, request.method, route)
        } else {
            logger.info("[{}] {} {}", response.status, request.method, route)
        }
    }

    companion object {
        private val logger = LoggerFactory.getLogger(IdOnlyRequestLogger::class.java)
    }
}

/** Every error as `{"error","error_description"}`; logs the route and the exception type, never messages. */
@Provider
@Singleton
class IdOnlyExceptionMapper(
    @Context private val uriInfo: UriInfo,
) : ExceptionMapper<Throwable> {
    override fun toResponse(exception: Throwable): Response {
        val (status, code, description) =
            when (exception) {
                is WebApplicationException ->
                    Triple(exception.response.status, "http_error", exception.message ?: "HTTP ${exception.response.status}")
                is HttpApplicationException -> Triple(exception.status, exception.code, exception.detailedMessage ?: exception.code)
                is JsonProcessingException -> Triple(400, "json_processing", "Invalid JSON body")
                else -> Triple(500, "unknown", "Unknown exception.")
            }
        if (status >= 500) {
            logger.error("[{}] {} error={}", status, uriInfo.route(), exception.javaClass.name)
        } else {
            logger.info("[{}] {} error={}", status, uriInfo.route(), exception.javaClass.simpleName)
        }
        val body =
            buildJsonObject {
                put("error", code)
                put("error_description", if (status >= 500 && exception !is WebApplicationException) "Unknown exception." else description)
            }
        return Response.status(status).type(MediaType.APPLICATION_JSON).entity(body.toString()).build()
    }

    companion object {
        private val logger = LoggerFactory.getLogger(IdOnlyExceptionMapper::class.java)
    }
}
