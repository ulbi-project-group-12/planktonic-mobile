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
import app.mobile.api.models.ChannelUpdateMemberRoleRequest
import app.mobile.api.models.InviteCreate201Response
import app.mobile.api.models.InviteCreateRequest
import app.mobile.api.models.InviteList200ResponseInner
import app.mobile.api.models.ProjectAddMember201Response
import app.mobile.api.models.ProjectAddMemberRequest
import app.mobile.api.models.ProjectCreateRequest
import app.mobile.api.models.ProjectGetByKey200Response
import app.mobile.api.models.ProjectList200ResponseInner
import app.mobile.api.models.ProjectListMemberCandidates200ResponseInner
import app.mobile.api.models.ProjectListMembers200ResponseInner
import app.mobile.api.models.ProjectUpdate409Response
import app.mobile.api.models.ProjectUpdateRequest
import app.mobile.api.models.WorkspaceCreate409Response
import app.mobile.api.models.WorkspaceCreateRequest
import app.mobile.api.models.WorkspaceGetBySlug200Response
import app.mobile.api.models.WorkspaceGetPresence200Response
import app.mobile.api.models.WorkspaceList200ResponseInner
import app.mobile.api.models.WorkspaceListMembers200ResponseInner
import app.mobile.api.models.WorkspaceUpdateRequest

interface WorkspaceApi {
    /**
     * POST api/workspaces/{slug}/invites
     * Create a workspace invitation
     * 
     * Responses:
     *  - 201: Invitation created
     *  - 400: Invalid workspace slug or invitation role
     *  - 401: Authentication required
     *  - 403: Invitation creation forbidden
     *  - 404: Workspace not found
     *
     * @param slug 
     * @param inviteCreateRequest 
     * @return [InviteCreate201Response]
     */
    @POST("api/workspaces/{slug}/invites")
    suspend fun inviteCreate(@Path("slug") slug: kotlin.String, @Body inviteCreateRequest: InviteCreateRequest): InviteCreate201Response

    /**
     * GET api/workspaces/{slug}/invites
     * List active workspace invitations
     * 
     * Responses:
     *  - 200: Active invitations
     *  - 400: Invalid workspace slug
     *  - 401: Authentication required
     *  - 403: Invitation list forbidden
     *  - 404: Workspace not found
     *
     * @param slug 
     * @return [kotlin.collections.List<InviteList200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/invites")
    suspend fun inviteList(@Path("slug") slug: kotlin.String): kotlin.collections.List<InviteList200ResponseInner>

    /**
     * POST api/workspaces/{slug}/projects/{key}/members
     * Add a workspace member to a project
     * 
     * Responses:
     *  - 201: Member added
     *  - 400: Invalid workspace slug, project key or user ID
     *  - 401: Authentication required
     *  - 403: Adding project members forbidden
     *  - 404: Project or target workspace member not found
     *  - 409: User is already a project member
     *
     * @param slug 
     * @param key 
     * @param projectAddMemberRequest 
     * @return [ProjectAddMember201Response]
     */
    @POST("api/workspaces/{slug}/projects/{key}/members")
    suspend fun projectAddMember(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body projectAddMemberRequest: ProjectAddMemberRequest): ProjectAddMember201Response

    /**
     * PATCH api/workspaces/{slug}/projects/{key}/members/{userId}/role
     * Change a project member role
     * 
     * Responses:
     *  - 200: Updated member
     *  - 400: Invalid workspace slug, project key, user ID or role
     *  - 401: Authentication required
     *  - 403: Role change forbidden
     *  - 404: Workspace, project or member not found
     *
     * @param slug 
     * @param key 
     * @param userId 
     * @param channelUpdateMemberRoleRequest 
     * @return [ProjectAddMember201Response]
     */
    @PATCH("api/workspaces/{slug}/projects/{key}/members/{userId}/role")
    suspend fun projectChangeMemberRole(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("userId") userId: java.util.UUID, @Body channelUpdateMemberRoleRequest: ChannelUpdateMemberRoleRequest): ProjectAddMember201Response

    /**
     * POST api/workspaces/{slug}/projects
     * Create a project in a workspace
     * 
     * Responses:
     *  - 201: Project created
     *  - 400: Invalid project fields or workspace slug
     *  - 401: Authentication required
     *  - 403: Project creation forbidden
     *  - 404: Workspace not found
     *  - 409: Project key is already in use
     *
     * @param slug 
     * @param projectCreateRequest 
     * @return [ProjectList200ResponseInner]
     */
    @POST("api/workspaces/{slug}/projects")
    suspend fun projectCreate(@Path("slug") slug: kotlin.String, @Body projectCreateRequest: ProjectCreateRequest): ProjectList200ResponseInner

    /**
     * GET api/workspaces/{slug}/projects/{key}
     * Get a workspace project by key
     * 
     * Responses:
     *  - 200: Project
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [ProjectGetByKey200Response]
     */
    @GET("api/workspaces/{slug}/projects/{key}")
    suspend fun projectGetByKey(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String): ProjectGetByKey200Response

    /**
     * POST api/workspaces/{slug}/projects/{key}/leave
     * Leave a workspace project
     * 
     * Responses:
     *  - 204: Left the project
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 403: Leaving the project is forbidden
     *  - 404: Workspace or project not found
     *
     * @param slug 
     * @param key 
     * @return [Unit]
     */
    @POST("api/workspaces/{slug}/projects/{key}/leave")
    suspend fun projectLeave(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String)

    /**
     * GET api/workspaces/{slug}/projects
     * List accessible workspace projects
     * Ordered by name, case-insensitively in the Russian collation (Cyrillic before Latin), then by key.
     * Responses:
     *  - 200: Projects
     *  - 400: Invalid workspace slug
     *  - 401: Authentication required
     *  - 404: Workspace not found
     *
     * @param slug 
     * @return [kotlin.collections.List<ProjectList200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/projects")
    suspend fun projectList(@Path("slug") slug: kotlin.String): kotlin.collections.List<ProjectList200ResponseInner>

    /**
     * GET api/workspaces/{slug}/projects/{key}/member-candidates
     * List project member candidates
     * 
     * Responses:
     *  - 200: List project member candidates
     *  - 400: Invalid workspace slug or project key
     *  - 401: Authentication required
     *  - 403: Permission denied
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @return [kotlin.collections.List<ProjectListMemberCandidates200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/projects/{key}/member-candidates")
    suspend fun projectListMemberCandidates(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String): kotlin.collections.List<ProjectListMemberCandidates200ResponseInner>


    /**
    * enum for parameter includeBlocked
    */
    @Serializable
    enum class IncludeBlockedProjectListMembers(val value: kotlin.String) {
        @SerialName(value = "true") TRUE("true"),
        @SerialName(value = "false") FALSE("false")
    }

    /**
     * GET api/workspaces/{slug}/projects/{key}/members
     * List project members
     * Members whose account is blocked are not listed. With &#x60;includeBlocked&#x3D;true&#x60; a caller who may remove them gets them too, with &#x60;blocked: true&#x60;; for anybody else the parameter changes nothing. In the workspace list an admin also gets a blocked owner, whom they cannot remove.
     * Responses:
     *  - 200: List project members
     *  - 400: Invalid workspace slug, project key or query parameter
     *  - 401: Authentication required
     *  - 403: Permission denied
     *  - 404: Project not found
     *
     * @param slug 
     * @param key 
     * @param includeBlocked  (optional)
     * @return [kotlin.collections.List<ProjectListMembers200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/projects/{key}/members")
    suspend fun projectListMembers(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Query("includeBlocked") includeBlocked: IncludeBlockedProjectListMembers? = null): kotlin.collections.List<ProjectListMembers200ResponseInner>

    /**
     * DELETE api/workspaces/{slug}/projects/{key}/members/{userId}
     * Remove a project member
     * 
     * Responses:
     *  - 204: Member removed
     *  - 400: Invalid workspace slug, project key or user ID
     *  - 401: Authentication required
     *  - 403: Member removal forbidden
     *  - 404: Workspace, project or member not found
     *
     * @param slug 
     * @param key 
     * @param userId 
     * @return [Unit]
     */
    @DELETE("api/workspaces/{slug}/projects/{key}/members/{userId}")
    suspend fun projectRemoveMember(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Path("userId") userId: java.util.UUID)

    /**
     * PATCH api/workspaces/{slug}/projects/{key}
     * Update a workspace project
     * 
     * Responses:
     *  - 200: Updated project
     *  - 400: Invalid project fields or route parameters
     *  - 401: Authentication required
     *  - 403: Project update forbidden
     *  - 404: Project not found
     *  - 409: A field holds neither an expected value nor the new one
     *
     * @param slug 
     * @param key 
     * @param projectUpdateRequest 
     * @return [ProjectList200ResponseInner]
     */
    @PATCH("api/workspaces/{slug}/projects/{key}")
    suspend fun projectUpdate(@Path("slug") slug: kotlin.String, @Path("key") key: kotlin.String, @Body projectUpdateRequest: ProjectUpdateRequest): ProjectList200ResponseInner

    /**
     * PATCH api/workspaces/{slug}/members/{userId}/role
     * Change a workspace member role
     * 
     * Responses:
     *  - 200: Updated member
     *  - 400: Invalid workspace slug, user ID or role
     *  - 401: Authentication required
     *  - 403: Role change forbidden
     *  - 404: Workspace or member not found
     *  - 409: Member role changed concurrently
     *
     * @param slug 
     * @param userId 
     * @param inviteCreateRequest 
     * @return [AdminTransferWorkspace200Response]
     */
    @PATCH("api/workspaces/{slug}/members/{userId}/role")
    suspend fun workspaceChangeMemberRole(@Path("slug") slug: kotlin.String, @Path("userId") userId: java.util.UUID, @Body inviteCreateRequest: InviteCreateRequest): AdminTransferWorkspace200Response

    /**
     * POST api/workspaces
     * Create a workspace
     * 
     * Responses:
     *  - 201: Workspace created
     *  - 400: Invalid workspace fields
     *  - 401: Authentication required
     *  - 403: Workspace creation forbidden
     *  - 409: Workspace slug is already in use
     *
     * @param workspaceCreateRequest 
     * @return [WorkspaceList200ResponseInner]
     */
    @POST("api/workspaces")
    suspend fun workspaceCreate(@Body workspaceCreateRequest: WorkspaceCreateRequest): WorkspaceList200ResponseInner

    /**
     * GET api/workspaces/{slug}
     * Get a workspace by slug
     * 
     * Responses:
     *  - 200: Workspace
     *  - 400: Invalid workspace slug
     *  - 401: Authentication required
     *  - 404: Workspace not found
     *
     * @param slug 
     * @return [WorkspaceGetBySlug200Response]
     */
    @GET("api/workspaces/{slug}")
    suspend fun workspaceGetBySlug(@Path("slug") slug: kotlin.String): WorkspaceGetBySlug200Response

    /**
     * GET api/workspaces/{slug}/presence
     * List the workspace members who are online now
     * 
     * Responses:
     *  - 200: Online members
     *  - 400: Invalid workspace slug
     *  - 401: Authentication required
     *  - 404: Workspace not found
     *  - 503: Presence is unavailable
     *
     * @param slug 
     * @return [WorkspaceGetPresence200Response]
     */
    @GET("api/workspaces/{slug}/presence")
    suspend fun workspaceGetPresence(@Path("slug") slug: kotlin.String): WorkspaceGetPresence200Response

    /**
     * GET api/workspaces
     * List the current user’s workspaces
     * 
     * Responses:
     *  - 200: Workspaces
     *  - 401: Authentication required
     *
     * @return [kotlin.collections.List<WorkspaceList200ResponseInner>]
     */
    @GET("api/workspaces")
    suspend fun workspaceList(): kotlin.collections.List<WorkspaceList200ResponseInner>


    /**
    * enum for parameter includeBlocked
    */
    @Serializable
    enum class IncludeBlockedWorkspaceListMembers(val value: kotlin.String) {
        @SerialName(value = "true") TRUE("true"),
        @SerialName(value = "false") FALSE("false")
    }

    /**
     * GET api/workspaces/{slug}/members
     * List workspace members
     * Members whose account is blocked are not listed. With &#x60;includeBlocked&#x3D;true&#x60; a caller who may remove them gets them too, with &#x60;blocked: true&#x60;; for anybody else the parameter changes nothing. In the workspace list an admin also gets a blocked owner, whom they cannot remove.
     * Responses:
     *  - 200: Workspace members
     *  - 400: Invalid workspace slug or query parameter
     *  - 401: Authentication required
     *  - 404: Workspace not found
     *
     * @param slug 
     * @param includeBlocked  (optional)
     * @return [kotlin.collections.List<WorkspaceListMembers200ResponseInner>]
     */
    @GET("api/workspaces/{slug}/members")
    suspend fun workspaceListMembers(@Path("slug") slug: kotlin.String, @Query("includeBlocked") includeBlocked: IncludeBlockedWorkspaceListMembers? = null): kotlin.collections.List<WorkspaceListMembers200ResponseInner>

    /**
     * DELETE api/workspaces/{slug}/members/{userId}
     * Remove a workspace member
     * 
     * Responses:
     *  - 204: Member removed
     *  - 400: Invalid workspace slug or user ID
     *  - 401: Authentication required
     *  - 403: Member removal forbidden
     *  - 404: Workspace or member not found
     *  - 409: Workspace membership changed concurrently
     *
     * @param slug 
     * @param userId 
     * @return [Unit]
     */
    @DELETE("api/workspaces/{slug}/members/{userId}")
    suspend fun workspaceRemoveMember(@Path("slug") slug: kotlin.String, @Path("userId") userId: java.util.UUID)

    /**
     * PATCH api/workspaces/{slug}
     * Update a workspace
     * 
     * Responses:
     *  - 200: Updated workspace
     *  - 400: Invalid workspace slug or name
     *  - 401: Authentication required
     *  - 403: Workspace update forbidden
     *  - 404: Workspace not found
     *
     * @param slug 
     * @param workspaceUpdateRequest 
     * @return [WorkspaceList200ResponseInner]
     */
    @PATCH("api/workspaces/{slug}")
    suspend fun workspaceUpdate(@Path("slug") slug: kotlin.String, @Body workspaceUpdateRequest: WorkspaceUpdateRequest): WorkspaceList200ResponseInner

}
