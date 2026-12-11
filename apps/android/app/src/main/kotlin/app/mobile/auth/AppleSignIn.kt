package app.mobile.auth

import app.mobile.api.models.AuthLogin200Response
import app.mobile.di.AppleFlowStore
import app.mobile.di.OAuthRedirectScheme
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import retrofit2.HttpException
import retrofit2.http.Body
import retrofit2.http.POST
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/*
 * Sign in with Apple on Android (UL-525) over the api's relay (docs/apple-android.md, UL-525 api). Apple has no
 * Android SDK and answers the name and email scopes only by `form_post` to an https return URL, so:
 *
 * 1. `POST /api/auth/apple/android/start {codeChallenge}` → Apple's address and a `state`.
 * 2. The address opens in a Custom Tab. Apple posts to the api, which sends the browser to
 *    `<scheme>:/oauth/apple?code=…&state=…` (OAuthRedirectActivity), or `?error=…`.
 * 3. `POST /api/auth/apple/android/complete {code, codeVerifier}` → a session or the two-factor
 *    challenge. The one-time code is useless without the verifier, which is never in a URL and
 *    never sent to Apple.
 */

/** The two routes, by hand until the generated Kotlin client is regenerated (`pnpm gen:mobile`). */
interface AppleAndroidApi {
    @POST("api/auth/apple/android/start")
    suspend fun start(@Body body: AppleAndroidStartRequest): AppleAndroidStartResponse

    @POST("api/auth/apple/android/complete")
    suspend fun complete(@Body body: AppleAndroidCompleteRequest): AuthLogin200Response
}

@Serializable
data class AppleAndroidStartRequest(val codeChallenge: String)

@Serializable
data class AppleAndroidStartResponse(val authorizeUrl: String, val state: String)

@Serializable
data class AppleAndroidCompleteRequest(val code: String, val codeVerifier: String)

@Singleton
class AppleSignIn @Inject constructor(
    private val api: AppleAndroidApi,
    @param:AppleFlowStore private val pending: PendingGitHubStore,
    private val tokens: TokenStore,
    private val auth: AuthRepository,
    @param:OAuthRedirectScheme private val scheme: String,
) {
    /** Where the api sends the browser back: the server's APPLE_SIGNIN_ANDROID_REDIRECT_URI. */
    private val redirectUri: String get() = "$scheme:/oauth/apple"

    suspend fun start(): GitHubStart {
        val verifier = Pkce.verifier()
        val answer = try {
            api.start(AppleAndroidStartRequest(Pkce.challenge(verifier)))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            return GitHubStart.Failed(externalErrorResult(error.code(), error.response()?.errorBody()?.string(), AuthResult.AppleUnavailable))
        } catch (_: IOException) {
            return GitHubStart.Failed(AuthResult.Offline)
        } catch (_: SerializationException) {
            return GitHubStart.Failed(AuthResult.Unavailable)
        }
        // The page to open must be Apple's.
        if (!answer.authorizeUrl.startsWith(APPLE_AUTHORIZE)) return GitHubStart.Failed(AuthResult.AppleUnavailable)
        pending.save(PendingGitHubFlow(answer.state, verifier, redirectUri))
        return GitHubStart.Open(answer.authorizeUrl)
    }

    /**
     * Whether [uri] answers the waiting flow. A code needs the flow's state; only `invalid_state`
     * and `failed` may come without one, so a link from elsewhere cannot cancel the flow.
     */
    fun isRedirectOfPendingFlow(uri: String): Boolean {
        val flow = pending.load() ?: return false
        return when (val redirect = GitHubRedirect.parse(uri, flow.redirectUri)) {
            null -> false
            is GitHubRedirect.Code -> redirect.state == flow.state
            // The api has no state to send back only when it could not match Apple's post to a flow.
            is GitHubRedirect.Error -> redirect.state == flow.state ||
                (redirect.state == null && redirect.error in STATELESS_ERRORS)
        }
    }

    fun forgetStale() {
        if (pending.load() != null) pending.save(null)
    }

    fun cancel() {
        pending.save(null)
    }

    suspend fun complete(uri: String): AuthResult {
        if (!isRedirectOfPendingFlow(uri)) return AuthResult.ExternalTokenInvalid
        val flow = pending.load() ?: return AuthResult.ExternalTokenInvalid
        val redirect = GitHubRedirect.parse(uri, flow.redirectUri) ?: return AuthResult.ExternalTokenInvalid
        pending.save(null)
        val code = when (redirect) {
            is GitHubRedirect.Error -> return when (redirect.error) {
                "cancelled" -> AuthResult.AppleCancelled
                "invalid_state" -> AuthResult.ExternalTokenInvalid
                else -> AuthResult.AppleUnavailable
            }
            is GitHubRedirect.Code -> redirect.code
        }
        return try {
            val session = api.complete(AppleAndroidCompleteRequest(code, flow.verifier))
            val refreshToken = session.refreshToken ?: return AuthResult.Unavailable
            auth.beginSession(Tokens(session.accessToken, refreshToken))
            AuthResult.Success
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            externalErrorResult(error.code(), error.response()?.errorBody()?.string(), AuthResult.AppleUnavailable)
        } catch (_: IOException) {
            AuthResult.Offline
        } catch (_: SerializationException) {
            AuthResult.Unavailable
        }
    }

    companion object {
        const val APPLE_AUTHORIZE = "https://appleid.apple.com/auth/authorize"
        private val STATELESS_ERRORS = setOf("invalid_state", "failed")
    }
}
