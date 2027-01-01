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
import app.mobile.api.models.TaskLinkedMessagesList200ResponseInner

interface TaskLinkedMessagesApi {
    /**
     * PUT api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/linked-messages/{messageId}
     * Link a message to a task (idempotent)
     * 
     * Responses:
     *  - 200: The linked message
     *  - 400: Invalid workspace slug, project key, task key or message id
     *  - 401: Authentication required
     *  - 403: Task editing or reading the message forbidden
     *  - 404: Project or task not found
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param messageId 
     * @return [TaskLinkedMessagesList200ResponseInner]
     */
    @PUT("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/linked-messages/{messageId}")
    suspend fun taskLinkedMessagesLink(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Path("messageId") messageId: java.util.UUID): TaskLinkedMessagesList200ResponseInner

    /**
     * GET api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/linked-messages
     * List the messages linked to a task that the user may read
     * 
     * Responses:
     *  - 200: Readable linked messages
     *  - 400: Invalid workspace slug, project key or task key
     *  - 401: Authentication required
     *  - 403: Task read forbidden
     *  - 404: Project or task not found
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @return [kotlin.collections.List<TaskLinkedMessagesList200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/linked-messages")
    suspend fun taskLinkedMessagesList(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String): kotlin.collections.List<TaskLinkedMessagesList200ResponseInner>

    /**
     * DELETE api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/linked-messages/{messageId}
     * Unlink a message from a task
     * 
     * Responses:
     *  - 204: The message is not linked to the task
     *  - 400: Invalid workspace slug, project key, task key or message id
     *  - 401: Authentication required
     *  - 403: Task editing forbidden
     *  - 404: Project, task or message not found
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param messageId 
     * @return [Unit]
     */
    @DELETE("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/linked-messages/{messageId}")
    suspend fun taskLinkedMessagesUnlink(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Path("messageId") messageId: java.util.UUID)

}
