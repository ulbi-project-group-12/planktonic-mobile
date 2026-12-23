package app.mobile.auth

import kotlinx.serialization.Serializable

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
