package org.radarbase.delegate.api

import jakarta.inject.Inject
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.DELETE
import jakarta.ws.rs.GET
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.QueryParam
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import kotlinx.coroutines.runBlocking
import org.radarbase.delegate.service.DelegateApiService
import org.radarbase.delegate.service.DelegateHealthMetric
import org.radarbase.delegate.service.ManagementPortalClient
import org.radarbase.gatewayauth.GatewayAuthFilter
import org.radarbase.gatewayauth.GatewayIdentity
import org.radarbase.gatewayauth.KetoChecker
import org.radarbase.gatewayauth.Namespaces
import org.radarbase.gatewayauth.Permits

/**
 * Every route but health needs the caller's Oathkeeper id_token ([GatewayAuthFilter]) and, when it is about a
 * project, a Keto permit on `Project:{name}` (spec §8.2): `USER_*` for researchers, `SUBJECT_*` for participants,
 * `PROJECT_READ`/`PROJECT_UPDATE` otherwise. The project comes from the `projectId` query parameter or the path; an
 * all-digit value is MP's numeric project id and is resolved to the name first. SYS_ADMINs pass every check
 * ([KetoChecker] asks `Platform:radar` first). Clients (client-credentials tokens) are checked in Keto as
 * `client:<id>` like anyone else: no route skips Keto.
 *
 * Calls to user-service go through Oathkeeper with the caller's own Hydra token, which Oathkeeper forwards here
 * in [FORWARDED_TOKEN]; the other services get that token directly, as before.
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
    ): Response {
        return Response.ok(runBlocking { apiService.getUsers(requireProject(projectId, Permits.USER_READ), authToken) }).build()
    }

    @GET
    @Path("/users/{userId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun user(
        @QueryParam("projectId") projectId: String?,
        @PathParam("userId") userId: String,
    ): Response {
        return Response.ok(runBlocking { apiService.getUser(requireProject(projectId, Permits.USER_READ), userId, authToken) }).build()
    }

    @POST
    @Path("/users")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun createUser(
        @QueryParam("projectId") projectId: String?,
        body: String,
    ): Response {
        val (status, responseBody) = runBlocking { apiService.createUser(requireProject(projectId, Permits.USER_CREATE), body, authToken) }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @PUT
    @Path("/users/{userId}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateUser(
        @QueryParam("projectId") projectId: String?,
        @PathParam("userId") userId: String,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking {
                apiService.updateUser(
                    requireProject(projectId, Permits.USER_UPDATE),
                    userId,
                    body,
                    authToken,
                )
            }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @GET
    @Path("/participants")
    @Produces(MediaType.APPLICATION_JSON)
    fun participants(
        @QueryParam("projectId") projectId: String?,
    ): Response {
        return Response.ok(runBlocking { apiService.getParticipants(requireProject(projectId, Permits.SUBJECT_READ), authToken) }).build()
    }

    @GET
    @Path("/participants/{participantId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun participant(
        @QueryParam("projectId") projectId: String?,
        @PathParam("participantId") participantId: String,
    ): Response {
        return Response.ok(
            runBlocking {
                apiService.getParticipant(requireProject(projectId, Permits.SUBJECT_READ), participantId, authToken)
            },
        ).build()
    }

    @POST
    @Path("/participants")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun createParticipant(
        @QueryParam("projectId") projectId: String?,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking {
                apiService.createParticipant(requireProject(projectId, Permits.SUBJECT_CREATE), body, authToken)
            }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @PUT
    @Path("/participants/{participantId}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateParticipant(
        @QueryParam("projectId") projectId: String?,
        @PathParam("participantId") participantId: String,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking {
                apiService.updateParticipant(requireProject(projectId, Permits.SUBJECT_UPDATE), participantId, body, authToken)
            }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @GET
    @Path("/projects")
    @Produces(MediaType.APPLICATION_JSON)
    fun projects(): Response {
        return Response.ok(runBlocking { apiService.getProjects(authToken).filter { readable(it.projectId) } }).build()
    }

    @GET
    @Path("/projects/{projectId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun project(
        @PathParam("projectId") projectId: String,
    ): Response {
        return Response.ok(
            runBlocking {
                requireProject(projectId, Permits.PROJECT_READ)
                apiService.getProject(projectId, authToken)
            },
        ).build()
    }

    @GET
    @Path("/projects/{projectId}/participants")
    @Produces(MediaType.APPLICATION_JSON)
    fun projectParticipants(
        @PathParam("projectId") projectId: String,
    ): Response {
        return Response.ok(
            runBlocking {
                requireProject(projectId, Permits.SUBJECT_READ)
                apiService.getProjectParticipants(projectId, authToken)
            },
        ).build()
    }

    @GET
    @Path("/projects/{projectId}/participants/{participantId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun projectParticipant(
        @PathParam("projectId") projectId: String,
        @PathParam("participantId") participantId: String,
    ): Response {
        return Response
            .ok(
                runBlocking {
                    requireProject(projectId, Permits.SUBJECT_READ)
                    apiService.getProjectParticipant(projectId, participantId, authToken)
                },
            ).build()
    }

    @GET
    @Path("/projects/{projectName}/groups")
    @Produces(MediaType.APPLICATION_JSON)
    fun listGroups(
        @PathParam("projectName") projectName: String,
    ): Response {
        return Response.ok(runBlocking { apiService.listGroups(requireProject(projectName, Permits.PROJECT_READ), authToken) }).build()
    }

    @POST
    @Path("/projects/{projectName}/groups")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun createGroup(
        @PathParam("projectName") projectName: String,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking {
                apiService.createGroup(
                    requireProject(projectName, Permits.PROJECT_UPDATE),
                    body,
                    authToken,
                )
            }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @DELETE
    @Path("/projects/{projectName}/groups/{groupName}")
    @Produces(MediaType.APPLICATION_JSON)
    fun deleteGroup(
        @PathParam("projectName") projectName: String,
        @PathParam("groupName") groupName: String,
        @QueryParam("unlinkSubjects") unlinkSubjects: Boolean?,
    ): Response {
        val (status, responseBody) =
            runBlocking {
                apiService.deleteGroup(requireProject(projectName, Permits.PROJECT_UPDATE), groupName, unlinkSubjects ?: false, authToken)
            }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @GET
    @Path("/sources")
    @Produces(MediaType.APPLICATION_JSON)
    fun sourceCatalog(): Response {
        val body = runBlocking { apiService.getSourceCatalog() }
        return Response.ok(body, MediaType.APPLICATION_JSON).build()
    }

    @GET
    @Path("/sources/projects/{projectId}/participants/{participantId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun participantSources(
        @PathParam("projectId") projectId: String,
        @PathParam("participantId") participantId: String,
    ): Response {
        val body =
            runBlocking {
                requireProject(projectId, Permits.SUBJECT_READ)
                apiService.getParticipantSources(projectId, participantId)
            }
        return Response.ok(body, MediaType.APPLICATION_JSON).build()
    }

    @GET
    @Path("/config/projects/{projectId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyConfig(
        @PathParam("projectId") projectId: String,
    ): Response {
        val body = runBlocking { apiService.getStudyConfig(requireProject(projectId, Permits.PROJECT_READ), authToken) }
        return Response.ok(body, MediaType.APPLICATION_JSON).build()
    }

    @GET
    @Path("/config/projects/{projectId}/protocol")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyProtocol(
        @PathParam("projectId") projectId: String,
    ): Response {
        val body = runBlocking { apiService.getProtocol(requireProject(projectId, Permits.PROJECT_READ), authToken) }
        return Response.ok(body, MediaType.APPLICATION_JSON).build()
    }

    @GET
    @Path("/config/projects/{projectId}/sources/enrolment")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyEnrolmentSource(
        @PathParam("projectId") projectId: String,
    ): Response {
        val body = runBlocking { apiService.getEnrolmentSource(requireProject(projectId, Permits.PROJECT_READ), authToken) }
        return Response.ok(body, MediaType.APPLICATION_JSON).build()
    }

    @GET
    @Path("/config/projects/{projectId}/enrolment/landing")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyEnrolmentLanding(
        @PathParam("projectId") projectId: String,
    ): Response {
        val body = runBlocking { apiService.getEnrolmentLanding(requireProject(projectId, Permits.PROJECT_READ), authToken) }
        return Response.ok(body, MediaType.APPLICATION_JSON).build()
    }

    @GET
    @Path("/config/projects/{projectId}/enrolment/protocol")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyEnrolmentProtocol(
        @PathParam("projectId") projectId: String,
    ): Response {
        val body = runBlocking { apiService.getEnrolmentProtocol(requireProject(projectId, Permits.PROJECT_READ), authToken) }
        return Response.ok(body, MediaType.APPLICATION_JSON).build()
    }

    @GET
    @Path("/config/projects/{projectId}/questionnaires")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyQuestionnaires(
        @PathParam("projectId") projectId: String,
    ): Response {
        val body = runBlocking { apiService.getQuestionnaires(requireProject(projectId, Permits.PROJECT_READ), authToken) }
        return Response.ok(body, MediaType.APPLICATION_JSON).build()
    }

    @GET
    @Path("/config/projects/{projectId}/questionnaires/{questionnaireId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun studyQuestionnaire(
        @PathParam("projectId") projectId: String,
        @PathParam("questionnaireId") questionnaireId: String,
    ): Response {
        val body = runBlocking { apiService.getQuestionnaire(requireProject(projectId, Permits.PROJECT_READ), questionnaireId, authToken) }
        return Response.ok(body, MediaType.APPLICATION_JSON).build()
    }

    @PUT
    @Path("/config/projects/{projectId}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateStudyConfig(
        @PathParam("projectId") projectId: String,
        body: String?,
    ): Response {
        if (body.isNullOrBlank()) {
            return Response
                .status(Response.Status.BAD_REQUEST)
                .entity("Request body is required (StudyDefinition JSON)")
                .type(MediaType.APPLICATION_JSON)
                .build()
        }
        val (status, responseBody) =
            runBlocking {
                apiService.updateStudyConfig(requireProject(projectId, Permits.PROJECT_UPDATE), body, authToken)
            }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @PUT
    @Path("/config/projects/{projectId}/questionnaires")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateQuestionnaires(
        @PathParam("projectId") projectId: String,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking {
                apiService.updateQuestionnaires(requireProject(projectId, Permits.PROJECT_UPDATE), body, authToken)
            }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @POST
    @Path("/config/projects/{projectId}/questionnaires")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun createQuestionnaire(
        @PathParam("projectId") projectId: String,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking {
                apiService.createQuestionnaire(requireProject(projectId, Permits.PROJECT_UPDATE), body, authToken)
            }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @PUT
    @Path("/config/projects/{projectId}/questionnaires/{questionnaireId}")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateQuestionnaire(
        @PathParam("projectId") projectId: String,
        @PathParam("questionnaireId") questionnaireId: String,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking {
                apiService.updateQuestionnaire(
                    requireProject(projectId, Permits.PROJECT_UPDATE),
                    questionnaireId,
                    body,
                    authToken,
                )
            }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @DELETE
    @Path("/config/projects/{projectId}/questionnaires/{questionnaireId}")
    @Produces(MediaType.APPLICATION_JSON)
    fun deleteQuestionnaire(
        @PathParam("projectId") projectId: String,
        @PathParam("questionnaireId") questionnaireId: String,
    ): Response {
        val (status, responseBody) =
            runBlocking { apiService.deleteQuestionnaire(requireProject(projectId, Permits.PROJECT_UPDATE), questionnaireId, authToken) }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @PUT
    @Path("/config/projects/{projectId}/sources/protocol")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateProtocolSource(
        @PathParam("projectId") projectId: String,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking {
                apiService.updateProtocolSource(requireProject(projectId, Permits.PROJECT_UPDATE), body, authToken)
            }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @PUT
    @Path("/config/projects/{projectId}/protocol")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateProtocolBody(
        @PathParam("projectId") projectId: String,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking {
                apiService.updateProtocolBody(requireProject(projectId, Permits.PROJECT_UPDATE), body, authToken)
            }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @PUT
    @Path("/config/projects/{projectId}/sources/enrolment")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateEnrolmentSource(
        @PathParam("projectId") projectId: String,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking { apiService.updateEnrolmentSource(requireProject(projectId, Permits.PROJECT_UPDATE), body, authToken) }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @PUT
    @Path("/config/projects/{projectId}/enrolment/landing")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateEnrolmentLandingBody(
        @PathParam("projectId") projectId: String,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking { apiService.updateEnrolmentLandingBody(requireProject(projectId, Permits.PROJECT_UPDATE), body, authToken) }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    @PUT
    @Path("/config/projects/{projectId}/enrolment/protocol")
    @Consumes(MediaType.APPLICATION_JSON)
    @Produces(MediaType.APPLICATION_JSON)
    fun updateEnrolmentProtocolBody(
        @PathParam("projectId") projectId: String,
        body: String,
    ): Response {
        val (status, responseBody) =
            runBlocking { apiService.updateEnrolmentProtocolBody(requireProject(projectId, Permits.PROJECT_UPDATE), body, authToken) }
        return Response
            .status(status)
            .entity(responseBody)
            .type(MediaType.APPLICATION_JSON)
            .build()
    }

    private val identity: GatewayIdentity
        get() = request.getProperty(GatewayAuthFilter.IDENTITY_PROPERTY) as GatewayIdentity

    /** The caller's own Hydra token, as Oathkeeper's `header` mutator forwards it; null when it did not. */
    private val authToken: String?
        get() = request.getHeaderString(FORWARDED_TOKEN)?.removePrefix("Bearer ")?.trim()?.ifEmpty { null }

    /** @return the MP project name, after checking [permit] on it (403 deny, 503 Keto error, 404 unknown id). */
    private suspend fun requireProject(
        projectId: String?,
        permit: String,
    ): String {
        if (projectId.isNullOrEmpty()) throw BadRequestException("Project ID is required")
        val name = mp.resolveProjectName(projectId)
        keto.require(Namespaces.PROJECT, name, permit, identity)
        return name
    }

    /** Whether the caller may read the project project-service lists as [listedId]; unknown ones are hidden. */
    private suspend fun readable(listedId: String): Boolean {
        val name = mp.nameOfListed(listedId) ?: return false
        return keto.allowed(Namespaces.PROJECT, name, Permits.PROJECT_READ, identity)
    }

    companion object {
        /** Set by Oathkeeper's `header` mutator on delegate-api routes: the caller's `Authorization` header. */
        const val FORWARDED_TOKEN = "X-Forwarded-Access-Token"
    }
}
