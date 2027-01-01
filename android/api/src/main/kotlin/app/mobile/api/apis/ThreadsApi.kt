package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesUpdateRequest
import app.mobile.api.models.RateLimitedResponse
import app.mobile.api.models.ThreadsList200Response
import app.mobile.api.models.ThreadsList200ResponseRepliesInner

interface ThreadsApi {
    /**
     * POST api/channels/{channelId}/messages/{messageId}/replies
     * 
     * 
     * Responses:
     *  - 201: The stored reply, new or retried
     *  - 400: The ids or the body failed their contract
     *  - 403: Sending to this channel is forbidden
     *  - 404: No such channel or root message
     *  - 409: The target is a reply itself, or clientMsgId was already used for another message
     *
     * @param channelId 
     * @param messageId 
     * @param messagesCreateRequest 
     * @return [ThreadsList200ResponseRepliesInner]
     */
    @POST("api/channels/{channelId}/messages/{messageId}/replies")
    suspend fun threadsCreate(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID, @Body messagesCreateRequest: MessagesCreateRequest): ThreadsList200ResponseRepliesInner

    /**
     * DELETE api/channels/{channelId}/messages/{messageId}/replies/{replyId}
     * 
     * 
     * Responses:
     *  - 200: The soft-deleted reply tombstone
     *  - 400: The ids failed their contract
     *  - 403: Deleting this reply is forbidden
     *  - 404: No such channel, root or reply
     *
     * @param channelId 
     * @param messageId 
     * @param replyId 
     * @return [ThreadsList200ResponseRepliesInner]
     */
    @DELETE("api/channels/{channelId}/messages/{messageId}/replies/{replyId}")
    suspend fun threadsDelete(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID, @Path("replyId") replyId: java.util.UUID): ThreadsList200ResponseRepliesInner

    /**
     * GET api/channels/{channelId}/messages/{messageId}/replies
     * 
     * 
     * Responses:
     *  - 200: The root and one page of its replies, oldest first
     *  - 400: The ids or the query failed their contract
     *  - 404: No such channel or root message
     *
     * @param channelId 
     * @param messageId 
     * @param afterThreadSeq  (optional)
     * @param limit  (optional)
     * @return [ThreadsList200Response]
     */
    @GET("api/channels/{channelId}/messages/{messageId}/replies")
    suspend fun threadsList(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID, @Query("afterThreadSeq") afterThreadSeq: kotlin.String? = null, @Query("limit") limit: kotlin.String? = null): ThreadsList200Response

    /**
     * PATCH api/channels/{channelId}/messages/{messageId}/replies/{replyId}
     * 
     * 
     * Responses:
     *  - 200: The updated reply with its new version and edit time
     *  - 400: The ids or the body failed their contract
     *  - 403: Editing this reply is forbidden
     *  - 404: No such channel, root or reply
     *  - 409: The reply has been edited by someone else
     *  - 429: Over the per-user edit limit; `Retry-After` and `retryAfterMs` say when to retry
     *
     * @param channelId 
     * @param messageId 
     * @param replyId 
     * @param messagesUpdateRequest 
     * @return [ThreadsList200ResponseRepliesInner]
     */
    @PATCH("api/channels/{channelId}/messages/{messageId}/replies/{replyId}")
    suspend fun threadsUpdate(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID, @Path("replyId") replyId: java.util.UUID, @Body messagesUpdateRequest: MessagesUpdateRequest): ThreadsList200ResponseRepliesInner

}
