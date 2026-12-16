package org.radarbase.user.resource

import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.Consumes
import jakarta.ws.rs.ForbiddenException
import jakarta.ws.rs.GET
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.POST
import jakarta.ws.rs.PUT
import jakarta.ws.rs.Path
import jakarta.ws.rs.PathParam
import jakarta.ws.rs.Produces
import jakarta.ws.rs.container.AsyncResponse
import jakarta.ws.rs.container.ContainerRequestContext
import jakarta.ws.rs.container.Suspended
import jakarta.ws.rs.core.Context
import jakarta.ws.rs.core.HttpHeaders
import jakarta.ws.rs.core.MediaType
import jakarta.ws.rs.core.Response
import org.radarbase.gatewayauth.GatewayAuthFilter
import org.radarbase.gatewayauth.GatewayIdentity
import org.radarbase.gatewayauth.KetoChecker
import org.radarbase.gatewayauth.Namespaces
import org.radarbase.gatewayauth.Permits
import org.radarbase.jersey.service.AsyncCoroutineService
import org.radarbase.user.config.UserServiceConfig
import org.radarbase.user.model.CreateParticipantRequest
import org.radarbase.user.model.Participant
import org.radarbase.user.model.TriggerRecoveryEmailRequest
import org.radarbase.user.model.UpdateUserRequest
import org.radarbase.user.model.UserDTO
import org.radarbase.user.service.CombinedUser
import org.radarbase.user.service.UserService
import org.radarbase.user.service.UserServiceImpl
import org.slf4j.LoggerFactory
import kotlin.time.DurationUnit.SECONDS
import kotlin.time.toDuration

/**
 * Every route needs the caller's Oathkeeper id_token ([GatewayAuthFilter]) and a Keto permit: `USER_*` on
 * `Project:{name}` for researcher routes, `SUBJECT_*` on `Subject:{login}` for a single participant and on
 * `Project:{name}` for participant lists. A numeric `projectId` is MP's project id and is resolved to the name,
 * which is then used for every downstream call.
 *
 * Client-credentials callers ([GatewayIdentity.isService]) skip Keto but may use only the routes delegate-api
 * calls (its `UserServiceImpl` and `ParticipantServiceImpl`), marked `internal = true` below:
 * `GET`/`POST project/{projectId}/users`, `PUT project/{projectId}/user/{userId}`,
 * `GET`/`POST project/{projectId}/participants`, `GET`/`PUT project/{projectId}/participants/{participantId}`.
 */
@Path("/user-service")
@Produces(MediaType.APPLICATION_JSON)
@Consumes(MediaType.APPLICATION_JSON)
@Singleton
class UserResource
    @Inject
    constructor(
        private val userService: UserService,
        private val asyncCoroutineService: AsyncCoroutineService,
        private val keto: KetoChecker,
        config: UserServiceConfig,
    ) {
        private val logger = LoggerFactory.getLogger(UserResource::class.java)
        private val timeout =
            config.server.requestTimeout.seconds
                .toDuration(SECONDS)

        @GET
        @Path("/project/{projectId}/users")
        fun getUsers(
            @PathParam("projectId") projectId: String,
            @Context headers: HttpHeaders,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) {
            try {
                val identity = context.identity()
                asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
                    val project = requireProject(identity, projectId, Permits.USER_READ, internal = true)
                    userService
                        .getUsers(project, headers.getHeaderString(HttpHeaders.AUTHORIZATION)!!)
                        .map { it.toParticipant() }
                }
            } catch (e: Exception) {
                logger.error("Error fetching users for project $projectId", e)
                asyncResponse.resume(
                    Response
                        .status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity("Error fetching users: ${e.message}")
                        .build(),
                )
            }
        }

        @POST
        @Path("/project/{projectId}/users")
        fun createUser(
            @PathParam("projectId") projectId: String,
            @Context headers: HttpHeaders,
            @Context context: ContainerRequestContext,
            request: UserDTO,
            @Suspended asyncResponse: AsyncResponse,
        ) {
            try {
                val identity = context.identity()
                asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
                    val project = requireProject(identity, projectId, Permits.USER_CREATE, internal = true)
                    val mpResponse =
                        userService.createUser(
                            project,
                            request,
                            headers.getHeaderString(HttpHeaders.AUTHORIZATION)!!,
                        )
                    Response
                        .status(mpResponse.status)
                        .entity(mpResponse.body)
                        .build()
                }
            } catch (e: IllegalArgumentException) {
                asyncResponse.resume(
                    Response
                        .status(Response.Status.BAD_REQUEST)
                        .entity(e.message ?: "Invalid request")
                        .build(),
                )
            } catch (e: Exception) {
                logger.error("Error creating user for project $projectId", e)
                asyncResponse.resume(
                    Response
                        .status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity("Error creating user: ${e.message}")
                        .build(),
                )
            }
        }

        @GET
        @Path("/project/{projectId}/user/{userId}")
        fun getUser(
            @PathParam("projectId") projectId: String,
            @PathParam("userId") userId: String,
            @Context headers: HttpHeaders,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) {
            try {
                val identity = context.identity()
                asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
                    val project = requireProject(identity, projectId, Permits.USER_READ, internal = false)
                    val user =
                        userService
                            .getUser(project, userId, headers.getHeaderString(HttpHeaders.AUTHORIZATION)!!)
                            ?.toParticipant()
                    if (user == null) {
                        Response
                            .status(Response.Status.NOT_FOUND)
                            .entity("User $userId not found")
                            .build()
                    } else {
                        Response.ok(user).build()
                    }
                }
            } catch (e: Exception) {
                logger.error("Error fetching user $userId for project $projectId", e)
                asyncResponse.resume(
                    Response
                        .status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity("Error fetching user: ${e.message}")
                        .build(),
                )
            }
        }

        @GET
        @Path("/project/{projectId}/user/email/{email}")
        fun getUserByEmail(
            @PathParam("projectId") projectId: String,
            @PathParam("email") email: String,
            @Context headers: HttpHeaders,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) {
            try {
                val identity = context.identity()
                asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
                    val project = requireProject(identity, projectId, Permits.USER_READ, internal = false)
                    val user =
                        userService.getUserByEmail(
                            project,
                            email,
                            headers.getHeaderString(HttpHeaders.AUTHORIZATION)!!,
                        )
                    if (user == null) {
                        Response
                            .status(Response.Status.NOT_FOUND)
                            .entity("User with email $email not found")
                            .build()
                    } else {
                        Response.ok(user).build()
                    }
                }
            } catch (e: Exception) {
                logger.error("Error fetching user by email for project $projectId", e)
                asyncResponse.resume(
                    Response
                        .status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity("Error fetching user: ${e.message}")
                        .build(),
                )
            }
        }

        @POST
        @Path("/recovery")
        fun triggerRecoveryEmail(
            @Context headers: HttpHeaders,
            @Context context: ContainerRequestContext,
            request: TriggerRecoveryEmailRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) {
            try {
                val identity = context.identity()
                asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
                    requireRecoveryAllowed(identity, request.email)
                    val ok =
                        userService.triggerRecoveryEmail(
                            request,
                            headers.getHeaderString(HttpHeaders.AUTHORIZATION)!!,
                        )
                    if (ok) {
                        Response.accepted(mapOf("status" to "sent")).build()
                    } else {
                        Response
                            .status(Response.Status.BAD_GATEWAY)
                            .entity("Failed to trigger recovery email")
                            .build()
                    }
                }
            } catch (e: Exception) {
                logger.error("Error triggering recovery email", e)
                asyncResponse.resume(
                    Response
                        .status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity("Error triggering recovery email: ${e.message}")
                        .build(),
                )
            }
        }

        @GET
        @Path("/project/{projectId}/participants")
        fun getParticipants(
            @PathParam("projectId") projectId: String,
            @Context headers: HttpHeaders,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) {
            try {
                val identity = context.identity()
                asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
                    val project = requireProject(identity, projectId, Permits.SUBJECT_READ, internal = true)
                    userService
                        .getParticipants(project, headers.getHeaderString(HttpHeaders.AUTHORIZATION)!!)
                        .map { it.toParticipant() }
                }
            } catch (e: Exception) {
                logger.error("Error fetching participants for project $projectId", e)
                asyncResponse.resume(
                    Response
                        .status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity("Error fetching participants: ${e.message}")
                        .build(),
                )
            }
        }

        @POST
        @Path("/project/{projectId}/participants")
        fun createParticipant(
            @PathParam("projectId") projectId: String,
            @Context headers: HttpHeaders,
            @Context context: ContainerRequestContext,
            request: CreateParticipantRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) {
            try {
                val identity = context.identity()
                asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
                    val project = requireProject(identity, projectId, Permits.SUBJECT_CREATE, internal = true)
                    val created =
                        userService.createParticipant(
                            project,
                            request,
                            headers.getHeaderString(HttpHeaders.AUTHORIZATION)!!,
                        )
                    if (created == null) {
                        Response
                            .status(Response.Status.INTERNAL_SERVER_ERROR)
                            .entity("Failed to create participant")
                            .build()
                    } else {
                        Response.ok(created.toParticipant()).build()
                    }
                }
            } catch (e: Exception) {
                logger.error("Error creating participant for project $projectId", e)
                asyncResponse.resume(
                    Response
                        .status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity("Error creating participant: ${e.message}")
                        .build(),
                )
            }
        }

        @GET
        @Path("/project/{projectId}/participants/{participantId}")
        fun getParticipant(
            @PathParam("projectId") projectId: String,
            @PathParam("participantId") participantId: String,
            @Context headers: HttpHeaders,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) {
            try {
                val identity = context.identity()
                asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
                    val project = requireSubject(identity, projectId, participantId, Permits.SUBJECT_READ)
                    val participant =
                        userService
                            .getParticipant(
                                project,
                                participantId,
                                headers.getHeaderString(HttpHeaders.AUTHORIZATION)!!,
                            )?.toParticipant()
                    if (participant == null) {
                        Response
                            .status(Response.Status.NOT_FOUND)
                            .entity("Participant $participantId not found")
                            .build()
                    } else {
                        Response.ok(participant).build()
                    }
                }
            } catch (e: Exception) {
                logger.error("Error fetching participant $participantId for project $projectId", e)
                asyncResponse.resume(
                    Response
                        .status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity("Error fetching participant: ${e.message}")
                        .build(),
                )
            }
        }

        @PUT
        @Path("/project/{projectId}/user/{userId}")
        fun updateUser(
            @PathParam("projectId") projectId: String,
            @PathParam("userId") userId: String,
            @Context headers: HttpHeaders,
            @Context context: ContainerRequestContext,
            updateRequest: UpdateUserRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) {
            try {
                val identity = context.identity()
                asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
                    val project = requireProject(identity, projectId, Permits.USER_UPDATE, internal = true)
                    val updatedUser =
                        userService.updateUser(
                            project,
                            userId,
                            updateRequest,
                            headers.getHeaderString(HttpHeaders.AUTHORIZATION)!!,
                        )
                    if (updatedUser == null) {
                        Response
                            .status(Response.Status.NOT_FOUND)
                            .entity("User $userId not found or update failed")
                            .build()
                    } else {
                        Response.ok(updatedUser.toParticipant()).build()
                    }
                }
            } catch (e: Exception) {
                logger.error("Error updating user $userId for project $projectId", e)
                asyncResponse.resume(
                    Response
                        .status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity("Error updating user: ${e.message}")
                        .build(),
                )
            }
        }

        @PUT
        @Path("/project/{projectId}/participants/{participantId}")
        fun updateParticipant(
            @PathParam("projectId") projectId: String,
            @PathParam("participantId") participantId: String,
            @Context headers: HttpHeaders,
            @Context context: ContainerRequestContext,
            updateRequest: UpdateUserRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) {
            try {
                val identity = context.identity()
                asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) {
                    val project = requireSubject(identity, projectId, participantId, Permits.SUBJECT_UPDATE)
                    val updatedParticipant =
                        userService.updateParticipant(
                            project,
                            participantId,
                            updateRequest,
                            headers.getHeaderString(HttpHeaders.AUTHORIZATION)!!,
                        )
                    if (updatedParticipant == null) {
                        Response
                            .status(Response.Status.NOT_FOUND)
                            .entity("Participant $participantId not found or update failed")
                            .build()
                    } else {
                        Response.ok(updatedParticipant.toParticipant()).build()
                    }
                }
            } catch (e: Exception) {
                logger.error("Error updating participant $participantId for project $projectId", e)
                asyncResponse.resume(
                    Response
                        .status(Response.Status.INTERNAL_SERVER_ERROR)
                        .entity("Error updating participant: ${e.message}")
                        .build(),
                )
            }
        }

        private fun ContainerRequestContext.identity() = getProperty(GatewayAuthFilter.IDENTITY_PROPERTY) as GatewayIdentity

        /** @return the MP project name, after checking [permit] on it. */
        private suspend fun requireProject(
            identity: GatewayIdentity,
            projectId: String,
            permit: String,
            internal: Boolean,
        ): String {
            if (identity.isService && !internal) throw ForbiddenException()
            val project = userService.resolveProjectName(projectId)
            if (!identity.isService) keto.require(Namespaces.PROJECT, project, permit, identity)
            return project
        }

        /** @return the MP project name, after checking [permit] on the participant's subject login in it. */
        private suspend fun requireSubject(
            identity: GatewayIdentity,
            projectId: String,
            participantId: String,
            permit: String,
        ): String {
            val project = userService.resolveProjectName(projectId)
            val login = userService.getParticipantLogin(project, participantId) ?: throw NotFoundException()
            if (!identity.isService) keto.require(Namespaces.SUBJECT, login, permit, identity)
            return project
        }

        /** Recovery may be triggered by whoever may update the identity behind [email]; unknown is a deny. */
        private suspend fun requireRecoveryAllowed(
            identity: GatewayIdentity,
            email: String,
        ) {
            if (identity.isService) throw ForbiddenException()
            val target = userService.getIdentityByEmail(email) ?: throw ForbiddenException()
            val allowed =
                if (target.schemaId == UserServiceImpl.PARTICIPANT_SCHEMA_ID) {
                    target.traits.projects.any { keto.allowed(Namespaces.SUBJECT, it.userId, Permits.SUBJECT_UPDATE, identity) }
                } else {
                    target.metadataPublic?.mpLogin?.let { keto.allowed(Namespaces.USER, it, Permits.USER_UPDATE, identity) } ?: false
                }
            if (!allowed) throw ForbiddenException()
        }

        fun CombinedUser.toParticipant() =
            Participant(
                id = id,
                projectId = projectId,
                name = email,
                email = email,
                status = radarInfo?.status ?: kratosInfo?.state ?: "unknown",
                sources = radarInfo?.sources ?: emptyList(),
                studyGroup = radarInfo?.group ?: "",
                enrollmentDate = radarInfo?.enrollmentDate ?: "",
                attributes = radarInfo?.attributes ?: emptyMap(),
                dateOfBirth = radarInfo?.dateOfBirth,
                personName = radarInfo?.personName,
                radarInfo = radarInfo,
                kratosInfo = kratosInfo,
                mpLogin = kratosInfo?.metadataPublic?.mpLogin,
            )
    }
