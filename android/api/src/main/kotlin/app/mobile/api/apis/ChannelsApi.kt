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
import app.mobile.api.models.AuthTwoFactorRecoveryCancel400Response
import app.mobile.api.models.ChannelCreateGroupConversation409Response
import app.mobile.api.models.ChannelCreateGroupConversationRequest
import app.mobile.api.models.ChannelCreateInvite201Response
import app.mobile.api.models.ChannelCreateInviteRequest
import app.mobile.api.models.ChannelCreateRequest
import app.mobile.api.models.ChannelGetById200Response
import app.mobile.api.models.ChannelList200ResponseInner
import app.mobile.api.models.ChannelListDirectMessages200ResponseInner
import app.mobile.api.models.ChannelListGroupConversations200ResponseInner
import app.mobile.api.models.ChannelListInvites200ResponseInner
import app.mobile.api.models.ChannelListMembers200Response
import app.mobile.api.models.ChannelOpenDirectMessage200Response
import app.mobile.api.models.ChannelOpenDirectMessageRequest
import app.mobile.api.models.ChannelUpdate200Response
import app.mobile.api.models.ChannelUpdate401Response
import app.mobile.api.models.ChannelUpdateMemberRoleRequest
import app.mobile.api.models.ChannelUpdateRequest
import app.mobile.api.models.WorkspaceCreate409Response

interface ChannelsApi {
    /**
     * POST api/workspaces/{slug}/channels/{channelId}/invites/{inviteId}/accept
     * Accept a private channel invitation
     * 
     * Responses:
     *  - 200: Joined channel
     *  - 400: Invalid workspace slug, channel id or invitation id
     *  - 401: Authentication required
     *  - 404: Invitation not found
     *  - 410: Invitation expired
     *
     * @param slug 
     * @param channelId 
     * @param inviteId 
     * @return [ChannelUpdate200Response]
     */
    @POST("api/workspaces/{slug}/channels/{channelId}/invites/{inviteId}/accept")
    suspend fun channelAcceptInvite(@Path("slug") slug: kotlin.String, @Path("channelId") channelId: java.util.UUID, @Path("inviteId") inviteId: java.util.UUID): ChannelUpdate200Response

    /**
     * POST api/workspaces/{slug}/projects/{key}/channels
     * Create a channel in a project
     * 
     * Responses:
     *  - 201: Channel created
     *  - 400: Invalid channel fields, workspace slug or project key
     *  - 401: Authentication required
     *  - 403: Channel creation forbidden
     *  - 404: Project not found
     *  - 409: Channel name is already in use
     *
     * @param slug 
     * @param key 
     * @param channelCreateRequest 
     * @return [ChannelUpdate200Response]
     */
    @POST("api/workspaces/{slug}/projects/{key}/channels")
    suspend fun channelCreate(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body channelCreateRequest: ChannelCreateRequest): ChannelUpdate200Response

    /**
     * POST api/workspaces/{slug}/group-conversations
     * Create a group conversation
     * 
     * Responses:
     *  - 201: Group conversation created, or the one already created for this clientRequestId
     *  - 400: Invalid workspace slug or participant selection
     *  - 401: Authentication required
     *  - 404: Workspace or member not found
     *  - 409: clientRequestId was already used: for other people, or for a group its author has left
     *
     * @param slug 
     * @param channelCreateGroupConversationRequest 
     * @return [ChannelOpenDirectMessage200Response]
     */
    @POST("api/workspaces/{slug}/group-conversations")
    suspend fun channelCreateGroupConversation(@Path("slug") slug: kotlin.String, @Body channelCreateGroupConversationRequest: ChannelCreateGroupConversationRequest): ChannelOpenDirectMessage200Response

    /**
     * POST api/workspaces/{slug}/channels/{channelId}/invites
     * Invite a project member to a private channel
     * 
     * Responses:
     *  - 201: Channel invitation
     *  - 400: Invalid workspace slug, channel id or recipient id
     *  - 401: Authentication required
     *  - 403: Channel invitation forbidden
     *  - 404: Channel or eligible recipient not found
     *  - 409: Recipient already belongs to the channel
     *
     * @param slug 
     * @param channelId 
     * @param channelCreateInviteRequest 
     * @return [ChannelCreateInvite201Response]
     */
    @POST("api/workspaces/{slug}/channels/{channelId}/invites")
    suspend fun channelCreateInvite(@Path("slug") slug: kotlin.String, @Path("channelId") channelId: java.util.UUID, @Body channelCreateInviteRequest: ChannelCreateInviteRequest): ChannelCreateInvite201Response

    /**
     * GET api/workspaces/{slug}/channels/{channelId}
     * Get a channel by id
     * 
     * Responses:
     *  - 200: Channel
     *  - 400: Invalid workspace slug or channel id
     *  - 401: Authentication required
     *  - 404: Channel not found
     *
     * @param slug 
     * @param channelId 
     * @return [ChannelGetById200Response]
     */
    @GET("api/workspaces/{slug}/channels/{channelId}")
    suspend fun channelGetById(@Path("slug") slug: kotlin.String, @Path("channelId") channelId: java.util.UUID): ChannelGetById200Response

    /**
     * POST api/workspaces/{slug}/channels/{channelId}/leave
     * Leave a private channel or a group conversation
     * 
     * Responses:
     *  - 204: Channel left
     *  - 400: Invalid workspace slug or channel id
     *  - 401: Authentication required
     *  - 404: Channel not found
     *
     * @param slug 
     * @param channelId 
     * @return [Unit]
     */
    @POST("api/workspaces/{slug}/channels/{channelId}/leave")
    suspend fun channelLeave(@Path("slug") slug: kotlin.String, @Path("channelId") channelId: java.util.UUID)

    /**
     * GET api/workspaces/{slug}/projects/{key}/channels
     * List the project channels the user may read
     * 
     * Responses:
     *  - 200: Channels
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [kotlin.collections.List<ChannelList200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/projects/{key}/channels")
    suspend fun channelList(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String): kotlin.collections.List<ChannelList200ResponseInner>

    /**
     * GET api/workspaces/{slug}/direct-messages
     * List direct messages
     * 
     * Responses:
     *  - 200: Direct messages
     *  - 400: Invalid workspace slug
     *  - 401: Authentication required
     *  - 404: Workspace not found
     *
     * @param slug 
     * @return [kotlin.collections.List<ChannelListDirectMessages200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/direct-messages")
    suspend fun channelListDirectMessages(@Path("slug") slug: kotlin.String): kotlin.collections.List<ChannelListDirectMessages200ResponseInner>

    /**
     * GET api/workspaces/{slug}/group-conversations
     * List group conversations
     * 
     * Responses:
     *  - 200: Group conversations
     *  - 400: Invalid workspace slug
     *  - 401: Authentication required
     *  - 404: Workspace not found
     *
     * @param slug 
     * @return [kotlin.collections.List<ChannelListGroupConversations200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/group-conversations")
    suspend fun channelListGroupConversations(@Path("slug") slug: kotlin.String): kotlin.collections.List<ChannelListGroupConversations200ResponseInner>

    /**
     * GET api/workspaces/{slug}/channels/{channelId}/invites
     * List pending private channel invitations
     * 
     * Responses:
     *  - 200: Pending channel invitations
     *  - 400: Invalid workspace slug or channel id
     *  - 401: Authentication required
     *  - 403: Channel invitation access forbidden
     *  - 404: Channel not found
     *
     * @param slug 
     * @param channelId 
     * @return [kotlin.collections.List<ChannelListInvites200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/channels/{channelId}/invites")
    suspend fun channelListInvites(@Path("slug") slug: kotlin.String, @Path("channelId") channelId: java.util.UUID): kotlin.collections.List<ChannelListInvites200ResponseInner>


    /**
    * enum for parameter includeBlocked
    */
    @Serializable
    enum class IncludeBlockedChannelListMembers(val value: kotlin.String) {
        @SerialName(value = "true") TRUE("true"),
        @SerialName(value = "false") FALSE("false")
    }

    /**
     * GET api/workspaces/{slug}/channels/{channelId}/members
     * List members of a project channel
     * Members whose account is blocked are not listed. With &#x60;includeBlocked&#x3D;true&#x60; a caller who may remove them gets them too, with &#x60;blocked: true&#x60;; for anybody else the parameter changes nothing. In the workspace list an admin also gets a blocked owner, whom they cannot remove.
     * Responses:
     *  - 200: Channel members
     *  - 400: Invalid workspace slug, channel id or query parameter
     *  - 401: Authentication required
     *  - 404: Channel not found
     *
     * @param slug 
     * @param channelId 
     * @param includeBlocked  (optional)
     * @return [ChannelListMembers200Response]
     */
    @GET("api/workspaces/{slug}/channels/{channelId}/members")
    suspend fun channelListMembers(@Path("slug") slug: kotlin.String, @Path("channelId") channelId: java.util.UUID, @Query("includeBlocked") includeBlocked: IncludeBlockedChannelListMembers? = null): ChannelListMembers200Response

    /**
     * POST api/workspaces/{slug}/direct-messages
     * Open a direct message
     * 
     * Responses:
     *  - 200: Opened direct message
     *  - 400: Invalid workspace slug or user id
     *  - 401: Authentication required
     *  - 403: Cannot message yourself
     *  - 404: Workspace or member not found
     *
     * @param slug 
     * @param channelOpenDirectMessageRequest 
     * @return [ChannelOpenDirectMessage200Response]
     */
    @POST("api/workspaces/{slug}/direct-messages")
    suspend fun channelOpenDirectMessage(@Path("slug") slug: kotlin.String, @Body channelOpenDirectMessageRequest: ChannelOpenDirectMessageRequest): ChannelOpenDirectMessage200Response

    /**
     * DELETE api/workspaces/{slug}/channels/{channelId}/members/{userId}
     * Remove a member from a private channel
     * 
     * Responses:
     *  - 204: Channel member removed
     *  - 400: Invalid workspace slug, channel id or user id
     *  - 401: Authentication required
     *  - 403: Channel member removal forbidden
     *  - 404: Channel or member not found
     *
     * @param slug 
     * @param channelId 
     * @param userId 
     * @return [Unit]
     */
    @DELETE("api/workspaces/{slug}/channels/{channelId}/members/{userId}")
    suspend fun channelRemoveMember(@Path("slug") slug: kotlin.String, @Path("channelId") channelId: java.util.UUID, @Path("userId") userId: java.util.UUID)

    /**
     * DELETE api/workspaces/{slug}/channels/{channelId}/invites/{inviteId}
     * Revoke a pending private channel invitation
     * 
     * Responses:
     *  - 204: Channel invitation revoked
     *  - 400: Invalid workspace slug, channel id or invitation id
     *  - 401: Authentication required
     *  - 403: Channel invitation revocation forbidden
     *  - 404: Channel or invitation not found
     *
     * @param slug 
     * @param channelId 
     * @param inviteId 
     * @return [Unit]
     */
    @DELETE("api/workspaces/{slug}/channels/{channelId}/invites/{inviteId}")
    suspend fun channelRevokeInvite(@Path("slug") slug: kotlin.String, @Path("channelId") channelId: java.util.UUID, @Path("inviteId") inviteId: java.util.UUID)

    /**
     * PATCH api/workspaces/{slug}/channels/{channelId}
     * Update a channel: rename, change description, or archive
     * 
     * Responses:
     *  - 200: Channel updated
     *  - 400: Invalid channel fields, workspace slug or channel id
     *  - 401: Authentication required
     *  - 403: Channel update forbidden or channel is archived
     *  - 404: Channel not found
     *  - 409: Channel name is already in use
     *
     * @param slug 
     * @param channelId 
     * @param channelUpdateRequest 
     * @return [ChannelUpdate200Response]
     */
    @PATCH("api/workspaces/{slug}/channels/{channelId}")
    suspend fun channelUpdate(@Path("slug") slug: kotlin.String, @Path("channelId") channelId: java.util.UUID, @Body channelUpdateRequest: ChannelUpdateRequest): ChannelUpdate200Response

    /**
     * PATCH api/workspaces/{slug}/channels/{channelId}/members/{userId}
     * Update a channel member role
     * 
     * Responses:
     *  - 204: Channel member role updated
     *  - 400: Invalid channel member role or path parameters
     *  - 401: Authentication required
     *  - 403: Channel member role change forbidden
     *  - 404: Channel or member not found
     *  - 409: The last channel admin cannot be demoted
     *
     * @param slug 
     * @param channelId 
     * @param userId 
     * @param channelUpdateMemberRoleRequest 
     * @return [Unit]
     */
    @PATCH("api/workspaces/{slug}/channels/{channelId}/members/{userId}")
    suspend fun channelUpdateMemberRole(@Path("slug") slug: kotlin.String, @Path("channelId") channelId: java.util.UUID, @Path("userId") userId: java.util.UUID, @Body channelUpdateMemberRoleRequest: ChannelUpdateMemberRoleRequest)

}
