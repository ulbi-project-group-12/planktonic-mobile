package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthListSessions200ResponseInner
import app.mobile.api.models.AuthListSessions401Response
import app.mobile.api.models.AuthRevokeOtherSessions200Response
import app.mobile.api.models.AuthRevokeSession400Response
import app.mobile.api.models.AuthRevokeSession404Response

interface SessionsApi {
    /**
     * GET api/auth/sessions
     * List active account sessions
     * 
     * Responses:
     *  - 200: Active sessions of the current account
     *  - 401: Authentication required
     *
     * @return [kotlin.collections.List<AuthListSessions200ResponseInner>]
     */
    @GET("api/auth/sessions")
    suspend fun authListSessions(): kotlin.collections.List<AuthListSessions200ResponseInner>

    /**
     * DELETE api/auth/sessions
     * Revoke all sessions except the current one
     * 
     * Responses:
     *  - 200: Other sessions revoked
     *  - 401: Authentication required
     *
     * @return [AuthRevokeOtherSessions200Response]
     */
    @DELETE("api/auth/sessions")
    suspend fun authRevokeOtherSessions(): AuthRevokeOtherSessions200Response

    /**
     * DELETE api/auth/sessions/{sessionId}
     * Revoke a specific session
     * 
     * Responses:
     *  - 200: Session revoked
     *  - 400: Invalid session id, or the current session
     *  - 401: Authentication required
     *  - 404: Session not found
     *
     * @param sessionId 
     * @return [kotlin.Any]
     */
    @DELETE("api/auth/sessions/{sessionId}")
    suspend fun authRevokeSession(@Path("sessionId") sessionId: java.util.UUID): kotlin.Any

}
