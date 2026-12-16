package org.radarbase.delegate.api

import jakarta.inject.Inject
import jakarta.ws.rs.GET
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.container.AsyncResponse
import jakarta.ws.rs.container.Suspended
import jakarta.ws.rs.core.MediaType
import org.radarbase.delegate.service.ManagementPortalClient
import org.radarbase.delegate.service.requireMpId
import org.radarbase.jersey.service.AsyncCoroutineService

/**
 * Whether a study accepts new participants, for SEP UI's join page (spec §8.3). Anonymous; the path segment is the
 * MP project name, which SEP UI uses as its study id.
 *
 * R71: an unknown project and one that does not accept enrolment get the same answer, `acceptingEnrolment: false`
 * and no tags, so the endpoint tells nobody which projects exist. Both are answered from the same MP snapshot, so
 * neither costs an extra MP call. A name MP cannot hold is 400.
 */
@Path("/api/v2/delegate/projects/{projectName}/status")
class ProjectStatusResource {
    @Inject
    lateinit var mp: ManagementPortalClient

    @Inject
    lateinit var asyncService: AsyncCoroutineService

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    fun status(
        @PathParam("projectName") projectName: String,
        @Suspended asyncResponse: AsyncResponse,
    ) {
        requireMpId(projectName)
        asyncService.runAsCoroutine(asyncResponse, DelegateResource.DEADLINE) {
            val project = mp.project(projectName)?.takeIf { it.acceptsEnrolment }
            ProjectStatus(projectName, project != null, project?.tags.orEmpty())
        }
    }

    data class ProjectStatus(
        val projectName: String,
        val acceptingEnrolment: Boolean,
        val tags: List<String>,
    )
}
