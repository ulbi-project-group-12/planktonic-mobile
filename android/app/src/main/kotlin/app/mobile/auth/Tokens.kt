package app.mobile.auth

import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The session's token pair. The server rotates the refresh token on every refresh (UL-492): the
 * pair is always replaced whole, and an old refresh token is never sent again (reusing one ends the
 * whole session family).
 */
@Serializable
data class Tokens(val accessToken: String, val refreshToken: String)

/**
 * The stored pair and the sign-in it came from (UL-775). Rotation keeps [signIn], a new sign-in
 * raises it, so a late answer can tell its own session from one that replaced it. The number only
 * orders the sign-ins of one process; it is not persisted. [signInId] is: it tells what was saved in this
 * sign-in from what an earlier one left, also after a restart.
 */
data class StoredSession(val tokens: Tokens, val signIn: Int, val signInId: String = "")

/** A sign-in that may be over. [userId] is its token's, null when that cannot be read. */
data class LastSignIn(val signIn: Int, val id: String, val userId: String?)

/** The user an access token names (its `sub`), unverified; null when it cannot be read. */
fun tokenUserId(accessToken: String): String? = try {
    val claims = accessToken.split('.').takeIf { it.size == 3 }?.let { Base64.getUrlDecoder().decode(it[1]).decodeToString() }
    ((claims?.let(Json::parseToJsonElement) as? JsonObject)?.get("sub") as? JsonPrimitive)?.contentOrNull
} catch (_: IllegalArgumentException) {
    null
}
