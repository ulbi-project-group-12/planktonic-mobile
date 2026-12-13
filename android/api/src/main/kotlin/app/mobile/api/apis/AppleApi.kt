package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit400Response
import app.mobile.api.models.AdminAudit403Response
import app.mobile.api.models.AuthAppleAndroidCompleteRequest
import app.mobile.api.models.AuthAppleAndroidStart200Response
import app.mobile.api.models.AuthAppleAndroidStartRequest
import app.mobile.api.models.AuthAppleNonce200Response
import app.mobile.api.models.AuthAppleSignIn200Response
import app.mobile.api.models.AuthAppleSignIn401Response
import app.mobile.api.models.AuthAppleSignIn403Response
import app.mobile.api.models.AuthAppleSignIn429Response
import app.mobile.api.models.AuthAppleSignInRequest

interface AppleApi {
    /**
     * POST api/auth/apple/android/complete
     * Finish Sign in with Apple on Android
     * Spends the deep link code with the PKCE verifier and signs in like &#x60;POST /api/auth/apple&#x60;, including the two-factor challenge. Send &#x60;X-Client: android&#x60; for the refresh token in the body.
     * Responses:
     *  - 200: Access token issued
     *  - 400: A body that fails the contract
     *  - 401: An unknown or spent code, a wrong verifier, an invalid token, or the second factor is due
     *  - 403: This Apple account cannot sign in here
     *  - 429: Too many attempts from this client
     *  - 503: Sign in with Apple on Android is unavailable
     *
     * @param authAppleAndroidCompleteRequest 
     * @return [AuthAppleSignIn200Response]
     */
    @POST("api/auth/apple/android/complete")
    suspend fun authAppleAndroidComplete(@Body authAppleAndroidCompleteRequest: AuthAppleAndroidCompleteRequest): AuthAppleSignIn200Response

    /**
     * POST api/auth/apple/android/start
     * Start Sign in with Apple on Android
     * Apple has no Android SDK: open &#x60;authorizeUrl&#x60; in a Custom Tab. Apple posts its answer to the api, which sends the browser to &#x60;APPLE_SIGNIN_ANDROID_REDIRECT_URI&#x60; with &#x60;code&#x60; and &#x60;state&#x60; (or &#x60;error&#x60;: cancelled, failed, invalid_state, unavailable). Spend the code with the PKCE verifier on &#x60;POST /api/auth/apple/android/complete&#x60; within two minutes.
     * Responses:
     *  - 200: Apple authorization address and the flow state
     *  - 400: A body that fails the contract
     *  - 429: Too many attempts from this client
     *  - 503: Sign in with Apple on Android is unavailable
     *
     * @param authAppleAndroidStartRequest 
     * @return [AuthAppleAndroidStart200Response]
     */
    @POST("api/auth/apple/android/start")
    suspend fun authAppleAndroidStart(@Body authAppleAndroidStartRequest: AuthAppleAndroidStartRequest): AuthAppleAndroidStart200Response

    /**
     * POST api/auth/apple/nonce
     * Get a nonce for Sign in with Apple
     * A single-use nonce, valid for ten minutes. The native apps pass Apple its SHA-256 (lowercase hex), the web the value itself; the identity token carries it back. Also names the Services ID and return URL for Sign in with Apple JS.
     * Responses:
     *  - 200: The nonce
     *  - 429: Too many attempts from this client
     *  - 503: Sign in with Apple is unavailable
     *
     * @return [AuthAppleNonce200Response]
     */
    @POST("api/auth/apple/nonce")
    suspend fun authAppleNonce(): AuthAppleNonce200Response

    /**
     * POST api/auth/apple
     * Sign in with an Apple identity token
     * Verifies the identity token (ES256 signature, issuer, audience, expiry, nonce) and signs the Apple account in: by its link, else by a verified matching address (a private relay address included), else as a new account named by &#x60;name&#x60;. The authorization code is exchanged for the refresh token Apple needs to revoke the authorization on account deletion. The web gets the refresh token as the cookie, a native app (&#x60;X-Client&#x60;) in the body. An account with two-factor authentication answers the 401 challenge of the password sign-in.
     * Responses:
     *  - 200: Access token issued
     *  - 400: A body that fails the contract
     *  - 401: An invalid token or nonce, a deactivated account, or the second factor is due
     *  - 403: This Apple account cannot sign in here
     *  - 429: Too many attempts from this client
     *  - 503: Sign in with Apple is unavailable
     *
     * @param authAppleSignInRequest 
     * @return [AuthAppleSignIn200Response]
     */
    @POST("api/auth/apple")
    suspend fun authAppleSignIn(@Body authAppleSignInRequest: AuthAppleSignInRequest): AuthAppleSignIn200Response

}
