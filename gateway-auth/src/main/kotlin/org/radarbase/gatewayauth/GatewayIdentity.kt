package org.radarbase.gatewayauth

/**
 * Caller as stated by Oathkeeper's id_token. [ketoSubjectId] is the `user_name` claim when present,
 * else `sub`; [isService] marks client-credentials callers (`client_id` present, no `user_name`).
 */
data class GatewayIdentity(val ketoSubjectId: String, val isService: Boolean)
