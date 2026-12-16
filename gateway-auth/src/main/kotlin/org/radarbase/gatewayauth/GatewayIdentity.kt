package org.radarbase.gatewayauth

/**
 * Caller as stated by Oathkeeper's id_token.
 * - User: [ketoSubjectId] is the `user_name` claim (the MP login) when present; a `user_name` that is not a
 *   non-blank string is rejected. Without `user_name` it is `sub`.
 * - Service: [isService] only for client-credentials tokens, i.e. no `user_name` and `client_id == sub`
 *   (Hydra also puts `client_id` in user tokens, so its presence alone means nothing). Its [ketoSubjectId]
 *   is `client:<client_id>`, so a client can never collide with an MP login in Keto.
 */
data class GatewayIdentity(val ketoSubjectId: String, val isService: Boolean)
