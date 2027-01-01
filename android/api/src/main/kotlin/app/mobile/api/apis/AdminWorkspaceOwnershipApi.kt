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
import app.mobile.api.models.AdminTransferWorkspaceRequest

interface AdminWorkspaceOwnershipApi {
    /**
     * POST api/admin/workspaces/{workspaceId}/ownership
     * Hand a workspace of a blocked owner to a member (journaled)
     * Only while the account of the present owner is blocked. The former owner becomes an admin of the workspace. Naming the present, active owner changes nothing.
     * Responses:
     *  - 200: The new owner
     *  - 400: Invalid workspace id, user id or reason
     *  - 401: Authentication required
     *  - 403: Two-factor authentication is not enabled or Admin Mode is not open
     *  - 404: No such workspace, the new owner is not an active member of it, or the caller is not a platform admin
     *  - 409: The present owner is not blocked (admin.workspace_owner_active), or the owner changed meanwhile
     *
     * @param workspaceId 
     * @param adminTransferWorkspaceRequest 
     * @return [AdminTransferWorkspace200Response]
     */
    @POST("api/admin/workspaces/{workspaceId}/ownership")
    suspend fun adminTransferWorkspace(@Path("workspaceId") workspaceId: java.util.UUID, @Body adminTransferWorkspaceRequest: AdminTransferWorkspaceRequest): AdminTransferWorkspace200Response

}
