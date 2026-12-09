package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthRequestEmailLink503Response

interface LogoutApi {
    /**
     * POST api/auth/logout
     * End the current device session
     * 
     * Responses:
     *  - 200: Signed out
     *  - 503: Logout is unavailable
     *
     * @return [kotlin.Any]
     */
    @POST("api/auth/logout")
    suspend fun authLogout(): kotlin.Any

}
