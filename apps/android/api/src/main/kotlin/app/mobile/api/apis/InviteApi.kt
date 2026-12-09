package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthListSessions401Response
import app.mobile.api.models.AuthRequestEmailLink400Response
import app.mobile.api.models.AuthRequestEmailLink503Response
import app.mobile.api.models.InviteAccept200Response
import app.mobile.api.models.InviteGet200Response
import app.mobile.api.models.InviteGet404Response
import app.mobile.api.models.InviteGet410Response

interface InviteApi {
    /**
     * POST api/invites/{token}/accept
     * Accept a workspace invitation
     * 
     * Responses:
     *  - 200: Workspace to open
     *  - 401: Authentication required
     *  - 403: Invitation acceptance forbidden
     *  - 404: Invite not found
     *  - 410: Invite is no longer valid
     *
     * @param token 
     * @return [InviteAccept200Response]
     */
    @POST("api/invites/{token}/accept")
    suspend fun inviteAccept(@Path("token") token: kotlin.String): InviteAccept200Response

    /**
     * GET api/invites/{token}
     * Preview a workspace invitation
     * 
     * Responses:
     *  - 200: Invitation details
     *  - 401: Authentication required
     *  - 404: Invite not found
     *  - 410: Invite is no longer valid
     *
     * @param token 
     * @return [InviteGet200Response]
     */
    @GET("api/invites/{token}")
    suspend fun inviteGet(@Path("token") token: kotlin.String): InviteGet200Response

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
