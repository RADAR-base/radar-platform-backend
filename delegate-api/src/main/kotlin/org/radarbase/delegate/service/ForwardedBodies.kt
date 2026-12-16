package org.radarbase.delegate.service

import jakarta.ws.rs.BadRequestException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The bodies delegate-api sends user-service, built from the caller's JSON with only the fields user-service
 * accepts. Anything else the frontend sends (`login`, `authorities`, `activated`, `metadataPublic`, ...) is dropped,
 * never forwarded: MP alone decides those (spec §8.1).
 */
object ForwardedBodies {
    private val NEW_USER = setOf("email", "firstName", "lastName", "langKey")
    private val NEW_PARTICIPANT = setOf("email", "projectUserId", "state")

    /** user-service's `UpdateUserRequest` without `metadataPublic`, which it always refuses. */
    private val UPDATE = setOf("email", "status", "studyGroup", "attributes", "dateOfBirth", "personName", "state", "traits")
    private val ROLE = setOf("projectName", "organizationName", "authorityName")

    /**
     * A researcher for [project]. A role naming neither project nor organization (or a bare authority string) is a
     * role in [project]; user-service checks `ROLE_UPDATE` where each role is and refuses what does not fit.
     */
    fun newUser(
        body: String,
        project: String,
    ): String {
        val json = parse(body)
        val roles =
            (json["roles"] as? JsonArray)?.map { role ->
                val fields =
                    when {
                        role is JsonPrimitive && role.isString -> JsonObject(mapOf("authorityName" to role))
                        role is JsonObject -> role.only(ROLE)
                        else -> throw BadRequestException("Invalid role")
                    }
                if ("projectName" in fields || "organizationName" in fields) {
                    fields
                } else {
                    JsonObject(fields + ("projectName" to JsonPrimitive(project)))
                }
            }
        return JsonObject(json.only(NEW_USER) + listOfNotNull(roles?.let { "roles" to JsonArray(it) })).toString()
    }

    fun newParticipant(body: String): String = parse(body).only(NEW_PARTICIPANT).toString()

    fun update(body: String): String = parse(body).only(UPDATE).toString()

    private fun parse(body: String): JsonObject =
        try {
            Json.parseToJsonElement(body) as? JsonObject
        } catch (e: IllegalArgumentException) {
            null
        } ?: throw BadRequestException("Body must be a JSON object")

    private fun JsonObject.only(fields: Set<String>): JsonObject = JsonObject(filterKeys { it in fields })
}
