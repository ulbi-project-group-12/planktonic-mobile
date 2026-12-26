package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit400Response
import app.mobile.api.models.AdminAudit403Response
import app.mobile.api.models.AdminStats401Response
import app.mobile.api.models.AuthTwoFactorRecoveryCancel400Response
import app.mobile.api.models.GithubConnectRepositoryRequest
import app.mobile.api.models.GithubUpdateConnectionRequest
import app.mobile.api.models.RateLimitedResponse

interface ProjectReposApi {
    /**
     * PUT api/workspaces/{slug}/projects/{key}/github/repository
     * Connect a repository to a project
     * One of the &#x60;candidates&#x60; of the connection. A project has one repository, and a repository one project: disconnect first to choose another.
     * Responses:
     *  - 204: The repository is connected
     *  - 400: An invalid body or channel, or the list of repositories has expired
     *  - 401: Authentication required
     *  - 403: Connecting GitHub forbidden
     *  - 404: Project not found
     *  - 409: The project has a repository, or this one is connected elsewhere or not accessible
     *  - 429: Too many attempts
     *  - 502: GitHub did not answer as expected
     *  - 503: GitHub is unavailable on this server
     *
     * @param slug 
     * @param key 
     * @param githubConnectRepositoryRequest 
     * @return [Unit]
     */
    @PUT("api/workspaces/{slug}/projects/{key}/github/repository")
    suspend fun githubConnectRepository(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body githubConnectRepositoryRequest: GithubConnectRepositoryRequest)

    /**
     * DELETE api/workspaces/{slug}/projects/{key}/github/repository
     * Disconnect the repository of a project
     * Does nothing when no repository is connected.
     * Responses:
     *  - 204: No repository is connected
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 403: Connecting GitHub forbidden
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [Unit]
     */
    @DELETE("api/workspaces/{slug}/projects/{key}/github/repository")
    suspend fun githubDisconnectRepository(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String)

    /**
     * PATCH api/workspaces/{slug}/projects/{key}/github
     * Change the notification channel of the connected repository
     * 
     * Responses:
     *  - 204: The channel is changed
     *  - 400: An invalid body or channel
     *  - 401: Authentication required
     *  - 403: Connecting GitHub forbidden
     *  - 404: Project not found, or nothing is connected
     *
     * @param slug 
     * @param key 
     * @param githubUpdateConnectionRequest 
     * @return [Unit]
     */
    @PATCH("api/workspaces/{slug}/projects/{key}/github")
    suspend fun githubUpdateConnection(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body githubUpdateConnectionRequest: GithubUpdateConnectionRequest)

}
