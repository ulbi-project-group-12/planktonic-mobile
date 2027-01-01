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
import app.mobile.api.models.AdminStartImpersonation201Response
import app.mobile.api.models.AdminStartImpersonationRequest
import app.mobile.api.models.AdminStopImpersonation200Response

interface AdminImpersonationsApi {
    /**
     * POST api/admin/impersonations
     * Sign in as a user for support, read-only (returns a one-time handoff ticket)
     * 
     * Responses:
     *  - 201: Started; exchange the ticket for the access token
     *  - 400: Invalid request
     *  - 401: Authentication required
     *  - 403: Admin Mode required, or this account cannot be signed in as
     *  - 404: Unknown user, or impersonation is switched off
     *  - 409: Another sign-in as a user is still active
     *
     * @param adminStartImpersonationRequest 
     * @return [AdminStartImpersonation201Response]
     */
    @POST("api/admin/impersonations")
    suspend fun adminStartImpersonation(@Body adminStartImpersonationRequest: AdminStartImpersonationRequest): AdminStartImpersonation201Response

    /**
     * DELETE api/admin/impersonations/{impersonationId}
     * End a sign-in as a user
     * 
     * Responses:
     *  - 200: Ended
     *  - 401: Authentication required
     *  - 403: Admin Mode required
     *  - 404: No such active sign-in of this admin
     *
     * @param impersonationId 
     * @return [AdminStopImpersonation200Response]
     */
    @DELETE("api/admin/impersonations/{impersonationId}")
    suspend fun adminStopImpersonation(@Path("impersonationId") impersonationId: java.util.UUID): AdminStopImpersonation200Response

}
