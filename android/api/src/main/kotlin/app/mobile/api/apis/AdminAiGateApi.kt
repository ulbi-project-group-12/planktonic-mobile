package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate200Response
import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate401Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.AdminReleaseAiGateRequest

interface AdminAiGateApi {
    /**
     * POST api/admin/ai/gate/release
     * End the pause of a shared AI provider and wake the waiting jobs (journaled)
     * What was counted today stays counted. When the provider is still overloaded, its next refusal pauses it again.
     * Responses:
     *  - 200: What was ended, and how many jobs woke
     *  - 400: Unknown key, or no reason
     *  - 401: Authentication required
     *  - 403: Two-factor authentication is not enabled or Admin Mode is not open
     *  - 404: The caller is not a platform admin
     *  - 503: Redis did not answer (service.unavailable): ask again, a repeat does no harm
     *
     * @param adminReleaseAiGateRequest 
     * @return [AdminReleaseAiGate200Response]
     */
    @POST("api/admin/ai/gate/release")
    suspend fun adminReleaseAiGate(@Body adminReleaseAiGateRequest: AdminReleaseAiGateRequest): AdminReleaseAiGate200Response

}
