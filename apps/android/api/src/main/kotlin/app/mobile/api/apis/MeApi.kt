package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthMe200Response
import app.mobile.api.models.AuthMe401Response

interface MeApi {
    /**
     * GET api/auth/me
     * Get the current user
     * 
     * Responses:
     *  - 200: Current user profile
     *  - 401: Authentication required
     *
     * @return [AuthMe200Response]
     */
    @GET("api/auth/me")
    suspend fun authMe(): AuthMe200Response

}
