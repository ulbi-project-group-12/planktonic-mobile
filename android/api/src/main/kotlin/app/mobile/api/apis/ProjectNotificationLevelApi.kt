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
import app.mobile.api.models.NotificationLevelResponse
import app.mobile.api.models.SetNotificationLevelRequest

interface ProjectNotificationLevelApi {
    /**
     * GET api/workspaces/{slug}/projects/{key}/notification-level
     * Read the notification level of a project for the current user
     * 
     * Responses:
     *  - 200: The level; `source` is `DEFAULT` when the user set none
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [NotificationLevelResponse]
     */
    @GET("api/workspaces/{slug}/projects/{key}/notification-level")
    suspend fun projectNotificationLevelGet(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String): NotificationLevelResponse

    /**
     * DELETE api/workspaces/{slug}/projects/{key}/notification-level
     * Remove the notification level of a project for the current user
     * 
     * Responses:
     *  - 204: The project is at the default level
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [Unit]
     */
    @DELETE("api/workspaces/{slug}/projects/{key}/notification-level")
    suspend fun projectNotificationLevelReset(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String)

    /**
     * PUT api/workspaces/{slug}/projects/{key}/notification-level
     * Set the notification level of a project for the current user
     * Applies to the messages of the project channels that have no level of their own. Notifications addressed to the person (a task, a review, a standup) do not follow it.
     * Responses:
     *  - 200: The stored level
     *  - 400: Invalid workspace slug, project key or level
     *  - 401: Authentication required
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @param setNotificationLevelRequest 
     * @return [NotificationLevelResponse]
     */
    @PUT("api/workspaces/{slug}/projects/{key}/notification-level")
    suspend fun projectNotificationLevelSet(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body setNotificationLevelRequest: SetNotificationLevelRequest): NotificationLevelResponse

}
