package app.mobile.auth

import android.app.Activity
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import app.mobile.api.infrastructure.Serializer
import app.mobile.di.SingleShot
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import retrofit2.HttpException
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.Path
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/*
 * Passkeys (UL-533) over the api's WebAuthn routes (UL-530, packages/contracts/src/auth/passkey.ts)
 * and Android's Credential Manager. The api's options go to Credential Manager as they are, and its
 * JSON answer goes back as it is: both sides speak the WebAuthn Level 3 JSON forms. The api accepts
 * the app's origin (`android:apk-key-hash:…`) through PASSKEY_EXTRA_ORIGINS, and the site's
 * assetlinks.json (UL-494) lets the app use the site's passkeys (`get_login_creds`).
 */

/**
 * The passkey routes, written by hand until the generated Kotlin client is regenerated
 * (`npm run gen:mobile`). The WebAuthn payloads stay JSON objects: the app never reads them.
 */
interface PasskeySignInApi {
    @POST("api/auth/login/passkey/options")
    suspend fun signInOptions(): JsonObject

    @POST("api/auth/login/passkey")
    suspend fun signIn(@Body body: JsonObject): TokenResponse
}

/** A passkey as listed. Dates are text: one the app cannot read must not take the list with it. */
@Serializable
data class PasskeyRow(val id: String, val name: String, val createdAt: String? = null, val lastUsedAt: String? = null, val backedUp: Boolean = false)

/** What adding or removing a passkey asks for; neither means that a sign-in of the last ten minutes stands in. */
@Serializable
data class PasskeyFlags(val password: Boolean, val code: Boolean)

@Serializable
data class PasskeyListAnswer(val passkeys: List<PasskeyRow>, val reauthentication: PasskeyFlags)

/** The passkey routes of the signed-in account. */
interface PasskeyApi {
    @GET("api/auth/passkeys")
    suspend fun list(): PasskeyListAnswer

    /** A POST because it carries the proof. The server's schema is strict: no nulls, `{}` when nothing is asked. */
    @POST("api/auth/passkeys/{id}/delete")
    suspend fun delete(@Path("id") id: String, @Body body: JsonObject): JsonObject

    @POST("api/auth/passkeys/registration-options")
    suspend fun registrationOptions(@Body body: JsonObject): JsonObject

    @POST("api/auth/passkeys")
    suspend fun register(@Body body: JsonObject): JsonObject
}

/** What the device's passkey prompt answered. */
sealed interface PasskeyOutcome {
    /** The WebAuthn JSON response to send to the api. */
    data class Answered(val json: String) : PasskeyOutcome

    /** The user closed the prompt: nothing to say. */
    data object Cancelled : PasskeyOutcome

    /** No passkey for this app on the device. */
    data object NoPasskey : PasskeyOutcome

    /** The provider failed (no screen lock, domain not verified, …). */
    data class Failed(val reason: String?) : PasskeyOutcome
}

/** A prompt the screen shows with its activity: Credential Manager needs one. */
sealed interface PasskeyPrompt {
    val requestJson: String

    data class SignIn(override val requestJson: String) : PasskeyPrompt

    data class Create(override val requestJson: String) : PasskeyPrompt
}

/** Shows [PasskeyPrompt]s with Credential Manager. */
object PasskeyPrompts {
    suspend fun show(activity: Activity, prompt: PasskeyPrompt): PasskeyOutcome {
        val manager = CredentialManager.create(activity)
        return when (prompt) {
            is PasskeyPrompt.SignIn -> try {
                val answer = manager.getCredential(activity, GetCredentialRequest(listOf(GetPublicKeyCredentialOption(prompt.requestJson))))
                (answer.credential as? PublicKeyCredential)?.let { PasskeyOutcome.Answered(it.authenticationResponseJson) }
                    ?: PasskeyOutcome.Failed("not a passkey")
            } catch (_: GetCredentialCancellationException) {
                PasskeyOutcome.Cancelled
            } catch (_: NoCredentialException) {
                PasskeyOutcome.NoPasskey
            } catch (error: GetCredentialException) {
                PasskeyOutcome.Failed(error::class.simpleName)
            }
            is PasskeyPrompt.Create -> try {
                val answer = manager.createCredential(activity, CreatePublicKeyCredentialRequest(prompt.requestJson))
                (answer as? CreatePublicKeyCredentialResponse)?.let { PasskeyOutcome.Answered(it.registrationResponseJson) }
                    ?: PasskeyOutcome.Failed("not a passkey")
            } catch (_: CreateCredentialCancellationException) {
                PasskeyOutcome.Cancelled
            } catch (error: CreateCredentialException) {
                PasskeyOutcome.Failed(error::class.simpleName)
            }
        }
    }

    /** [show], and anything else a provider throws is a failure, never a crash. */
    suspend fun showSafely(activity: Activity, prompt: PasskeyPrompt): PasskeyOutcome =
        try {
            show(activity, prompt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            PasskeyOutcome.Failed(error::class.simpleName)
        }
}

/** How asking the api for options ended. */
sealed interface PasskeyStart {
    data class Prompt(val prompt: PasskeyPrompt) : PasskeyStart

    data class Failed(val result: AuthResult) : PasskeyStart
}

@Singleton
class PasskeyRepository @Inject constructor(
    private val signInApi: PasskeySignInApi,
    /** Neither request of adding is repeated: the first one spends a recovery code. */
    @param:SingleShot private val api: SessionApi<PasskeyApi>,
    private val signIns: SignIns,
    private val tokens: TokenStore,
    private val auth: AuthRepository,
    private val settings: PasskeySettings,
) {
    /** Options for a discoverable passkey: no account is named, the user picks one in the prompt. */
    suspend fun signInOptions(): PasskeyStart = start(adding = false) { PasskeyPrompt.SignIn(options(signInApi.signInOptions())) }

    /** Signs in with the prompt's answer. */
    suspend fun signIn(outcome: PasskeyOutcome): AuthResult {
        val json = when (outcome) {
            is PasskeyOutcome.Answered -> outcome.json
            else -> return outcome.result()
        }
        val credential = credential(json) ?: return AuthResult.PasskeyUnavailable
        return call(adding = false) {
            val session = signInApi.signIn(buildJsonObject { put("credential", credential) })
            val refreshToken = session.refreshToken ?: return@call AuthResult.Unavailable
            auth.beginSession(Tokens(session.accessToken, refreshToken))
            AuthResult.Success
        }
    }

    /**
     * Starts adding a passkey: the api re-authenticates with the password (when the account has
     * one) and the two-factor code (when it is on); blank ones are not sent.
     */
    suspend fun registrationOptions(password: String, code: String): PasskeyStart = signIns.boundOr(PasskeyStart.Failed(AuthResult.SignInEnded)) {
        val work = this
        start(adding = true, onLimit = { waitMs, limit -> settings.addRefused(work, waitMs, shared = limit == PasskeySettings.SHARED_LIMIT) }) {
            val body = buildJsonObject {
                if (password.isNotEmpty()) put("password", password)
                code.filterNot(Char::isWhitespace).takeIf { it.isNotEmpty() }?.let { put("code", it) }
            }
            PasskeyPrompt.Create(options(api { registrationOptions(body) }))
        }.also { if (it is PasskeyStart.Failed) settings.addEnded() }
    }

    suspend fun register(outcome: PasskeyOutcome): AuthResult {
        val credential = (outcome as? PasskeyOutcome.Answered)?.let { credential(it.json) }
        if (credential == null) {
            // Nothing to send, but the list may have changed while the prompt was up.
            settings.addEnded()
            return if (outcome is PasskeyOutcome.Answered) AuthResult.PasskeyUnavailable else outcome.result()
        }
        return signIns.boundOr(AuthResult.SignInEnded) {
            val reply = reply { api { register(buildJsonObject { put("credential", credential) }) } }
            if (reply is Reply.Failed && reply.status == 429) {
                val waitMs = reply.retryAfterMs ?: Reauthentication.DEFAULT_WAIT_MS
                settings.addRefused(this, waitMs, shared = reply.code == PasskeySettings.SHARED_LIMIT)
            }
            settings.addEnded()
            when {
                reply !is Reply.Failed -> AuthResult.Success
                reply.code == "auth.passkeys_unavailable" -> AuthResult.PasskeyUnavailable
                // The passkey may be on the account: the list, read again, tells.
                reply.unclear -> AuthResult.PasskeyUnconfirmed
                reply.status == null -> AuthResult.Offline
                reply.status == 429 -> AuthResult.RateLimited(reply.retryAfterMs?.let { (it / 1_000).toInt() })
                reply.code == AuthRepository.ACCOUNT_BLOCKED -> AuthResult.AccountDeactivated
                else -> passkeyErrorResult(reply.status, null, adding = true)
            }
        }
    }

    private fun options(answer: JsonObject): String =
        (answer["options"] as? JsonObject)?.toString() ?: throw SerializationException("no options")

    /** The provider's answer as JSON, or null when it is not (a provider bug): never sent. */
    private fun credential(json: String): JsonElement? = try {
        Serializer.kotlinxSerializationJson.parseToJsonElement(json)
    } catch (_: SerializationException) {
        null
    }

    private suspend fun start(
        adding: Boolean,
        onLimit: suspend (waitMs: Long, code: String?) -> Unit = { _, _ -> },
        block: suspend () -> PasskeyPrompt,
    ): PasskeyStart {
        var prompt: PasskeyPrompt? = null
        val result = call(adding, onLimit) {
            prompt = block()
            AuthResult.Success
        }
        return prompt?.let(PasskeyStart::Prompt) ?: PasskeyStart.Failed(result)
    }

    private suspend fun call(
        adding: Boolean,
        onLimit: suspend (waitMs: Long, code: String?) -> Unit = { _, _ -> },
        block: suspend () -> AuthResult,
    ): AuthResult =
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            val body = error.response()?.errorBody()?.string()
            passkeyErrorResult(error.code(), body, adding).also { result ->
                if (result is AuthResult.RateLimited) {
                    onLimit(result.retryAfterSeconds?.let { it * 1_000L } ?: Reauthentication.DEFAULT_WAIT_MS, GitHubSignIn.errorCode(body))
                }
            }
        } catch (_: IOException) {
            AuthResult.Offline
        } catch (_: SerializationException) {
            AuthResult.Unavailable
        }

    companion object {
        fun PasskeyOutcome.result(): AuthResult = when (this) {
            is PasskeyOutcome.Answered -> AuthResult.Success
            PasskeyOutcome.Cancelled -> AuthResult.PasskeyCancelled
            PasskeyOutcome.NoPasskey -> AuthResult.NoPasskey
            is PasskeyOutcome.Failed -> AuthResult.PasskeyUnavailable
        }

        /**
         * The passkey routes' refusals (UL-530). Signing in, 401 is a passkey that did not verify
         * (unknown, removed on the web, another origin). Adding, a 401 is the session itself (the
         * authenticator already tried a refresh), and 403 is a wrong password or code on the
         * options, or a new credential that did not verify.
         */
        fun passkeyErrorResult(status: Int, body: String?, adding: Boolean): AuthResult = when {
            status == 401 && !adding -> AuthResult.PasskeyRejected
            status == 401 -> AuthResult.Unavailable
            status == 403 && GitHubSignIn.errorCode(body) == PasskeySettings.RECENT_SIGN_IN -> AuthResult.PasskeyNeedsSignIn
            status == 403 && GitHubSignIn.errorCode(body) == AuthRepository.ACCOUNT_BLOCKED -> AuthResult.AccountDeactivated
            status == 403 -> AuthResult.ReauthenticationFailed
            status == 409 -> AuthResult.PasskeyLimit
            status == 503 -> AuthResult.PasskeyUnavailable
            else -> AuthRepository.errorResult(status, body)
        }
    }
}
