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
import app.mobile.api.models.TaskCreateRequest
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.api.models.TaskUpdate409Response
import app.mobile.api.models.TaskUpdateRequest

interface TasksApi {
    /**
     * POST api/workspaces/{slug}/projects/{key}/tasks
     * Create a task in a project
     * 
     * Responses:
     *  - 201: Task created
     *  - 400: Invalid task fields, workspace slug or project key
     *  - 401: Authentication required
     *  - 403: Task creation forbidden
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @param taskCreateRequest 
     * @return [TaskList200ResponseInner]
     */
    @POST("api/workspaces/{slug}/projects/{key}/tasks")
    suspend fun taskCreate(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body taskCreateRequest: TaskCreateRequest): TaskList200ResponseInner

    /**
     * GET api/workspaces/{slug}/projects/{key}/tasks/{taskKey}
     * Get a task by its project key
     * 
     * Responses:
     *  - 200: The task
     *  - 400: Invalid workspace slug, project key or task key
     *  - 401: Authentication required
     *  - 403: Task read forbidden
     *  - 404: Project or task not found
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @return [TaskList200ResponseInner]
     */
    @GET("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}")
    suspend fun taskGetByKey(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String): TaskList200ResponseInner

    /**
     * GET api/workspaces/{slug}/projects/{key}/tasks
     * List the tasks of a project
     * 
     * Responses:
     *  - 200: Tasks
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 403: Task list forbidden
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [kotlin.collections.List<TaskList200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/projects/{key}/tasks")
    suspend fun taskList(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String): kotlin.collections.List<TaskList200ResponseInner>

    /**
     * PATCH api/workspaces/{slug}/projects/{key}/tasks/{taskKey}
     * Update mutable fields of a task
     * 
     * Responses:
     *  - 200: The updated or unchanged task
     *  - 400: Invalid task fields, workspace slug, project key or task key
     *  - 401: Authentication required
     *  - 403: Task update forbidden
     *  - 404: Project or task not found
     *  - 409: The task has been changed by someone else
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param taskUpdateRequest 
     * @return [TaskList200ResponseInner]
     */
    @PATCH("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}")
    suspend fun taskUpdate(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Body taskUpdateRequest: TaskUpdateRequest): TaskList200ResponseInner

}
