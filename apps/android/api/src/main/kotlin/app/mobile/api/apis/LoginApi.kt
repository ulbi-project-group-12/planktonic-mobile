package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthLogin200Response
import app.mobile.api.models.AuthLogin401Response
import app.mobile.api.models.AuthLogin429Response
import app.mobile.api.models.AuthLogin503Response
import app.mobile.api.models.AuthLoginRequest
import app.mobile.api.models.AuthRequestEmailLink400Response

interface LoginApi {
    /**
     * POST api/auth/login
     * Sign in a user
     * 
     * Responses:
     *  - 200: Access token issued
     *  - 400: Invalid login fields
     *  - 401: Invalid email or password
     *  - 429: Too many login attempts
     *  - 503: Login is unavailable
     *
     * @param authLoginRequest 
     * @return [AuthLogin200Response]
     */
    @POST("api/auth/login")
    suspend fun authLogin(@Body authLoginRequest: AuthLoginRequest): AuthLogin200Response

}
