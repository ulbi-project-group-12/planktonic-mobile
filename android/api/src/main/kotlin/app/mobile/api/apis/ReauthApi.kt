package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit401Response
import app.mobile.api.models.AdminEnterMode429Response
import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.AuthReauth200Response
import app.mobile.api.models.AuthReauthRequest
import app.mobile.api.models.AuthReauthSendCode200Response
import app.mobile.api.models.AuthReauthStatus200Response

interface ReauthApi {
    /**
     * POST api/auth/reauth
     * Re-authenticate the current session with the password or an emailed code
     * 
     * Responses:
     *  - 200: The session re-authenticated
     *  - 400: Invalid password or code fields
     *  - 401: Authentication required
     *  - 403: Incorrect password or code
     *  - 409: The account proves itself with the other method
     *  - 429: Too many failed attempts
     *
     * @param authReauthRequest 
     * @return [AuthReauth200Response]
     */
    @POST("api/auth/reauth")
    suspend fun authReauth(@Body authReauthRequest: AuthReauthRequest): AuthReauth200Response

    /**
     * POST api/auth/reauth/code
     * Email a re-authentication code to a passwordless account
     * 
     * Responses:
     *  - 200: The code was sent to the profile address
     *  - 401: Authentication required
     *  - 409: The account re-authenticates with its password
     *  - 429: A code was sent less than a minute ago
     *  - 503: Mail is not configured on this server
     *
     * @return [AuthReauthSendCode200Response]
     */
    @POST("api/auth/reauth/code")
    suspend fun authReauthSendCode(): AuthReauthSendCode200Response

    /**
     * GET api/auth/reauth
     * How the account re-authenticates, and the current session window
     * 
     * Responses:
     *  - 200: Re-authentication method and window
     *  - 401: Authentication required
     *
     * @return [AuthReauthStatus200Response]
     */
    @GET("api/auth/reauth")
    suspend fun authReauthStatus(): AuthReauthStatus200Response

}
