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
import app.mobile.api.models.MentionListMine200Response

interface MentionsApi {
    /**
     * GET api/workspaces/{slug}/my-mentions
     * The messages of the workspace that mention the caller («My work»), newest first
     * 
     * Responses:
     *  - 200: One page of the caller's mentions
     *  - 400: Invalid workspace slug or query
     *  - 401: Authentication required
     *  - 404: Workspace not found
     *
     * @param slug 
     * @param cursor  (optional)
     * @param limit  (optional)
     * @return [MentionListMine200Response]
     */
    @GET("api/workspaces/{slug}/my-mentions")
    suspend fun mentionListMine(@Path("slug") slug: kotlin.String, @Query("cursor") cursor: kotlin.String? = null, @Query("limit") limit: kotlin.String? = null): MentionListMine200Response

}
