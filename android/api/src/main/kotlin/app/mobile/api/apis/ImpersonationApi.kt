package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit401Response
import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.AdminStopImpersonation200Response
import app.mobile.api.models.AuthExchangeImpersonation200Response
import app.mobile.api.models.AuthExchangeImpersonationRequest
import app.mobile.api.models.AuthImpersonation200Response

interface ImpersonationApi {
    /**
     * POST api/auth/impersonation/exchange
     * Exchange a handoff ticket for the impersonation access token
     * 
     * Responses:
     *  - 200: The access token; no refresh token exists
     *  - 400: Invalid request
     *  - 403: Unknown, used or expired ticket
     *  - 404: Impersonation is switched off
     *
     * @param authExchangeImpersonationRequest 
     * @return [AuthExchangeImpersonation200Response]
     */
    @POST("api/auth/impersonation/exchange")
    suspend fun authExchangeImpersonation(@Body authExchangeImpersonationRequest: AuthExchangeImpersonationRequest): AuthExchangeImpersonation200Response

    /**
     * GET api/auth/impersonation
     * The current impersonation session
     * 
     * Responses:
     *  - 200: Who signed in as whom, why and until when
     *  - 401: Authentication required
     *  - 404: Not an impersonation session
     *
     * @return [AuthImpersonation200Response]
     */
    @GET("api/auth/impersonation")
    suspend fun authImpersonation(): AuthImpersonation200Response

    /**
     * POST api/auth/impersonation/stop
     * End the current impersonation session
     * 
     * Responses:
     *  - 200: Ended
     *  - 401: Authentication required
     *  - 404: Not an impersonation session
     *
     * @return [AdminStopImpersonation200Response]
     */
    @POST("api/auth/impersonation/stop")
    suspend fun authStopImpersonation(): AdminStopImpersonation200Response

}
