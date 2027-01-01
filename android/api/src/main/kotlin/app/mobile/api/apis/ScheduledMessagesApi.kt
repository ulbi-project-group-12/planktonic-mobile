package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.AuthTwoFactorRecoveryCancel400Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.ScheduledMessagesCreate201Response
import app.mobile.api.models.ScheduledMessagesCreateRequest
import app.mobile.api.models.ScheduledMessagesList200Response
import app.mobile.api.models.ScheduledMessagesUpdateRequest

interface ScheduledMessagesApi {
    /**
     * POST api/channels/{channelId}/scheduled-messages
     * 
     * 
     * Responses:
     *  - 201: The stored scheduled message, new or retried
     *  - 400: The channel id or the body failed its contract (validation.failed), or sendAt is not in the next year (scheduled_message.send_at_invalid)
     *  - 403: Sending to this channel is forbidden
     *  - 404: No such channel
     *  - 409: clientMsgId was already used for another message
     *
     * @param channelId 
     * @param scheduledMessagesCreateRequest 
     * @return [ScheduledMessagesCreate201Response]
     */
    @POST("api/channels/{channelId}/scheduled-messages")
    suspend fun scheduledMessagesCreate(@Path("channelId") channelId: java.util.UUID, @Body scheduledMessagesCreateRequest: ScheduledMessagesCreateRequest): ScheduledMessagesCreate201Response

    /**
     * DELETE api/scheduled-messages/{scheduledMessageId}
     * 
     * 
     * Responses:
     *  - 204: Scheduled message deleted
     *  - 400: The id failed its contract
     *  - 404: No such scheduled message of the caller
     *  - 409: It is being sent right now
     *
     * @param scheduledMessageId 
     * @return [Unit]
     */
    @DELETE("api/scheduled-messages/{scheduledMessageId}")
    suspend fun scheduledMessagesDelete(@Path("scheduledMessageId") scheduledMessageId: java.util.UUID)

    /**
     * GET api/scheduled-messages
     * 
     * 
     * Responses:
     *  - 200: The caller's scheduled messages
     *  - 400: The query failed its contract
     *
     * @param channelId  (optional)
     * @return [ScheduledMessagesList200Response]
     */
    @GET("api/scheduled-messages")
    suspend fun scheduledMessagesList(@Query("channelId") channelId: java.util.UUID? = null): ScheduledMessagesList200Response

    /**
     * POST api/scheduled-messages/{scheduledMessageId}/send
     * 
     * 
     * Responses:
     *  - 201: The message it became
     *  - 400: The id failed its contract
     *  - 403: Sending to this channel is forbidden now
     *  - 404: No such scheduled message, or the channel is gone
     *  - 409: It is being sent right now
     *
     * @param scheduledMessageId 
     * @return [MessagesList200ResponseMessagesInner]
     */
    @POST("api/scheduled-messages/{scheduledMessageId}/send")
    suspend fun scheduledMessagesSendNow(@Path("scheduledMessageId") scheduledMessageId: java.util.UUID): MessagesList200ResponseMessagesInner

    /**
     * PATCH api/scheduled-messages/{scheduledMessageId}
     * 
     * 
     * Responses:
     *  - 200: The changed scheduled message
     *  - 400: The id or the body failed its contract (validation.failed), or sendAt is not in the next year (scheduled_message.send_at_invalid)
     *  - 404: No such scheduled message of the caller
     *  - 409: It is being sent right now
     *
     * @param scheduledMessageId 
     * @param scheduledMessagesUpdateRequest 
     * @return [ScheduledMessagesCreate201Response]
     */
    @PATCH("api/scheduled-messages/{scheduledMessageId}")
    suspend fun scheduledMessagesUpdate(@Path("scheduledMessageId") scheduledMessageId: java.util.UUID, @Body scheduledMessagesUpdateRequest: ScheduledMessagesUpdateRequest): ScheduledMessagesCreate201Response

}
