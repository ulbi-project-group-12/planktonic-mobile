package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit400Response
import app.mobile.api.models.AdminAudit403Response
import app.mobile.api.models.AuthListSessions401Response
import app.mobile.api.models.InviteAccept200Response
import app.mobile.api.models.InviteAccept404Response
import app.mobile.api.models.InviteAccept410Response
import app.mobile.api.models.InviteAcceptRequest
import app.mobile.api.models.InvitePreview200Response

interface InviteApi {
    /**
     * POST api/invites/accept
     * Accept a workspace invitation
     * 
     * Responses:
     *  - 200: Workspace to open
     *  - 400: Invalid invitation token
     *  - 401: Authentication required
     *  - 403: Invitation acceptance forbidden
     *  - 404: Invite not found
     *  - 410: Invite is no longer valid
     *
     * @param inviteAcceptRequest 
     * @return [InviteAccept200Response]
     */
    @POST("api/invites/accept")
    suspend fun inviteAccept(@Body inviteAcceptRequest: InviteAcceptRequest): InviteAccept200Response

    /**
     * POST api/invites/preview
     * Preview a workspace invitation
     * 
     * Responses:
     *  - 200: Invitation details
     *  - 400: Invalid invitation token
     *  - 401: Authentication required
     *  - 404: Invite not found
     *  - 410: Invite is no longer valid
     *
     * @param inviteAcceptRequest 
     * @return [InvitePreview200Response]
     */
    @POST("api/invites/preview")
    suspend fun invitePreview(@Body inviteAcceptRequest: InviteAcceptRequest): InvitePreview200Response

    /**
     * POST api/invites/{inviteId}/revoke
     * Revoke a workspace invitation
     * 
     * Responses:
     *  - 204: Invitation revoked
     *  - 400: Invalid invitation ID
     *  - 401: Authentication required
     *  - 403: Invitation revocation forbidden
     *  - 404: Invite not found
     *
     * @param inviteId 
     * @return [Unit]
     */
    @POST("api/invites/{inviteId}/revoke")
    suspend fun inviteRevoke(@Path("inviteId") inviteId: java.util.UUID)

}
