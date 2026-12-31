package app.mobile

import app.mobile.api.apis.LoginApi
import app.mobile.api.models.AuthLoginRequest
import app.mobile.auth.AppleSignIn
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.EncryptedPendingGitHubStore
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.GoogleOutcome
import app.mobile.auth.GoogleSignInRepository
import app.mobile.auth.OAuthRedirects
import app.mobile.auth.PasskeyOutcome
import app.mobile.auth.PasskeyRepository
import app.mobile.auth.SessionApi
import app.mobile.auth.SignOutHook
import app.mobile.auth.TokenResponse
import app.mobile.auth.Tokens
import app.mobile.auth.alone
import app.mobile.auth.contextOfOwnWork
import app.mobile.data.local.CurrentUserDao
import app.mobile.ui.auth.AuthViewModel
import app.mobile.ui.auth.FormState
import app.mobile.ui.auth.Notice
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the person sees of a sign-out, and what the next one does not (UL-1017). */
@OptIn(ExperimentalCoroutinesApi::class)
class SignOutTest {
    private val store = MemoryTokenStore()
    private val users = FakeCurrentUserDao()
    private val logout = FakeLogoutApi()
    private var clearFails = false
    private var hook: suspend () -> Unit = {}
    private val dao = object : CurrentUserDao by users {
        // Room throws what is no IOException.
        override suspend fun clear() = if (clearFails) throw IllegalStateException("disk") else users.clear()
    }
    private val profile = FakeMeApi { me() }
    private val verification = FakeEmailVerificationApi()
    private var login: suspend () -> TokenResponse = { TokenResponse(accessToken = "b1", refreshToken = "s1") }
    private val loginApi = object : LoginApi {
        override suspend fun authLogin(authLoginRequest: AuthLoginRequest) = login()
    }
    private val repository = AuthRepository(
        store, dao, loginApi, FakeRegisterApi(), SessionApi(profile), verification,
        SessionApi(FakeEmailVerificationApi()), SessionApi(logout), FakeTwoFactorApi(), FakeEmailLinkApi(), FakeEmailLinkSignInApi(),
        SessionApi(FakeUsersApi()), FakeAppLanguage(), setOf(SignOutHook { hook() }), store.signIns,
    )

    private fun onMain(test: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        test()
    }

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    @Test
    fun aSecondTapWhileSigningOutSendsNothing() = onMain {
        repository.beginSession(Tokens("a1", "r1"))
        val viewModel = authViewModel(repository, store)
        val answer = CompletableDeferred<Unit>()
        logout.answer = { answer.await() }
        assertFalse(viewModel.signingOut.value)

        viewModel.signOut()
        assertTrue(viewModel.signingOut.value)
        viewModel.signOut()
        assertEquals(1, logout.sent.size)

        answer.complete(Unit)
        runCurrent()
        assertFalse(viewModel.signingOut.value)
        assertNull(store.session.value)
    }

    @Test
    fun aSignOutStillRunningIsSeenByANewScreen() = onMain {
        repository.beginSession(Tokens("a1", "r1"))
        logout.answer = { awaitCancellation() }
        authViewModel(repository, store).signOut()

        val recreated = authViewModel(repository, store)
        assertTrue(recreated.signingOut.value)
        recreated.signOut()
        assertEquals(1, logout.sent.size)
    }

    @Test
    fun aSignOutWhoseEraseFailsLeavesTheSignInScreenAndNoCrash() = onMain {
        repository.beginSession(Tokens("a1", "r1"))
        val viewModel = authViewModel(repository, store)
        clearFails = true

        // An exception that nobody catches fails the test at its end.
        viewModel.signOut()
        runCurrent()

        assertNull(store.session.value)
        assertFalse(viewModel.signingOut.value)
        assertNull(viewModel.form.value.result)
        clearFails = false
        repository.beginSession(Tokens("b1", "s1"))
        assertEquals("b1", store.current.tokens.accessToken)
    }

    /** The ways a sign-in ends. In each the last account had just confirmed its address. */
    @Test
    fun aNoticeOfTheLastAccountIsNotShownToTheNext() = onMain {
        val ends = listOf<Pair<String, suspend () -> Unit>>(
            "the server ended it" to { store.rotate(store.current.tokens.refreshToken, null) },
            "another one took its place" to { repository.beginSession(Tokens("c1", "t1")) },
            "signed out by another screen" to { repository.signOut() },
        )
        for ((name, end) in ends) {
            repository.beginSession(Tokens("a1", "r1"))
            val viewModel = authViewModel(repository, store)
            viewModel.confirmEmail("token")
            assertEquals(name, Notice.EMAIL_CONFIRMED, viewModel.notice.value)
            end()
            runCurrent()
            assertNull(name, viewModel.notice.value)
        }
    }

    @Test
    fun aSignInThatCannotBeStoredIsToldAndCanBeSentAgain() = onMain {
        val viewModel = authViewModel(repository, store)
        clearFails = true
        // An exception that nobody catches fails the test at its end.
        viewModel.signIn("b@example.com", "password")
        runCurrent()
        assertEquals(FormState(result = AuthResult.Unavailable), viewModel.form.value)
        assertNull(store.session.value)

        clearFails = false
        viewModel.signIn("b@example.com", "password")
        runCurrent()
        assertEquals("b1", store.current.tokens.accessToken)
    }

    @Test
    fun aCancellationIsNoFailureToStore() = runTest {
        hook = { throw CancellationException("ended") }
        val failure = runCatching { repository.beginSession(Tokens("b1", "s1")) }.exceptionOrNull()
        assertTrue("$failure", failure is CancellationException)
    }

    /** The sign-in screen shows while the erase still runs: what is sent there is the next person's. */
    @Test
    fun aSignInSentWhileTheEraseRunsStaysBusy() = onMain {
        repository.beginSession(Tokens("a1", "r1"))
        val viewModel = authViewModel(repository, store)
        val erase = CompletableDeferred<Unit>()
        hook = { erase.await() }
        val answer = CompletableDeferred<Unit>()
        login = { answer.await(); throw IOException("offline") }
        viewModel.signOut()
        runCurrent()
        assertNull(store.session.value)
        viewModel.signIn("b@example.com", "password")
        erase.complete(Unit)
        runCurrent()
        assertTrue(viewModel.form.value.busy)
        answer.complete(Unit)
        runCurrent()
        assertEquals(AuthResult.Offline, viewModel.form.value.result)
    }

    /** Its session is there before its form is done: the profile is still loading. */
    @Test
    fun theFormOfASignInIsNotCutByItsOwnSuccess() = onMain {
        val viewModel = authViewModel(repository, store)
        val loaded = CompletableDeferred<Unit>()
        profile.answer = { loaded.await(); me() }
        viewModel.signIn("b@example.com", "password")
        runCurrent()
        assertEquals("b1", store.current.tokens.accessToken)
        assertTrue(viewModel.form.value.busy)
        loaded.complete(Unit)
        runCurrent()
        assertEquals(FormState(), viewModel.form.value)
    }

    /** Each way in: the session has begun, its profile is still loading, and the server ends it. */
    @Test
    fun aSignInWhoseSessionEndsBeforeItsProfileLeavesAFreeForm() = onMain {
        val twoFactorNeeded = httpError(401, """{"code":"auth.two_factor_required","twoFactorTicket":"ticket"}""")
        val redirects = OAuthRedirects()
        val passkeyApi = FakePasskeyApi()
        val gitHubFiles = EncryptedPendingGitHubStore(FakeCipher(), MemorySecretFile())
        val github = GitHubSignIn(FakeGitHubNativeApi(), gitHubFiles, store, repository, "app.example.dev")
        val appleFiles = EncryptedPendingGitHubStore(FakeCipher(), MemorySecretFile())
        val apple = AppleSignIn(FakeAppleAndroidApi(), appleFiles, store, repository, "app.example.dev")
        val ways = listOf<Pair<String, suspend (AuthViewModel) -> Unit>>(
            "password" to { it.signIn("a@example.com", "password") },
            "two-factor" to {
                val password = login
                login = { throw twoFactorNeeded }
                it.signIn("a@example.com", "password")
                login = password
                assertTrue(it.twoFactorPending.value)
                it.completeTwoFactor("123456")
            },
            "letter" to {
                it.requestEmailLink("a@example.com")
                it.signInWithEmailCode("012345")
            },
            "passkey" to {
                it.signInWithPasskey()
                it.onPasskeyAnswered(PasskeyOutcome.Answered("{}"))
            },
            "Google" to {
                it.signInWithGoogle()
                it.onGoogleAnswered(GoogleOutcome.Answered("id.token.jwt"))
            },
            "GitHub" to {
                it.signInWithGitHub()
                it.onBrowserOpened()
                redirects.deliver("app.example.dev:/oauth/github?code=abc&state=${gitHubFiles.load()?.state}")
            },
            "Apple" to {
                it.signInWithApple()
                it.onBrowserOpened()
                redirects.deliver("app.example.dev:/oauth/apple?code=${"c".repeat(43)}&state=${appleFiles.load()?.state}")
            },
        )
        val viewModel = authViewModel(
            repository, store, redirects = redirects, github = github, apple = apple,
            passkeys = PasskeyRepository(passkeyApi, SessionApi(passkeyApi), store.signIns, store, repository, passkeySettings(store, passkeyApi)),
            google = GoogleSignInRepository(FakeGoogleApi(), store, repository, "client"),
        )
        val signedIn = login
        for ((name, way) in ways) {
            val loaded = CompletableDeferred<Unit>()
            profile.answer = { loaded.await(); me() }
            way(viewModel)
            runCurrent()
            assertTrue("$name: signed in", store.session.value != null)
            assertTrue(name, viewModel.form.value.busy)

            store.rotate(store.current.tokens.refreshToken, null)
            runCurrent()
            assertEquals(name, FormState(), viewModel.form.value)
            assertFalse(name, viewModel.twoFactorPending.value)
            assertNull(name, viewModel.emailLinkSentTo.value)

            // The next form is not touched by what the last one still waited for.
            val answer = CompletableDeferred<Unit>()
            login = { answer.await(); throw IOException("offline") }
            viewModel.signIn("b@example.com", "password")
            loaded.complete(Unit)
            runCurrent()
            assertTrue("$name: the next form", viewModel.form.value.busy)
            answer.complete(Unit)
            runCurrent()
            assertEquals(name, AuthResult.Offline, viewModel.form.value.result)
            login = signedIn
        }
    }

    @Test
    fun aFormOfTheLastAccountIsNotLeftToTheNext() = onMain {
        val out = CompletableDeferred<Unit>()
        val forms = listOf<Pair<String, suspend () -> Unit>>("busy" to { out.await() }, "answered" to {})
        for ((name, wait) in forms) {
            repository.beginSession(Tokens("a1", "r1"))
            verification.confirmAnswer = {
                wait()
                throw httpError(410, "{}")
            }
            val viewModel = authViewModel(repository, store)
            viewModel.confirmEmail("token")
            runCurrent()
            assertTrue(name, viewModel.form.value != FormState())
            store.rotate("r1", null)
            runCurrent()
            assertEquals(name, FormState(), viewModel.form.value)
            out.complete(Unit)
            runCurrent()
            assertEquals("$name, a late answer", FormState(), viewModel.form.value)
        }
    }

    @Test
    fun theTapTakesTheNoticeAwayAlsoWhenAnotherCallEndsTheSession() = onMain {
        repository.beginSession(Tokens("a1", "r1"))
        val viewModel = authViewModel(repository, store)
        viewModel.confirmEmail("token")
        logout.answer = { awaitCancellation() }
        viewModel.signOut()
        assertNull(viewModel.notice.value)
    }

    @Test
    fun aWriteInsideAWriteFailsAtOnce() {
        store.save(Tokens("a", "r"))
        assertThrows(AssertionError::class.java) {
            runTest { store.signIns.bound { write { write { } } } }
        }
        assertThrows("also in a bound of its own", AssertionError::class.java) {
            runTest { store.signIns.bound { write { store.signIns.bound { write { } } } } }
        }
        // The lock is free again.
        runTest { assertEquals(1, store.signIns.bound { write { 1 } }) }
    }

    @Test
    fun aWriteInsideAChangeFailsAtOnce() {
        store.save(Tokens("a", "r"))
        for (nested in listOf<suspend () -> Unit>({ store.signIns.bound { write { } } }, { store.signIns.change { } })) {
            assertThrows(AssertionError::class.java) { runTest { store.signIns.change(nested) } }
        }
    }

    @Test
    fun workOfAnotherScopeIsNotNested() = runTest {
        store.save(Tokens("a", "r"))
        val order = mutableListOf<String>()
        store.signIns.bound {
            write {
                backgroundScope.launch { store.signIns.bound { write { order += "after" } } }
                // With the context of the one who started it, as a repair that a sign-in starts.
                backgroundScope.launch(contextOfOwnWork()) { store.signIns.bound { write { order += "after too" } } }
                runCurrent()
                order += "first"
            }
        }
        runCurrent()
        assertEquals(listOf("first", "after", "after too"), order)
    }

    @Test
    fun aContextThatOutlivesItsBlockTakesTheLockAgain() = runTest {
        val lock = Mutex()
        val late = lock.alone { currentCoroutineContext().minusKey(Job) }
        backgroundScope.launch(late) { lock.alone(failsNested = false) { assertTrue(lock.isLocked) } }.join()
    }

    @Test
    fun inAReleaseANestedBlockRunsUnderTheLockThatIsHeld() = runTest {
        val lock = Mutex()
        val other = Mutex()
        lock.alone(failsNested = false) {
            assertEquals(1, lock.alone(failsNested = false) { 1 })
            assertTrue("the inner one leaves it held", lock.isLocked)
            // Another lock is taken as always.
            other.alone { assertTrue(other.isLocked) }
        }
        assertFalse(lock.isLocked)
    }
}
