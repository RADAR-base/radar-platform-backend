package org.radarbase.user.model

import kotlinx.serialization.Serializable

/**
 * Request DTO for updating a user or participant
 * Fields are optional to support partial updates
 */
@Serializable
data class UpdateUserRequest(
    val email: String? = null,
    val status: String? = null,
    val studyGroup: String? = null,
    val attributes: Map<String, String>? = null,
    val dateOfBirth: String? = null,
    val personName: String? = null,
    // Kratos state (active, inactive, etc.)
    val state: String? = null,
    // Replaces the Kratos traits; traits.projects must be unchanged (else 400)
    val traits: KratosTraits? = null,
    // Always rejected (400): MP is the only writer of metadata_public
    val metadataPublic: KratosMetadataPublic? = null,
)
