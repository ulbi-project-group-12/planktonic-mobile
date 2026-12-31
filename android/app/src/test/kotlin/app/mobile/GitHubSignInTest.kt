package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.api.apis.GithubApi
import app.mobile.api.models.AuthCompleteGithubLink200Response
import app.mobile.api.models.AuthCompleteGithubLinkRequest
import app.mobile.api.models.AuthCompleteGithubNativeRequest
import app.mobile.api.models.NativeTokenPair
import app.mobile.api.models.AuthGithubCompleteRequest
import app.mobile.api.models.AuthStartGithubLink200Response
import app.mobile.api.models.AuthStartGithubNativeLink200Response
import app.mobile.api.models.AuthStartGithubNativeLinkRequest
import app.mobile.api.models.TokenPair
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.EncryptedPendingGitHubStore
import app.mobile.auth.GitHubRedirect
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.GitHubStart
import app.mobile.auth.OAuthRedirects
import app.mobile.auth.PendingGitHubFlow
import app.mobile.auth.Pkce
import app.mobile.auth.Tokens
import java.io.IOException
import java.net.URI
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val SCHEME = "app.example.dev"
private const val REDIRECT = "$SCHEME:/oauth/github"
private val STATE = "s".repeat(43)

class FakeGitHubNativeApi : GithubApi {
    val starts = mutableListOf<AuthStartGithubNativeLinkRequest>()
    val completes = mutableListOf<AuthCompleteGithubNativeRequest>()
    var startAnswer: () -> AuthStartGithubNativeLink200Response =
        { startResponse("https://github.com/login/oauth/authorize?state=$STATE", STATE, REDIRECT) }
    var completeAnswer: () -> NativeTokenPair = { NativeTokenPair(accessToken = "a-gh", refreshToken = "r-gh") }

    override suspend fun authStartGithubNative(
        authStartGithubNativeLinkRequest: AuthStartGithubNativeLinkRequest,
    ): AuthStartGithubNativeLink200Response {
        starts += authStartGithubNativeLinkRequest
        return startAnswer()
    }

    override suspend fun authCompleteGithubNative(
        authCompleteGithubNativeRequest: AuthCompleteGithubNativeRequest,
    ): NativeTokenPair {
        completes += authCompleteGithubNativeRequest
        return completeAnswer()
    }

    override suspend fun authCompleteGithubLink(authCompleteGithubLinkRequest: AuthCompleteGithubLinkRequest): AuthCompleteGithubLink200Response =
        unused()

    override suspend fun authGithubCallback(): Unit = unused()

    override suspend fun authGithubComplete(authGithubCompleteRequest: AuthGithubCompleteRequest): TokenPair = unused()

    override suspend fun authStartGithub(): Unit = unused()

    override suspend fun authStartGithubLink(): AuthStartGithubLink200Response = unused()

    val linkStarts = mutableListOf<AuthStartGithubNativeLinkRequest>()
    val linkCompletes = mutableListOf<AuthCompleteGithubNativeRequest>()
    var linkStartAnswer: suspend () -> AuthStartGithubNativeLink200Response = { error("unused") }
    var linkCompleteAnswer: suspend () -> AuthCompleteGithubLink200Response = { error("unused") }

    override suspend fun authStartGithubNativeLink(
        authStartGithubNativeLinkRequest: AuthStartGithubNativeLinkRequest,
    ): AuthStartGithubNativeLink200Response {
        linkStarts += authStartGithubNativeLinkRequest
        return linkStartAnswer()
    }

    override suspend fun authCompleteGithubNativeLink(
        authCompleteGithubNativeRequest: AuthCompleteGithubNativeRequest,
    ): AuthCompleteGithubLink200Response {
        linkCompletes += authCompleteGithubNativeRequest
        return linkCompleteAnswer()
    }
}

fun startResponse(authorizeUrl: String, state: String, redirectUri: String) =
    AuthStartGithubNativeLink200Response(authorizeUrl = URI(authorizeUrl), redirectUri = redirectUri, state = state)

@OptIn(ExperimentalCoroutinesApi::class)
class GitHubSignInTest {
    private val store = MemoryTokenStore()
    private val users = FakeCurrentUserDao()
    private val repository = AuthRepository(
        store, users, FakeLoginApi { error("unused") }, FakeRegisterApi(), SessionApi(FakeMeApi { me(verified = true) }),
        FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns)
    private val api = FakeGitHubNativeApi()
    private val file = MemorySecretFile()
    private val pending = EncryptedPendingGitHubStore(FakeCipher(), file)
    private val github = GitHubSignIn(api, pending, store, repository, SCHEME)
    private val redirects = OAuthRedirects()

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    @Test
    fun pkceIsS256OfTheVerifier() {
        val verifier = Pkce.verifier()
        assertTrue(Regex("^[A-Za-z0-9._~-]{43,128}$").matches(verifier))
        val expected = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        assertEquals(expected, Pkce.challenge(verifier))
        assertEquals(43, Pkce.challenge(verifier).length)
        // RFC 7636 appendix B.
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk"))
    }

    @Test
    fun startSendsTheChallengeAndKeepsTheVerifierSealed() = runTest {
        val start = github.start()

        assertEquals(GitHubStart.Open("https://github.com/login/oauth/authorize?state=$STATE"), start)
        val request = api.starts.single()
        assertEquals(AuthStartGithubNativeLinkRequest.CodeChallengeMethod.S256, request.codeChallengeMethod)
        val flow = pending.load()!!
        assertEquals(Pkce.challenge(flow.verifier), request.codeChallenge)
        assertEquals(STATE, flow.state)
        // Never stored in the clear.
        assertFalse(String(file.bytes!!).contains(flow.verifier))
    }

    @Test
    fun aRedirectToAnotherSchemeIsAServerMisconfiguration() = runTest {
        api.startAnswer = { startResponse("https://github.com/x", STATE, "app.other:/oauth/github") }

        assertEquals(GitHubStart.Failed(AuthResult.GitHubUnavailable), github.start())
        assertNull(pending.load())
    }

    @Test
    fun onlyGitHubsPageIsOpened() = runTest {
        api.startAnswer = { startResponse("https://evil.example/login", STATE, REDIRECT) }

        assertEquals(GitHubStart.Failed(AuthResult.GitHubUnavailable), github.start())
    }

    @Test
    fun startRefusals() = runTest {
        api.startAnswer = { throw httpError(503, """{"code":"auth.github_unavailable"}""") }
        assertEquals(GitHubStart.Failed(AuthResult.GitHubUnavailable), github.start())

        api.startAnswer = { throw httpError(429, """{"code":"auth.too_many_github_requests","retryAfterSeconds":30}""") }
        assertEquals(GitHubStart.Failed(AuthResult.RateLimited(30)), github.start())

        api.startAnswer = { throw IOException("offline") }
        assertEquals(GitHubStart.Failed(AuthResult.Offline), github.start())
    }

    @Test
    fun theRedirectWithTheRightStateSignsIn() = runTest {
        github.start()
        val verifier = pending.load()!!.verifier

        assertEquals(AuthResult.Success, github.complete("$REDIRECT?code=abc%2B1&state=$STATE"))

        assertEquals(AuthCompleteGithubNativeRequest(code = "abc+1", codeVerifier = verifier, state = STATE), api.completes.single())
        assertEquals(Tokens("a-gh", "r-gh"), store.tokens.value)
        assertEquals(true, users.user.value?.emailVerified)
        assertNull(pending.load())
    }

    @Test
    fun aForeignStateNeverReachesTheServer() = runTest {
        github.start()

        assertEquals(AuthResult.GitHubExpired, github.complete("$REDIRECT?code=abc&state=${"x".repeat(43)}"))

        assertTrue(api.completes.isEmpty())
        assertNull(store.tokens.value)
    }

    @Test
    fun aRedirectWithoutAStartedFlowIsRefused() = runTest {
        assertEquals(AuthResult.GitHubExpired, github.complete("$REDIRECT?code=abc&state=$STATE"))
        assertTrue(api.completes.isEmpty())
    }

    @Test
    fun declinedOnGitHubIsCancelled() = runTest {
        github.start()

        assertEquals(AuthResult.GitHubCancelled, github.complete("$REDIRECT?error=access_denied&state=$STATE"))
        assertNull(pending.load())
    }

    @Test
    fun completeRefusalsAreNamed() = runTest {
        suspend fun refusal(status: Int, body: String): AuthResult {
            github.start()
            api.completeAnswer = { throw httpError(status, body) }
            return github.complete("$REDIRECT?code=abc&state=$STATE")
        }

        assertEquals(AuthResult.GitHubRefused("auth.github_unlinked"), refusal(403, """{"code":"auth.github_unlinked"}"""))
        assertEquals(AuthResult.AccountDeactivated, refusal(403, """{"code":"auth.account_blocked"}"""))
        assertEquals(AuthResult.GitHubExpired, refusal(400, """{"code":"auth.github_state_invalid"}"""))
        assertEquals(AuthResult.AccountDeactivated, refusal(401, """{"code":"auth.unauthorized"}"""))
        assertEquals(AuthResult.GitHubUnavailable, refusal(502, """{"code":"auth.github_upstream"}"""))
        assertNull(store.tokens.value)
    }

    @Test
    fun redirectParsing() {
        assertEquals(GitHubRedirect.Code("c", STATE), GitHubRedirect.parse("$REDIRECT?code=c&state=$STATE", REDIRECT))
        assertEquals(GitHubRedirect.Code("c", STATE), GitHubRedirect.parse("APP.EXAMPLE.DEV:/oauth/github?state=$STATE&code=c", REDIRECT))
        assertEquals(GitHubRedirect.Error("access_denied", STATE), GitHubRedirect.parse("$REDIRECT?error=access_denied&state=$STATE", REDIRECT))
        assertNull(GitHubRedirect.parse("$SCHEME:/elsewhere?code=c&state=$STATE", REDIRECT))
        assertNull(GitHubRedirect.parse("$REDIRECT?code=c", REDIRECT))
        assertNull(GitHubRedirect.parse("not a uri", REDIRECT))
    }

    @Test
    fun aLostKeyForgetsThePendingFlow() {
        file.bytes = "garbage".toByteArray()
        assertNull(pending.load())
        pending.save(PendingGitHubFlow(STATE, "v".repeat(43), REDIRECT))
        assertEquals(STATE, pending.load()?.state)
    }

    private fun viewModel() = authViewModel(repository, store, github = github, redirects = redirects)

    @Test
    fun theScreenOpensGitHubAndTheRedirectSignsIn() = runTest {
        val viewModel = viewModel()
        viewModel.signInWithGitHub()
        advanceUntilIdle()
        assertEquals("https://github.com/login/oauth/authorize?state=$STATE", viewModel.openInBrowser.value)
        viewModel.onBrowserOpened()
        assertTrue(viewModel.form.value.busy)

        redirects.deliver("$REDIRECT?code=abc&state=$STATE")
        viewModel.onResumed()
        advanceUntilIdle()

        assertEquals(Tokens("a-gh", "r-gh"), store.tokens.value)
        assertFalse(viewModel.form.value.busy)
        assertNull(viewModel.form.value.result)
    }

    @Test
    fun aStrayLinkToTheSchemeLeavesTheFlowAlone() = runTest {
        val viewModel = viewModel()
        viewModel.signInWithGitHub()
        advanceUntilIdle()
        viewModel.onBrowserOpened()

        redirects.deliver("$REDIRECT?code=abc&state=${"x".repeat(43)}")
        advanceUntilIdle()

        assertTrue(viewModel.form.value.busy)
        assertNull(viewModel.form.value.result)
        assertTrue(api.completes.isEmpty())
        // The real redirect still signs in.
        redirects.deliver("$REDIRECT?code=abc&state=$STATE")
        advanceUntilIdle()
        assertEquals(Tokens("a-gh", "r-gh"), store.tokens.value)
    }

    @Test
    fun comingBackWithoutARedirectIsCancelled() = runTest {
        val viewModel = viewModel()
        viewModel.onResumed()
        assertNull(viewModel.form.value.result)

        viewModel.signInWithGitHub()
        advanceUntilIdle()
        viewModel.onBrowserOpened()
        viewModel.onResumed()

        assertEquals(AuthResult.GitHubCancelled, viewModel.form.value.result)
        assertNull(pending.load())
    }

    @Test
    fun noBrowserIsSaid() = runTest {
        val viewModel = viewModel()
        viewModel.signInWithGitHub()
        advanceUntilIdle()

        viewModel.onBrowserMissing()

        assertEquals(AuthResult.NoBrowser, viewModel.form.value.result)
        assertNull(viewModel.openInBrowser.value)
    }

    @Test
    fun aRedirectAfterTheProcessWasStoppedStillSignsIn() = runTest {
        github.start()
        // The system stopped the app on GitHub's page: the redirect starts a new process.
        redirects.deliver("$REDIRECT?code=abc&state=$STATE")

        viewModel()
        advanceUntilIdle()

        assertEquals(Tokens("a-gh", "r-gh"), store.tokens.value)
    }

    @Test
    fun aFlowLeftBeforeTheAppWasStoppedIsForgotten() = runTest {
        github.start()

        viewModel()

        assertNull(pending.load())
    }
}
