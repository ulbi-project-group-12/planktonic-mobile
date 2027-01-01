package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.RateLimitedResponse
import app.mobile.api.models.SearchMessages200Response

interface SearchApi {
    /**
     * GET api/workspaces/{slug}/search/messages
     * Search messages
     * 
     * Responses:
     *  - 200: Messages of the channels the caller may read, best match first
     *  - 400: The workspace slug or the query failed its contract
     *  - 401: Authentication required
     *  - 404: Workspace not found
     *  - 422: The search did not finish in its time limit (`search.timeout`): narrow it
     *  - 429: Over the per-user search limit, or too many searches run at once; `Retry-After` and `retryAfterMs` say when to retry
     *
     * @param slug 
     * @param q 
     * @param cursor  (optional)
     * @param limit  (optional)
     * @param projectId  (optional)
     * @param channelIds  (optional)
     * @param authorId  (optional)
     * @param from  (optional)
     * @param to  (optional)
     * @return [SearchMessages200Response]
     */
    @GET("api/workspaces/{slug}/search/messages")
    suspend fun searchMessages(@Path("slug") slug: kotlin.String, @Query("q") q: kotlin.String, @Query("cursor") cursor: kotlin.String? = null, @Query("limit") limit: kotlin.String? = null, @Query("projectId") projectId: java.util.UUID? = null, @Query("channelIds") channelIds: @JvmSuppressWildcards kotlin.collections.List<java.util.UUID>? = null, @Query("authorId") authorId: java.util.UUID? = null, @Query("from") from: java.time.OffsetDateTime? = null, @Query("to") to: java.time.OffsetDateTime? = null): SearchMessages200Response

}
