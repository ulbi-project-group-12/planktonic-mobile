package app.mobile.auth

import android.app.Activity
import android.util.Log
import androidx.credentials.CredentialManager
import androidx.credentials.CustomCredential
import androidx.credentials.GetCredentialRequest
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.NoCredentialException
import app.mobile.BuildConfig
import app.mobile.api.infrastructure.Serializer
import app.mobile.di.GoogleWebClientId
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption
import com.google.android.libraries.identity.googleid.GoogleIdTokenCredential
import com.google.android.libraries.identity.googleid.GoogleIdTokenParsingException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException
import retrofit2.http.Body
import retrofit2.http.POST

/*
 * Sign in with Google (UL-529) over the api's external-provider flow (UL-526,
 * packages/contracts/src/auth/external.ts): a single-use nonce from the api, Credential Manager's
 * "Sign in with Google" with that nonce and the web client id, then the ID token to the api, which
 * checks signature, issuer, audience, expiry and the nonce. A build without the client id has no
 * Google button (app/build.gradle.kts).
 */

/** The two routes, by hand until the generated Kotlin client is regenerated (`npm run gen:mobile`). */
interface GoogleApi {
    @POST("api/auth/google/nonce")
    suspend fun nonce(): GoogleNonceResponse

    @POST("api/auth/google")
    suspend fun signIn(@Body body: GoogleSignInRequest): TokenResponse
}

@Serializable
data class GoogleNonceResponse(val nonce: String, val webClientId: String? = null)

@Serializable
data class GoogleSignInRequest(val idToken: String)

sealed interface GoogleOutcome {
    data class Answered(val idToken: String) : GoogleOutcome

    /** The user closed the sheet: nothing to say. */
    data object Cancelled : GoogleOutcome

    /** No Google account on the device. */
    data object NoAccount : GoogleOutcome

    data class Failed(val reason: String?) : GoogleOutcome
}

/** Shows Credential Manager's "Sign in with Google" sheet; Credential Manager needs the activity. */
object GooglePrompts {
    suspend fun show(activity: Activity, serverClientId: String, nonce: String): GoogleOutcome =
        try {
            val option = GetSignInWithGoogleOption.Builder(serverClientId).setNonce(nonce).build()
            val answer = CredentialManager.create(activity).getCredential(activity, GetCredentialRequest(listOf(option)))
            val credential = answer.credential
            if (credential is CustomCredential && credential.type in GOOGLE_ID_TOKEN_TYPES) {
                GoogleOutcome.Answered(GoogleIdTokenCredential.createFrom(credential.data).idToken)
            } else {
                GoogleOutcome.Failed("unexpected credential")
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: GetCredentialCancellationException) {
            // A Cloud Console mistake (no Android client, wrong SHA-1) also arrives as a cancel.
            debugLog(error)
            GoogleOutcome.Cancelled
        } catch (error: NoCredentialException) {
            debugLog(error)
            GoogleOutcome.NoAccount
        } catch (error: GetCredentialException) {
            debugLog(error)
            GoogleOutcome.Failed(error::class.simpleName)
        } catch (error: GoogleIdTokenParsingException) {
            debugLog(error)
            GoogleOutcome.Failed(error::class.simpleName)
        } catch (error: Exception) {
            // Anything else a provider throws is a failure, never a crash.
            debugLog(error)
            GoogleOutcome.Failed(error::class.simpleName)
        }

    /** The plain and the "Sign in with Google" button types carry the same ID token bundle. */
    private val GOOGLE_ID_TOKEN_TYPES = setOf(
        GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_CREDENTIAL,
        GoogleIdTokenCredential.TYPE_GOOGLE_ID_TOKEN_SIWG_CREDENTIAL,
    )

    /** Debug builds only, and never a token: what the sheet failed with, for setting up a project. */
    private fun debugLog(error: Exception) {
        if (BuildConfig.DEBUG) Log.w("GoogleSignIn", "${error::class.simpleName}: ${error.message}")
    }
}

sealed interface GoogleStart {
    /** Show the sheet with this client id and nonce. */
    data class Prompt(val serverClientId: String, val nonce: String) : GoogleStart

    data class Failed(val result: AuthResult) : GoogleStart
}

@Singleton
class GoogleSignInRepository @Inject constructor(
    private val api: GoogleApi,
    private val tokens: TokenStore,
    private val auth: AuthRepository,
    @param:GoogleWebClientId private val clientId: String,
) {
    /** This build was made with a web client id: the screen shows the Google button. */
    val enabled: Boolean get() = clientId.isNotBlank()

    suspend fun start(): GoogleStart {
        if (!enabled) return GoogleStart.Failed(AuthResult.GoogleUnavailable)
        return try {
            val answer = api.nonce()
            // The server checks the token's audience against its own client id: a build made with
            // another one could only fail later, with a misleading "start again".
            if (answer.webClientId != null && answer.webClientId != clientId) return GoogleStart.Failed(AuthResult.GoogleUnavailable)
            GoogleStart.Prompt(clientId, answer.nonce)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            GoogleStart.Failed(googleErrorResult(error.code(), error.response()?.errorBody()?.string()))
        } catch (_: IOException) {
            GoogleStart.Failed(AuthResult.Offline)
        } catch (_: SerializationException) {
            GoogleStart.Failed(AuthResult.Unavailable)
        }
    }

    suspend fun complete(outcome: GoogleOutcome): AuthResult {
        val idToken = when (outcome) {
            is GoogleOutcome.Answered -> outcome.idToken
            GoogleOutcome.Cancelled -> return AuthResult.GoogleCancelled
            GoogleOutcome.NoAccount -> return AuthResult.NoGoogleAccount
            is GoogleOutcome.Failed -> return AuthResult.GoogleUnavailable
        }
        return try {
            val session = api.signIn(GoogleSignInRequest(idToken))
            val refreshToken = session.refreshToken ?: return AuthResult.Unavailable
            auth.beginSession(Tokens(session.accessToken, refreshToken))
            AuthResult.Success
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            googleErrorResult(error.code(), error.response()?.errorBody()?.string())
        } catch (_: IOException) {
            AuthResult.Offline
        } catch (_: SerializationException) {
            AuthResult.Unavailable
        }
    }

    companion object {
        /** The external-provider routes' refusals (packages/contracts/src/auth/external.ts). */
        fun googleErrorResult(status: Int, body: String?): AuthResult = externalErrorResult(status, body, AuthResult.GoogleUnavailable)
    }
}

/**
 * The refusals of the external-provider routes, Google's and Apple's
 * (packages/contracts/src/auth/external.ts); [unavailable] is the provider's 503.
 */
fun externalErrorResult(status: Int, body: String?, unavailable: AuthResult): AuthResult {
    val code = body?.let {
        try {
            (Serializer.kotlinxSerializationJson.parseToJsonElement(it) as? JsonObject)?.get("code")?.jsonPrimitive?.contentOrNull
        } catch (_: IllegalArgumentException) {
            null
        }
    }
    return when {
        // The account has two-factor: the same challenge as the password sign-in.
        status == 401 && code == "auth.two_factor_required" -> AuthRepository.errorResult(status, body)
        // Also a one-time code that is spent or a verifier that does not match (Apple on Android).
        status == 401 && code == "auth.external_token_invalid" -> AuthResult.ExternalTokenInvalid
        status == 401 -> AuthResult.AccountDeactivated
        status == 403 && code == AuthRepository.ACCOUNT_BLOCKED -> AuthResult.AccountDeactivated
        status == 403 && code != null -> AuthResult.ExternalRefused(code)
        status == 503 -> unavailable
        else -> AuthRepository.errorResult(status, body)
    }
}
