package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthListSessions401Response
import app.mobile.api.models.AuthMe200Response
import app.mobile.api.models.AuthRequestEmailLink400Response
import app.mobile.api.models.UsersUpdateMeRequest

interface UsersApi {
    /**
     * PATCH api/users/me
     * Update the current user profile
     * 
     * Responses:
     *  - 200: Updated profile
     *  - 400: Invalid profile fields
     *  - 401: Authentication required
     *
     * @param usersUpdateMeRequest 
     * @return [AuthMe200Response]
     */
    @PATCH("api/users/me")
    suspend fun usersUpdateMe(@Body usersUpdateMeRequest: UsersUpdateMeRequest): AuthMe200Response

}
