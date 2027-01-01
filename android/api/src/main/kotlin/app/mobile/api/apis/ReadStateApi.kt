package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.ChannelMarkRead200Response
import app.mobile.api.models.ChannelMarkReadRequest

interface ReadStateApi {
    /**
     * POST api/channels/{channelId}/read
     * Mark a channel read up to a seq
     * 
     * Responses:
     *  - 200: The stored read state
     *  - 400: The channel id or the seq failed its contract
     *  - 404: No such channel
     *
     * @param channelId 
     * @param channelMarkReadRequest 
     * @return [ChannelMarkRead200Response]
     */
    @POST("api/channels/{channelId}/read")
    suspend fun channelMarkRead(@Path("channelId") channelId: java.util.UUID, @Body channelMarkReadRequest: ChannelMarkReadRequest): ChannelMarkRead200Response

}
