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
import app.mobile.api.models.BoardGet200Response
import app.mobile.api.models.DecisionList200ResponseInnerTasksInner
import app.mobile.api.models.InviteList200ResponseInnerCreatedBy
import app.mobile.api.models.TaskCreate409Response
import app.mobile.api.models.TaskCreateRequest
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.api.models.TaskListMine200ResponseInner
import app.mobile.api.models.TaskListMine200ResponseInnerColumn
import app.mobile.api.models.TaskMove200Response
import app.mobile.api.models.TaskMoveRequest
import app.mobile.api.models.TaskUpdate409Response
import app.mobile.api.models.TaskUpdateRequest

interface TasksApi {
    /**
     * GET api/workspaces/{slug}/projects/{key}/columns
     * List the board columns a task of the project can be in
     * 
     * Responses:
     *  - 200: Board columns
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 403: Column list forbidden
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [kotlin.collections.List<TaskListMine200ResponseInnerColumn>]
     */
    @GET("api/workspaces/{slug}/projects/{key}/columns")
    suspend fun boardColumnList(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String): kotlin.collections.List<TaskListMine200ResponseInnerColumn>

    /**
     * GET api/workspaces/{slug}/projects/{key}/board
     * The board of a project: columns and their tasks in board order
     * 
     * Responses:
     *  - 200: The board
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 403: Board read forbidden
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [BoardGet200Response]
     */
    @GET("api/workspaces/{slug}/projects/{key}/board")
    suspend fun boardGet(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String): BoardGet200Response

    /**
     * POST api/workspaces/{slug}/projects/{key}/tasks
     * Create a task in a project
     * 
     * Responses:
     *  - 201: Task created, or the one already created for this clientRequestId
     *  - 400: Invalid task fields, workspace slug or project key, or an assignee outside the project
     *  - 401: Authentication required
     *  - 403: Task creation forbidden
     *  - 404: Project not found
     *  - 409: clientRequestId was already used: for other content, or for a task its author cannot read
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
     * GET api/workspaces/{slug}/projects/{key}/assignees
     * List the people a task of the project may be assigned to
     * Active project members, ordered by name.
     * Responses:
     *  - 200: Assignable members
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 403: Task read forbidden
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [kotlin.collections.List<InviteList200ResponseInnerCreatedBy>]
     */
    @GET("api/workspaces/{slug}/projects/{key}/assignees")
    suspend fun taskListAssignees(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String): kotlin.collections.List<InviteList200ResponseInnerCreatedBy>

    /**
     * GET api/workspaces/{slug}/my-tasks
     * The caller&#39;s open tasks across the projects of the workspace («My work»)
     * 
     * Responses:
     *  - 200: The open assigned tasks, ordered by project key and number
     *  - 400: Invalid workspace slug
     *  - 401: Authentication required
     *  - 404: Workspace not found
     *
     * @param slug 
     * @return [kotlin.collections.List<TaskListMine200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/my-tasks")
    suspend fun taskListMine(@Path("slug") slug: kotlin.String): kotlin.collections.List<TaskListMine200ResponseInner>

    /**
     * GET api/workspaces/{slug}/projects/{key}/tasks/mentions
     * Key, title and status of the tasks among the given keys (task mentions)
     * 
     * Responses:
     *  - 200: The tasks found and readable among the keys; missing and hidden ones are absent
     *  - 400: Invalid workspace slug, project key or task keys
     *  - 401: Authentication required
     *
     * @param slug 
     * @param key 
     * @param keys 
     * @return [kotlin.collections.List<DecisionList200ResponseInnerTasksInner>]
     */
    @GET("api/workspaces/{slug}/projects/{key}/tasks/mentions")
    suspend fun taskMentions(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Query("keys") keys: kotlin.String): kotlin.collections.List<DecisionList200ResponseInnerTasksInner>

    /**
     * POST api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/move
     * Move a task on the board to the slot between the given neighbours
     * The server computes the position key itself; a stale version gets a 409 and changes nothing.
     * Responses:
     *  - 200: The moved task with its computed position
     *  - 400: Invalid fields or path params, a column of another project, or a slot that does not exist
     *  - 401: Authentication required
     *  - 403: Task move forbidden
     *  - 404: Project or task not found
     *  - 409: The task has been changed by someone else
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param taskMoveRequest 
     * @return [TaskMove200Response]
     */
    @POST("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/move")
    suspend fun taskMove(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Body taskMoveRequest: TaskMoveRequest): TaskMove200Response

    /**
     * PATCH api/workspaces/{slug}/projects/{key}/tasks/{taskKey}
     * Update mutable fields of a task
     * 
     * Responses:
     *  - 200: The updated or unchanged task
     *  - 400: Invalid task fields, workspace slug, project key or task key, or a column of another project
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
