package app.mobile.api.apis

import app.mobile.api.infrastructure.CollectionFormats.*
import retrofit2.http.*
import retrofit2.Response
import okhttp3.RequestBody
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

import app.mobile.api.models.AdminAudit400Response
import app.mobile.api.models.AdminAudit401Response
import app.mobile.api.models.AdminAudit403Response
import app.mobile.api.models.AdminEnterMode429Response
import app.mobile.api.models.AuthAppleSignIn200Response
import app.mobile.api.models.AuthLogin429Response
import app.mobile.api.models.AuthTwoFactorDisableRequest
import app.mobile.api.models.AuthTwoFactorLoginRequest
import app.mobile.api.models.AuthTwoFactorRecoveryCancel200Response
import app.mobile.api.models.AuthTwoFactorRecoveryCancel400Response
import app.mobile.api.models.AuthTwoFactorRecoveryCancelRequest
import app.mobile.api.models.AuthTwoFactorRecoveryRequest200Response
import app.mobile.api.models.AuthTwoFactorRecoveryRequest429Response
import app.mobile.api.models.AuthTwoFactorRecoveryRequestRequest
import app.mobile.api.models.AuthTwoFactorSetupConfirm200Response
import app.mobile.api.models.AuthTwoFactorSetupConfirm409Response
import app.mobile.api.models.AuthTwoFactorSetupConfirmRequest
import app.mobile.api.models.AuthTwoFactorSetupStart200Response
import app.mobile.api.models.AuthTwoFactorStatus200Response

interface TwoFactorApi {
    /**
     * POST api/auth/two-factor/disable
     * Disable two-factor authentication
     * 
     * Responses:
     *  - 200: Two-factor authentication disabled
     *  - 400: Invalid password or code fields
     *  - 401: Authentication required
     *  - 403: Invalid password or authentication code
     *  - 409: Two-factor authentication is not enabled
     *  - 429: Too many authentication code attempts
     *
     * @param authTwoFactorDisableRequest 
     * @return [kotlin.Any]
     */
    @POST("api/auth/two-factor/disable")
    suspend fun authTwoFactorDisable(@Body authTwoFactorDisableRequest: AuthTwoFactorDisableRequest): kotlin.Any

    /**
     * POST api/auth/login/two-factor
     * Complete sign-in with a second factor
     * 
     * Responses:
     *  - 200: Access token issued
     *  - 400: Invalid ticket or code fields
     *  - 401: Invalid sign-in ticket or authentication code
     *  - 429: Too many login attempts
     *
     * @param authTwoFactorLoginRequest 
     * @return [AuthAppleSignIn200Response]
     */
    @POST("api/auth/login/two-factor")
    suspend fun authTwoFactorLogin(@Body authTwoFactorLoginRequest: AuthTwoFactorLoginRequest): AuthAppleSignIn200Response

    /**
     * POST api/auth/login/two-factor/recovery/cancel
     * Cancel delayed two-factor account recovery
     * 
     * Responses:
     *  - 200: Recovery cancellation outcome
     *  - 400: Invalid token shape, or an unknown or expired cancellation token
     *  - 409: Recovery has already completed
     *  - 429: Too many recovery requests
     *
     * @param authTwoFactorRecoveryCancelRequest 
     * @return [AuthTwoFactorRecoveryCancel200Response]
     */
    @POST("api/auth/login/two-factor/recovery/cancel")
    suspend fun authTwoFactorRecoveryCancel(@Body authTwoFactorRecoveryCancelRequest: AuthTwoFactorRecoveryCancelRequest): AuthTwoFactorRecoveryCancel200Response

    /**
     * POST api/auth/two-factor/recovery-codes
     * Regenerate recovery codes
     * 
     * Responses:
     *  - 200: New recovery codes
     *  - 400: Invalid password or code fields
     *  - 401: Authentication required
     *  - 403: Invalid password or authentication code
     *  - 409: Two-factor authentication is not enabled
     *  - 429: Too many authentication code attempts
     *
     * @param authTwoFactorDisableRequest 
     * @return [AuthTwoFactorSetupConfirm200Response]
     */
    @POST("api/auth/two-factor/recovery-codes")
    suspend fun authTwoFactorRecoveryCodes(@Body authTwoFactorDisableRequest: AuthTwoFactorDisableRequest): AuthTwoFactorSetupConfirm200Response

    /**
     * POST api/auth/login/two-factor/recovery
     * Start delayed two-factor account recovery
     * 
     * Responses:
     *  - 200: Recovery requested
     *  - 400: Invalid ticket field
     *  - 401: Invalid or expired sign-in ticket
     *  - 409: Recovery is unavailable for this account
     *  - 429: Too many recovery requests
     *  - 503: Recovery mail is unavailable
     *
     * @param authTwoFactorRecoveryRequestRequest 
     * @return [AuthTwoFactorRecoveryRequest200Response]
     */
    @POST("api/auth/login/two-factor/recovery")
    suspend fun authTwoFactorRecoveryRequest(@Body authTwoFactorRecoveryRequestRequest: AuthTwoFactorRecoveryRequestRequest): AuthTwoFactorRecoveryRequest200Response

    /**
     * POST api/auth/two-factor/confirm
     * Confirm TOTP setup
     * 
     * Responses:
     *  - 200: Two-factor authentication enabled
     *  - 400: Invalid code field
     *  - 401: Authentication required
     *  - 403: Invalid authentication code, or re-authentication required (auth.reauth_required)
     *  - 409: Setup state conflict
     *  - 429: Too many authentication code attempts
     *
     * @param authTwoFactorSetupConfirmRequest 
     * @return [AuthTwoFactorSetupConfirm200Response]
     */
    @POST("api/auth/two-factor/confirm")
    suspend fun authTwoFactorSetupConfirm(@Body authTwoFactorSetupConfirmRequest: AuthTwoFactorSetupConfirmRequest): AuthTwoFactorSetupConfirm200Response

    /**
     * POST api/auth/two-factor/setup
     * Start TOTP setup
     * 
     * Responses:
     *  - 200: TOTP secret and provisioning URL
     *  - 401: Authentication required
     *  - 403: Re-authentication required (auth.reauth_required)
     *  - 409: Two-factor authentication is already enabled
     *
     * @return [AuthTwoFactorSetupStart200Response]
     */
    @POST("api/auth/two-factor/setup")
    suspend fun authTwoFactorSetupStart(): AuthTwoFactorSetupStart200Response

    /**
     * GET api/auth/two-factor
     * Get two-factor authentication status
     * 
     * Responses:
     *  - 200: Two-factor authentication status
     *  - 401: Authentication required
     *
     * @return [AuthTwoFactorStatus200Response]
     */
    @GET("api/auth/two-factor")
    suspend fun authTwoFactorStatus(): AuthTwoFactorStatus200Response

}
