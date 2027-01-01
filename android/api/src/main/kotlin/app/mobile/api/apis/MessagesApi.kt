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
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesForwardRequest
import app.mobile.api.models.MessagesList200Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.MessagesUpdateRequest
import app.mobile.api.models.RateLimitedResponse

interface MessagesApi {
    /**
     * POST api/channels/{channelId}/messages
     * 
     * 
     * Responses:
     *  - 201: The stored message, new or retried
     *  - 400: The channel id or the body failed its contract, or a file cannot be attached (`message.attachment_invalid`)
     *  - 403: Sending to this channel is forbidden
     *  - 404: No such channel
     *  - 409: clientMsgId was already used for another message
     *  - 429: Over the per-user send limit; `Retry-After` and `retryAfterMs` say when to retry
     *
     * @param channelId 
     * @param messagesCreateRequest 
     * @return [MessagesList200ResponseMessagesInner]
     */
    @POST("api/channels/{channelId}/messages")
    suspend fun messagesCreate(@Path("channelId") channelId: java.util.UUID, @Body messagesCreateRequest: MessagesCreateRequest): MessagesList200ResponseMessagesInner

    /**
     * DELETE api/channels/{channelId}/messages/{messageId}
     * 
     * 
     * Responses:
     *  - 200: The soft-deleted message tombstone
     *  - 400: The channel id or message id failed its contract
     *  - 403: Deleting this message is forbidden
     *  - 404: No such channel or message
     *
     * @param channelId 
     * @param messageId 
     * @return [MessagesList200ResponseMessagesInner]
     */
    @DELETE("api/channels/{channelId}/messages/{messageId}")
    suspend fun messagesDelete(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID): MessagesList200ResponseMessagesInner

    /**
     * POST api/channels/{channelId}/messages/{messageId}/forward
     * 
     * 
     * Responses:
     *  - 201: The forwarded copy in the target channel, new or retried
     *  - 400: The ids or the body failed their contract
     *  - 403: Sending to the target is forbidden, or the message may not go there
     *  - 404: No such channel or message
     *  - 409: clientMsgId was already used for another message
     *
     * @param channelId 
     * @param messageId 
     * @param messagesForwardRequest 
     * @return [MessagesList200ResponseMessagesInner]
     */
    @POST("api/channels/{channelId}/messages/{messageId}/forward")
    suspend fun messagesForward(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID, @Body messagesForwardRequest: MessagesForwardRequest): MessagesList200ResponseMessagesInner

    /**
     * GET api/channels/{channelId}/messages
     * 
     * 
     * Responses:
     *  - 200: One page of the channel, oldest first
     *  - 400: The channel id or the query failed its contract
     *  - 404: No such channel, or no such message in it (aroundMessageId)
     *
     * @param channelId 
     * @param afterSeq  (optional)
     * @param beforeSeq  (optional)
     * @param aroundSeq  (optional)
     * @param aroundMessageId  (optional)
     * @param limit  (optional)
     * @return [MessagesList200Response]
     */
    @GET("api/channels/{channelId}/messages")
    suspend fun messagesList(@Path("channelId") channelId: java.util.UUID, @Query("afterSeq") afterSeq: kotlin.String? = null, @Query("beforeSeq") beforeSeq: kotlin.String? = null, @Query("aroundSeq") aroundSeq: kotlin.String? = null, @Query("aroundMessageId") aroundMessageId: java.util.UUID? = null, @Query("limit") limit: kotlin.String? = null): MessagesList200Response

    /**
     * PATCH api/channels/{channelId}/messages/{messageId}
     * 
     * 
     * Responses:
     *  - 200: The updated message with its new version and edit time
     *  - 400: The channel id, message id or the body failed its contract
     *  - 403: Editing this message is forbidden
     *  - 404: No such channel or message
     *  - 409: The message has been edited by someone else
     *  - 429: Over the per-user edit limit; `Retry-After` and `retryAfterMs` say when to retry
     *
     * @param channelId 
     * @param messageId 
     * @param messagesUpdateRequest 
     * @return [MessagesList200ResponseMessagesInner]
     */
    @PATCH("api/channels/{channelId}/messages/{messageId}")
    suspend fun messagesUpdate(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID, @Body messagesUpdateRequest: MessagesUpdateRequest): MessagesList200ResponseMessagesInner

}
