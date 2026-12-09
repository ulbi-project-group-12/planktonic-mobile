package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthRequestEmailLink202Response
import app.mobile.api.models.AuthRequestEmailLink400Response
import app.mobile.api.models.AuthRequestEmailLink429Response
import app.mobile.api.models.AuthRequestEmailLink503Response
import app.mobile.api.models.AuthRequestEmailLinkRequest
import app.mobile.api.models.AuthVerifyEmailLink200Response
import app.mobile.api.models.AuthVerifyEmailLink401Response
import app.mobile.api.models.AuthVerifyEmailLinkRequest

interface EmailLinkApi {
    /**
     * POST api/auth/email-link
     * Email a sign-in link and code
     * Always 202 for a well-formed address, registered or not, so the answer reveals nothing.
     * Responses:
     *  - 202: Letter sent if the address belongs to an account
     *  - 400: Invalid address
     *  - 429: Too many letters for this address or client
     *  - 503: Sign-in by email is unavailable
     *
     * @param authRequestEmailLinkRequest 
     * @return [AuthRequestEmailLink202Response]
     */
    @POST("api/auth/email-link")
    suspend fun authRequestEmailLink(@Body authRequestEmailLinkRequest: AuthRequestEmailLinkRequest): AuthRequestEmailLink202Response

    /**
     * POST api/auth/email-link/verify
     * Sign in with the link token or the emailed code
     * Spends the link. A session starts as with a password, or a second-factor ticket is returned when the account has two-factor authentication enabled.
     * Responses:
     *  - 200: Access token issued, with the stored return address
     *  - 400: Invalid, used or expired link or code
     *  - 401: Two-factor authentication required
     *  - 429: Too many attempts from this client
     *  - 503: Sign-in is unavailable
     *
     * @param authVerifyEmailLinkRequest 
     * @return [AuthVerifyEmailLink200Response]
     */
    @POST("api/auth/email-link/verify")
    suspend fun authVerifyEmailLink(@Body authVerifyEmailLinkRequest: AuthVerifyEmailLinkRequest): AuthVerifyEmailLink200Response

}
