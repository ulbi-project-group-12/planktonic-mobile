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
import app.mobile.api.models.TaskFilesAttachRequest
import app.mobile.api.models.TaskList200ResponseInnerFilesInner

interface TaskFilesApi {
    /**
     * POST api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/files
     * Attach an uploaded file to a task
     * 
     * Responses:
     *  - 201: The attached file
     *  - 400: The file cannot be attached (`task.attachment_invalid`) or the route params failed validation
     *  - 401: Authentication required
     *  - 403: Task update forbidden
     *  - 404: Project or task not found
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param taskFilesAttachRequest 
     * @return [TaskList200ResponseInnerFilesInner]
     */
    @POST("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/files")
    suspend fun taskFilesAttach(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Body taskFilesAttachRequest: TaskFilesAttachRequest): TaskList200ResponseInnerFilesInner

    /**
     * DELETE api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/files/{fileId}
     * Detach a file from a task
     * 
     * Responses:
     *  - 204: File detached
     *  - 400: Invalid route params
     *  - 401: Authentication required
     *  - 403: Task update forbidden
     *  - 404: Project, task or attached file not found
     *
     * @param slug 
     * @param key 
     * @param taskKey 
     * @param fileId 
     * @return [Unit]
     */
    @DELETE("api/workspaces/{slug}/projects/{key}/tasks/{taskKey}/files/{fileId}")
    suspend fun taskFilesDetach(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("taskKey") taskKey: kotlin.String, @Path("fileId") fileId: java.util.UUID)

}
