package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthListSessions401Response
import app.mobile.api.models.AuthRequestEmailLink400Response
import app.mobile.api.models.AuthRequestEmailLink503Response
import app.mobile.api.models.TaskListEvents200Response

interface TaskEventsApi {
    /**
     * GET api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/events
     * List the change history of a task, newest first
     * 
     * Responses:
     *  - 200: One page of task events
     *  - 400: Invalid workspace slug, project key, task key or page query
     *  - 401: Authentication required
     *  - 403: Task read forbidden
     *  - 404: Project or task not found
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param beforeId  (optional)
     * @param limit  (optional)
     * @return [TaskListEvents200Response]
     */
    @GET("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/events")
    suspend fun taskListEvents(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Query("beforeId") beforeId: kotlin.String? = null, @Query("limit") limit: kotlin.String? = null): TaskListEvents200Response

}
