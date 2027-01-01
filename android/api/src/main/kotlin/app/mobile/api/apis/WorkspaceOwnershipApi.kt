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
import app.mobile.api.models.AdminTransferWorkspace200Response

interface WorkspaceOwnershipApi {
    /**
     * POST api/workspaces/{slug}/members/{userId}/ownership
     * Transfer the workspace to a member; the former owner becomes an admin
     * 
     * Responses:
     *  - 200: The new owner
     *  - 400: Invalid workspace slug or user ID
     *  - 401: Authentication required
     *  - 403: Not the owner, or re-authentication required (auth.reauth_required)
     *  - 404: Workspace or member not found
     *  - 409: A role changed concurrently
     *
     * @param slug 
     * @param userId 
     * @return [AdminTransferWorkspace200Response]
     */
    @POST("api/workspaces/{slug}/members/{userId}/ownership")
    suspend fun workspaceTransferOwnership(@Path("slug") slug: kotlin.String, @Path("userId") userId: java.util.UUID): AdminTransferWorkspace200Response

}
