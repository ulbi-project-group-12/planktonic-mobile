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
import app.mobile.api.models.NotificationGetUnreadCount200Response
import app.mobile.api.models.NotificationList200Response
import app.mobile.api.models.NotificationMarkAllRead200Response
import app.mobile.api.models.NotificationMarkRead200Response

interface NotificationsApi {
    /**
     * GET api/notifications/unread-count
     * How many unread notifications you have
     * 
     * Responses:
     *  - 200: Your unread notification count
     *  - 401: Authentication required
     *
     * @return [NotificationGetUnreadCount200Response]
     */
    @GET("api/notifications/unread-count")
    suspend fun notificationGetUnreadCount(): NotificationGetUnreadCount200Response

    /**
     * GET api/notifications
     * Your notifications, newest first
     * Only the caller’s own notifications. &#x60;message&#x60; is null when its channel is no longer readable, &#x60;task&#x60; when the task is gone or no longer readable. Page with &#x60;nextCursor&#x60;.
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

    /**
     * PATCH api/notifications/read-all
     * Read all your notifications
     * Marks every unread notification created at or before this request read at that instant. A notification created after the click stays unread. Repeating the request is safe: it answers how many rows this request marked and emits no event when that is zero.
     * Responses:
     *  - 200: The read-all cutoff and how many rows it marked
     *  - 401: Authentication required
     *
     * @return [NotificationMarkAllRead200Response]
     */
    @PATCH("api/notifications/read-all")
    suspend fun notificationMarkAllRead(): NotificationMarkAllRead200Response

    /**
     * PATCH api/notifications/{id}/read
     * Read one of your notifications
     * Marks the caller’s own notification read. The same request repeated keeps the first readAt and emits no second event. Somebody else’s notification is indistinguishable from one that does not exist and answers 404.
     * Responses:
     *  - 200: The stored read mark
     *  - 400: Invalid notification id
     *  - 401: Authentication required
     *  - 404: Notification not found
     *
     * @param id 
     * @return [NotificationMarkRead200Response]
     */
    @PATCH("api/notifications/{id}/read")
    suspend fun notificationMarkRead(@Path("id") id: java.util.UUID): NotificationMarkRead200Response

}
