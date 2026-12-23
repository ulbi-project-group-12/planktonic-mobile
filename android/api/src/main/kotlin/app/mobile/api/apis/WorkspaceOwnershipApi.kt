package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit400Response
import app.mobile.api.models.AdminAudit403Response
import app.mobile.api.models.AdminStats401Response
import app.mobile.api.models.WorkspaceListMembers200ResponseInner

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
     * @return [WorkspaceListMembers200ResponseInner]
     */
    @POST("api/workspaces/{slug}/members/{userId}/ownership")
    suspend fun workspaceTransferOwnership(@Path("slug") slug: kotlin.String, @Path("userId") userId: java.util.UUID): WorkspaceListMembers200ResponseInner

}
