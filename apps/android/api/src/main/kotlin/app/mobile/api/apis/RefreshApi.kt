package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthRefresh200Response
import app.mobile.api.models.AuthRefresh401Response
import app.mobile.api.models.AuthRefresh503Response

interface RefreshApi {
    /**
     * POST api/auth/refresh
     * Refresh the access token
     * 
     * Responses:
     *  - 200: New access token issued
     *  - 401: Refresh credentials missing, expired or revoked
     *  - 503: Refresh is unavailable
     *
     * @return [AuthRefresh200Response]
     */
    @POST("api/auth/refresh")
    suspend fun authRefresh(): AuthRefresh200Response

}
