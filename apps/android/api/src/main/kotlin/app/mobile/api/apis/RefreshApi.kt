package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthLogoutRequest
import app.mobile.api.models.AuthRefresh200Response
import app.mobile.api.models.AuthRefresh401Response
import app.mobile.api.models.AuthRefresh503Response
import app.mobile.api.models.AuthRequestEmailLink400Response

interface RefreshApi {
    /**
     * POST api/auth/refresh
     * Refresh the access token
     * Rotates the refresh token: the one sent stops working. The web sends it as the httpOnly cookie; a native app (&#x60;X-Client: ios|android&#x60;) sends it as &#x60;refreshToken&#x60; and gets the new one in the body. Reusing a replaced token ends the session, except that a native app may repeat a refresh whose response it lost within a few seconds.
     * Responses:
     *  - 200: New access token issued
     *  - 400: Invalid refresh body
     *  - 401: Refresh credentials missing, expired or revoked
     *  - 503: Refresh is unavailable
     *
     * @param authLogoutRequest A native app (&#x60;X-Client: ios|android&#x60;) sends &#x60;{ refreshToken }&#x60;. The web may send no body or &#x60;{}&#x60;: its token is the httpOnly cookie, and a body token is ignored.
     * @return [AuthRefresh200Response]
     */
    @POST("api/auth/refresh")
    suspend fun authRefresh(@Body authLogoutRequest: AuthLogoutRequest): AuthRefresh200Response

}
