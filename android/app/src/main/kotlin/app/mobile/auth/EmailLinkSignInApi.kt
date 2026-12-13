package app.mobile.auth

import app.mobile.api.models.AuthVerifyEmailLink200Response
import app.mobile.api.models.AuthVerifyEmailLinkRequestAnyOf
import app.mobile.api.models.AuthVerifyEmailLinkRequestAnyOf1
import retrofit2.http.Body
import retrofit2.http.POST

/**
 * `POST /api/auth/email-link/verify` with one of its two bodies (UL-513). The generated
 * EmailLinkApi takes the merged model of the `anyOf`, whose token, code and email are all
 * required, so it cannot send either real body; these two methods send `{token}` and `{email, code}`
 * with the generated parts of the union.
 */
interface EmailLinkSignInApi {
    @POST("api/auth/email-link/verify")
    suspend fun verifyToken(@Body body: AuthVerifyEmailLinkRequestAnyOf): AuthVerifyEmailLink200Response

    @POST("api/auth/email-link/verify")
    suspend fun verifyCode(@Body body: AuthVerifyEmailLinkRequestAnyOf1): AuthVerifyEmailLink200Response
}
