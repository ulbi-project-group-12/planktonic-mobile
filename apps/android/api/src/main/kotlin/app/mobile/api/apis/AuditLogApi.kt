package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit200Response
import app.mobile.api.models.AdminAudit400Response
import app.mobile.api.models.AdminAudit401Response
import app.mobile.api.models.AdminAudit403Response

interface AuditLogApi {

    /**
    * enum for parameter actorKind
    */
    @Serializable
    enum class ActorKindAdminAudit(val value: kotlin.String) {
        @SerialName(value = "USER") USER("USER"),
        @SerialName(value = "CLI") CLI("CLI"),
        @SerialName(value = "SYSTEM") SYSTEM("SYSTEM")
    }

    /**
     * GET api/admin/audit
     * List the audit journal, newest first
     * 
     * Responses:
     *  - 200: One page of the audit journal
     *  - 400: Invalid filter or cursor
     *  - 401: Authentication required
     *  - 403: Two-factor authentication is not enabled or Admin Mode is not open
     *
     * @param actor  (optional)
     * @param actorKind  (optional)
     * @param action  (optional)
     * @param from  (optional)
     * @param to  (optional)
     * @param before  (optional)
     * @param limit  (optional)
     * @return [AdminAudit200Response]
     */
    @GET("api/admin/audit")
    suspend fun adminAudit(@Query("actor") actor: java.util.UUID? = null, @Query("actorKind") actorKind: ActorKindAdminAudit? = null, @Query("action") action: kotlin.String? = null, @Query("from") from: java.time.OffsetDateTime? = null, @Query("to") to: java.time.OffsetDateTime? = null, @Query("before") before: java.util.UUID? = null, @Query("limit") limit: kotlin.String? = null): AdminAudit200Response

}
