package org.radarbase.delegate.inject

import jakarta.annotation.Priority
import jakarta.inject.Singleton
import jakarta.ws.rs.WebApplicationException
import jakarta.ws.rs.core.Response
import jakarta.ws.rs.ext.ExceptionMapper
import org.slf4j.LoggerFactory

/**
 * Replaces radar-jersey's mapper, which logs every 4xx at ERROR with the full URL: callers' mistakes and denials are
 * routine (and anonymous callers could flood the log, R76). Logs the status only: 4xx at DEBUG, 5xx at WARN.
 */
@Singleton
@Priority(1)
class QuietWebApplicationExceptionMapper : ExceptionMapper<WebApplicationException> {
    override fun toResponse(exception: WebApplicationException): Response {
        val response = exception.response
        if (response.status >= 500) {
            logger.warn("request_failed status={}", response.status)
        } else {
            logger.debug("request_refused status={}", response.status)
        }
        return response
    }

    private companion object {
        private val logger = LoggerFactory.getLogger(QuietWebApplicationExceptionMapper::class.java)
    }
}
