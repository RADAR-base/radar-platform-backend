package org.radarbase.user.service

import org.radarbase.user.model.CreateParticipantRequest
import org.radarbase.user.model.KratosUser
import org.radarbase.user.model.ManagementPortalProxyResponse
import org.radarbase.user.model.NewAccount
import org.radarbase.user.model.NewUser
import org.radarbase.user.model.RadarAccount
import org.radarbase.user.model.RadarUser
import org.radarbase.user.model.TriggerRecoveryEmailRequest
import org.radarbase.user.model.UpdateUserRequest

/**
 * Researchers ("users") and participants of one MP project, joined with their Kratos identities.
 * `project` is always the MP project name; ids are Kratos identity ids. Kratos or MP failures are 503s.
 * Authorization is the caller's ([org.radarbase.user.resource.UserResource]).
 */
interface UserService {
    /** MP project name for [projectId], which may be MP's numeric id. */
    suspend fun resolveProjectName(projectId: String): String

    /** MP subject login of participant identity [participantId], as MP wrote it (`metadata_public.mp_login`). */
    suspend fun getParticipantLogin(participantId: String): String?

    suspend fun getIdentityByEmail(email: String): KratosUser?

    suspend fun getUsers(project: String): List<CombinedUser>

    /** Null unless [userId] is a user of [project]. */
    suspend fun getUser(
        project: String,
        userId: String,
    ): CombinedUser?

    suspend fun getUserByEmail(
        project: String,
        email: String,
    ): CombinedUser?

    suspend fun getParticipants(project: String): List<CombinedUser>

    /** Null unless [participantId] is a participant whose MP subject is in [project]. */
    suspend fun getParticipant(
        project: String,
        participantId: String,
    ): CombinedUser?

    /** Kratos first (email, state), then MP: a Kratos failure leaves MP untouched. */
    suspend fun updateUser(
        project: String,
        current: CombinedUser,
        request: UpdateUserRequest,
    ): CombinedUser

    suspend fun updateParticipant(
        project: String,
        current: CombinedUser,
        request: UpdateUserRequest,
    ): CombinedUser

    suspend fun createParticipant(
        project: String,
        request: CreateParticipantRequest,
    ): CombinedUser

    /** MP's answer; an MP error carries a generic message and a request id, never MP's body. */
    suspend fun createUser(
        project: String,
        user: NewUser,
    ): ManagementPortalProxyResponse

    suspend fun triggerRecoveryEmail(request: TriggerRecoveryEmailRequest): Boolean

    /** An account with no project or roles; 409 when its login or email is taken. */
    suspend fun createAccount(account: NewAccount): RadarAccount

    /** The MP accounts whose email is exactly [email]. */
    suspend fun findAccountsByEmail(email: String): List<RadarAccount>

    /** The MP account linked to Kratos identity [identityId], or null. */
    suspend fun findAccountByIdentity(identityId: String): RadarAccount?
}

data class CombinedUser(
    val id: String,
    val projectId: String,
    val email: String,
    val radarMpId: String?,
    val radarInfo: RadarUser?,
    val kratosInfo: KratosUser?,
)
