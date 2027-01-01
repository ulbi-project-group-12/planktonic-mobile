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
import app.mobile.api.models.PushConfigResponse
import app.mobile.api.models.PushSubscriptionRequest
import app.mobile.api.models.PushTestResponse
import app.mobile.api.models.PushUnsubscribeRequest

interface PushApi {
    /**
     * GET api/push/config
     * The VAPID public key browsers subscribe with
     * 
     * Responses:
     *  - 200: The key, or null while web push is not configured
     *  - 401: Authentication required
     *
     * @return [PushConfigResponse]
     */
    @GET("api/push/config")
    suspend fun pushConfig(): PushConfigResponse

    /**
     * PUT api/push/subscriptions
     * Save this browser&#39;s push subscription
     * 
     * Responses:
     *  - 204: Subscription saved
     *  - 400: Invalid subscription
     *  - 401: Authentication required
     *  - 503: Web push is not configured
     *
     * @param pushSubscriptionRequest 
     * @return [Unit]
     */
    @PUT("api/push/subscriptions")
    suspend fun pushSubscribe(@Body pushSubscriptionRequest: PushSubscriptionRequest)

    /**
     * POST api/push/test
     * Send a test notification to the user&#39;s subscribed browsers
     * 
     * Responses:
     *  - 200: How many browsers it went to
     *  - 401: Authentication required
     *  - 503: Web push is not configured
     *
     * @return [PushTestResponse]
     */
    @POST("api/push/test")
    suspend fun pushTest(): PushTestResponse

    /**
     * POST api/push/unsubscribe
     * Forget this browser&#39;s push subscription
     * 
     * Responses:
     *  - 204: Subscription removed, or there was none
     *  - 400: Invalid endpoint
     *  - 401: Authentication required
     *
     * @param pushUnsubscribeRequest 
     * @return [Unit]
     */
    @POST("api/push/unsubscribe")
    suspend fun pushUnsubscribe(@Body pushUnsubscribeRequest: PushUnsubscribeRequest)

}
