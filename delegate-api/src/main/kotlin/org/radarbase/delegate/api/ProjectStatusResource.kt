package org.radarbase.delegate.api

import jakarta.inject.Inject
import jakarta.ws.rs.GET
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.core.MediaType
import kotlinx.coroutines.runBlocking
import org.radarbase.delegate.service.ManagementPortalClient

/**
 * Whether a study accepts new participants, for SEP UI's join page (spec §8.3). Anonymous; the path segment is the
 * MP project name, which SEP UI uses as its study id. 404 for no such project; a project that exists but is closed is
 * 200 with `acceptingEnrolment: false`. Says nothing else about the project.
 */
@Path("/api/v2/delegate/projects/{projectName}/status")
class ProjectStatusResource {
    @Inject
    lateinit var mp: ManagementPortalClient

    @GET
    @Produces(MediaType.APPLICATION_JSON)
    fun status(
        @PathParam("projectName") projectName: String,
    ): ProjectStatus {
        val project = runBlocking { mp.project(projectName) } ?: throw NotFoundException()
        return ProjectStatus(project.projectName, project.acceptsEnrolment, project.tags)
    }

    data class ProjectStatus(
        val projectName: String,
        val acceptingEnrolment: Boolean,
        val tags: List<String>,
    )
}
