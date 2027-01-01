package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate401Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.AiRequest
import app.mobile.api.models.AiRequestCreate429Response
import app.mobile.api.models.AiRequestCreateRequest

interface AiRequestsApi {
    /**
     * POST api/ai/requests/{requestId}/cancel
     * Cancel a queued or running AI request of the caller
     * 
     * Responses:
     *  - 200: The request, now CANCELLED
     *  - 400: Invalid request id
     *  - 401: Authentication required
     *  - 404: Request not found
     *  - 409: The request has already finished
     *
     * @param requestId 
     * @return [AiRequest]
     */
    @POST("api/ai/requests/{requestId}/cancel")
    suspend fun aiRequestCancel(@Path("requestId") requestId: java.util.UUID): AiRequest

    /**
     * POST api/ai/requests
     * Ask the AI assistant: queue a request over a scope the caller may read
     * 
     * Responses:
     *  - 201: Request queued, or the one already stored for this clientRequestId
     *  - 400: Invalid kind, scope, question or afterSeq, or a scope this kind does not take
     *  - 401: Authentication required
     *  - 403: The assistant is not available to this session, or the caller sees the project but may not read its content
     *  - 404: Scope not found, or not visible to the caller
     *  - 429: Over the per-user limit (`request.rate_limited`), the shared daily quota (`ai.quota_exhausted`), the daily token budget of the caller (`ai.token_budget_exhausted`) or of the workspace (`ai.workspace_token_budget_exhausted`), or the daily number of requests of the caller (`ai.daily_requests_exhausted`) or of the workspace (`ai.workspace_daily_requests_exhausted`); `Retry-After` and `retryAfterMs` say when to retry
     *  - 503: The platform admin has switched the assistant off (`ai.disabled`), or its queue is unavailable (`service.unavailable`); nothing says when to retry
     *
     * @param aiRequestCreateRequest 
     * @return [AiRequest]
     */
    @POST("api/ai/requests")
    suspend fun aiRequestCreate(@Body aiRequestCreateRequest: AiRequestCreateRequest): AiRequest

    /**
     * GET api/ai/requests/{requestId}
     * Get an AI request of the caller with its status and result
     * 
     * Responses:
     *  - 200: The request
     *  - 400: Invalid request id
     *  - 401: Authentication required
     *  - 404: Request not found
     *
     * @param requestId 
     * @return [AiRequest]
     */
    @GET("api/ai/requests/{requestId}")
    suspend fun aiRequestGet(@Path("requestId") requestId: java.util.UUID): AiRequest

}
