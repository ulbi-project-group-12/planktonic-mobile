package app.mobile.auth

import app.mobile.api.models.TokenPair

/**
 * The tokens every sign-in endpoint answers with (`accessToken`, `refreshToken`, `next`): the
 * `TokenPair` schema of the OpenAPI document. App code keeps its own name for it.
 */
typealias TokenResponse = TokenPair
