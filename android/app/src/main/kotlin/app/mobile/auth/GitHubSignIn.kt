package app.mobile.auth

import app.mobile.api.apis.GithubApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.AuthCompleteGithubNativeRequest
import app.mobile.api.models.AuthStartGithubNativeLink200Response
import app.mobile.api.models.AuthStartGithubNativeLinkRequest
import app.mobile.di.OAuthRedirectScheme
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException

/*
 * Sign-in with GitHub from the app (UL-514) over the api's native PKCE flow (UL-495,
 * packages/contracts/src/auth/github.ts):
 *
 * 1. The app makes a PKCE pair and calls `native/start` with the S256 challenge; the api answers
 *    with the GitHub authorization address, the `state` it stored and the redirect address.
 * 2. The address opens in a Custom Tab. GitHub returns to `<scheme>:/oauth/github?code=…&state=…`
 *    (OAuthRedirectActivity), or with `error=access_denied` when the user declines.
 * 3. `native/complete` with the code, the state and the verifier gives a session. The code is never
 *    exchanged here: that needs the OAuth app's secret, which only the api has.
 *
 * The verifier and state are kept encrypted until the redirect, so the flow survives the system
 * stopping the app while the user is on GitHub.
 */

/** RFC 7636 with S256, the only method GitHub accepts. */
object Pkce {
    private val base64Url = Base64.getUrlEncoder().withoutPadding()

    /** 64 random bytes: 86 characters, within the 43–128 the RFC allows. */
    fun verifier(random: SecureRandom = SecureRandom()): String =
        base64Url.encodeToString(ByteArray(64).also(random::nextBytes))

    fun challenge(verifier: String): String =
        base64Url.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))
}

/** A flow waiting for GitHub's redirect. */
@Serializable
data class PendingGitHubFlow(val state: String, val verifier: String, val redirectUri: String)

/** Where the pending flow waits: encrypted on the device, one at a time. */
interface PendingGitHubStore {
    fun save(flow: PendingGitHubFlow?)

    fun load(): PendingGitHubFlow?
}

/** The pending flow sealed with the session key's cipher, in its own preferences entry. */
class EncryptedPendingGitHubStore(private val cipher: SecretCipher, private val file: SecretFile) : PendingGitHubStore {
    override fun save(flow: PendingGitHubFlow?) {
        file.write(flow?.let { cipher.encrypt(Serializer.kotlinxSerializationJson.encodeToString(PendingGitHubFlow.serializer(), it).toByteArray()) })
    }

    override fun load(): PendingGitHubFlow? {
        val sealed = file.read() ?: return null
        return try {
            Serializer.kotlinxSerializationJson.decodeFromString(PendingGitHubFlow.serializer(), String(cipher.decrypt(sealed)))
        } catch (_: java.security.GeneralSecurityException) {
            null
        } catch (_: SerializationException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }
    }
}

/** What came back to the redirect address. */
sealed interface GitHubRedirect {
    val state: String?

    data class Code(val code: String, override val state: String) : GitHubRedirect

    /** GitHub's `error=…`: `access_denied` when the user declined. */
    data class Error(val error: String, override val state: String?) : GitHubRedirect

    companion object {
        /**
         * Parses [uri] when it is [redirectUri] with a query (scheme and path compared, the scheme
         * case-insensitively); anything else is not this flow's redirect.
         */
        fun parse(uri: String, redirectUri: String): GitHubRedirect? {
            val incoming = uri.toUri() ?: return null
            val expected = redirectUri.toUri() ?: return null
            if (!incoming.scheme.equals(expected.scheme, ignoreCase = true)) return null
            if (incoming.rawAuthority != expected.rawAuthority || incoming.rawPath != expected.rawPath) return null
            val query = incoming.rawQuery.orEmpty().split('&').filter { it.isNotEmpty() }.associate { part ->
                val name = part.substringBefore('=')
                val value = part.substringAfter('=', missingDelimiterValue = "")
                decode(name) to decode(value)
            }
            val state = query["state"]?.takeIf { it.isNotEmpty() }
            query["error"]?.takeIf { it.isNotEmpty() }?.let { return Error(it, state) }
            val code = query["code"]?.takeIf { it.isNotEmpty() } ?: return null
            return Code(code, state ?: return null)
        }

        private fun String.toUri(): URI? = try {
            URI(this)
        } catch (_: URISyntaxException) {
            null
        }

        private fun decode(value: String): String = try {
            // The Charset overload is API 33; minSdk is 26.
            URLDecoder.decode(value, "UTF-8")
        } catch (_: IllegalArgumentException) {
            value
        }
    }
}

/**
 * Redirects handed over by OAuthRedirectActivity (GitHub and Apple), at most one waiting. A singleton in the process:
 * the activity that started the flow may have been recreated, or the process restarted for the
 * redirect.
 */
@Singleton
class OAuthRedirects @Inject constructor() {
    private val waiting = MutableStateFlow<String?>(null)
    val pending: StateFlow<String?> = waiting.asStateFlow()

    fun deliver(uri: String) {
        waiting.value = uri
    }

    /** The waiting redirect, once. */
    fun take(): String? = waiting.getAndUpdate { null }
}

/** How starting the flow ended: the address to open, or why there is none. */
sealed interface GitHubStart {
    data class Open(val authorizeUrl: String) : GitHubStart

    data class Failed(val result: AuthResult) : GitHubStart
}

@Singleton
class GitHubSignIn @Inject constructor(
    private val api: GithubApi,
    private val pending: PendingGitHubStore,
    private val tokens: TokenStore,
    private val auth: AuthRepository,
    @param:OAuthRedirectScheme private val scheme: String,
) {
    /**
     * Whether [uri] is a redirect of the flow that is waiting, by address and state. Anything else
     * (a stray link to the scheme) is ignored without touching the flow on screen.
     */
    fun isRedirectOfPendingFlow(uri: String): Boolean {
        val flow = pending.load() ?: return false
        return when (val redirect = GitHubRedirect.parse(uri, flow.redirectUri)) {
            null -> false
            is GitHubRedirect.Code -> redirect.state == flow.state
            is GitHubRedirect.Error -> redirect.state == flow.state
        }
    }

    /** A flow stored before the app was stopped, and no redirect came for it: forget it. */
    fun forgetStale() {
        if (pending.load() != null) pending.save(null)
    }

    suspend fun start(): GitHubStart {
        val verifier = Pkce.verifier()
        val answer = try {
            api.authStartGithubNative(AuthStartGithubNativeLinkRequest(codeChallenge = Pkce.challenge(verifier), codeChallengeMethod = AuthStartGithubNativeLinkRequest.CodeChallengeMethod.S256))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            return GitHubStart.Failed(errorResult(error))
        } catch (_: IOException) {
            return GitHubStart.Failed(AuthResult.Offline)
        } catch (_: SerializationException) {
            return GitHubStart.Failed(AuthResult.Unavailable)
        }
        if (!opensGitHubAndReturns(answer, scheme)) return GitHubStart.Failed(AuthResult.GitHubUnavailable)
        pending.save(PendingGitHubFlow(answer.state, verifier, answer.redirectUri))
        return GitHubStart.Open(answer.authorizeUrl.toString())
    }

    /**
     * Ends the flow with GitHub's redirect: a session, or why not. A redirect with another state is
     * not this flow and is refused, so a link from elsewhere cannot sign the user in.
     */
    suspend fun complete(uri: String): AuthResult {
        val flow = pending.load() ?: return AuthResult.GitHubExpired
        val redirect = GitHubRedirect.parse(uri, flow.redirectUri) ?: return AuthResult.GitHubExpired
        val state = when (redirect) {
            is GitHubRedirect.Code -> redirect.state
            is GitHubRedirect.Error -> redirect.state
        }
        if (state != flow.state) return AuthResult.GitHubExpired
        pending.save(null)
        if (redirect is GitHubRedirect.Error) {
            return if (redirect.error == "access_denied") AuthResult.GitHubCancelled else AuthResult.GitHubUnavailable
        }
        redirect as GitHubRedirect.Code
        return try {
            val session = api.authCompleteGithubNative(
                AuthCompleteGithubNativeRequest(code = redirect.code, codeVerifier = flow.verifier, state = flow.state),
            )
            auth.beginSession(Tokens(session.accessToken, session.refreshToken))
            AuthResult.Success
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            errorResult(error)
        } catch (_: IOException) {
            AuthResult.Offline
        } catch (_: SerializationException) {
            AuthResult.Unavailable
        }
    }

    /** The user came back without a redirect: the flow is over. */
    fun cancel() {
        pending.save(null)
    }

    private fun errorResult(error: HttpException): AuthResult = githubErrorResult(error.code(), error.response()?.errorBody()?.string())

    companion object {
        const val GITHUB_AUTHORIZE = "https://github.com/login/oauth/authorize"

        /**
         * A redirect to another scheme would never come back to this build (server misconfigured), and
         * the page to open must be GitHub's.
         */
        fun opensGitHubAndReturns(flow: AuthStartGithubNativeLink200Response, scheme: String): Boolean =
            flow.redirectUri.startsWith("$scheme:", ignoreCase = true) && flow.authorizeUrl.toString().startsWith(GITHUB_AUTHORIZE)

        /** The `code` of an api error answer; null when the body is not one. */
        fun errorCode(body: String?): String? = body?.let {
            try {
                (Serializer.kotlinxSerializationJson.parseToJsonElement(it) as? JsonObject)?.get("code")?.jsonPrimitive?.contentOrNull
            } catch (_: IllegalArgumentException) {
                null
            }
        }

        /** The native routes' refusals (packages/contracts/src/auth/github.ts) as results. */
        fun githubErrorResult(status: Int, body: String?): AuthResult {
            val code = errorCode(body)
            return when {
                status == 403 && code == AuthRepository.ACCOUNT_BLOCKED -> AuthResult.AccountDeactivated
                status == 403 && code != null -> AuthResult.GitHubRefused(code)
                status == 400 && code == "auth.github_state_invalid" -> AuthResult.GitHubExpired
                status == 401 -> AuthResult.AccountDeactivated
                // 503: not set up on this server; 502 (`auth.github_upstream`): GitHub failed.
                status == 503 || status == 502 -> AuthResult.GitHubUnavailable
                else -> AuthRepository.errorResult(status, body)
            }
        }
    }
}
