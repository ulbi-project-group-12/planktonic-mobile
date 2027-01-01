package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate401Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.AuthTwoFactorRecoveryCancel400Response
import app.mobile.api.models.GithubCompleteConnect200Response
import app.mobile.api.models.GithubCompleteConnectRequest
import app.mobile.api.models.GithubGetConnection200Response
import app.mobile.api.models.GithubStartConnect200Response
import app.mobile.api.models.GithubStartConnectRequest
import app.mobile.api.models.RateLimitedResponse

interface GithubConnectApi {
    /**
     * POST api/workspaces/{slug}/projects/{key}/github/connect/complete
     * Finish connecting GitHub after the return
     * Spends the one-time ticket of the return address. &#x60;choosing&#x60;: read the repositories from the connection. &#x60;install&#x60;: send the browser to &#x60;url&#x60; to install the App first.
     * Responses:
     *  - 200: What comes next
     *  - 400: An invalid body, not on the canonical application host, or a ticket that is unknown, spent, expired or not for this person and project
     *  - 401: Authentication required
     *  - 403: Connecting GitHub forbidden
     *  - 404: Project not found
     *  - 409: The App is still not installed, or suspended, or the project has a repository already
     *  - 429: Too many attempts
     *  - 502: GitHub did not answer as expected
     *  - 503: GitHub is unavailable on this server
     *
     * @param slug 
     * @param key 
     * @param githubCompleteConnectRequest 
     * @return [GithubCompleteConnect200Response]
     */
    @POST("api/workspaces/{slug}/projects/{key}/github/connect/complete")
    suspend fun githubCompleteConnect(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body githubCompleteConnectRequest: GithubCompleteConnectRequest): GithubCompleteConnect200Response

    /**
     * GET api/workspaces/{slug}/projects/{key}/github
     * Get the GitHub connection of a project
     * &#x60;disconnected&#x60; also when the caller may not see the connected repository. Those who manage the connection always see it.
     * Responses:
     *  - 200: The connection; the repositories to choose from only for the admin who went through GitHub
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 404: Project not found
     *  - 503: Temporarily unavailable
     *
     * @param slug 
     * @param key 
     * @return [GithubGetConnection200Response]
     */
    @GET("api/workspaces/{slug}/projects/{key}/github")
    suspend fun githubGetConnection(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String): GithubGetConnection200Response

    /**
     * POST api/workspaces/{slug}/projects/{key}/github/connect
     * Start connecting GitHub to a project
     * Send the browser to &#x60;url&#x60;. GitHub returns it to the project page with &#x60;#github_ticket&#x3D;…&#x60; or &#x60;#github_error&#x3D;&lt;code&gt;&#x60;.
     * Responses:
     *  - 200: The GitHub address
     *  - 400: Invalid workspace slug, project key or body, or not on the canonical application host
     *  - 401: Authentication required
     *  - 403: Connecting GitHub forbidden
     *  - 404: Project not found
     *  - 409: The project has a repository already
     *  - 429: Too many attempts
     *  - 502: GitHub did not answer as expected
     *  - 503: GitHub is unavailable on this server
     *
     * @param slug 
     * @param key 
     * @param githubStartConnectRequest 
     * @return [GithubStartConnect200Response]
     */
    @POST("api/workspaces/{slug}/projects/{key}/github/connect")
    suspend fun githubStartConnect(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body githubStartConnectRequest: GithubStartConnectRequest): GithubStartConnect200Response

}
