package org.radarbase.user.resource

import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.Consumes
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
import org.radarbase.gatewayauth.GatewayAuthFilter
import org.radarbase.gatewayauth.GatewayIdentity
import org.radarbase.gatewayauth.KetoChecker
import org.radarbase.gatewayauth.Namespaces
import org.radarbase.gatewayauth.Permits
import org.radarbase.jersey.service.AsyncCoroutineService
import org.radarbase.user.config.UserServiceConfig
import org.radarbase.user.model.CreateParticipantRequest
import org.radarbase.user.model.KratosUser
import org.radarbase.user.model.NewAccount
import org.radarbase.user.model.NewRole
import org.radarbase.user.model.NewUser
import org.radarbase.user.model.Participant
import org.radarbase.user.model.RadarUser
import org.radarbase.user.model.TriggerRecoveryEmailRequest
import org.radarbase.user.model.UpdateUserRequest
import org.radarbase.user.service.CombinedUser
import org.radarbase.user.service.UserService
import org.radarbase.user.service.UserServiceImpl
import org.radarbase.user.service.changesManagementPortal
import kotlin.time.DurationUnit.SECONDS
import kotlin.time.toDuration

/**
 * Every route needs the caller's Oathkeeper id_token ([GatewayAuthFilter]) and a Keto permit: `USER_*` on
 * `Project:{name}` for researcher routes, `SUBJECT_*` on `Subject:{login}` for a single participant and on
 * `Project:{name}` for participant lists. A numeric `projectId` is MP's project id and is resolved to the name,
 * which is then used for every downstream call. SYS_ADMINs pass every check ([KetoChecker] asks `Platform:radar`
 * first).
 *
 * Changing a researcher's email or state (which hands over the account, through recovery) also needs `USER_UPDATE`
 * on every project and organization the researcher holds a role in, and `Platform:radar` for a SYS_ADMIN (R34);
 * when its roles do not even include the path project, the role data is incomplete and the change is refused.
 * A participant's needs `SUBJECT_UPDATE` on every project it is enrolled in (R49), except its own email change;
 * it may change nothing else itself (R41). Services never change email or state. Granting roles needs
 * `ROLE_UPDATE` where each role is (R35).
 *
 * Client-credentials callers ([GatewayIdentity.isService]) whose client id is in `serviceClients` skip Keto but may
 * use only the routes delegate-api calls (its `UserServiceImpl` and `ParticipantServiceImpl`), marked
 * `internal = true` below: `GET`/`POST project/{projectId}/users`, `PUT project/{projectId}/user/{userId}`,
 * `GET`/`POST project/{projectId}/participants`, `GET`/`PUT project/{projectId}/participants/{participantId}`.
 * Any other client is a 403 (R32).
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
        private val config: UserServiceConfig,
    ) {
        private val timeout =
            config.server.requestTimeout.seconds
                .toDuration(SECONDS)

        @GET
        @Path("/project/{projectId}/users")
        fun getUsers(
            @PathParam("projectId") projectId: String,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            val project = requireProject(identity, projectId, Permits.USER_READ, internal = true)
            userService.getUsers(project).map { it.toParticipant() }
        }

        @POST
        @Path("/project/{projectId}/users")
        fun createUser(
            @PathParam("projectId") projectId: String,
            @Context context: ContainerRequestContext,
            body: String,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            val project = requireProject(identity, projectId, Permits.USER_CREATE, internal = true)
            val user = NewUser.parse(body)
            user.roles.forEach { requireRoleGrant(identity, it) }
            val response = userService.createUser(project, user)
            Response.status(response.status).type(MediaType.APPLICATION_JSON).entity(response.body).build()
        }

        @GET
        @Path("/project/{projectId}/user/{userId}")
        fun getUser(
            @PathParam("projectId") projectId: String,
            @PathParam("userId") userId: String,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            val project = requireProject(identity, projectId, Permits.USER_READ, internal = false)
            userService.getUser(project, userId)?.toParticipant() ?: throw NotFoundException()
        }

        @GET
        @Path("/project/{projectId}/user/email/{email}")
        fun getUserByEmail(
            @PathParam("projectId") projectId: String,
            @PathParam("email") email: String,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            val project = requireProject(identity, projectId, Permits.USER_READ, internal = false)
            userService.getUserByEmail(project, email)?.toParticipant() ?: throw NotFoundException()
        }

        /** Listed service clients only: an account with no project or roles. */
        @POST
        @Path("/users")
        fun createAccount(
            @Context context: ContainerRequestContext,
            account: NewAccount,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            requireListedService(identity)
            if (account.login.isBlank() || account.email.isBlank()) throw BadRequestException()
            Response.status(Response.Status.CREATED).entity(userService.createAccount(account)).build()
        }

        /** Listed service clients only: the accounts whose email is exactly [email]. */
        @GET
        @Path("/users")
        fun getAccountsByEmail(
            @QueryParam("email") email: String?,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            requireListedService(identity)
            if (email.isNullOrBlank()) throw BadRequestException()
            userService.findAccountsByEmail(email)
        }

        /** Listed service clients only: the account linked to a Kratos identity. */
        @GET
        @Path("/users/by-identity/{identityId}")
        fun getAccountByIdentity(
            @PathParam("identityId") identityId: String,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            requireListedService(identity)
            userService.findAccountByIdentity(identityId) ?: throw NotFoundException()
        }

        @POST
        @Path("/recovery")
        fun triggerRecoveryEmail(
            @Context context: ContainerRequestContext,
            request: TriggerRecoveryEmailRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            requireRecoveryAllowed(identity, request.email)
            if (userService.triggerRecoveryEmail(request)) {
                Response.accepted(mapOf("status" to "sent")).build()
            } else {
                Response.status(Response.Status.BAD_GATEWAY).entity(mapOf("error" to "recovery_failed")).build()
            }
        }

        @GET
        @Path("/project/{projectId}/participants")
        fun getParticipants(
            @PathParam("projectId") projectId: String,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            val project = requireProject(identity, projectId, Permits.SUBJECT_READ, internal = true)
            userService.getParticipants(project).map { it.toParticipant() }
        }

        @POST
        @Path("/project/{projectId}/participants")
        fun createParticipant(
            @PathParam("projectId") projectId: String,
            @Context context: ContainerRequestContext,
            request: CreateParticipantRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            val project = requireProject(identity, projectId, Permits.SUBJECT_CREATE, internal = true)
            userService.createParticipant(project, request).toParticipant()
        }

        @GET
        @Path("/project/{projectId}/participants/{participantId}")
        fun getParticipant(
            @PathParam("projectId") projectId: String,
            @PathParam("participantId") participantId: String,
            @Context context: ContainerRequestContext,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            val (project, _) = requireSubject(identity, projectId, participantId, Permits.SUBJECT_READ)
            userService.getParticipant(project, participantId)?.toParticipant() ?: throw NotFoundException()
        }

        @PUT
        @Path("/project/{projectId}/user/{userId}")
        fun updateUser(
            @PathParam("projectId") projectId: String,
            @PathParam("userId") userId: String,
            @Context context: ContainerRequestContext,
            updateRequest: UpdateUserRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            val project = requireProject(identity, projectId, Permits.USER_UPDATE, internal = true)
            val current = userService.getUser(project, userId) ?: throw NotFoundException()
            if (updateRequest.movesAccount) {
                // Services never move accounts: delegate-api forwards the user's own token for that (M-1).
                if (identity.isService) throw ForbiddenException()
                val scopes = roleScopes(current.kratosInfo, current.radarInfo)
                // No role in the path project means the role data is incomplete: other projects may be missing too (M-2).
                if (Namespaces.PROJECT to project !in scopes) throw ForbiddenException()
                for ((namespace, obj) in scopes) keto.require(namespace, obj, Permits.USER_UPDATE, identity)
            }
            userService.updateUser(project, current, updateRequest).toParticipant()
        }

        @PUT
        @Path("/project/{projectId}/participants/{participantId}")
        fun updateParticipant(
            @PathParam("projectId") projectId: String,
            @PathParam("participantId") participantId: String,
            @Context context: ContainerRequestContext,
            updateRequest: UpdateUserRequest,
            @Suspended asyncResponse: AsyncResponse,
        ) = run(context, asyncResponse) { identity ->
            val (project, login) = requireSubject(identity, projectId, participantId, Permits.SUBJECT_UPDATE)
            val current = userService.getParticipant(project, participantId) ?: throw NotFoundException()
            // Subject#SUBJECT_UPDATE includes the participant itself; it may change its email and nothing else.
            val isSelf = !identity.isService && identity.ketoSubjectId == login
            if (isSelf && (updateRequest.changesManagementPortal || updateRequest.state != null)) throw ForbiddenException()
            if (updateRequest.movesAccount && !isSelf) {
                if (identity.isService) throw ForbiddenException()
                // Staff of every project the participant is enrolled in (R49).
                requireEveryParticipantProject(identity, current.kratosInfo, current.radarInfo, project)
            }
            userService.updateParticipant(project, current, updateRequest).toParticipant()
        }

        private fun run(
            context: ContainerRequestContext,
            asyncResponse: AsyncResponse,
            block: suspend (GatewayIdentity) -> Any,
        ) {
            val identity = context.getProperty(GatewayAuthFilter.IDENTITY_PROPERTY) as GatewayIdentity
            asyncCoroutineService.runAsCoroutine(asyncResponse, timeout) { block(identity) }
        }

        private fun requireListedService(identity: GatewayIdentity) {
            if (!identity.isService) throw ForbiddenException()
            requireService(identity, internal = true)
        }

        /** Only listed clients, and only on [internal] routes; they skip Keto. */
        private fun requireService(
            identity: GatewayIdentity,
            internal: Boolean,
        ) {
            if (identity.isService && (!internal || identity.ketoSubjectId.removePrefix("client:") !in config.serviceClients)) {
                throw ForbiddenException()
            }
        }

        /** @return the MP project name, after checking [permit] on it. */
        private suspend fun requireProject(
            identity: GatewayIdentity,
            projectId: String,
            permit: String,
            internal: Boolean,
        ): String {
            requireService(identity, internal)
            val project = userService.resolveProjectName(projectId)
            if (!identity.isService) keto.require(Namespaces.PROJECT, project, permit, identity)
            return project
        }

        /** @return the MP project name and the participant's MP login, after checking [permit] on that login. */
        private suspend fun requireSubject(
            identity: GatewayIdentity,
            projectId: String,
            participantId: String,
            permit: String,
        ): Pair<String, String> {
            requireService(identity, internal = true)
            val project = userService.resolveProjectName(projectId)
            val login = userService.getParticipantLogin(participantId) ?: throw NotFoundException()
            if (!identity.isService) keto.require(Namespaces.SUBJECT, login, permit, identity)
            return project to login
        }

        /** Services never grant roles: MP would apply them under its all-scope token. */
        private suspend fun requireRoleGrant(
            identity: GatewayIdentity,
            role: NewRole,
        ) {
            if (identity.isService) throw ForbiddenException()
            when (role.scope) {
                NewRole.Scope.GLOBAL -> keto.require(Namespaces.PLATFORM, Namespaces.PLATFORM_OBJECT, Permits.ROLE_UPDATE, identity)
                NewRole.Scope.ORGANIZATION -> keto.require(Namespaces.ORGANIZATION, role.organizationName!!, Permits.ROLE_UPDATE, identity)
                NewRole.Scope.PROJECT -> keto.require(Namespaces.PROJECT, role.projectName!!, Permits.ROLE_UPDATE, identity)
            }
        }

        /** [pathProject] always counts, so a participant missing from the role data is still checked there. */
        private suspend fun requireEveryParticipantProject(
            identity: GatewayIdentity,
            kratos: KratosUser?,
            radar: RadarUser?,
            pathProject: String? = null,
        ) {
            val scopes = roleScopes(kratos, radar, participantOnly = true) + listOfNotNull(pathProject?.let { Namespaces.PROJECT to it })
            for ((namespace, obj) in scopes) keto.require(namespace, obj, Permits.SUBJECT_UPDATE, identity)
        }

        /** Recovery hands over the account: allowed to whoever may update the identity behind [email]. Unknown is a deny. */
        private suspend fun requireRecoveryAllowed(
            identity: GatewayIdentity,
            email: String,
        ) {
            if (identity.isService) throw ForbiddenException()
            val target = userService.getIdentityByEmail(email) ?: throw ForbiddenException()
            val login = target.metadataPublic?.mpLogin ?: throw ForbiddenException()
            if (target.schemaId == UserServiceImpl.PARTICIPANT_SCHEMA_ID) {
                keto.require(Namespaces.SUBJECT, login, Permits.SUBJECT_UPDATE, identity)
                requireEveryParticipantProject(identity, target, null)
            } else {
                keto.require(Namespaces.USER, login, Permits.USER_UPDATE, identity)
                val scopes = roleScopes(target, null)
                if (scopes.isEmpty()) throw ForbiddenException()
                for ((namespace, obj) in scopes) keto.require(namespace, obj, Permits.USER_UPDATE, identity)
            }
        }

        private fun CombinedUser.toParticipant() =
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
                // Only what concerns this project: no other project's traits or roles, no metadata_admin.
                radarInfo = radarInfo?.let { it.copy(roles = it.roles.filter { role -> role.projectName == projectId }) },
                kratosInfo = kratosInfo?.visibleIn(projectId),
                mpLogin = kratosInfo?.metadataPublic?.mpLogin,
            )

        companion object {
            /** Email (through recovery) or state hand over or lock the account. */
            private val UpdateUserRequest.movesAccount get() = email != null || traits != null || state != null

            /**
             * Where [kratos] (MP-written metadata_public) and [radar] say the user holds roles, as Keto objects.
             * [participantOnly]: only the projects of active participant roles (former projects are read-only).
             */
            fun roleScopes(
                kratos: KratosUser?,
                radar: RadarUser?,
                participantOnly: Boolean = false,
            ): Set<Pair<String, String>> {
                if (participantOnly) {
                    val kratosProjects =
                        kratos?.metadataPublic?.roles.orEmpty()
                            .filter { it.substringAfterLast(':') == PARTICIPANT && ':' in it }
                            .map { it.substringBeforeLast(':') }
                    val radarProjects = radar?.roles.orEmpty().filter { it.authorityName == PARTICIPANT }.mapNotNull { it.projectName }
                    return (kratosProjects + radarProjects).map { Namespaces.PROJECT to it }.toSet()
                }
                val platform = Namespaces.PLATFORM to Namespaces.PLATFORM_OBJECT
                val scopes = mutableSetOf<Pair<String, String>>()
                kratos?.metadataPublic?.let { metadata ->
                    if (metadata.authorities.any { it == SYS_ADMIN }) scopes += platform
                    for (role in metadata.roles) {
                        val authority = role.substringAfterLast(':')
                        val on = role.substringBeforeLast(':', missingDelimiterValue = "")
                        scopes +=
                            when {
                                on.isEmpty() -> platform
                                authority == ORGANIZATION_ADMIN -> Namespaces.ORGANIZATION to on
                                else -> Namespaces.PROJECT to on
                            }
                    }
                }
                radar?.roles?.forEach { role ->
                    when {
                        role.authorityName == SYS_ADMIN -> scopes += platform
                        role.organizationName != null -> scopes += Namespaces.ORGANIZATION to role.organizationName
                        role.projectName != null -> scopes += Namespaces.PROJECT to role.projectName
                    }
                }
                return scopes
            }

            private const val SYS_ADMIN = "ROLE_SYS_ADMIN"
            private const val ORGANIZATION_ADMIN = "ROLE_ORGANIZATION_ADMIN"
            private const val PARTICIPANT = "ROLE_PARTICIPANT"
        }
    }
