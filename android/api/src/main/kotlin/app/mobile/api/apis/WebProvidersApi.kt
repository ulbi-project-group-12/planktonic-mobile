package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.WebSignInProvidersResponse

interface WebProvidersApi {
    /**
     * GET api/auth/web-providers
     * Web sign-in providers config
     * 
     * Responses:
     *  - 200: Web sign-in provider availability
     *
     * @return [WebSignInProvidersResponse]
     */
    @GET("api/auth/web-providers")
    suspend fun authWebProviders(): WebSignInProvidersResponse

}
