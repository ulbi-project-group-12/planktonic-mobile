package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthCompleteGithubLink200Response
import app.mobile.api.models.AuthCompleteGithubLink409Response
import app.mobile.api.models.AuthCompleteGithubLinkRequest
import app.mobile.api.models.AuthGithubComplete400Response
import app.mobile.api.models.AuthGithubComplete429Response
import app.mobile.api.models.AuthGithubCompleteRequest
import app.mobile.api.models.AuthRequestEmailLink503Response
import app.mobile.api.models.AuthStartGithubLink200Response
import app.mobile.api.models.AuthVerifyEmailLink200Response

interface GithubApi {
    /**
     * POST api/auth/github/link/complete
     * Confirm linking a GitHub account
     * Spends the link ticket of the settings redirect fragment.
     * Responses:
     *  - 200: The account is linked
     *  - 400: Invalid, used or expired ticket, or a body that fails the contract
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
     * The one-time ticket of the redirect fragment becomes an ordinary session: an access token in the body, the refresh token in the cookie.
     * Responses:
     *  - 200: Access token issued, with the stored return address
     *  - 400: Invalid, used or expired ticket, or a body that fails the contract
     *  - 401: The account is no longer active
     *  - 429: Too many attempts from this client
     *  - 503: Sign-in is unavailable
     *
     * @param authGithubCompleteRequest 
     * @return [AuthVerifyEmailLink200Response]
     */
    @POST("api/auth/github/complete")
    suspend fun authGithubComplete(@Body authGithubCompleteRequest: AuthGithubCompleteRequest): AuthVerifyEmailLink200Response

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

}
