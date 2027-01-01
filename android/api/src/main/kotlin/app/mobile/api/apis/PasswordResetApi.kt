package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminReleaseAiGate400Response
import app.mobile.api.models.AdminReleaseAiGate403Response
import app.mobile.api.models.AuthAppleSignIn429Response
import app.mobile.api.models.AuthConfirmPasswordResetRequest
import app.mobile.api.models.AuthRequestPasswordReset202Response
import app.mobile.api.models.AuthRequestPasswordResetRequest
import app.mobile.api.models.PasswordResetConfirmResponse

interface PasswordResetApi {
    /**
     * POST api/auth/password-reset/confirm
     * Reset the password with the emailed token
     * Spends the one-time token, replaces the password and revokes every session of the account. Two-factor authentication, passkeys and linked external accounts survive, unless the address was never confirmed: then two-factor authentication and passkeys set up before are removed. A started two-factor recovery is cancelled. The answer names the passkeys and linked accounts that remain.
     * Responses:
     *  - 200: Password reset; every session was revoked
     *  - 400: Password fails the policy
     *  - 410: Invalid, used or expired token
     *  - 429: Too many attempts from this client
     *  - 503: Password reset is unavailable
     *
     * @param authConfirmPasswordResetRequest 
     * @return [PasswordResetConfirmResponse]
     */
    @POST("api/auth/password-reset/confirm")
    suspend fun authConfirmPasswordReset(@Body authConfirmPasswordResetRequest: AuthConfirmPasswordResetRequest): PasswordResetConfirmResponse

    /**
     * POST api/auth/password-reset/request
     * Email a password reset link
     * Always 202 for a well-formed address, registered or not, so the answer reveals nothing.
     * Responses:
     *  - 202: Request accepted; a letter is sent only if the address belongs to an active account
     *  - 400: Invalid address
     *  - 429: Too many reset letters for this address or client
     *  - 503: Password reset is unavailable
     *
     * @param authRequestPasswordResetRequest 
     * @return [AuthRequestPasswordReset202Response]
     */
    @POST("api/auth/password-reset/request")
    suspend fun authRequestPasswordReset(@Body authRequestPasswordResetRequest: AuthRequestPasswordResetRequest): AuthRequestPasswordReset202Response

}
