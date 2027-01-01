package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.PinsList200Response
import app.mobile.api.models.PinsList200ResponsePinsInner

interface PinsApi {
    /**
     * GET api/channels/{channelId}/pins
     * 
     * 
     * Responses:
     *  - 200: Every pin of the channel, the newest pin first
     *  - 400: The channel id failed its contract
     *  - 404: No such channel
     *
     * @param channelId 
     * @return [PinsList200Response]
     */
    @GET("api/channels/{channelId}/pins")
    suspend fun pinsList(@Path("channelId") channelId: java.util.UUID): PinsList200Response

    /**
     * PUT api/channels/{channelId}/pins/{messageId}
     * 
     * 
     * Responses:
     *  - 200: The pin, new or existing
     *  - 400: The channel id or message id failed its contract
     *  - 403: Pinning in this channel is forbidden
     *  - 404: No such channel, or no such active message in it
     *
     * @param channelId 
     * @param messageId 
     * @return [PinsList200ResponsePinsInner]
     */
    @PUT("api/channels/{channelId}/pins/{messageId}")
    suspend fun pinsPin(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID): PinsList200ResponsePinsInner

    /**
     * DELETE api/channels/{channelId}/pins/{messageId}
     * 
     * 
     * Responses:
     *  - 204: The message is not pinned (any more)
     *  - 400: The channel id or message id failed its contract
     *  - 403: Unpinning in this channel is forbidden
     *  - 404: No such channel
     *
     * @param channelId 
     * @param messageId 
     * @return [Unit]
     */
    @DELETE("api/channels/{channelId}/pins/{messageId}")
    suspend fun pinsUnpin(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID)

}
