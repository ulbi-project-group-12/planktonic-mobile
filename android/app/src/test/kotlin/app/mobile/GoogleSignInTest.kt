package app.mobile

import app.mobile.auth.SessionApi
import androidx.lifecycle.SavedStateHandle
import app.mobile.auth.AuthRepository
import app.mobile.auth.AppleSignIn
import app.mobile.auth.AuthResult
import app.mobile.auth.EncryptedPendingGitHubStore
import app.mobile.auth.OAuthRedirects
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.GoogleApi
import app.mobile.auth.GoogleNonceResponse
import app.mobile.auth.GoogleOutcome
import app.mobile.auth.GoogleSignInRepository
import app.mobile.auth.GoogleSignInRequest
import app.mobile.auth.GoogleStart
import app.mobile.auth.PasskeyRepository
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

private const val CLIENT_ID = "1234-abc.apps.googleusercontent.com"
private val NONCE = "n".repeat(43)

class FakeGoogleApi : GoogleApi {
    var nonceAnswer: () -> GoogleNonceResponse = { GoogleNonceResponse(NONCE, null) }
    var signInAnswer: () -> TokenResponse = { TokenResponse(accessToken = "a-g", refreshToken = "r-g") }
    val signIns = mutableListOf<GoogleSignInRequest>()

    override suspend fun nonce(): GoogleNonceResponse = nonceAnswer()

    override suspend fun signIn(body: GoogleSignInRequest): TokenResponse {
        signIns += body
        return signInAnswer()
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class GoogleSignInTest {
    private val store = MemoryTokenStore()
    private val users = FakeCurrentUserDao()
    private val auth = AuthRepository(
        store, users, FakeLoginApi { error("unused") }, FakeRegisterApi(), SessionApi(FakeMeApi { me(verified = true) }),
        FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns)
    private val api = FakeGoogleApi()
    private val google = GoogleSignInRepository(api, store, auth, CLIENT_ID)

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    @Test
    fun theSheetGetsTheWebClientIdAndTheServersNonce() = runTest {
        assertEquals(GoogleStart.Prompt(CLIENT_ID, NONCE), google.start())
    }

    @Test
    fun aServerWithAnotherClientIdIsNotAsked() = runTest {
        api.nonceAnswer = { GoogleNonceResponse(NONCE, "other.apps.googleusercontent.com") }
        assertEquals(GoogleStart.Failed(AuthResult.GoogleUnavailable), google.start())

        api.nonceAnswer = { GoogleNonceResponse(NONCE, CLIENT_ID) }
        assertEquals(GoogleStart.Prompt(CLIENT_ID, NONCE), google.start())
    }

    @Test
    fun aBuildWithoutAClientIdHasNoGoogleSignIn() = runTest {
        val off = GoogleSignInRepository(api, store, auth, " ")

        assertFalse(off.enabled)
        assertEquals(GoogleStart.Failed(AuthResult.GoogleUnavailable), off.start())
    }

    @Test
    fun theIdTokenSignsIn() = runTest {
        assertEquals(AuthResult.Success, google.complete(GoogleOutcome.Answered("id.token.jwt")))

        assertEquals(GoogleSignInRequest("id.token.jwt"), api.signIns.single())
        assertEquals(Tokens("a-g", "r-g"), store.tokens.value)
        assertEquals(true, users.user.value?.emailVerified)
    }

    @Test
    fun sheetOutcomesWithoutAToken() = runTest {
        assertEquals(AuthResult.GoogleCancelled, google.complete(GoogleOutcome.Cancelled))
        assertEquals(AuthResult.NoGoogleAccount, google.complete(GoogleOutcome.NoAccount))
        assertEquals(AuthResult.GoogleUnavailable, google.complete(GoogleOutcome.Failed("x")))
        assertTrue(api.signIns.isEmpty())
    }

    @Test
    fun refusalsAreNamed() = runTest {
        suspend fun refusal(status: Int, body: String): AuthResult {
            api.signInAnswer = { throw httpError(status, body) }
            return google.complete(GoogleOutcome.Answered("t"))
        }

        assertEquals(AuthResult.ExternalTokenInvalid, refusal(401, """{"code":"auth.external_token_invalid"}"""))
        assertEquals(
            AuthResult.TwoFactorRequired("ticket-1"),
            refusal(401, """{"code":"auth.two_factor_required","twoFactorTicket":"ticket-1"}"""),
        )
        assertEquals(AuthResult.AccountDeactivated, refusal(401, """{"code":"auth.unauthorized"}"""))
        assertEquals(AuthResult.ExternalRefused("auth.external_unlinked"), refusal(403, """{"code":"auth.external_unlinked"}"""))
        assertEquals(AuthResult.GoogleUnavailable, refusal(503, "{}"))
        assertEquals(AuthResult.RateLimited(12), refusal(429, """{"code":"auth.too_many_external_requests","retryAfterSeconds":12}"""))
        assertNull(store.tokens.value)

        api.nonceAnswer = { throw IOException("offline") }
        assertEquals(GoogleStart.Failed(AuthResult.Offline), google.start())
    }

    private fun viewModel() = AuthViewModel(
        auth,
        appLinksFor(),
        SavedStateHandle(),
        GitHubSignIn(FakeGitHubNativeApi(), EncryptedPendingGitHubStore(FakeCipher(), MemorySecretFile()), store, auth, "app.example.dev"),
        OAuthRedirects(),
        PasskeyRepository(FakePasskeyApi(), SessionApi(FakePasskeyApi()), store.signIns, store, auth),
        google,
        AppleSignIn(FakeAppleAndroidApi(), EncryptedPendingGitHubStore(FakeCipher(), MemorySecretFile()), store, auth, "app.example.dev"),
        app.mobile.workspace.PendingInvite(),
    )

    @Test
    fun theScreenShowsTheSheetThenSignsIn() = runTest {
        val viewModel = viewModel()
        assertTrue(viewModel.googleEnabled)
        viewModel.signInWithGoogle()
        advanceUntilIdle()
        assertEquals(GoogleStart.Prompt(CLIENT_ID, NONCE), viewModel.googlePrompt.value)

        viewModel.onGoogleAnswered(GoogleOutcome.Answered("id.token.jwt"))
        advanceUntilIdle()

        assertNull(viewModel.googlePrompt.value)
        assertEquals(Tokens("a-g", "r-g"), store.tokens.value)
        assertFalse(viewModel.form.value.busy)
    }

    @Test
    fun aClosedSheetSaysNothing() = runTest {
        val viewModel = viewModel()
        viewModel.signInWithGoogle()
        advanceUntilIdle()

        viewModel.onGoogleAnswered(GoogleOutcome.Cancelled)
        advanceUntilIdle()

        assertFalse(viewModel.form.value.busy)
        assertNull(viewModel.form.value.result)
    }
}
