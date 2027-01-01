package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit401Response
import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.AuthAppleSignIn429Response
import app.mobile.api.models.AuthLoginRequest
import app.mobile.api.models.TokenPair

interface LoginApi {
    /**
     * POST api/auth/login
     * Sign in a user
     * 
     * Responses:
     *  - 200: Access token issued
     *  - 400: Invalid login fields
     *  - 401: Invalid email or password
     *  - 403: The account is blocked
     *  - 429: Too many login attempts
     *  - 503: Login is unavailable
     *
     * @param authLoginRequest 
     * @return [TokenPair]
     */
    @POST("api/auth/login")
    suspend fun authLogin(@Body authLoginRequest: AuthLoginRequest): TokenPair

}
