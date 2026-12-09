package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthRegister201Response
import app.mobile.api.models.AuthRegister409Response
import app.mobile.api.models.AuthRegisterRequest
import app.mobile.api.models.AuthRequestEmailLink400Response

interface RegisterApi {
    /**
     * POST api/auth/register
     * Register a user
     * 
     * Responses:
     *  - 201: User registered
     *  - 400: Invalid registration fields
     *  - 409: Email is already in use
     *
     * @param acceptLanguage 
     * @param authRegisterRequest 
     * @return [AuthRegister201Response]
     */
    @POST("api/auth/register")
    suspend fun authRegister(@Header("accept-language") acceptLanguage: kotlin.String, @Body authRegisterRequest: AuthRegisterRequest): AuthRegister201Response

}
