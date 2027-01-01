package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.VoiceTokenResponse

interface VoiceApi {
    /**
     * POST api/workspaces/{slug}/channels/{channelId}/voice/token
     * Get a join token for the channel&#39;s voice room
     * A LiveKit token for the room &#x60;&lt;env&gt;:ch_&lt;channelId&gt;&#x60; only, valid for 10 minutes: connect with it before &#x60;expiresAt&#x60; and ask for a new one to reconnect later. Issued to whoever may read the channel.
     * Responses:
     *  - 200: Join token
     *  - 400: Invalid workspace slug or channel id
     *  - 401: Authentication required
     *  - 403: The channel is archived
     *  - 404: Channel not found
     *  - 503: Voice rooms are not configured
     *
     * @param slug 
     * @param channelId 
     * @return [VoiceTokenResponse]
     */
    @POST("api/workspaces/{slug}/channels/{channelId}/voice/token")
    suspend fun voiceCreateToken(@Path("slug") slug: kotlin.String, @Path("channelId") channelId: java.util.UUID): VoiceTokenResponse

}
