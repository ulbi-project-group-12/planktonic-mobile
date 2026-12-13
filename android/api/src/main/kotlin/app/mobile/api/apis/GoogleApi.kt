package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit400Response
import app.mobile.api.models.AdminAudit403Response
import app.mobile.api.models.AuthAppleSignIn200Response
import app.mobile.api.models.AuthAppleSignIn401Response
import app.mobile.api.models.AuthAppleSignIn403Response
import app.mobile.api.models.AuthAppleSignIn429Response
import app.mobile.api.models.AuthGoogleNonce200Response
import app.mobile.api.models.AuthGoogleSignInRequest

interface GoogleApi {
    /**
     * POST api/auth/google/nonce
     * Get a nonce for sign-in with Google
     * A single-use nonce, valid for ten minutes, to pass to Google Sign-In; the ID token carries it back.
     * Responses:
     *  - 200: The nonce
     *  - 429: Too many attempts from this client
     *  - 503: Sign-in with Google is unavailable
     *
     * @return [AuthGoogleNonce200Response]
     */
    @POST("api/auth/google/nonce")
    suspend fun authGoogleNonce(): AuthGoogleNonce200Response

    /**
     * POST api/auth/google
     * Sign in with a Google ID token
     * Verifies the ID token (signature, issuer, audience, expiry, nonce) and signs the Google account in: by its link, else by a verified matching address, else as a new account. The web gets the refresh token as the cookie, a native app (&#x60;X-Client&#x60;) in the body. An account with two-factor authentication answers the 401 challenge of the password sign-in.
     * Responses:
     *  - 200: Access token issued
     *  - 400: A body that fails the contract
     *  - 401: An invalid token or nonce, a deactivated account, or the second factor is due
     *  - 403: This Google account cannot sign in here
     *  - 429: Too many attempts from this client
     *  - 503: Sign-in with Google is unavailable
     *
     * @param authGoogleSignInRequest 
     * @return [AuthAppleSignIn200Response]
     */
    @POST("api/auth/google")
    suspend fun authGoogleSignIn(@Body authGoogleSignInRequest: AuthGoogleSignInRequest): AuthAppleSignIn200Response

}
