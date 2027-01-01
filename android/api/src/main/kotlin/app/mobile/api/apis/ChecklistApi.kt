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
import app.mobile.api.models.TaskChecklistAddRequest
import app.mobile.api.models.TaskChecklistUpdateRequest
import app.mobile.api.models.TaskList200ResponseInnerChecklistInner

interface ChecklistApi {
    /**
     * POST api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/checklist
     * Append an item to the checklist of a task
     * 
     * Responses:
     *  - 201: Checklist item added
     *  - 400: Invalid item text, clientRequestId or route params
     *  - 401: Authentication required
     *  - 403: Task update forbidden
     *  - 404: Project or task not found
     *  - 409: The checklist has reached its item limit, or clientRequestId was already used for another text
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param taskChecklistAddRequest 
     * @return [TaskList200ResponseInnerChecklistInner]
     */
    @POST("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/checklist")
    suspend fun taskChecklistAdd(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Body taskChecklistAddRequest: TaskChecklistAddRequest): TaskList200ResponseInnerChecklistInner

    /**
     * DELETE api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/checklist/{itemId}
     * Delete a checklist item
     * 
     * Responses:
     *  - 204: Checklist item deleted
     *  - 400: Invalid route params
     *  - 401: Authentication required
     *  - 403: Task update forbidden
     *  - 404: Project, task or checklist item not found
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param itemId 
     * @return [Unit]
     */
    @DELETE("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/checklist/{itemId}")
    suspend fun taskChecklistDelete(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Path("itemId") itemId: java.util.UUID)

    /**
     * PATCH api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/checklist/{itemId}
     * Mark or unmark a checklist item
     * 
     * Responses:
     *  - 200: The updated checklist item
     *  - 400: Invalid mark or route params
     *  - 401: Authentication required
     *  - 403: Task update forbidden
     *  - 404: Project, task or checklist item not found
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param itemId 
     * @param taskChecklistUpdateRequest 
     * @return [TaskList200ResponseInnerChecklistInner]
     */
    @PATCH("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/checklist/{itemId}")
    suspend fun taskChecklistUpdate(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Path("itemId") itemId: java.util.UUID, @Body taskChecklistUpdateRequest: TaskChecklistUpdateRequest): TaskList200ResponseInnerChecklistInner

}
