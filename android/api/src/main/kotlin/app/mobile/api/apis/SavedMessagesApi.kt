package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.SavedMessageList200Response
import app.mobile.api.models.SavedMessageListInChannel200Response

interface SavedMessagesApi {
    /**
     * GET api/workspaces/{slug}/saved-messages
     * Your saved messages in the workspace, newest first
     * 
     * Responses:
     *  - 200: One page of your saved messages
     *  - 400: Invalid workspace slug or query
     *  - 404: No such workspace
     *
     * @param slug 
     * @param cursor  (optional)
     * @param limit  (optional)
     * @return [SavedMessageList200Response]
     */
    @GET("api/workspaces/{slug}/saved-messages")
    suspend fun savedMessageList(@Path("slug") slug: kotlin.String, @Query("cursor") cursor: kotlin.String? = null, @Query("limit") limit: kotlin.String? = null): SavedMessageList200Response

    /**
     * GET api/channels/{channelId}/saved-messages
     * Which messages of the channel you saved
     * 
     * Responses:
     *  - 200: Ids of your saved messages in the channel
     *  - 400: The channel id failed its contract
     *  - 404: No such channel
     *
     * @param channelId 
     * @return [SavedMessageListInChannel200Response]
     */
    @GET("api/channels/{channelId}/saved-messages")
    suspend fun savedMessageListInChannel(@Path("channelId") channelId: java.util.UUID): SavedMessageListInChannel200Response

    /**
     * DELETE api/channels/{channelId}/messages/{messageId}/saved
     * Remove a message from your saved
     * 
     * Responses:
     *  - 204: Not saved any more (also when it was not saved)
     *  - 400: The channel id or message id failed its contract
     *
     * @param channelId 
     * @param messageId 
     * @return [Unit]
     */
    @DELETE("api/channels/{channelId}/messages/{messageId}/saved")
    suspend fun savedMessageRemove(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID)

    /**
     * PUT api/channels/{channelId}/messages/{messageId}/saved
     * Save a message for yourself
     * 
     * Responses:
     *  - 204: Saved (saving again changes nothing)
     *  - 400: The channel id or message id failed its contract
     *  - 404: No such channel, or no such message in it
     *
     * @param channelId 
     * @param messageId 
     * @return [Unit]
     */
    @PUT("api/channels/{channelId}/messages/{messageId}/saved")
    suspend fun savedMessageSave(@Path("channelId") channelId: java.util.UUID, @Path("messageId") messageId: java.util.UUID)

}
