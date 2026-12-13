package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit400Response
import app.mobile.api.models.AiRequestCreate401Response
import app.mobile.api.models.NotificationList200Response

interface NotificationsApi {
    /**
     * GET api/notifications
     * Your notifications, newest first
     * Only the caller’s own notifications. &#x60;message&#x60; is null when its channel is no longer readable. Page with &#x60;nextCursor&#x60;.
     * Responses:
     *  - 200: One page of your notifications
     *  - 400: Invalid cursor or limit
     *  - 401: Authentication required
     *
     * @param cursor  (optional)
     * @param limit  (optional)
     * @return [NotificationList200Response]
     */
    @GET("api/notifications")
    suspend fun notificationList(@Query("cursor") cursor: java.util.UUID? = null, @Query("limit") limit: kotlin.String? = null): NotificationList200Response

}
