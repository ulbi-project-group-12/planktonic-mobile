package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate401Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.TelegramLinkStartResponse
import app.mobile.api.models.TelegramLinkStatus

interface TelegramSettingsApi {
    /**
     * POST api/users/me/telegram/link
     * Create a one-time Telegram link address
     * 
     * Responses:
     *  - 200: The t.me address to open
     *  - 401: Authentication required
     *  - 503: No Telegram bot on this server
     *
     * @return [TelegramLinkStartResponse]
     */
    @POST("api/users/me/telegram/link")
    suspend fun telegramStartLink(): TelegramLinkStartResponse

    /**
     * GET api/users/me/telegram
     * Whether the current user linked Telegram
     * 
     * Responses:
     *  - 200: Link status
     *  - 401: Authentication required
     *
     * @return [TelegramLinkStatus]
     */
    @GET("api/users/me/telegram")
    suspend fun telegramStatus(): TelegramLinkStatus

    /**
     * DELETE api/users/me/telegram
     * Unlink Telegram
     * 
     * Responses:
     *  - 204: Unlinked, or nothing was linked
     *  - 401: Authentication required
     *
     * @return [Unit]
     */
    @DELETE("api/users/me/telegram")
    suspend fun telegramUnlink()

}
