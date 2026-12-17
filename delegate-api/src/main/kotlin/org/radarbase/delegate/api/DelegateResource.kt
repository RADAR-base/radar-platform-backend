package org.radarbase.delegate.api

import jakarta.inject.Inject
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.container.AsyncResponse
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.Suspended
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.radarbase.delegate.model.Project
import org.radarbase.delegate.service.DelegateApiService
import org.radarbase.delegate.service.DelegateHealthMetric
import org.radarbase.delegate.service.ManagementPortalClient
import org.radarbase.delegate.service.MpProject
import org.radarbase.delegate.service.requireMpId
import org.radarbase.gatewayauth.GatewayAuthFilter
import org.radarbase.gatewayauth.GatewayIdentity
import org.radarbase.gatewayauth.KetoChecker
import org.radarbase.gatewayauth.Namespaces
import org.radarbase.gatewayauth.Permits
import org.radarbase.jersey.service.AsyncCoroutineService
import kotlin.time.Duration.Companion.seconds

/**
 * Every route but health needs the caller's Oathkeeper id_token ([GatewayAuthFilter]) and, when it is about a
 * project, a Keto permit on `Project:{name}` (spec §8.2): `USER_*` for researchers, `SUBJECT_*` for participants,
 * `PROJECT_READ`/`PROJECT_UPDATE` otherwise. SYS_ADMINs pass every check ([KetoChecker] asks `Platform:radar` first).
 * Clients (client-credentials tokens) are checked in Keto as `client:<id>` like anyone else: no route skips Keto.
 *
 * - The project comes from the `projectId` query parameter or the path. An all-digit value is MP's numeric project
 *   id; anything else is the name, and must be one MP could hold (else 400).
 * - Unknown and inaccessible projects are the same 403; only callers Keto allows learn that a project does not
 *   exist (404), so SYS_ADMINs and nobody else (R58, R70).
 * - Participant routes also need the participant in the path project (R72).
 * - Requests run as coroutines with a [DEADLINE]: no worker thread waits on a downstream, and a caller that waits
 *   longer gets 503.
 *
 * Calls to user-service go through Oathkeeper with the caller's own Hydra token, which Oathkeeper forwards here in
 * [FORWARDED_TOKEN]; it checks the caller again, the participant routes included. The other services are called
 * through Oathkeeper as delegate-api itself.
 */
@Path("/api/v2/delegate")
class DelegateResource {
    @Inject
    lateinit var healthMetric: DelegateHealthMetric

    @Inject
    lateinit var apiService: DelegateApiService

    @Inject
    lateinit var keto: KetoChecker

    @Inject
    lateinit var mp: ManagementPortalClient

    @Inject
    lateinit var asyncService: AsyncCoroutineService

    @Context
    lateinit var request: ContainerRequestContext

    @GET
    @Path("/health")
    @Produces(MediaType.APPLICATION_JSON)
    fun healthCheck(): Response = Response.ok(runBlocking { healthMetric.computeMetrics() }).build()

    @GET
    @Path("/health/status")
    @Produces(MediaType.APPLICATION_JSON)
    fun healthStatus(): Response = Response.ok(runBlocking { healthMetric.computeStatus() }).build()

    @GET
    @Path("/users")
    @Produces(MediaType.APPLICATION_JSON)
    fun users(
        @QueryParam("projectId") projectId: String?,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        apiService.getUsers(requireProject(projectId, Permits.USER_READ).projectName, token)
    }

    @GET
    @Path("/users/{userId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun user(
        @QueryParam("projectId") projectId: String?,
        @PathParam("userId") userId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        apiService.getUser(requireProject(projectId, Permits.USER_READ).projectName, userId, token) ?: throw NotFoundException()
    }

    @POST
    @Path("/users")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun createUser(
        @QueryParam("projectId") projectId: String?,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.createUser(requireProject(projectId, Permits.USER_CREATE).projectName, body, token))
    }

    @PUT
    @Path("/users/{userId}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateUser(
        @QueryParam("projectId") projectId: String?,
        @PathParam("userId") userId: String,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.updateUser(requireProject(projectId, Permits.USER_UPDATE).projectName, userId, body, token))
    }

    @GET
    @Path("/participants")
    @Produces(MediaType.APPLICATION_JSON)
    fun participants(
        @QueryParam("projectId") projectId: String?,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        apiService.getParticipants(requireProject(projectId, Permits.SUBJECT_READ).projectName, token)
    }

    /** Looked up in the project's own participant list, so only a participant of that project is found. */
    @GET
    @Path("/participants/{participantId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun participant(
        @QueryParam("projectId") projectId: String?,
        @PathParam("participantId") participantId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        val project = requireProject(projectId, Permits.SUBJECT_READ).projectName
        apiService.getParticipant(project, participantId, token) ?: throw NotFoundException()
    }

    @POST
    @Path("/participants")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun createParticipant(
        @QueryParam("projectId") projectId: String?,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.createParticipant(requireProject(projectId, Permits.SUBJECT_CREATE).projectName, body, token))
    }

    /** user-service checks the participant itself (`Subject:{login}` and its project) on the caller's token. */
    @PUT
    @Path("/participants/{participantId}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateParticipant(
        @QueryParam("projectId") projectId: String?,
        @PathParam("participantId") participantId: String,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        val project = requireProject(projectId, Permits.SUBJECT_UPDATE).projectName
        forward(apiService.updateParticipant(project, participantId, body, token))
    }

    @GET
    @Path("/projects")
    @Produces(MediaType.APPLICATION_JSON)
    fun projects(
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        readable(apiService.getProjects())
    }

    // project-service takes MP's numeric project id.
    @GET
    @Path("/projects/{projectId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun project(
        @PathParam("projectId") projectId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        apiService.getProject(requireProject(projectId, Permits.PROJECT_READ).id.toString()) ?: throw NotFoundException()
    }

    @GET
    @Path("/projects/{projectId}/participants")
    @Produces(MediaType.APPLICATION_JSON)
    fun projectParticipants(
        @PathParam("projectId") projectId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        apiService.getProjectParticipants(requireProject(projectId, Permits.SUBJECT_READ).id.toString())
    }

    @GET
    @Path("/projects/{projectId}/participants/{participantId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun projectParticipant(
        @PathParam("projectId") projectId: String,
        @PathParam("participantId") participantId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        val project = requireParticipant(projectId, participantId, Permits.SUBJECT_READ)
        apiService.getProjectParticipant(project.id.toString(), participantId) ?: throw NotFoundException()
    }

    @GET
    @Path("/projects/{projectName}/groups")
    @Produces(MediaType.APPLICATION_JSON)
    fun listGroups(
        @PathParam("projectName") projectName: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        apiService.listGroups(requireProject(projectName, Permits.PROJECT_READ).projectName)
    }

    @POST
    @Path("/projects/{projectName}/groups")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun createGroup(
        @PathParam("projectName") projectName: String,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.createGroup(requireProject(projectName, Permits.PROJECT_UPDATE).projectName, body))
    }

    @DELETE
    @Path("/projects/{projectName}/groups/{groupName}")
    @Produces(MediaType.APPLICATION_JSON)
    fun deleteGroup(
        @PathParam("projectName") projectName: String,
        @PathParam("groupName") groupName: String,
        @QueryParam("unlinkSubjects") unlinkSubjects: Boolean?,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        val project = requireProject(projectName, Permits.PROJECT_UPDATE).projectName
        forward(apiService.deleteGroup(project, groupName, unlinkSubjects ?: false))
    }

    @GET
    @Path("/sources")
    @Produces(MediaType.APPLICATION_JSON)
    fun sourceCatalog(
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        json(apiService.getSourceCatalog())
    }

    @GET
    @Path("/sources/projects/{projectId}/participants/{participantId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun participantSources(
        @PathParam("projectId") projectId: String,
        @PathParam("participantId") participantId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        val project = requireParticipant(projectId, participantId, Permits.SUBJECT_READ)
        json(apiService.getParticipantSources(project.projectName, participantId))
    }

    @GET
    @Path("/config/projects/{projectId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyConfig(
        @PathParam("projectId") projectId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        json(apiService.getStudyConfig(requireProject(projectId, Permits.PROJECT_READ).projectName))
    }

    @GET
    @Path("/config/projects/{projectId}/protocol")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyProtocol(
        @PathParam("projectId") projectId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        json(apiService.getProtocol(requireProject(projectId, Permits.PROJECT_READ).projectName))
    }

    @GET
    @Path("/config/projects/{projectId}/sources/enrolment")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyEnrolmentSource(
        @PathParam("projectId") projectId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        json(apiService.getEnrolmentSource(requireProject(projectId, Permits.PROJECT_READ).projectName))
    }

    @GET
    @Path("/config/projects/{projectId}/enrolment/landing")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyEnrolmentLanding(
        @PathParam("projectId") projectId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        json(apiService.getEnrolmentLanding(requireProject(projectId, Permits.PROJECT_READ).projectName))
    }

    @GET
    @Path("/config/projects/{projectId}/enrolment/protocol")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyEnrolmentProtocol(
        @PathParam("projectId") projectId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        json(apiService.getEnrolmentProtocol(requireProject(projectId, Permits.PROJECT_READ).projectName))
    }

    @GET
    @Path("/config/projects/{projectId}/questionnaires")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyQuestionnaires(
        @PathParam("projectId") projectId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        json(apiService.getQuestionnaires(requireProject(projectId, Permits.PROJECT_READ).projectName))
    }

    @GET
    @Path("/config/projects/{projectId}/questionnaires/{questionnaireId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyQuestionnaire(
        @PathParam("projectId") projectId: String,
        @PathParam("questionnaireId") questionnaireId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        json(apiService.getQuestionnaire(requireProject(projectId, Permits.PROJECT_READ).projectName, questionnaireId))
    }

    @PUT
    @Path("/config/projects/{projectId}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateStudyConfig(
        @PathParam("projectId") projectId: String,
        body: String?,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        val project = requireProject(projectId, Permits.PROJECT_UPDATE).projectName
        if (body.isNullOrBlank()) throw BadRequestException("Request body is required (StudyDefinition JSON)")
        forward(apiService.updateStudyConfig(project, body))
    }

    @PUT
    @Path("/config/projects/{projectId}/questionnaires")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateQuestionnaires(
        @PathParam("projectId") projectId: String,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.updateQuestionnaires(requireProject(projectId, Permits.PROJECT_UPDATE).projectName, body))
    }

    @POST
    @Path("/config/projects/{projectId}/questionnaires")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun createQuestionnaire(
        @PathParam("projectId") projectId: String,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.createQuestionnaire(requireProject(projectId, Permits.PROJECT_UPDATE).projectName, body))
    }

    @PUT
    @Path("/config/projects/{projectId}/questionnaires/{questionnaireId}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateQuestionnaire(
        @PathParam("projectId") projectId: String,
        @PathParam("questionnaireId") questionnaireId: String,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        val project = requireProject(projectId, Permits.PROJECT_UPDATE).projectName
        forward(apiService.updateQuestionnaire(project, questionnaireId, body))
    }

    @DELETE
    @Path("/config/projects/{projectId}/questionnaires/{questionnaireId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun deleteQuestionnaire(
        @PathParam("projectId") projectId: String,
        @PathParam("questionnaireId") questionnaireId: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.deleteQuestionnaire(requireProject(projectId, Permits.PROJECT_UPDATE).projectName, questionnaireId))
    }

    @PUT
    @Path("/config/projects/{projectId}/sources/protocol")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateProtocolSource(
        @PathParam("projectId") projectId: String,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.updateProtocolSource(requireProject(projectId, Permits.PROJECT_UPDATE).projectName, body))
    }

    @PUT
    @Path("/config/projects/{projectId}/protocol")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateProtocolBody(
        @PathParam("projectId") projectId: String,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.updateProtocolBody(requireProject(projectId, Permits.PROJECT_UPDATE).projectName, body))
    }

    @PUT
    @Path("/config/projects/{projectId}/sources/enrolment")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateEnrolmentSource(
        @PathParam("projectId") projectId: String,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.updateEnrolmentSource(requireProject(projectId, Permits.PROJECT_UPDATE).projectName, body))
    }

    @PUT
    @Path("/config/projects/{projectId}/enrolment/landing")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateEnrolmentLandingBody(
        @PathParam("projectId") projectId: String,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.updateEnrolmentLandingBody(requireProject(projectId, Permits.PROJECT_UPDATE).projectName, body))
    }

    @PUT
    @Path("/config/projects/{projectId}/enrolment/protocol")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateEnrolmentProtocolBody(
        @PathParam("projectId") projectId: String,
        body: String,
        @Suspended asyncResponse: AsyncResponse,
    ) = run(asyncResponse) {
        forward(apiService.updateEnrolmentProtocolBody(requireProject(projectId, Permits.PROJECT_UPDATE).projectName, body))
    }

    /** The verified caller and its own Hydra token, read on the request thread before the coroutine starts. */
    inner class Caller(
        val identity: GatewayIdentity,
        /** The caller's own Hydra token, as Oathkeeper's `header` mutator forwards it; null when it did not. */
        val token: String?,
    ) {
        /**
         * @return the MP project [projectId] names, after checking [permit] on it: 403 deny or unknown (unless the
         * caller is allowed, then 404), 400 for a name MP cannot hold, 503 when Keto or MP fail.
         */
        suspend fun requireProject(
            projectId: String?,
            permit: String,
        ): MpProject {
            if (projectId.isNullOrEmpty()) throw BadRequestException("Project ID is required")
            if (projectId.all { it in '0'..'9' }) {
                val project = projectId.toLongOrNull()?.let { mp.projectById(it) }
                if (project == null) {
                    // R70: only a caller with the permit everywhere may learn the id does not exist.
                    keto.require(Namespaces.PLATFORM, Namespaces.PLATFORM_OBJECT, permit, identity)
                    throw NotFoundException()
                }
                keto.require(Namespaces.PROJECT, project.projectName, permit, identity)
                return project
            }
            keto.require(Namespaces.PROJECT, requireMpId(projectId), permit, identity)
            return mp.project(projectId) ?: throw NotFoundException()
        }

        /** [requireProject], and the participant must be in that project now or before (Keto, R72); else 403. */
        suspend fun requireParticipant(
            projectId: String,
            participantId: String,
            permit: String,
        ): MpProject {
            val project = requireProject(projectId, permit)
            requireMpId(participantId)
            val inProject =
                PARTICIPANT_RELATIONS.any { relation ->
                    keto.isRelated(Namespaces.SUBJECT, participantId, relation, Namespaces.PROJECT, project.projectName)
                }
            if (!inProject) throw ForbiddenException()
            return project
        }

        /** The projects of project-service's list that the caller may read; unknown ones are hidden. */
        suspend fun readable(listed: List<Project>): List<Project> {
            val named = listed.map { it to mp.nameOfListed(it.projectId) }
            val names = keto.allowedAmong(Namespaces.PROJECT, named.mapNotNull { it.second }, Permits.PROJECT_READ, identity)
            return named.filter { it.second in names }.map { it.first }
        }
    }

    private fun run(
        asyncResponse: AsyncResponse,
        block: suspend Caller.() -> Any,
    ) {
        val identity = request.getProperty(GatewayAuthFilter.IDENTITY_PROPERTY) as GatewayIdentity
        val caller = Caller(identity, bearer(request.getHeaderString(FORWARDED_TOKEN)))
        asyncService.runAsCoroutine(asyncResponse, DEADLINE) { caller.block() }
    }

    private fun json(body: String): Response = Response.ok(body, MediaType.APPLICATION_JSON).build()

    private fun forward(result: Pair<Int, String>): Response =
        Response.status(result.first).entity(result.second).type(MediaType.APPLICATION_JSON).build()

    companion object {
        /** Set by Oathkeeper's `header` mutator on delegate-api routes: the caller's `Authorization` header. */
        const val FORWARDED_TOKEN = "X-Forwarded-Access-Token"

        /** How long a request may take; then 503. Downstream calls are bounded below it. */
        val DEADLINE = 10.seconds

        /** Keto relations from a participant (`Subject`) to the projects it is or was in. */
        private val PARTICIPANT_RELATIONS = listOf("project", "former_projects")

        /** The token of an `Authorization` value; the scheme is case-insensitive (RFC 7235). */
        fun bearer(header: String?): String? {
            val value = header?.trim() ?: return null
            val token = if (value.startsWith("Bearer ", ignoreCase = true)) value.substring(7).trim() else value
            return token.ifEmpty { null }
        }
    }
}
