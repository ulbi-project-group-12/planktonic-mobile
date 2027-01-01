package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.ReactionsAdd200Response

interface ReactionsApi {
    /**
     * PUT api/channels/{channelId}/messages/{messageId}/reactions/{emoji}
     * 
     * 
     * Responses:
     *  - 200: The message's reactions after the change
     *  - 400: An id or the emoji failed its contract
     *  - 403: Reacting in this channel is forbidden
     *  - 404: No such channel or message
     *
     * @param channelId 
     * @param messageId 
     * @param emoji Exactly one emoji (RGI), skin tone included
     * @return [ReactionsAdd200Response]
     */
    @PUT("api/channels/{channelId}/messages/{messageId}/reactions/{emoji}")
    suspend fun reactionsAdd(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID, @Path("emoji") emoji: kotlin.String): ReactionsAdd200Response

    /**
     * DELETE api/channels/{channelId}/messages/{messageId}/reactions/{emoji}
     * 
     * 
     * Responses:
     *  - 200: The message's reactions after the change
     *  - 400: An id or the emoji failed its contract
     *  - 403: Reacting in this channel is forbidden
     *  - 404: No such channel or message
     *
     * @param channelId 
     * @param messageId 
     * @param emoji Exactly one emoji (RGI), skin tone included
     * @return [ReactionsAdd200Response]
     */
    @DELETE("api/channels/{channelId}/messages/{messageId}/reactions/{emoji}")
    suspend fun reactionsRemove(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID, @Path("emoji") emoji: kotlin.String): ReactionsAdd200Response

}
