package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AuthConfirmEmailVerification200Response
import app.mobile.api.models.AuthMe401Response
import app.mobile.api.models.AuthRequestEmailLink400Response
import app.mobile.api.models.AuthRequestEmailLink503Response
import app.mobile.api.models.AuthResendEmailVerification202Response
import app.mobile.api.models.AuthResendEmailVerification429Response
import app.mobile.api.models.AuthVerifyEmailLinkRequestAnyOf

interface EmailVerificationApi {
    /**
     * POST api/auth/verify-email
     * Confirm the address with the token of the letter
     * Spends the token: it works once, for its TTL, and a resend cancels it. A used token is a 409 (the address is already confirmed), an expired, superseded or unknown one a 410.
     * Responses:
     *  - 200: Address confirmed
     *  - 400: Invalid token shape
     *  - 409: Token already used
     *  - 410: Token expired, superseded or unknown
     *
     * @param authVerifyEmailLinkRequestAnyOf 
     * @return [AuthConfirmEmailVerification200Response]
     */
    @POST("api/auth/verify-email")
    suspend fun authConfirmEmailVerification(@Body authVerifyEmailLinkRequestAnyOf: AuthVerifyEmailLinkRequestAnyOf): AuthConfirmEmailVerification200Response

    /**
     * POST api/auth/verify-email/resend
     * Send a new confirmation letter
     * The letter goes to the session account’s own address, so the answer tells nothing a stranger could use. A new letter cancels the previous one.
     * Responses:
     *  - 202: Letter accepted for sending
     *  - 401: Authentication required
     *  - 429: Too many letters for this account or client
     *  - 503: Email confirmation is unavailable
     *
     * @return [AuthResendEmailVerification202Response]
     */
    @POST("api/auth/verify-email/resend")
    suspend fun authResendEmailVerification(): AuthResendEmailVerification202Response

}
