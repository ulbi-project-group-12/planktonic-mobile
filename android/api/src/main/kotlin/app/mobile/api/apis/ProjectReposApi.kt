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
import app.mobile.api.models.GithubConnectRepositoryRequest
import app.mobile.api.models.GithubUpdateConnectionRequest
import app.mobile.api.models.RateLimitedResponse

interface ProjectReposApi {
    /**
     * PUT api/workspaces/{slug}/projects/{key}/github/repository
     * Connect a repository to a project
     * One of the &#x60;candidates&#x60; of the connection. A project has one repository, and a repository one project: disconnect first to choose another. &#x60;visibility&#x60; says who sees it from the start: without it, only the readers of the notification channel (&#x60;CHANNEL&#x60;).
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
     * Change the channel, the visibility or the move rules of the connected repository
     * A channel, a visibility, rules or several; &#x60;visibility&#x60; and &#x60;rules&#x60; need the &#x60;repoId&#x60; they were chosen for. A rule that &#x60;rules&#x60; does not name stays as it is. Under &#x60;CHANNEL&#x60; only the readers of the notification channel see the repository, and nobody while it has no channel.
     * Responses:
     *  - 204: The connection is changed
     *  - 400: An invalid body or channel
     *  - 401: Authentication required
     *  - 403: Connecting GitHub forbidden
     *  - 404: Project not found, or nothing is connected
     *  - 409: Another repository is connected by now
     *
     * @param slug 
     * @param key 
     * @param githubUpdateConnectionRequest 
     * @return [Unit]
     */
    @PATCH("api/workspaces/{slug}/projects/{key}/github")
    suspend fun githubUpdateConnection(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body githubUpdateConnectionRequest: GithubUpdateConnectionRequest)

}
