package org.radarbase.user.service

import jakarta.inject.Inject
import jakarta.inject.Singleton
import jakarta.ws.rs.BadRequestException
import jakarta.ws.rs.ClientErrorException
import jakarta.ws.rs.NotFoundException
import jakarta.ws.rs.ServiceUnavailableException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.radarbase.user.client.KratosClient
import org.radarbase.user.client.RadarClient
import org.radarbase.user.model.CreateParticipantRequest
import org.radarbase.user.model.KratosCreateIdentityRequest
import org.radarbase.user.model.KratosProject
import org.radarbase.user.model.KratosSubjectWebhookDTO
import org.radarbase.user.model.KratosTraits
import org.radarbase.user.model.KratosUser
import org.radarbase.user.model.ManagementPortalProxyResponse
import org.radarbase.user.model.NewAccount
import org.radarbase.user.model.NewRole
import org.radarbase.user.model.NewUser
import org.radarbase.user.model.RadarAccount
import org.radarbase.user.model.RadarUser
import org.radarbase.user.model.TriggerRecoveryEmailRequest
import org.radarbase.user.model.UpdateUserRequest
import org.slf4j.LoggerFactory
import java.util.UUID

@Singleton
class UserServiceImpl
    @Inject
    constructor(
        private val kratosClient: KratosClient,
        private val radarClient: RadarClient,
    ) : UserService {
        private val logger = LoggerFactory.getLogger(UserServiceImpl::class.java)

        override suspend fun resolveProjectName(projectId: String): String {
            // shortcut: an MP project whose name is all digits cannot be addressed by name; rename it if one appears.
            if (projectId.isEmpty() || projectId.any { it !in '0'..'9' }) return projectId
            val id = projectId.toLongOrNull() ?: throw NotFoundException()
            return radarClient.getProjects().find { it.id == id }?.projectName ?: throw NotFoundException()
        }

        override suspend fun getParticipantLogin(participantId: String): String? =
            participantIdentity(
                participantId,
            )?.metadataPublic?.mpLogin

        override suspend fun getIdentityByEmail(email: String): KratosUser? = kratosClient.getIdentityByEmail(email)

        override suspend fun getUsers(project: String): List<CombinedUser> =
            combine(radarClient.getUsers(project), kratosClient.getIdentities().filter { it.schemaId != PARTICIPANT_SCHEMA_ID }, project)

        override suspend fun getUser(
            project: String,
            userId: String,
        ): CombinedUser? {
            val kratosUser = kratosClient.getIdentity(userId)?.takeIf { it.schemaId != PARTICIPANT_SCHEMA_ID }
            // Only users of this project: the caller's permit is on the project, not on every identity.
            val radarUser = radarClient.getUsers(project).find { it.isLinkedTo(userId, kratosUser) } ?: return null
            return createCombinedUser(radarUser, kratosUser, project)
        }

        override suspend fun getUserByEmail(
            project: String,
            email: String,
        ): CombinedUser? {
            val kratosUser = kratosClient.getIdentityByEmail(email)?.takeIf { it.schemaId != PARTICIPANT_SCHEMA_ID } ?: return null
            val radarUser = radarClient.getUsers(project).find { it.isLinkedTo(kratosUser.id, kratosUser) } ?: return null
            return createCombinedUser(radarUser, kratosUser, project)
        }

        override suspend fun getParticipants(project: String): List<CombinedUser> =
            combine(
                radarClient.getParticipants(project),
                kratosClient.getIdentities().filter { it.schemaId == PARTICIPANT_SCHEMA_ID },
                project,
            )

        override suspend fun getParticipant(
            project: String,
            participantId: String,
        ): CombinedUser? {
            val kratosUser = participantIdentity(participantId) ?: return null
            val login = kratosUser.metadataPublic?.mpLogin ?: return null
            // The subject's project is MP's, not the participant-editable traits'.
            val radarParticipant = radarClient.getParticipant(project, login)?.takeIf { it.project?.projectName == project } ?: return null
            return createCombinedUser(radarParticipant, kratosUser, project)
        }

        override suspend fun updateUser(
            project: String,
            current: CombinedUser,
            request: UpdateUserRequest,
        ): CombinedUser {
            rejectForbiddenChanges(request, current.kratosInfo)
            val kratosUser = patchKratos(current, request)
            val radarUser =
                current.radarInfo?.let {
                    if (request.changesManagementPortal) radarClient.updateUser(project, it.login, applyRadarUpdates(it, request)) else it
                }
            return createCombinedUser(radarUser, kratosUser, project)
        }

        override suspend fun updateParticipant(
            project: String,
            current: CombinedUser,
            request: UpdateUserRequest,
        ): CombinedUser {
            rejectForbiddenChanges(request, current.kratosInfo)
            val kratosUser = patchKratos(current, request)
            val radarParticipant =
                current.radarInfo?.let {
                    if (request.changesManagementPortal) {
                        radarClient.updateParticipant(
                            project,
                            it.login,
                            applyRadarUpdates(it, request),
                        )
                    } else {
                        it
                    }
                }
            return createCombinedUser(radarParticipant, kratosUser, project)
        }

        override suspend fun createParticipant(
            project: String,
            request: CreateParticipantRequest,
        ): CombinedUser {
            val createdIdentity =
                kratosClient.createIdentity(
                    KratosCreateIdentityRequest(
                        schemaId = PARTICIPANT_SCHEMA_ID,
                        traits =
                            KratosTraits(
                                email = request.email,
                                projects = listOf(KratosProject(id = project, name = null, userId = request.projectUserId)),
                            ),
                        state = request.state,
                    ),
                )

            val webhookOk =
                radarClient.callKratosSubjectsWebhook(
                    KratosSubjectWebhookDTO(
                        identity =
                            KratosSubjectWebhookDTO.Identity(
                                id = createdIdentity.id,
                                schemaId = createdIdentity.schemaId,
                                traits =
                                    KratosSubjectWebhookDTO.Traits(
                                        email = request.email,
                                        projects =
                                            listOf(
                                                KratosSubjectWebhookDTO.ProjectTrait(id = project, userId = request.projectUserId),
                                            ),
                                    ),
                            ),
                    ),
                )
            // MP may not have it yet, or may have refused the login because another subject holds it.
            // That subject is not this participant: show it only if it is in this project and not linked elsewhere.
            val radarParticipant =
                try {
                    radarClient.getParticipant(project, request.projectUserId)
                        ?.takeIf { it.project?.projectName == project && (it.identity == null || it.identity == createdIdentity.id) }
                } catch (e: ServiceUnavailableException) {
                    if (webhookOk) throw e
                    null
                }
            if (!webhookOk && radarParticipant?.identity != createdIdentity.id) {
                // An identity without its MP subject cannot be used, and would make a retry 409 on the email.
                logger.warn("participant_webhook_failed identity={}", createdIdentity.id)
                try {
                    kratosClient.deleteIdentity(createdIdentity.id)
                } catch (e: ServiceUnavailableException) {
                    logger.error("participant_orphan_identity identity={}", createdIdentity.id)
                }
                throw ServiceUnavailableException()
            }
            return createCombinedUser(radarParticipant, createdIdentity, project)
        }

        override suspend fun createUser(
            project: String,
            user: NewUser,
        ): ManagementPortalProxyResponse {
            val projectIds =
                if (user.roles.any {
                        it.projectName != null
                    }
                ) {
                    radarClient.getProjects().associate { it.projectName to it.id }
                } else {
                    emptyMap()
                }
            val organizationIds =
                if (user.roles.any { it.organizationName != null }) {
                    radarClient.getOrganizations().associate { it.name to it.id }
                } else {
                    emptyMap()
                }
            val body =
                buildJsonObject {
                    // MP needs a login; it is never the caller's to pick (it is the Keto subject of the new user).
                    put("login", UUID.randomUUID().toString())
                    put("firstName", user.firstName)
                    put("lastName", user.lastName)
                    put("email", user.email)
                    put("langKey", user.langKey)
                    put("roles", buildJsonArray { user.roles.forEach { add(it.toManagementPortal(projectIds, organizationIds)) } })
                }
            val response = radarClient.createUserRaw(project, body.toString())
            if (response.status in 200..299) return response.copy(body = response.body?.let(::createdUserView))
            val requestId = UUID.randomUUID().toString()
            logger.warn("mp_create_user_failed status={} request_id={}", response.status, requestId)
            val error =
                buildJsonObject {
                    put("error", "management_portal_error")
                    put("error_description", "Management Portal did not create the user")
                    put("request_id", requestId)
                }
            return ManagementPortalProxyResponse(if (response.status in 400..499) response.status else 502, error.toString())
        }

        /** Upstream MP answers with its User entity, resetKey included: pass on only these fields (N-2). */
        private fun createdUserView(body: String): String {
            val user = Json.parseToJsonElement(body).jsonObject
            return JsonObject(user.filterKeys { it in CREATED_USER_FIELDS }).toString()
        }

        override suspend fun createAccount(account: NewAccount): RadarAccount = radarClient.createAccount(account.login, account.email)

        // MP's email filter is a LIKE, so keep only exact matches.
        override suspend fun findAccountsByEmail(email: String): List<RadarAccount> =
            radarClient.findAccountsByEmail(email).filter { it.email.equals(email, ignoreCase = true) }

        override suspend fun findAccountByIdentity(identityId: String): RadarAccount? {
            val email = kratosClient.getIdentity(identityId)?.traits?.email ?: return null
            return radarClient.findAccountsByEmail(email).firstOrNull { it.identity == identityId }
        }

        override suspend fun triggerRecoveryEmail(request: TriggerRecoveryEmailRequest): Boolean {
            val method = request.method?.trim().takeUnless { it.isNullOrEmpty() } ?: "link"
            return kratosClient.triggerRecoveryEmail(request.email, method)
        }

        private suspend fun participantIdentity(participantId: String) =
            kratosClient.getIdentity(participantId)?.takeIf { it.schemaId == PARTICIPANT_SCHEMA_ID }

        /** Email and state only, as a JSON Patch; nothing is sent when neither changes. */
        private suspend fun patchKratos(
            current: CombinedUser,
            request: UpdateUserRequest,
        ): KratosUser? {
            val identity = current.kratosInfo
            val email = (request.email ?: request.traits?.email)?.takeIf { it != identity?.traits?.email }
            val state = request.state?.takeIf { it != identity?.state }
            if (email == null && state == null) return identity
            if (identity == null) throw ClientErrorException("No identity to change", 409)
            return kratosClient.patchIdentity(identity.id, email, state)
        }

        /** Checked before anything is written. */
        private fun rejectForbiddenChanges(
            updateRequest: UpdateUserRequest,
            currentKratosUser: KratosUser?,
        ) {
            // MP is the only writer of metadata_public: its roles, authorities and scope end up in access tokens.
            if (updateRequest.metadataPublic != null) throw BadRequestException("metadataPublic cannot be changed")
            // Project membership is MP's: traits may carry the email only, with projects exactly as they are.
            if (updateRequest.traits != null && updateRequest.traits.projects != currentKratosUser?.traits?.projects) {
                throw BadRequestException("traits.projects cannot be changed")
            }
        }

        private fun applyRadarUpdates(
            currentUser: RadarUser,
            updateRequest: UpdateUserRequest,
        ): RadarUser =
            currentUser.copy(
                status = updateRequest.status ?: currentUser.status,
                group = updateRequest.studyGroup ?: currentUser.group,
                attributes = updateRequest.attributes ?: currentUser.attributes,
                dateOfBirth = updateRequest.dateOfBirth ?: currentUser.dateOfBirth,
                personName = updateRequest.personName ?: currentUser.personName,
            )

        /** By Kratos identity id or MP-written mp_login only: emails and external ids are not MP's link (R39). */
        private fun combine(
            radarUsers: List<RadarUser>,
            kratosUsers: List<KratosUser>,
            project: String,
        ): List<CombinedUser> {
            val kratosById = kratosUsers.associateBy { it.id }
            val kratosByMpLogin = kratosUsers.filter { it.metadataPublic?.mpLogin != null }.associateBy { it.metadataPublic?.mpLogin }
            return radarUsers.map { radarUser ->
                val kratosUser = radarUser.identity?.let { kratosById[it] } ?: kratosByMpLogin[radarUser.login]
                createCombinedUser(radarUser, kratosUser, project)
            }
        }

        private fun RadarUser.isLinkedTo(
            identityId: String,
            identity: KratosUser?,
        ) = this.identity == identityId || (identity?.metadataPublic?.mpLogin != null && login == identity.metadataPublic.mpLogin)

        private fun createCombinedUser(
            radarUser: RadarUser?,
            kratosUser: KratosUser?,
            project: String,
        ): CombinedUser =
            CombinedUser(
                id = kratosUser?.id ?: radarUser?.login ?: throw IllegalArgumentException("no user"),
                projectId = project,
                email = kratosUser?.traits?.email ?: "",
                radarMpId = radarUser?.login,
                radarInfo = radarUser,
                kratosInfo = kratosUser,
            )

        private fun NewRole.toManagementPortal(
            projectIds: Map<String, Long>,
            organizationIds: Map<String, Long>,
        ) = buildJsonObject {
            put("authorityName", authorityName)
            projectName?.let {
                put("projectName", it)
                put("projectId", projectIds[it] ?: throw BadRequestException("Unknown project"))
            }
            organizationName?.let {
                put("organizationName", it)
                put("organizationId", organizationIds[it] ?: throw BadRequestException("Unknown organization"))
            }
        }

        companion object {
            const val PARTICIPANT_SCHEMA_ID = "subject"
            private val CREATED_USER_FIELDS =
                setOf("id", "login", "firstName", "lastName", "email", "activated", "langKey", "roles", "identity")
        }
    }

/** Fields MP stores (the rest are Kratos'). */
val UpdateUserRequest.changesManagementPortal: Boolean
    get() = status != null || studyGroup != null || attributes != null || dateOfBirth != null || personName != null
