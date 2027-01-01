package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminBanUserRequest
import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate401Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.AdminSignOutUser200Response
import app.mobile.api.models.AdminUser200Response

interface AdminUserActionsApi {
    /**
     * POST api/admin/users/{userId}/ban
     * Ban a user (journaled)
     * Closes the account: every session ends, sockets close on all replicas, sign-in answers &#x60;auth.account_blocked&#x60;. Memberships and roles stay. The user gets a letter with the reason. Banning a banned user changes nothing.
     * Responses:
     *  - 200: The user's card after the ban
     *  - 400: Invalid user id or reason
     *  - 401: Authentication required
     *  - 403: The user is a platform admin, two-factor authentication is not enabled or Admin Mode is not open
     *  - 404: No such user, or the caller is not a platform admin
     *
     * @param userId 
     * @param adminBanUserRequest 
     * @return [AdminUser200Response]
     */
    @POST("api/admin/users/{userId}/ban")
    suspend fun adminBanUser(@Path("userId") userId: java.util.UUID, @Body adminBanUserRequest: AdminBanUserRequest): AdminUser200Response

    /**
     * POST api/admin/users/{userId}/sign-out
     * Sign a user out on every device (journaled)
     * Ends every session of the user. The account stays active and can sign in again.
     * Responses:
     *  - 200: How many sessions ended
     *  - 400: Invalid user id or reason
     *  - 401: Authentication required
     *  - 403: The user is a platform admin, two-factor authentication is not enabled or Admin Mode is not open
     *  - 404: No such user, or the caller is not a platform admin
     *
     * @param userId 
     * @param adminBanUserRequest 
     * @return [AdminSignOutUser200Response]
     */
    @POST("api/admin/users/{userId}/sign-out")
    suspend fun adminSignOutUser(@Path("userId") userId: java.util.UUID, @Body adminBanUserRequest: AdminBanUserRequest): AdminSignOutUser200Response

    /**
     * POST api/admin/users/{userId}/unban
     * Unban a user (journaled)
     * The user can sign in again, with the memberships and roles from before; ended sessions stay ended. The user gets a letter. Unbanning an active user changes nothing.
     * Responses:
     *  - 200: The user's card after the unban
     *  - 400: Invalid user id or reason
     *  - 401: Authentication required
     *  - 403: The user is a platform admin, two-factor authentication is not enabled or Admin Mode is not open
     *  - 404: No such user, or the caller is not a platform admin
     *
     * @param userId 
     * @param adminBanUserRequest 
     * @return [AdminUser200Response]
     */
    @POST("api/admin/users/{userId}/unban")
    suspend fun adminUnbanUser(@Path("userId") userId: java.util.UUID, @Body adminBanUserRequest: AdminBanUserRequest): AdminUser200Response

}
