package app.mobile.auth

import java.util.Base64
import java.util.UUID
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

/** A sign-in that may be over. [userId] is null while it is not known, see [TokenStore.user]. */
data class LastSignIn(val signIn: Int, val id: String, val userId: String?)

/**
 * The person signed out of the sign-in [id]; [author] is its user, null when the token does not say (UL-876).
 * It outlives the process, so what an interrupted sign-out did not erase is erased later. [mark] is its own: a
 * session that came back, as nothing of its end reached the disk, can be signed out of again.
 */
data class SignOutNote(val id: String, val author: String?, val mark: String = UUID.randomUUID().toString()) {
    /**
     * Whether an unsent message is to be erased: it is of that sign-in, or of the same author and not known to be
     * later. A sign-in names the notes it came after ([signInIdAfter]), so nothing written since is ever covered.
     */
    fun covers(authorId: String, signInId: String?): Boolean =
        signInId == id || (author == authorId && (signInId == null || mark !in signInId.substringAfter(AFTER, "").split(',')))
}

/** A new [StoredSession.signInId]; it names the [notes] that may still be on disk. */
fun signInIdAfter(notes: Set<SignOutNote>): String =
    UUID.randomUUID().toString() + if (notes.isEmpty()) "" else notes.joinToString(",", prefix = AFTER) { it.mark }

private const val AFTER = ">"

/** The user an access token names (its `sub`), unverified; null when it cannot be read. */
fun tokenUserId(accessToken: String): String? = try {
    val claims = accessToken.split('.').takeIf { it.size == 3 }?.let { Base64.getUrlDecoder().decode(it[1]).decodeToString() }
    ((claims?.let(Json::parseToJsonElement) as? JsonObject)?.get("sub") as? JsonPrimitive)?.contentOrNull
} catch (_: IllegalArgumentException) {
    null
}
