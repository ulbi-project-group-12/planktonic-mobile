package app.mobile

import app.mobile.auth.SessionApi
import androidx.lifecycle.SavedStateHandle
import app.mobile.auth.AppleAndroidApi
import app.mobile.auth.AppleAndroidCompleteRequest
import app.mobile.auth.AppleAndroidStartRequest
import app.mobile.auth.AppleAndroidStartResponse
import app.mobile.auth.AppleSignIn
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.EncryptedPendingGitHubStore
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.GitHubStart
import app.mobile.auth.GoogleSignInRepository
import app.mobile.auth.OAuthRedirects
import app.mobile.auth.PasskeyRepository
import app.mobile.auth.Pkce
import app.mobile.auth.TokenResponse
import app.mobile.auth.Tokens
import app.mobile.ui.auth.AuthViewModel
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
import java.io.IOException

private const val APPLE_REDIRECT = "app.example.dev:/oauth/apple"
private val APPLE_STATE = "a".repeat(43)
private val APPLE_CODE = "c".repeat(43)

class FakeAppleAndroidApi : AppleAndroidApi {
    val starts = mutableListOf<AppleAndroidStartRequest>()
    val completes = mutableListOf<AppleAndroidCompleteRequest>()
    var startAnswer: () -> AppleAndroidStartResponse =
        { AppleAndroidStartResponse("https://appleid.apple.com/auth/authorize?state=$APPLE_STATE", APPLE_STATE) }
    var completeAnswer: () -> TokenResponse = { TokenResponse(accessToken = "a-ap", refreshToken = "r-ap") }

    override suspend fun start(body: AppleAndroidStartRequest): AppleAndroidStartResponse {
        starts += body
        return startAnswer()
    }

    override suspend fun complete(body: AppleAndroidCompleteRequest): TokenResponse {
        completes += body
        return completeAnswer()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class AppleSignInTest {
    private val store = MemoryTokenStore()
    private val users = FakeCurrentUserDao()
    private val auth = AuthRepository(
        store, users, FakeLoginApi { error("unused") }, FakeRegisterApi(), SessionApi(FakeMeApi { me(verified = true) }),
        FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns)
    private val api = FakeAppleAndroidApi()
    private val pending = EncryptedPendingGitHubStore(FakeCipher(), MemorySecretFile())
    private val apple = AppleSignIn(api, pending, store, auth, "app.example.dev")
    private val redirects = OAuthRedirects()

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    @Test
    fun startSendsTheChallengeAndKeepsTheVerifier() = runTest {
        assertEquals(GitHubStart.Open("https://appleid.apple.com/auth/authorize?state=$APPLE_STATE"), apple.start())

        val flow = pending.load()!!
        assertEquals(Pkce.challenge(flow.verifier), api.starts.single().codeChallenge)
        assertEquals(APPLE_REDIRECT, flow.redirectUri)
    }

    @Test
    fun onlyApplesPageIsOpened() = runTest {
        api.startAnswer = { AppleAndroidStartResponse("https://evil.example/auth", APPLE_STATE) }

        assertEquals(GitHubStart.Failed(AuthResult.AppleUnavailable), apple.start())
        assertNull(pending.load())
    }

    @Test
    fun startRefusals() = runTest {
        api.startAnswer = { throw httpError(503, """{"code":"auth.external_unavailable"}""") }
        assertEquals(GitHubStart.Failed(AuthResult.AppleUnavailable), apple.start())

        api.startAnswer = { throw IOException("offline") }
        assertEquals(GitHubStart.Failed(AuthResult.Offline), apple.start())
    }

    @Test
    fun theCodeWithTheVerifierSignsIn() = runTest {
        apple.start()
        val verifier = pending.load()!!.verifier

        assertEquals(AuthResult.Success, apple.complete("$APPLE_REDIRECT?code=$APPLE_CODE&state=$APPLE_STATE"))

        assertEquals(AppleAndroidCompleteRequest(APPLE_CODE, verifier), api.completes.single())
        assertEquals(Tokens("a-ap", "r-ap"), store.tokens.value)
        assertNull(pending.load())
    }

    @Test
    fun aCodeWithAnotherStateIsNotThisFlow() = runTest {
        apple.start()

        assertFalse(apple.isRedirectOfPendingFlow("$APPLE_REDIRECT?code=$APPLE_CODE&state=${"x".repeat(43)}"))
        assertEquals(AuthResult.ExternalTokenInvalid, apple.complete("$APPLE_REDIRECT?code=$APPLE_CODE&state=${"x".repeat(43)}"))
        assertTrue(api.completes.isEmpty())
        // GitHub's address is not Apple's.
        assertFalse(apple.isRedirectOfPendingFlow("app.example.dev:/oauth/github?code=$APPLE_CODE&state=$APPLE_STATE"))
    }

    @Test
    fun aLinkFromElsewhereCannotCancelTheFlow() = runTest {
        apple.start()

        assertFalse(apple.isRedirectOfPendingFlow("$APPLE_REDIRECT?error=cancelled"))
        assertEquals(APPLE_STATE, pending.load()?.state)
    }

    @Test
    fun theRelaysErrors() = runTest {
        apple.start()
        assertEquals(AuthResult.AppleCancelled, apple.complete("$APPLE_REDIRECT?error=cancelled&state=$APPLE_STATE"))

        apple.start()
        // The api could not tie Apple's post to a flow: it has no state to send.
        assertTrue(apple.isRedirectOfPendingFlow("$APPLE_REDIRECT?error=invalid_state"))
        assertEquals(AuthResult.ExternalTokenInvalid, apple.complete("$APPLE_REDIRECT?error=invalid_state"))

        apple.start()
        assertEquals(AuthResult.AppleUnavailable, apple.complete("$APPLE_REDIRECT?error=unavailable&state=$APPLE_STATE"))
        assertTrue(api.completes.isEmpty())
    }

    @Test
    fun completeRefusals() = runTest {
        suspend fun refusal(status: Int, body: String): AuthResult {
            apple.start()
            api.completeAnswer = { throw httpError(status, body) }
            return apple.complete("$APPLE_REDIRECT?code=$APPLE_CODE&state=$APPLE_STATE")
        }

        assertEquals(AuthResult.ExternalTokenInvalid, refusal(401, """{"code":"auth.external_token_invalid"}"""))
        assertEquals(
            AuthResult.TwoFactorRequired("t-1"),
            refusal(401, """{"code":"auth.two_factor_required","twoFactorTicket":"t-1"}"""),
        )
        assertEquals(AuthResult.ExternalRefused("auth.external_account_taken"), refusal(403, """{"code":"auth.external_account_taken"}"""))
        assertEquals(AuthResult.AppleUnavailable, refusal(503, "{}"))
        assertNull(store.tokens.value)
    }

    private fun viewModel(github: GitHubSignIn = GitHubSignIn(FakeGitHubNativeApi(), EncryptedPendingGitHubStore(FakeCipher(), MemorySecretFile()), store, auth, "app.example.dev")) =
        AuthViewModel(
            auth,
            appLinksFor(),
            SavedStateHandle(),
            github,
            redirects,
            PasskeyRepository(FakePasskeyApi(), SessionApi(FakePasskeyApi()), store.signIns, store, auth),
            GoogleSignInRepository(FakeGoogleApi(), store, auth, ""),
            apple,
            app.mobile.workspace.PendingInvite(),
        )

    @Test
    fun theScreenOpensAppleAndTheDeepLinkSignsIn() = runTest {
        val viewModel = viewModel()
        viewModel.signInWithApple()
        advanceUntilIdle()
        assertEquals("https://appleid.apple.com/auth/authorize?state=$APPLE_STATE", viewModel.openInBrowser.value)
        viewModel.onBrowserOpened()

        redirects.deliver("$APPLE_REDIRECT?code=$APPLE_CODE&state=$APPLE_STATE")
        viewModel.onResumed()
        advanceUntilIdle()

        assertEquals(Tokens("a-ap", "r-ap"), store.tokens.value)
        assertFalse(viewModel.form.value.busy)
        assertNull(viewModel.form.value.result)
    }

    @Test
    fun comingBackFromApplesPageWithoutARedirectIsCancelled() = runTest {
        val viewModel = viewModel()
        viewModel.signInWithApple()
        advanceUntilIdle()
        viewModel.onBrowserOpened()

        viewModel.onResumed()

        assertEquals(AuthResult.AppleCancelled, viewModel.form.value.result)
        assertNull(pending.load())
    }

    @Test
    fun aGitHubRedirectDoesNotTouchApplesFlow() = runTest {
        val viewModel = viewModel()
        viewModel.signInWithApple()
        advanceUntilIdle()
        viewModel.onBrowserOpened()

        redirects.deliver("app.example.dev:/oauth/github?code=x&state=${"s".repeat(43)}")
        advanceUntilIdle()

        assertTrue(viewModel.form.value.busy)
        assertTrue(api.completes.isEmpty())
        assertEquals(APPLE_STATE, pending.load()?.state)
    }
}
