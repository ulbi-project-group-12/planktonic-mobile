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
import app.mobile.api.models.AdminStats200Response
import app.mobile.api.models.AdminUser200Response
import app.mobile.api.models.AdminUsers200Response

interface AdminOverviewApi {
    /**
     * GET api/admin/stats
     * Platform counters
     * 
     * Responses:
     *  - 200: The counters
     *  - 401: Authentication required
     *  - 403: Two-factor authentication is not enabled or Admin Mode is not open
     *  - 404: The caller is not a platform admin
     *
     * @return [AdminStats200Response]
     */
    @GET("api/admin/stats")
    suspend fun adminStats(): AdminStats200Response

    /**
     * GET api/admin/users/{userId}
     * One user&#39;s card (journaled)
     * 
     * Responses:
     *  - 200: The user's card
     *  - 400: Invalid user id
     *  - 401: Authentication required
     *  - 403: Two-factor authentication is not enabled or Admin Mode is not open
     *  - 404: No such user, or the caller is not a platform admin
     *
     * @param userId 
     * @return [AdminUser200Response]
     */
    @GET("api/admin/users/{userId}")
    suspend fun adminUser(@Path("userId") userId: java.util.UUID): AdminUser200Response


    /**
    * enum for parameter status
    */
    @Serializable
    enum class StatusAdminUsers(val value: kotlin.String) {
        @SerialName(value = "active") ACTIVE("active"),
        @SerialName(value = "deactivated") DEACTIVATED("deactivated")
    }


    /**
    * enum for parameter emailVerified
    */
    @Serializable
    enum class EmailVerifiedAdminUsers(val value: kotlin.String) {
        @SerialName(value = "true") TRUE("true"),
        @SerialName(value = "false") FALSE("false")
    }


    /**
    * enum for parameter twoFactor
    */
    @Serializable
    enum class TwoFactorAdminUsers(val value: kotlin.String) {
        @SerialName(value = "true") TRUE("true"),
        @SerialName(value = "false") FALSE("false")
    }


    /**
    * enum for parameter sort
    */
    @Serializable
    enum class SortAdminUsers(val value: kotlin.String) {
        @SerialName(value = "newest") NEWEST("newest"),
        @SerialName(value = "name") NAME("name"),
        @SerialName(value = "lastActive") LAST_ACTIVE("lastActive")
    }

    /**
     * GET api/admin/users
     * List and search users (journaled)
     * 
     * Responses:
     *  - 200: One page of users
     *  - 400: Invalid search, filter or page
     *  - 401: Authentication required
     *  - 403: Two-factor authentication is not enabled or Admin Mode is not open
     *  - 404: The caller is not a platform admin
     *
     * @param q  (optional)
     * @param status  (optional)
     * @param emailVerified  (optional)
     * @param twoFactor  (optional)
     * @param sort  (optional, default to Sort.NEWEST)
     * @param offset  (optional)
     * @param limit  (optional)
     * @return [AdminUsers200Response]
     */
    @GET("api/admin/users")
    suspend fun adminUsers(@Query("q") q: kotlin.String? = null, @Query("status") status: StatusAdminUsers? = null, @Query("emailVerified") emailVerified: EmailVerifiedAdminUsers? = null, @Query("twoFactor") twoFactor: TwoFactorAdminUsers? = null, @Query("sort") sort: SortAdminUsers? = SortAdminUsers.NEWEST, @Query("offset") offset: kotlin.String? = null, @Query("limit") limit: kotlin.String? = null): AdminUsers200Response

}
