package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit401Response
import app.mobile.api.models.AdminEnterMode429Response
import app.mobile.api.models.AdminEnterModeRequest
import app.mobile.api.models.AdminMode200Response
import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response

interface AdminModeApi {
    /**
     * POST api/admin/mode
     * Enter Admin Mode with an authentication or recovery code
     * 
     * Responses:
     *  - 200: Admin Mode is open
     *  - 400: Invalid code field
     *  - 401: Authentication required
     *  - 403: Invalid authentication code, or two-factor authentication is not enabled
     *  - 429: Too many authentication code attempts
     *
     * @param adminEnterModeRequest 
     * @return [AdminMode200Response]
     */
    @POST("api/admin/mode")
    suspend fun adminEnterMode(@Body adminEnterModeRequest: AdminEnterModeRequest): AdminMode200Response

    /**
     * DELETE api/admin/mode
     * Leave Admin Mode
     * 
     * Responses:
     *  - 200: Admin Mode is closed
     *  - 401: Authentication required
     *  - 403: Two-factor authentication is not enabled
     *
     * @return [AdminMode200Response]
     */
    @DELETE("api/admin/mode")
    suspend fun adminExitMode(): AdminMode200Response

    /**
     * GET api/admin/mode
     * Get Admin Mode of the current session
     * 
     * Responses:
     *  - 200: Admin Mode of the current session
     *  - 401: Authentication required
     *  - 403: Two-factor authentication is not enabled
     *
     * @return [AdminMode200Response]
     */
    @GET("api/admin/mode")
    suspend fun adminMode(): AdminMode200Response

}
