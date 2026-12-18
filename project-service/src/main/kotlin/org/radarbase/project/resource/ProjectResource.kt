package org.radarbase.project.resource

import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.container.AsyncResponse
import jakarta.ws.rs.container.Suspended
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.radarbase.jersey.service.AsyncCoroutineService
import org.radarbase.project.model.CreateGroupRequest
import org.radarbase.project.model.CreateOrganizationRequest
import org.radarbase.project.model.CreateProjectRequest
import org.radarbase.project.model.ProjectStatusRequest
import org.radarbase.project.service.ProjectService
import kotlin.time.Duration.Companion.seconds

/**
 * Only delegate-api calls this service (R75: Oathkeeper's id_token for its client, see the enhancer), after its own
 * Keto check; MP is called as project-service. MP failures are 503 (the exception mapper), unknown ids 404.
 */
@Path("/project-service")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Singleton
class ProjectResource
    @Inject
    constructor(
        private val projectService: ProjectService,
        private val asyncCoroutineService: AsyncCoroutineService,
    ) {
        private val timeout = 10.seconds

        @GET
        @Path("/projects")
        fun getProjects(
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) { projectService.getProjects() }

        @GET
        @Path("/projects/{projectId}")
        fun getProject(
            @PathParam("projectId") projectId: Long,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
            projectService.getProject(projectId) ?: throw NotFoundException()
        }

        @GET
        @Path("/projects/{projectId}/participants")
        fun getProjectParticipants(
            @PathParam("projectId") projectId: Long,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) { projectService.getProjectParticipants(projectId) }

        @GET
        @Path("/projects/{projectId}/participants/{participantId}")
        fun getProjectParticipant(
            @PathParam("projectId") projectId: Long,
            @PathParam("participantId") participantId: String,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
            projectService.getProjectParticipant(projectId, participantId) ?: throw NotFoundException()
        }

        @GET
        @Path("/projects/{projectName}/groups")
        fun listGroups(
            @PathParam("projectName") projectName: String,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) { projectService.listGroups(projectName) }

        @POST
        @Path("/projects/{projectName}/groups")
        fun createGroup(
            @PathParam("projectName") projectName: String,
            createGroupRequest: CreateGroupRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) { projectService.createGroup(projectName, createGroupRequest) }

        @DELETE
        @Path("/projects/{projectName}/groups/{groupName}")
        fun deleteGroup(
            @PathParam("projectName") projectName: String,
            @PathParam("groupName") groupName: String,
            @QueryParam("unlinkSubjects") unlinkSubjects: Boolean?,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
            projectService.deleteGroup(projectName, groupName, unlinkSubjects ?: false)
        }

        @POST
        @Path("/organizations")
        fun createOrganization(
            request: CreateOrganizationRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
            projectService.createOrganization(request)
            Response.status(Response.Status.CREATED).build()
        }

        @GET
        @Path("/organizations/by-name/{name}")
        fun getOrganizationByName(
            @PathParam("name") name: String,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
            projectService.getOrganizationByName(name) ?: throw NotFoundException()
        }

        @POST
        @Path("/projects")
        fun createProject(
            request: CreateProjectRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
            projectService.createProject(request)
            Response.status(Response.Status.CREATED).build()
        }

        @GET
        @Path("/projects/by-name/{projectName}")
        fun getProjectByName(
            @PathParam("projectName") projectName: String,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
            projectService.getProjectByName(projectName) ?: throw NotFoundException()
        }

        @PUT
        @Path("/projects/by-name/{projectName}/status")
        fun updateProjectStatus(
            @PathParam("projectName") projectName: String,
            request: ProjectStatusRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
            if (!projectService.updateProjectStatus(projectName, request.status)) throw NotFoundException()
            Response.noContent().build()
        }

        @GET
        @Path("/projects/by-name/{projectName}/participants/count")
        fun countActiveParticipants(
            @PathParam("projectName") projectName: String,
            @Suspended asyncResponse: AsyncResponse,
        ) = asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) { projectService.countActiveParticipants(projectName) }
    }
