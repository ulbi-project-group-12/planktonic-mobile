package app.mobile.auth

import kotlinx.serialization.Serializable

/**
 * The session's token pair. The server rotates the refresh token on every refresh (UL-492): the
 * pair is always replaced whole, and an old refresh token is never sent again (reusing one ends the
 * whole session family).
 */
@Serializable
data class Tokens(val accessToken: String, val refreshToken: String)
