package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit403Response
import app.mobile.api.models.AuthCompleteGithubLink200Response
import app.mobile.api.models.AuthCompleteGithubLink409Response
import app.mobile.api.models.AuthCompleteGithubLinkRequest
import app.mobile.api.models.AuthCompleteGithubNative200Response
import app.mobile.api.models.AuthCompleteGithubNative400Response
import app.mobile.api.models.AuthCompleteGithubNative403Response
import app.mobile.api.models.AuthCompleteGithubNative502Response
import app.mobile.api.models.AuthCompleteGithubNativeLink403Response
import app.mobile.api.models.AuthCompleteGithubNativeRequest
import app.mobile.api.models.AuthGithubComplete200Response
import app.mobile.api.models.AuthGithubComplete400Response
import app.mobile.api.models.AuthGithubComplete401Response
import app.mobile.api.models.AuthGithubComplete429Response
import app.mobile.api.models.AuthGithubCompleteRequest
import app.mobile.api.models.AuthStartGithubLink200Response
import app.mobile.api.models.AuthStartGithubNativeLink200Response
import app.mobile.api.models.AuthStartGithubNativeLinkRequest

interface GithubApi {
    /**
     * POST api/auth/github/link/complete
     * Confirm linking a GitHub account
     * Spends the link ticket of the settings redirect fragment.
     * Responses:
     *  - 200: The account is linked
     *  - 400: Invalid, used or expired ticket, or a body that fails the contract
     *  - 401: The account is no longer active
     *  - 409: This GitHub account belongs to another user
     *  - 429: Too many attempts from this client
     *  - 503: GitHub linking is unavailable
     *
     * @param authCompleteGithubLinkRequest 
     * @return [AuthCompleteGithubLink200Response]
     */
    @POST("api/auth/github/link/complete")
    suspend fun authCompleteGithubLink(@Body authCompleteGithubLinkRequest: AuthCompleteGithubLinkRequest): AuthCompleteGithubLink200Response

    /**
     * POST api/auth/github/native/complete
     * Finish sign-in with GitHub in a native app
     * Exchanges the code of GitHub&#39;s redirect with the app&#39;s PKCE verifier and starts a native session: both tokens in the body, no cookie. Needs &#x60;X-Client: ios|android&#x60;; the web keeps the redirect flow. An account with two-factor authentication answers the 401 challenge of the password sign-in instead.
     * Responses:
     *  - 200: A native session
     *  - 400: Unknown, spent or expired state, a verifier that does not match, a request without a native X-Client, or a body that fails the contract
     *  - 401: The account is no longer active, or the second factor is due
     *  - 403: This GitHub account cannot sign in here
     *  - 429: Too many attempts from this client
     *  - 502: GitHub refused the code or did not answer
     *  - 503: Sign-in with GitHub is unavailable
     *
     * @param authCompleteGithubNativeRequest 
     * @return [AuthCompleteGithubNative200Response]
     */
    @POST("api/auth/github/native/complete")
    suspend fun authCompleteGithubNative(@Body authCompleteGithubNativeRequest: AuthCompleteGithubNativeRequest): AuthCompleteGithubNative200Response

    /**
     * POST api/auth/github/native/link/complete
     * Finish linking a GitHub account in a native app
     * Exchanges the code of GitHub&#39;s redirect with the app&#39;s PKCE verifier and links the account to the signed-in caller, like the web settings confirmation (UL-776). Needs &#x60;X-Client: ios|android&#x60;.
     * Responses:
     *  - 200: The account is linked
     *  - 400: Unknown, spent or expired state, a state of another user or of a sign-in flow, a verifier that does not match, a request without a native X-Client, or a body that fails the contract
     *  - 401: The account is no longer active
     *  - 403: GitHub vouches for no verified email
     *  - 409: This GitHub account belongs to another user
     *  - 429: Too many attempts from this client
     *  - 502: GitHub refused the code or did not answer
     *  - 503: Sign-in with GitHub is unavailable
     *
     * @param authCompleteGithubNativeRequest 
     * @return [AuthCompleteGithubLink200Response]
     */
    @POST("api/auth/github/native/link/complete")
    suspend fun authCompleteGithubNativeLink(@Body authCompleteGithubNativeRequest: AuthCompleteGithubNativeRequest): AuthCompleteGithubLink200Response

    /**
     * GET api/auth/github/callback
     * GitHub OAuth callback
     * Verifies state and nonce, resolves the identity and redirects to the web app with a one-time ticket (or an error) in the fragment.
     * Responses:
     *  - 200: 
     *
     * @return [Unit]
     */
    @GET("api/auth/github/callback")
    suspend fun authGithubCallback()

    /**
     * POST api/auth/github/complete
     * Spend the sign-in ticket
     * The one-time ticket of the redirect fragment becomes an ordinary session: an access token in the body, the refresh token in the cookie. An account with two-factor authentication answers the 401 challenge of the password sign-in instead.
     * Responses:
     *  - 200: Access token issued, with the stored return address
     *  - 400: Invalid, used or expired ticket, or a body that fails the contract
     *  - 401: The account is no longer active, or the second factor is due
     *  - 429: Too many attempts from this client
     *  - 503: Sign-in is unavailable
     *
     * @param authGithubCompleteRequest 
     * @return [AuthGithubComplete200Response]
     */
    @POST("api/auth/github/complete")
    suspend fun authGithubComplete(@Body authGithubCompleteRequest: AuthGithubCompleteRequest): AuthGithubComplete200Response

    /**
     * GET api/auth/github
     * Start sign-in with GitHub
     * Redirects to GitHub authorization with state and PKCE, or to the done page with an error fragment.
     * Responses:
     *  - 200: 
     *
     * @return [Unit]
     */
    @GET("api/auth/github")
    suspend fun authStartGithub()

    /**
     * POST api/auth/github/link
     * Start linking a GitHub account
     * The signed-in user is sent to GitHub authorization; the settings screen confirms the link afterwards, so a flow one person starts cannot attach a GitHub account to another account.
     * Responses:
     *  - 200: The GitHub authorization address
     *  - 400: The flow must start on the canonical application host
     *  - 429: Too many attempts from this client
     *  - 503: Sign-in with GitHub is unavailable
     *
     * @return [AuthStartGithubLink200Response]
     */
    @POST("api/auth/github/link")
    suspend fun authStartGithubLink(): AuthStartGithubLink200Response

    /**
     * POST api/auth/github/native/start
     * Start sign-in with GitHub from a native app
     * Stores the app&#39;s PKCE S256 challenge under a new state and returns the GitHub authorization address for the native redirect (UL-495). The app opens it in ASWebAuthenticationSession or a Custom Tab.
     * Responses:
     *  - 200: The authorization address and its state
     *  - 400: A body that fails the contract
     *  - 429: Too many attempts from this client
     *  - 503: Sign-in with GitHub is unavailable
     *
     * @param authStartGithubNativeLinkRequest 
     * @return [AuthStartGithubNativeLink200Response]
     */
    @POST("api/auth/github/native/start")
    suspend fun authStartGithubNative(@Body authStartGithubNativeLinkRequest: AuthStartGithubNativeLinkRequest): AuthStartGithubNativeLink200Response

    /**
     * POST api/auth/github/native/link/start
     * Start linking a GitHub account from a native app
     * Stores the app&#39;s PKCE S256 challenge with the signed-in user&#39;s id under a new state and returns the GitHub authorization address for the native redirect (UL-776). The address asks GitHub for the account picker, so the wrong account is not linked silently.
     * Responses:
     *  - 200: The authorization address and its state
     *  - 400: A body that fails the contract
     *  - 429: Too many attempts from this client
     *  - 503: Sign-in with GitHub is unavailable
     *
     * @param authStartGithubNativeLinkRequest 
     * @return [AuthStartGithubNativeLink200Response]
     */
    @POST("api/auth/github/native/link/start")
    suspend fun authStartGithubNativeLink(@Body authStartGithubNativeLinkRequest: AuthStartGithubNativeLinkRequest): AuthStartGithubNativeLink200Response

}
