package org.radarbase.user.model

import jakarta.ws.rs.BadRequestException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

/**
 * A researcher to create in MP: only what a caller may choose. MP's login, activation, authorities,
 * access token and identity link are never taken from callers (spec §8.1, R35).
 */
@Serializable
data class NewUser(
    val email: String,
    val firstName: String? = null,
    val lastName: String? = null,
    val langKey: String? = null,
    val roles: List<NewRole> = emptyList(),
) {
    companion object {
        private val USER_FIELDS = setOf("email", "firstName", "lastName", "langKey", "roles")
        private val ROLE_FIELDS = setOf("projectName", "organizationName", "authorityName")

        /** @throws BadRequestException for any field not listed above, or a role without its project or organization. */
        fun parse(body: String): NewUser {
            val json =
                try {
                    Json.parseToJsonElement(body).jsonObject
                } catch (e: IllegalArgumentException) {
                    throw BadRequestException("Body must be a JSON object")
                }
            json.requireOnly(USER_FIELDS)
            (json["roles"] as? JsonArray)?.forEach { role ->
                (role as? JsonObject ?: throw BadRequestException("Invalid role")).requireOnly(ROLE_FIELDS)
            }
            val user =
                try {
                    Json.decodeFromJsonElement<NewUser>(json)
                } catch (e: SerializationException) {
                    throw BadRequestException("Invalid user")
                } catch (e: IllegalArgumentException) {
                    throw BadRequestException("Invalid user")
                }
            user.roles.forEach { it.scope }
            return user
        }

        private fun JsonObject.requireOnly(allowed: Set<String>) {
            if (!allowed.containsAll(keys)) throw BadRequestException("Unsupported fields: ${(keys - allowed).sorted()}")
        }
    }
}

@Serializable
data class NewRole(
    val projectName: String? = null,
    val organizationName: String? = null,
    val authorityName: String,
) {
    enum class Scope { GLOBAL, ORGANIZATION, PROJECT }

    /** @throws BadRequestException unless the role names exactly what its authority is granted on. */
    val scope: Scope
        get() {
            val scope =
                when (authorityName) {
                    "ROLE_SYS_ADMIN" -> Scope.GLOBAL
                    "ROLE_ORGANIZATION_ADMIN" -> Scope.ORGANIZATION
                    "ROLE_PROJECT_ADMIN", "ROLE_PROJECT_OWNER", "ROLE_PROJECT_AFFILIATE", "ROLE_PROJECT_ANALYST" -> Scope.PROJECT
                    // Participant roles belong to subjects, not researchers.
                    else -> throw BadRequestException("Unsupported authority")
                }
            val named = (projectName != null) to (organizationName != null)
            val expected =
                when (scope) {
                    Scope.GLOBAL -> false to false
                    Scope.ORGANIZATION -> false to true
                    Scope.PROJECT -> true to false
                }
            if (named != expected) throw BadRequestException("A $authorityName role names ${scope.name.lowercase()} scope only")
            return scope
        }
}
