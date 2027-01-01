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
import app.mobile.api.models.AdminWorkspace200Response
import app.mobile.api.models.AdminWorkspaces200Response

interface AdminWorkspacesApi {
    /**
     * GET api/admin/workspaces/{workspaceId}
     * One workspace&#39;s card (journaled)
     * 
     * Responses:
     *  - 200: The workspace's card
     *  - 400: Invalid workspace id
     *  - 401: Authentication required
     *  - 403: Two-factor authentication is not enabled or Admin Mode is not open
     *  - 404: No such workspace, or the caller is not a platform admin
     *
     * @param workspaceId 
     * @return [AdminWorkspace200Response]
     */
    @GET("api/admin/workspaces/{workspaceId}")
    suspend fun adminWorkspace(@Path("workspaceId") workspaceId: java.util.UUID): AdminWorkspace200Response


    /**
    * enum for parameter sort
    */
    @Serializable
    enum class SortAdminWorkspaces(val value: kotlin.String) {
        @SerialName(value = "newest") NEWEST("newest"),
        @SerialName(value = "name") NAME("name"),
        @SerialName(value = "members") MEMBERS("members"),
        @SerialName(value = "storage") STORAGE("storage")
    }

    /**
     * GET api/admin/workspaces
     * List and search workspaces (journaled)
     * 
     * Responses:
     *  - 200: One page of workspaces
     *  - 400: Invalid search, filter or cursor
     *  - 401: Authentication required
     *  - 403: Two-factor authentication is not enabled or Admin Mode is not open
     *  - 404: The caller is not a platform admin
     *
     * @param q  (optional)
     * @param createdFrom ISO 8601 with an offset; at most three digits of a second. (optional)
     * @param createdTo ISO 8601 with an offset; at most three digits of a second. (optional)
     * @param sort  (optional, default to Sort.NEWEST)
     * @param cursor  (optional)
     * @param limit  (optional)
     * @return [AdminWorkspaces200Response]
     */
    @GET("api/admin/workspaces")
    suspend fun adminWorkspaces(@Query("q") q: kotlin.String? = null, @Query("createdFrom") createdFrom: java.time.OffsetDateTime? = null, @Query("createdTo") createdTo: java.time.OffsetDateTime? = null, @Query("sort") sort: SortAdminWorkspaces? = SortAdminWorkspaces.NEWEST, @Query("cursor") cursor: kotlin.String? = null, @Query("limit") limit: kotlin.String? = null): AdminWorkspaces200Response

}
