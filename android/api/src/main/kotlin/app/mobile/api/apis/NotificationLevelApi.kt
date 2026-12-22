package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit400Response
import app.mobile.api.models.AdminAudit403Response
import app.mobile.api.models.AiRequestCreate401Response
import app.mobile.api.models.NotificationLevelResponse
import app.mobile.api.models.SetNotificationLevelRequest

interface NotificationLevelApi {
    /**
     * GET api/channels/{channelId}/notification-level
     * Read the notification level of a channel for the current user
     * 
     * Responses:
     *  - 200: `ALL` when the user never changed it
     *  - 400: The channel id failed its contract
     *  - 401: Authentication required
     *  - 404: No such channel
     *
     * @param channelId 
     * @return [NotificationLevelResponse]
     */
    @GET("api/channels/{channelId}/notification-level")
    suspend fun notificationLevelGet(@Path("channelId") channelId: java.util.UUID): NotificationLevelResponse

    /**
     * PUT api/channels/{channelId}/notification-level
     * Set the notification level of a channel for the current user
     * &#x60;ALL&#x60;: mentions and thread digests; &#x60;MENTIONS&#x60;: mentions only; &#x60;NONE&#x60;: no notifications from this channel. Applies to notifications made from now on; unread counters do not change.
     * Responses:
     *  - 200: The stored level
     *  - 400: Invalid channel id or level
     *  - 401: Authentication required
     *  - 404: No such channel
     *
     * @param channelId 
     * @param setNotificationLevelRequest 
     * @return [NotificationLevelResponse]
     */
    @PUT("api/channels/{channelId}/notification-level")
    suspend fun notificationLevelSet(@Path("channelId") channelId: java.util.UUID, @Body setNotificationLevelRequest: SetNotificationLevelRequest): NotificationLevelResponse

}
