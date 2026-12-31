package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.Session
import app.mobile.auth.TokenResponse
import app.mobile.auth.Tokens
import app.mobile.auth.User
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class AuthRepositoryTest {
    private val store = MemoryTokenStore()
    private val users = FakeCurrentUserDao()
    private val login = FakeLoginApi { TokenResponse(accessToken = "a1", refreshToken = "r1") }
    private val register = FakeRegisterApi()
    private val meApi = FakeMeApi { me() }
    private val verification = FakeEmailVerificationApi()
    private val logout = FakeLogoutApi()
    private val twoFactor = FakeTwoFactorApi()
    private val hookCalls = mutableListOf<String>()
    private var hookGate: CompletableDeferred<Unit>? = null
    private val hook = app.mobile.auth.SignOutHook {
        assertNull("the profile goes first: what is being written must not find it", users.user.value)
        hookCalls += "cleared:" + (store.tokens.value?.accessToken ?: "none")
        hookGate?.await()
    }
    private val emailLink = FakeEmailLinkApi()
    private val usersApi = FakeUsersApi()
    private val appLanguage = FakeAppLanguage()
    private val emailLinkSignIn = FakeEmailLinkSignInApi()
    private val repository =
        AuthRepository(store, users, login, register, SessionApi(meApi), verification, SessionApi(verification), SessionApi(logout), twoFactor, emailLink, emailLinkSignIn, SessionApi(usersApi), appLanguage, setOf(hook), store.signIns)

    @Test
    fun signInStoresThePairAndTheProfile() = runTest {
        assertEquals(Session.SignedOut, repository.session.first())

        assertEquals(AuthResult.Success, repository.signIn(" ada@example.com ", "correct horse battery"))

        assertEquals(Tokens("a1", "r1"), store.tokens.value)
        assertEquals(
            Session.SignedIn(User("00000000-0000-4000-8000-000000000001", "ada@example.com", "Ada", false, "en", "UTC")),
            repository.session.first(),
        )
    }

    @Test
    fun aSessionWithoutAProfileYetIsStillSignedIn() = runTest {
        meApi.answer = { throw IOException("offline") }
        repository.signIn("ada@example.com", "pw")

        assertEquals(Session.SignedIn(null), repository.session.first())
    }

    @Test
    fun aBlockedAccountIsSaidAtPasswordSignIn() = runTest {
        login.answer = { throw httpError(403, """{"code":"auth.account_blocked"}""") }
        assertEquals(AuthResult.AccountDeactivated, repository.signIn("a@b.c", "x"))

        // Another refusal, or one without a code, is shown as before.
        login.answer = { throw httpError(403, """{"code":"auth.other"}""") }
        assertEquals(AuthResult.Unavailable, repository.signIn("a@b.c", "x"))
        login.answer = { throw httpError(403) }
        assertEquals(AuthResult.Unavailable, repository.signIn("a@b.c", "x"))
        assertNull(store.tokens.value)
    }

    @Test
    fun signInFailuresMapToResults() = runTest {
        login.answer = { throw httpError(401, """{"statusCode":401,"message":"Invalid email or password"}""") }
        assertEquals(AuthResult.InvalidCredentials, repository.signIn("a@b.c", "x"))

        login.answer = {
            throw httpError(401, """{"statusCode":401,"code":"auth.two_factor_required","twoFactorTicket":"${"t".repeat(40)}"}""")
        }
        assertEquals(AuthResult.TwoFactorRequired("t".repeat(40)), repository.signIn("a@b.c", "x"))

        login.answer = { throw httpError(429, """{"statusCode":429,"code":"auth.too_many_login_attempts","retryAfterSeconds":30}""") }
        assertEquals(AuthResult.RateLimited(30), repository.signIn("a@b.c", "x"))

        login.answer = { throw IOException("offline") }
        assertEquals(AuthResult.Offline, repository.signIn("a@b.c", "x"))

        login.answer = { throw httpError(503) }
        assertEquals(AuthResult.Unavailable, repository.signIn("a@b.c", "x"))
        assertNull(store.tokens.value)
    }

    @Test
    fun theWaitOfA429IsReadFromEitherFieldAndOnlyWhenBelievable() {
        fun wait(fields: String) = AuthRepository.errorResult(429, """{"code":"x",$fields}""")
        assertEquals(AuthResult.RateLimited(90), wait(""""retryAfterSeconds":90"""))
        // Rounded up: as "unknown" it would hold the sign-in form for a minute.
        assertEquals(AuthResult.RateLimited(1), wait(""""retryAfterMs":999"""))
        assertEquals(AuthResult.RateLimited(2), wait(""""retryAfterMs":1001"""))
        assertEquals(AuthResult.RateLimited(86_400), wait(""""retryAfterMs":86400000"""))
        for (absurd in listOf("0", "-5", "86401", "1e300", "null", "{}", "\"soon\"", "\"NaN\"")) {
            assertEquals(absurd, AuthResult.RateLimited(null), wait(""""retryAfterSeconds":$absurd"""))
        }
        assertEquals(AuthResult.RateLimited(null), AuthRepository.errorResult(429, "<html>"))
    }

    @Test
    fun registrationSignsInWithTheSameCredentials() = runTest {
        assertEquals(AuthResult.Success, repository.register("Ada", "ada@example.com", "p".repeat(15), "p".repeat(15)))
        assertEquals(Tokens("a1", "r1"), store.tokens.value)
    }

    @Test
    fun registrationErrorsKeepTheUserSignedOut() = runTest {
        register.answer = {
            throw httpError(409, """{"statusCode":409,"code":"auth.email_taken","issues":[{"path":"email","code":"auth.email_taken"}]}""")
        }
        assertEquals(AuthResult.EmailTaken, repository.register("Ada", "ada@example.com", "p".repeat(15), "p".repeat(15)))

        register.answer = {
            throw httpError(400, """{"statusCode":400,"code":"validation.failed","issues":[{"path":"password","code":"auth.password_too_short"}]}""")
        }
        assertEquals(
            AuthResult.Invalid("auth.password_too_short", listOf(app.mobile.auth.ApiIssue("password", "auth.password_too_short"))),
            repository.register("Ada", "ada@example.com", "short", "short"),
        )
        assertNull(store.tokens.value)
    }

    @Test
    fun confirmingTheEmailAcceptsTheTokenOrTheWholeLinkAndReloadsTheProfile() = runTest {
        repository.signIn("ada@example.com", "pw")
        meApi.answer = { me(verified = true) }

        assertEquals(AuthResult.Success, repository.confirmEmail("https://app.example.com/verify-email?token=abc%2Bdef&x=1"))
        assertEquals(AuthResult.Success, repository.confirmEmail("  plain-token  "))
        assertEquals(listOf("abc+def", "plain-token"), verification.confirmed)
        assertEquals(true, users.user.value?.emailVerified)
    }

    @Test
    fun usedAndExpiredLinksAreToldApart() = runTest {
        verification.confirmAnswer = { throw httpError(409) }
        assertEquals(AuthResult.LinkUsed, repository.confirmEmail("t"))
        verification.confirmAnswer = { throw httpError(410) }
        assertEquals(AuthResult.LinkExpired, repository.confirmEmail("t"))
    }

    @Test
    fun signOutRevokesTheSessionOnTheServerThenLocally() = runTest {
        repository.signIn("ada@example.com", "pw")
        repository.signOut()

        assertEquals(listOf<String?>("r1"), logout.sent)
        assertNull(store.tokens.value)
        assertNull(users.user.value)
        assertEquals(Session.SignedOut, repository.session.first())
    }

    @Test
    fun accountCachesAreClearedBeforeANewSessionAndOnSignOut() = runTest {
        repository.signIn("ada@example.com", "pw")
        repository.signOut()

        // Before the first session's tokens are stored, and after they are gone.
        assertEquals(listOf("cleared:none", "cleared:none"), hookCalls)
    }

    @Test
    fun aLogoutWithoutAnAnswerDoesNotHoldTheSignOut() = runTest {
        repository.signIn("ada@example.com", "pw")
        logout.answer = { awaitCancellation() }
        val signOut = async { repository.signOut() }
        advanceTimeBy(10_001)

        assertTrue(signOut.isCompleted)
        assertNull(store.tokens.value)
    }

    @Test
    fun signOutOfflineStillEndsTheLocalSession() = runTest {
        repository.signIn("ada@example.com", "pw")
        logout.answer = { throw IOException("offline") }
        repository.signOut()

        assertNull(store.tokens.value)
    }

    @Test
    fun aSlowSignOutLeavesANewerSessionAlone() = runTest {
        repository.signIn("ada@example.com", "pw")
        val gate = CompletableDeferred<Unit>()
        logout.answer = { gate.await() }
        val signOut = async { repository.signOut() }
        runCurrent()
        repository.beginSession(Tokens("b1", "s1"))
        hookCalls.clear()

        gate.complete(Unit)

        assertFalse(signOut.await())
        assertEquals(listOf<String?>("r1"), logout.sent)
        assertEquals(Tokens("b1", "s1"), store.tokens.value)
        assertEquals("Ada", users.user.value?.name)
        assertEquals("the new session's data stays", emptyList<String>(), hookCalls)
    }

    @Test
    fun aSlowSignOutStillEndsItsOwnSessionAfterARefresh() = runTest {
        repository.signIn("ada@example.com", "pw")
        logout.answer = { store.rotate("r1", Tokens("a2", "r2")) }

        assertTrue(repository.signOut())

        assertNull(store.tokens.value)
        assertNull(users.user.value)
    }

    @Test
    fun twoSignOutsAtOnceEndTheSessionOnce() = runTest {
        // The server may also have ended the session (a rejected refresh) while both requests were out.
        for (endedByServer in listOf(false, true)) {
            repository.beginSession(Tokens("a1", "r1"))
            hookCalls.clear()
            val gate = CompletableDeferred<Unit>()
            logout.answer = { gate.await() }
            val signOuts = List(2) { async { repository.signOut() } }
            runCurrent()
            if (endedByServer) store.rotate("r1", null)
            gate.complete(Unit)

            assertEquals(listOf(true, false), signOuts.map { it.await() })
            assertEquals(listOf("cleared:none"), hookCalls)
            assertNull(store.tokens.value)
        }
    }

    @Test
    fun aSecondSignOutWhileTheCachesAreClearedClearsThemOnce() = runTest {
        repository.beginSession(Tokens("a1", "r1"))
        hookCalls.clear()
        hookGate = CompletableDeferred()
        val first = async { repository.signOut() }
        runCurrent()
        val second = async { repository.signOut() }
        runCurrent()
        assertEquals("the first is in the hooks", listOf("cleared:none"), hookCalls)
        hookGate?.complete(Unit)

        assertTrue(first.await())
        assertFalse(second.await())
        assertEquals(listOf("cleared:none"), hookCalls)
    }

    @Test
    fun theNextPersonIsNotSigningOut() = runTest {
        repository.beginSession(Tokens("a1", "r1"))
        logout.answer = { awaitCancellation() }
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch { repository.signingOut.collect(seen::add) }
        runCurrent()
        val late = async { repository.signOut() }
        runCurrent()
        assertTrue(repository.isSigningOut)

        // Somebody else signs in while the request of the last one is still out.
        repository.beginSession(Tokens("b1", "s1"))
        runCurrent()
        assertFalse(repository.isSigningOut)
        assertFalse(late.await())
        runCurrent()
        assertEquals(listOf(false, true, false), seen)
    }

    @Test
    fun aLateProfileOfTheLastAccountIsDropped() = runTest {
        repository.signIn("ada@example.com", "pw")
        val gate = CompletableDeferred<Unit>()
        meApi.answer = {
            gate.await()
            me().copy(name = "Late")
        }
        val late = async { repository.refreshProfile() }
        runCurrent()
        meApi.answer = { me().copy(name = "Grace") }
        repository.beginSession(Tokens("b1", "s1"))

        gate.complete(Unit)
        late.await()

        assertEquals("Grace", users.user.value?.name)
    }

    @Test
    fun aNewSessionNeverShowsTheLastAccountsProfile() = runTest {
        repository.signIn("ada@example.com", "pw")
        // A rejected refresh ends the session without a sign-out.
        store.rotate("r1", null)
        meApi.answer = { throw IOException("offline") }

        repository.beginSession(Tokens("b1", "s1"))

        assertEquals(Session.SignedIn(null), repository.session.first())
    }

    @Test
    fun aSignOutWaitsForASessionThatIsStarting() = runTest {
        repository.signIn("ada@example.com", "pw")
        hookGate = CompletableDeferred()
        val begin = async { repository.beginSession(Tokens("b1", "s1")) }
        runCurrent()
        val signOut = async { repository.signOut() }
        runCurrent()
        hookGate?.complete(Unit)

        begin.await()
        assertFalse(signOut.await())
        assertEquals(Tokens("b1", "s1"), store.tokens.value)
    }

    @Test
    fun theSecondFactorCompletesTheSignIn() = runTest {
        login.answer = { throw twoFactorRequired() }
        assertEquals(AuthResult.TwoFactorRequired(TICKET), repository.signIn("ada@example.com", "pw"))
        assertNull("no session before the second factor", store.tokens.value)

        assertEquals(AuthResult.Success, repository.completeTwoFactor(TICKET, " 123456 "))

        assertEquals(TICKET, twoFactor.sent.single().ticket)
        assertEquals("123456", twoFactor.sent.single().code)
        assertEquals(Tokens("a2fa", "r2fa"), store.tokens.value)
    }

    @Test
    fun aWrongCodeAndAnExpiredTicketAreToldApart() = runTest {
        twoFactor.answer = { throw httpError(401, """{"statusCode":401,"code":"auth.two_factor_invalid"}""") }
        assertEquals(AuthResult.TwoFactorInvalid, repository.completeTwoFactor(TICKET, "000000"))

        twoFactor.answer = { throw httpError(401, """{"statusCode":401,"code":"auth.two_factor_challenge_invalid"}""") }
        assertEquals(AuthResult.TwoFactorExpired, repository.completeTwoFactor(TICKET, "000000"))

        twoFactor.answer = { throw httpError(429, """{"statusCode":429,"code":"auth.too_many_login_attempts","retryAfterSeconds":90}""") }
        assertEquals(AuthResult.RateLimited(90), repository.completeTwoFactor(TICKET, "000000"))
        assertNull(store.tokens.value)
    }

    @Test
    fun twoFactorCodeShapes() {
        for (code in listOf("123456", " 123456 ", "ABCD-EF23", "abcd-ef23")) assertEquals(code, true, AuthRepository.isTwoFactorCode(code))
        for (code in listOf("", "12345", "1234567", "ABCD-EF2", "ABCD-EF01", "ABCDEF23", "12 3456")) {
            assertEquals(code, false, AuthRepository.isTwoFactorCode(code))
        }
    }

    @Test
    fun verificationTokenParsing() {
        assertEquals("abc", AuthRepository.verificationToken("abc"))
        assertEquals("abc", AuthRepository.verificationToken("https://x.test/verify-email?token=abc#top"))
        assertEquals("https://x.test/verify-email?other=1", AuthRepository.verificationToken("https://x.test/verify-email?other=1"))
    }

    @Test
    fun anEmailLinkTokenStartsASessionAndReportsWhereToContinue() = runTest {
        emailLinkSignIn.answer = {
            app.mobile.api.models.TokenPair("alink", next = "/channel-invite/team/c1/i1", refreshToken = "rlink")
        }
        var destination: app.mobile.auth.AppDestination? = null

        assertEquals(AuthResult.Success, repository.signInWithEmailLink(LINK_TOKEN) { destination = it })

        assertEquals(listOf(LINK_TOKEN), emailLinkSignIn.tokens)
        assertEquals(Tokens("alink", "rlink"), store.tokens.value)
        assertEquals(app.mobile.auth.AppDestination.ChannelInvite("team", "c1", "i1"), destination)
    }

    @Test
    fun anEmailCodeIsSentWithTheTrimmedAddress() = runTest {
        assertEquals(AuthResult.Success, repository.signInWithEmailCode(" ada@example.com ", " 012345 "))
        assertEquals(listOf("ada@example.com" to "012345"), emailLinkSignIn.codes)
    }

    @Test
    fun emailLinkFailuresMapToResults() = runTest {
        emailLinkSignIn.answer = { throw twoFactorRequired() }
        assertEquals(AuthResult.TwoFactorRequired(TICKET), repository.signInWithEmailLink(LINK_TOKEN))

        emailLinkSignIn.answer = { throw httpError(400, """{"statusCode":400,"code":"auth.email_link_invalid"}""") }
        assertEquals(AuthResult.Invalid("auth.email_link_invalid"), repository.signInWithEmailCode("ada@example.com", "000000"))

        emailLinkSignIn.answer = { throw IOException("offline") }
        assertEquals(AuthResult.Offline, repository.signInWithEmailLink(LINK_TOKEN))
        assertNull(store.tokens.value)

        emailLink.answer = { throw httpError(429, """{"statusCode":429,"code":"auth.too_many_email_link_requests","retryAfterSeconds":30}""") }
        assertEquals(AuthResult.RateLimited(30), repository.requestEmailLink("ada@example.com"))

        emailLink.answer = { throw httpError(503, """{"statusCode":503,"code":"auth.email_link_unavailable"}""") }
        assertEquals(AuthResult.Unavailable, repository.requestEmailLink("ada@example.com"))
    }

    @Test
    fun requestingALetterSendsTheTrimmedAddressOnly() = runTest {
        assertEquals(AuthResult.Success, repository.requestEmailLink(" ada@example.com "))
        assertEquals("ada@example.com", emailLink.requested.single().email)
        assertNull(emailLink.requested.single().next)
    }
}
