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
import app.mobile.api.models.TaskPullRequestsList200Response

interface TaskPullRequestsApi {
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

}
