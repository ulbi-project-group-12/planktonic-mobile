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
import app.mobile.api.models.RateLimitedResponse
import app.mobile.api.models.TaskPullRequestsLinkRequest
import app.mobile.api.models.TaskPullRequestsList200Response

interface TaskPullRequestsApi {
    /**
     * PUT api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/pull-requests
     * Link a pull request to a task by its address
     * Only a pull request of the repository connected to the project. One that is not known yet is asked from GitHub. The link never moves the task by itself. A repeated call changes nothing.
     * Responses:
     *  - 204: Linked
     *  - 400: Invalid body or route params, not the address of a pull request (`github.pull_request_url_invalid`), or one of another repository (`github.pull_request_other_repo`)
     *  - 401: Authentication required
     *  - 403: Task update forbidden
     *  - 404: Project or task not found, or GitHub has no such pull request (`github.pull_request_not_found`)
     *  - 409: No repository is connected, or the caller may not see it (`github.not_connected`); another one was connected meanwhile (`github.repo_changed`)
     *  - 429: Too many links in a minute
     *  - 502: GitHub did not answer as expected
     *  - 503: The GitHub integration is not configured
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param taskPullRequestsLinkRequest 
     * @return [Unit]
     */
    @PUT("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/pull-requests")
    suspend fun taskPullRequestsLink(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Body taskPullRequestsLinkRequest: TaskPullRequestsLinkRequest)

    /**
     * GET api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/pull-requests
     * List the pull requests linked to a task
     * By number. Empty when nothing is linked, when no repository is connected, and for a reader of the task who may not see the repository: the answer does not tell these apart.
     * Responses:
     *  - 200: The linked pull requests
     *  - 400: Invalid workspace slug, project key or task key
     *  - 401: Authentication required
     *  - 403: Task read forbidden
     *  - 404: Project or task not found
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @return [TaskPullRequestsList200Response]
     */
    @GET("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/pull-requests")
    suspend fun taskPullRequestsList(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String): TaskPullRequestsList200Response

    /**
     * DELETE api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/pull-requests/{pullRequestId}
     * Take back a link made by hand
     * The pull request stays on the task while its own text names it. A link that is not there, or was never made by hand, is not an error and stays as it is.
     * Responses:
     *  - 204: No longer linked by hand
     *  - 400: Invalid route params
     *  - 401: Authentication required
     *  - 403: Task update forbidden
     *  - 404: Project or task not found
     *  - 409: No repository is connected, or the caller may not see it (`github.not_connected`); another one was connected meanwhile (`github.repo_changed`)
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param pullRequestId 
     * @return [Unit]
     */
    @DELETE("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/pull-requests/{pullRequestId}")
    suspend fun taskPullRequestsUnlink(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Path("pullRequestId") pullRequestId: java.util.UUID)

}
