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
import app.mobile.api.models.AuthPasskeyList200Response
import app.mobile.api.models.AuthPasskeyLogin429Response
import app.mobile.api.models.AuthPasskeyLoginOptions200Response
import app.mobile.api.models.AuthPasskeyLoginRequest
import app.mobile.api.models.AuthPasskeyRegisterRequest
import app.mobile.api.models.AuthPasskeyRegistrationOptions200Response
import app.mobile.api.models.AuthPasskeyRegistrationOptions429Response
import app.mobile.api.models.AuthPasskeyRegistrationOptionsRequest
import app.mobile.api.models.Passkey

interface PasskeyApi {
    /**
     * POST api/auth/passkeys/{id}/delete
     * Remove a passkey
     * Re-authenticates like &#x60;POST /auth/passkeys/registration-options&#x60;.
     * Responses:
     *  - 200: The passkey was removed
     *  - 400: Invalid password or code fields
     *  - 401: Authentication required
     *  - 403: Invalid password or code, or a sign-in too old to stand in for them
     *  - 404: No such passkey on the account
     *  - 429: Too many attempts
     *
     * @param id 
     * @param authPasskeyRegistrationOptionsRequest 
     * @return [kotlin.Any]
     */
    @POST("api/auth/passkeys/{id}/delete")
    suspend fun authPasskeyDelete(@Path("id") id: java.util.UUID, @Body authPasskeyRegistrationOptionsRequest: AuthPasskeyRegistrationOptionsRequest): kotlin.Any

    /**
     * GET api/auth/passkeys
     * List the account’s passkeys
     * 
     * Responses:
     *  - 200: The passkeys, oldest first
     *  - 401: Authentication required
     *
     * @return [AuthPasskeyList200Response]
     */
    @GET("api/auth/passkeys")
    suspend fun authPasskeyList(): AuthPasskeyList200Response

    /**
     * POST api/auth/login/passkey
     * Sign in with a passkey
     * The passkey with user verification counts as both factors: the session is issued without the two-factor step.
     * Responses:
     *  - 200: Access token issued
     *  - 400: Invalid credential fields
     *  - 401: The passkey could not be verified
     *  - 429: Too many passkey attempts
     *  - 503: Passkeys are unavailable
     *
     * @param authPasskeyLoginRequest 
     * @return [AuthAppleSignIn200Response]
     */
    @POST("api/auth/login/passkey")
    suspend fun authPasskeyLogin(@Body authPasskeyLoginRequest: AuthPasskeyLoginRequest): AuthAppleSignIn200Response

    /**
     * POST api/auth/login/passkey/options
     * Start a passkey sign-in
     * WebAuthn request options for a discoverable passkey; no account is named.
     * Responses:
     *  - 200: WebAuthn request options
     *  - 429: Too many passkey attempts
     *  - 503: Passkeys are unavailable
     *
     * @return [AuthPasskeyLoginOptions200Response]
     */
    @POST("api/auth/login/passkey/options")
    suspend fun authPasskeyLoginOptions(): AuthPasskeyLoginOptions200Response

    /**
     * POST api/auth/passkeys
     * Add a passkey
     * 
     * Responses:
     *  - 201: The passkey was added
     *  - 400: Invalid credential fields
     *  - 401: Authentication required
     *  - 403: The credential could not be verified
     *  - 409: The account has the maximum number of passkeys
     *  - 503: Passkeys are unavailable
     *
     * @param authPasskeyRegisterRequest 
     * @return [Passkey]
     */
    @POST("api/auth/passkeys")
    suspend fun authPasskeyRegister(@Body authPasskeyRegisterRequest: AuthPasskeyRegisterRequest): Passkey

    /**
     * POST api/auth/passkeys/registration-options
     * Start adding a passkey
     * Re-authenticates (the password if the account has one, the code if two-factor is on) and returns WebAuthn creation options; finish with &#x60;POST /auth/passkeys&#x60; within five minutes.
     * Responses:
     *  - 200: WebAuthn creation options
     *  - 400: Invalid password or code fields
     *  - 401: Authentication required
     *  - 403: Invalid password or code, or a sign-in too old to stand in for them
     *  - 409: The account has the maximum number of passkeys
     *  - 429: Too many registrations or re-authentication attempts
     *  - 503: Passkeys are unavailable
     *
     * @param authPasskeyRegistrationOptionsRequest 
     * @return [AuthPasskeyRegistrationOptions200Response]
     */
    @POST("api/auth/passkeys/registration-options")
    suspend fun authPasskeyRegistrationOptions(@Body authPasskeyRegistrationOptionsRequest: AuthPasskeyRegistrationOptionsRequest): AuthPasskeyRegistrationOptions200Response

}
