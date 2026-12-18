package org.radarbase.user.model

import kotlinx.serialization.Serializable

/** An MP account without project or roles; [identity] is null when MP could not create its Kratos identity. */
@Serializable
data class RadarAccount(
    val login: String,
    val email: String,
    val identity: String? = null,
)

@Serializable
data class NewAccount(
    val login: String,
    val email: String,
)
