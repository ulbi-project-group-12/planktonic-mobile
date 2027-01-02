package app.mobile

import app.mobile.api.apis.PasswordResetApi
import app.mobile.api.models.AuthConfirmPasswordResetRequest
import app.mobile.api.models.AuthRequestPasswordResetRequest
import app.mobile.api.models.PasswordResetConfirmResponse
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.PasswordResetRepository
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.data.Clock
import app.mobile.di.AppModule
import app.mobile.auth.PasskeyOutcome
import app.mobile.ui.auth.FormState
import app.mobile.ui.auth.PasswordResetViewModel
import app.mobile.ui.auth.RecoverySent
import app.mobile.ui.auth.RecoveryState
import app.mobile.ui.auth.ResetStep
import app.mobile.version.AppVersion
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.time.Instant
import java.util.Collections
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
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

/** Recovery without the two-factor device and the recovery codes (UL-723): the request and its state. */
@OptIn(ExperimentalCoroutinesApi::class)
class TwoFactorRecoveryTest {
    private val store = MemoryTokenStore()
    private val login = FakeLoginApi { throw ticket("first") }
    private val twoFactor = FakeTwoFactorApi()
    private val emailLinkSignIn = FakeEmailLinkSignInApi()
    private val appLinks = appLinksFor()
    private val repository = repository(twoFactor)
    private var elapsed = 5_000L
    private val clock = object : Clock {
        override fun now() = error("not used")

        override fun elapsedRealtime() = elapsed
    }
    private val viewModel by lazy { authViewModel(repository, store, appLinks, clock = clock) }
    private val executeAt = Instant.parse("2026-12-24T10:00:00Z")

    private fun repository(api: app.mobile.api.apis.TwoFactorApi) = AuthRepository(
        store, FakeCurrentUserDao(), login, FakeRegisterApi(), SessionApi(FakeMeApi { me() }), FakeEmailVerificationApi(),
        SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), api, FakeEmailLinkApi(), emailLinkSignIn,
        SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
    )

    private fun ticket(name: String) = httpError(401, """{"code":"auth.two_factor_required","twoFactorTicket":"$name"}""")

    private val challengeInvalid = """{"statusCode":401,"code":"auth.two_factor_challenge_invalid"}"""

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private fun reachRecovery() {
        viewModel.signIn("ada@example.com", "pw")
        viewModel.openRecovery()
        assertEquals(RecoveryState(open = true), viewModel.recovery.value)
    }

    @Test
    fun theRequestShowsWhenTheSecondFactorIsSwitchedOffAndTheCodeStillSignsIn() = runTest {
        reachRecovery()
        assertTrue("opening it sends nothing", twoFactor.recoveryTickets.isEmpty())
        viewModel.requestRecovery()
        advanceUntilIdle()

        assertEquals(listOf("first"), twoFactor.recoveryTickets)
        assertEquals(RecoveryState(open = true, sent = RecoverySent(executeAt)), viewModel.recovery.value)
        assertTrue(viewModel.twoFactorPending.value)

        viewModel.closeRecovery()
        assertFalse(viewModel.recovery.value.open)
        viewModel.completeTwoFactor("123456")
        advanceUntilIdle()

        assertEquals("first", twoFactor.sent.single().ticket)
        assertEquals("a2fa", store.tokens.value?.accessToken)
        assertEquals(RecoveryState(), viewModel.recovery.value)
    }

    @Test
    fun aSecondTapSendsNoSecondRequest() = runTest {
        val gate = CompletableDeferred<String>()
        twoFactor.recoveryAnswer = { gate.await() }
        reachRecovery()
        viewModel.requestRecovery()
        viewModel.requestRecovery()
        // A slow one does not hold the user, and is still the only one when they come back.
        viewModel.closeRecovery()
        assertEquals(RecoveryState(form = FormState(busy = true)), viewModel.recovery.value)
        viewModel.openRecovery()
        viewModel.requestRecovery()
        assertEquals(1, twoFactor.recoveryTickets.size)

        gate.complete("2026-12-24T10:00:00Z")
        advanceUntilIdle()
        viewModel.requestRecovery()
        viewModel.closeRecovery()
        viewModel.openRecovery()
        viewModel.requestRecovery()
        advanceUntilIdle()

        assertEquals(1, twoFactor.recoveryTickets.size)
        assertEquals(RecoveryState(open = true, sent = RecoverySent(executeAt)), viewModel.recovery.value)
    }

    @Test
    fun anExpiredTicketEndsTheSecondStep() = runTest {
        twoFactor.recoveryAnswer = { throw httpError(401, challengeInvalid) }
        reachRecovery()
        viewModel.requestRecovery()
        advanceUntilIdle()

        assertFalse(viewModel.twoFactorPending.value)
        assertEquals(AuthResult.TwoFactorExpired, viewModel.form.value.result)
        assertEquals(RecoveryState(), viewModel.recovery.value)
        viewModel.requestRecovery()
        advanceUntilIdle()
        assertEquals("a spent ticket is never sent again", 1, twoFactor.recoveryTickets.size)
    }

    @Test
    fun aLateAnswerOfAnOlderSignInTouchesNothingOfTheNewerOne() = runTest {
        for (expired in listOf(true, false)) {
            login.answer = { throw ticket("first") }
            val gate = CompletableDeferred<Unit>()
            twoFactor.recoveryAnswer = {
                gate.await()
                if (expired) throw httpError(401, challengeInvalid)
                "2026-12-24T10:00:00Z"
            }
            reachRecovery()
            viewModel.requestRecovery()
            // A sign-in link opened meanwhile starts another sign-in, with a ticket of its own.
            emailLinkSignIn.answer = { throw ticket("second") }
            appLinks.offer("https://app.example.com/login/link#$LINK_TOKEN")
            advanceUntilIdle()
            assertEquals("expired: $expired", RecoveryState(), viewModel.recovery.value)
            viewModel.openRecovery()

            gate.complete(Unit)
            advanceUntilIdle()

            assertEquals("expired: $expired", RecoveryState(open = true), viewModel.recovery.value)
            assertTrue("expired: $expired", viewModel.twoFactorPending.value)
            assertNull("expired: $expired", viewModel.form.value.result)
            viewModel.cancelTwoFactor()
        }
    }

    @Test
    fun aLateAnswerOfACancelledSignInIsIgnored() = runTest {
        val gate = CompletableDeferred<Unit>()
        twoFactor.recoveryAnswer = {
            gate.await()
            throw httpError(401, challengeInvalid)
        }
        reachRecovery()
        viewModel.requestRecovery()
        viewModel.cancelTwoFactor()
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals(FormState(), viewModel.form.value)
        assertEquals(RecoveryState(), viewModel.recovery.value)
        viewModel.openRecovery()
        assertFalse("nothing to recover without a sign-in", viewModel.recovery.value.open)
    }

    @Test
    fun aLateRefusalBackAtTheCodeEntryLeavesTheCodeItsAnswer() = runTest {
        val gate = CompletableDeferred<Unit>()
        twoFactor.recoveryAnswer = {
            gate.await()
            throw httpError(401, challengeInvalid)
        }
        val profile = CompletableDeferred<Unit>()
        val slow = AuthRepository(
            store, FakeCurrentUserDao(), login, FakeRegisterApi(), SessionApi(FakeMeApi { profile.await(); me() }), FakeEmailVerificationApi(),
            SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), twoFactor, FakeEmailLinkApi(), emailLinkSignIn,
            SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
        )
        val viewModel = authViewModel(slow, store, appLinks)
        viewModel.signIn("ada@example.com", "pw")
        viewModel.openRecovery()
        viewModel.requestRecovery()
        viewModel.closeRecovery()
        viewModel.completeTwoFactor("123456")
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(FormState(busy = true), viewModel.form.value)

        profile.complete(Unit)
        advanceUntilIdle()
        assertEquals(FormState(), viewModel.form.value)
        assertFalse(viewModel.twoFactorPending.value)
    }

    private val mailDown = """{"code":"service.unavailable"}"""

    private fun ask() {
        viewModel.requestRecovery()
    }

    private fun warned(result: AuthResult = AuthResult.RecoveryMailUnavailable) {
        twoFactor.recoveryAnswer = {
            if (result == AuthResult.RecoveryUnconfirmed) throw IOException("offline")
            throw httpError(503, mailDown)
        }
        reachRecovery()
        ask()
        assertEquals(RecoveryState(open = true, warning = result), viewModel.recovery.value)
    }

    @Test
    fun aRefusalGoesWithTheScreenAndMayBeRetried() = runTest {
        twoFactor.recoveryAnswer = { throw httpError(400, """{"code":"validation.failed"}""") }
        reachRecovery()
        ask()
        assertEquals(RecoveryState(open = true, form = FormState(result = AuthResult.RecoveryFailed)), viewModel.recovery.value)
        assertNull("the code entry shows nothing of it", viewModel.form.value.result)

        viewModel.closeRecovery()
        viewModel.openRecovery()
        assertEquals(RecoveryState(open = true), viewModel.recovery.value)
        twoFactor.recoveryAnswer = { "2026-12-24T10:00:00Z" }
        ask()
        assertEquals(RecoverySent(executeAt), viewModel.recovery.value.sent)
    }

    @Test
    fun theWarningOutlivesTheWayBackAndTheCodeEntry() = runTest {
        for (result in listOf(AuthResult.RecoveryUnconfirmed, AuthResult.RecoveryMailUnavailable)) {
            warned(result)
            assertNull("the code entry shows nothing of it", viewModel.form.value.result)
            viewModel.closeRecovery()
            assertEquals("$result", RecoveryState(warning = result), viewModel.recovery.value)
            twoFactor.answer = { throw httpError(401, """{"code":"auth.two_factor_invalid"}""") }
            viewModel.completeTwoFactor("123456")
            viewModel.openRecovery()
            assertEquals("$result", RecoveryState(open = true, warning = result), viewModel.recovery.value)
            viewModel.cancelTwoFactor()
        }
    }

    @Test
    fun aLate503AfterTheWayBackShowsWhenRecoveryIsOpenedAgain() = runTest {
        val gate = CompletableDeferred<Unit>()
        twoFactor.recoveryAnswer = {
            gate.await()
            throw httpError(503, mailDown)
        }
        reachRecovery()
        ask()
        viewModel.closeRecovery()
        gate.complete(Unit)
        advanceUntilIdle()
        assertNull("the code entry is not disturbed", viewModel.form.value.result)

        viewModel.openRecovery()
        assertEquals(RecoveryState(open = true, warning = AuthResult.RecoveryMailUnavailable), viewModel.recovery.value)
    }

    @Test
    fun theNextRequestKeepsTheWarningWhileItIsOut() = runTest {
        warned()
        val gate = CompletableDeferred<String>()
        twoFactor.recoveryAnswer = { gate.await() }
        ask()
        val out = RecoveryState(open = true, form = FormState(busy = true), warning = AuthResult.RecoveryMailUnavailable)
        assertEquals("the warning alone does not hold the request", 2, twoFactor.recoveryTickets.size)
        assertEquals(out, viewModel.recovery.value)
        viewModel.closeRecovery()
        assertEquals(out.copy(open = false), viewModel.recovery.value)
    }

    @Test
    fun aLaterRefusalOrWaitDoesNotReplaceTheWarning() = runTest {
        warned()
        val warning = AuthResult.RecoveryMailUnavailable
        twoFactor.recoveryAnswer = { throw httpError(409, """{"code":"auth.two_factor_recovery_unavailable"}""") }
        ask()
        assertEquals(
            RecoveryState(open = true, form = FormState(result = AuthResult.RecoveryUnavailable), warning = warning),
            viewModel.recovery.value,
        )
        viewModel.closeRecovery()
        assertEquals(RecoveryState(warning = warning), viewModel.recovery.value)
        viewModel.openRecovery()

        twoFactor.recoveryAnswer = { throw httpError(429, """{"code":"x","retryAfterSeconds":20}""") }
        ask()
        val limited = RecoveryState(
            open = true, form = FormState(result = AuthResult.RateLimited(20)), retryAt = elapsed + 20_000, warning = warning,
        )
        assertEquals(limited, viewModel.recovery.value)
        viewModel.closeRecovery()
        viewModel.openRecovery()
        assertEquals(limited, viewModel.recovery.value)

        // A newer possibly sent letter is the newer word.
        elapsed += 20_000
        twoFactor.recoveryAnswer = { throw IOException("offline") }
        ask()
        assertEquals(RecoveryState(open = true, warning = AuthResult.RecoveryUnconfirmed), viewModel.recovery.value)
    }

    @Test
    fun aConfirmedLetterClearsTheWarning() = runTest {
        for (left in listOf(false, true)) {
            warned()
            val gate = CompletableDeferred<String>()
            twoFactor.recoveryAnswer = { gate.await() }
            ask()
            if (left) viewModel.closeRecovery()
            gate.complete("2026-12-24T10:00:00Z")
            advanceUntilIdle()
            assertEquals("left: $left", RecoveryState(open = !left, sent = RecoverySent(executeAt)), viewModel.recovery.value)
            viewModel.cancelTwoFactor()
        }
    }

    @Test
    fun theWarningDoesNotFollowToAnotherTicket() = runTest {
        warned()
        viewModel.cancelTwoFactor()
        assertEquals(RecoveryState(), viewModel.recovery.value)
        login.answer = { throw ticket("second") }
        reachRecovery()
        viewModel.cancelTwoFactor()

        // Another person's sign-in link takes the step over, also while an answer is on its way.
        login.answer = { throw ticket("first") }
        warned()
        val gate = CompletableDeferred<Unit>()
        twoFactor.recoveryAnswer = {
            gate.await()
            throw httpError(503, mailDown)
        }
        ask()
        emailLinkSignIn.answer = { throw ticket("third") }
        appLinks.offer("https://app.example.com/login/link#$LINK_TOKEN")
        advanceUntilIdle()
        assertEquals(RecoveryState(), viewModel.recovery.value)
        gate.complete(Unit)
        advanceUntilIdle()
        viewModel.openRecovery()
        assertEquals(RecoveryState(open = true), viewModel.recovery.value)
    }

    @Test
    fun aSessionBegunByAPasskeyTakesTheWarningWithTheTicket() = runTest {
        // The profile is still loading when the session starts, as with a server.
        val profile = CompletableDeferred<Unit>()
        val slow = AuthRepository(
            store, FakeCurrentUserDao(), login, FakeRegisterApi(), SessionApi(FakeMeApi { profile.await(); me() }), FakeEmailVerificationApi(),
            SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), twoFactor, FakeEmailLinkApi(), emailLinkSignIn,
            SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
        )
        val viewModel = authViewModel(slow, store, appLinks)
        twoFactor.recoveryAnswer = { throw httpError(503, mailDown) }
        viewModel.signIn("ada@example.com", "pw")
        viewModel.openRecovery()
        viewModel.requestRecovery()
        assertEquals(AuthResult.RecoveryMailUnavailable, viewModel.recovery.value.warning)

        viewModel.signInWithPasskey()
        viewModel.onPasskeyAnswered(PasskeyOutcome.Answered("{}"))
        assertFalse(viewModel.twoFactorPending.value)
        assertEquals(RecoveryState(), viewModel.recovery.value)
        profile.complete(Unit)
        advanceUntilIdle()
        assertEquals(RecoveryState(), viewModel.recovery.value)
    }

    @Test
    fun anExpiredTicketTakesTheWarningWithIt() = runTest {
        warned()
        twoFactor.answer = { throw httpError(401, challengeInvalid) }
        viewModel.closeRecovery()
        viewModel.completeTwoFactor("123456")
        advanceUntilIdle()
        assertFalse(viewModel.twoFactorPending.value)
        assertEquals(RecoveryState(), viewModel.recovery.value)
    }

    @Test
    fun aFinishedPasswordResetTakesTheWarningWithTheTicket() = runTest {
        warned()
        resets.confirm("t1", "p1", "p1")
        advanceUntilIdle()
        assertFalse(viewModel.twoFactorPending.value)
        assertEquals(RecoveryState(), viewModel.recovery.value)
        reachRecovery()
    }

    @Test
    fun aWaitLongerThanADayHoldsTheRequestForAllOfIt() = runTest {
        twoFactor.recoveryAnswer = { throw httpError(429, """{"code":"x","retryAfterSeconds":200000}""") }
        reachRecovery()
        ask()
        assertEquals(AuthResult.RateLimited(200_000), viewModel.recovery.value.form.result)

        elapsed += 86_401_000L
        ask()
        assertEquals(1, twoFactor.recoveryTickets.size)
        elapsed += 200_000_000L - 86_401_000L
        ask()
        assertEquals(2, twoFactor.recoveryTickets.size)
    }

    @Test
    fun aRequestWithoutAnAnswerEndsAfterTwentySecondsAndSaysTheLetterMayBeOut() = runTest {
        // Over the scheduler of this test, so the wait is virtual.
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        for (left in listOf(false, true)) {
            twoFactor.recoveryAnswer = { awaitCancellation() }
            reachRecovery()
            viewModel.requestRecovery()
            if (left) viewModel.closeRecovery()
            advanceTimeBy(19_999)
            assertTrue("left: $left", viewModel.recovery.value.form.busy)
            advanceTimeBy(2)

            assertEquals("left: $left", RecoveryState(open = !left, warning = AuthResult.RecoveryUnconfirmed), viewModel.recovery.value)
            viewModel.cancelTwoFactor()
        }
    }

    @Test
    fun theWaitOfA429OutlivesTheWayBackAndHoldsTheRequest() = runTest {
        for (wait in listOf(20, 21_600)) {
            twoFactor.recoveryTickets.clear()
            twoFactor.recoveryAnswer = { throw httpError(429, """{"code":"x","retryAfterSeconds":$wait}""") }
            reachRecovery()
            viewModel.requestRecovery()
            advanceUntilIdle()
            val limited = RecoveryState(open = true, form = FormState(result = AuthResult.RateLimited(wait)), retryAt = elapsed + wait * 1_000L)
            assertEquals(limited, viewModel.recovery.value)

            elapsed += wait * 1_000L - 1
            viewModel.closeRecovery()
            viewModel.openRecovery()
            assertEquals("the same deadline", limited, viewModel.recovery.value)
            viewModel.requestRecovery()
            advanceUntilIdle()
            assertEquals(1, twoFactor.recoveryTickets.size)

            elapsed += 1
            viewModel.requestRecovery()
            advanceUntilIdle()
            assertEquals(2, twoFactor.recoveryTickets.size)

            // The wait is this sign-in's, not the next one's.
            viewModel.cancelTwoFactor()
        }
        reachRecovery()
    }

    private val resetApi = object : PasswordResetApi {
        override suspend fun authConfirmPasswordReset(authConfirmPasswordResetRequest: AuthConfirmPasswordResetRequest): PasswordResetConfirmResponse {
            resetAnswer()
            return PasswordResetConfirmResponse("password_reset")
        }

        override suspend fun authRequestPasswordReset(authRequestPasswordResetRequest: AuthRequestPasswordResetRequest) = error("not used")
    }
    private var resetAnswer: suspend () -> Unit = {}
    private val resets = PasswordResetRepository(resetApi, SessionApi(FakeMeApi { me() }), store.signIns)

    @Test
    fun aPasswordResetEndsTheSecondStepAlsoWhileACodeIsOnItsWay() = runTest {
        val gate = CompletableDeferred<Unit>()
        val slowCode = object : app.mobile.api.apis.TwoFactorApi by twoFactor {
            override suspend fun authTwoFactorLogin(authTwoFactorLoginRequest: app.mobile.api.models.AuthTwoFactorLoginRequest): app.mobile.api.models.TokenPair {
                gate.await()
                throw httpError(401, """{"code":"auth.two_factor_invalid"}""")
            }
        }
        val viewModel = authViewModel(repository(slowCode), store, appLinks)
        viewModel.signIn("ada@example.com", "pw")
        viewModel.openRecovery()
        viewModel.requestRecovery()
        viewModel.closeRecovery()
        viewModel.completeTwoFactor("123456")
        assertTrue(viewModel.form.value.busy)

        assertEquals(AuthResult.Success, resets.confirm("t1", "p1", "p1"))
        assertFalse(viewModel.twoFactorPending.value)
        assertEquals(RecoveryState(), viewModel.recovery.value)
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals("the refused code is nobody's news", FormState(), viewModel.form.value)
        assertFalse(viewModel.twoFactorPending.value)
    }

    @Test
    fun aRefusedPasswordResetLeavesTheSecondStep() = runTest {
        reachRecovery()
        resetAnswer = { throw httpError(410) }
        assertEquals(AuthResult.LinkExpired, resets.confirm("t1", "p1", "p1"))
        assertTrue(viewModel.twoFactorPending.value)
        assertTrue(viewModel.recovery.value.open)
    }

    @Test
    fun aSignInAnsweredAfterThePasswordResetOpensNoSecondStep() = runTest {
        val gate = CompletableDeferred<Unit>()
        val slowLogin = object : app.mobile.api.apis.LoginApi {
            override suspend fun authLogin(authLoginRequest: app.mobile.api.models.AuthLoginRequest): app.mobile.api.models.TokenPair {
                gate.await()
                throw ticket("first")
            }
        }
        val slow = AuthRepository(
            store, FakeCurrentUserDao(), slowLogin, FakeRegisterApi(), SessionApi(FakeMeApi { me() }), FakeEmailVerificationApi(),
            SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), twoFactor, FakeEmailLinkApi(), emailLinkSignIn,
            SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
        )
        val viewModel = authViewModel(slow, store, appLinks)
        viewModel.signIn("ada@example.com", "pw")
        resets.confirm("t1", "p1", "p1")
        gate.complete(Unit)
        advanceUntilIdle()
        assertFalse(viewModel.twoFactorPending.value)
        assertEquals(FormState(), viewModel.form.value)

        // The next one, with the new password, is no older ticket.
        viewModel.signIn("ada@example.com", "new")
        advanceUntilIdle()
        assertTrue(viewModel.twoFactorPending.value)
    }

    @Test
    fun aResetThatANewerLinkTookTheScreenFromStillEndsTheSecondStep() = runTest {
        reachRecovery()
        viewModel.requestRecovery()
        val gate = CompletableDeferred<Unit>()
        resetAnswer = { gate.await() }
        val screen = PasswordResetViewModel(appLinks, resets)
        appLinks.offer("https://app.example.com/reset-password#$LINK_TOKEN")
        screen.password = "correct horse battery"
        screen.confirmation = "correct horse battery"
        screen.submit()
        appLinks.offer("https://app.example.com/reset-password#${LINK_TOKEN.reversed()}")
        gate.complete(Unit)
        advanceUntilIdle()

        assertEquals("the newer link's own screen", ResetStep.NewPassword, screen.open.value?.step)
        assertFalse(viewModel.twoFactorPending.value)
        assertEquals(RecoveryState(), viewModel.recovery.value)
    }

    @Test
    fun overTheRealClientTheCallIsPublicAndItsRefusalsAreToldApart() = runBlocking {
        store.save(Tokens("a1", "r1"))
        LoopbackApi().use { server ->
            val configuration = AppConfiguration.Ready(AppEnvironment.DEV, server.url)
            val waits = Collections.synchronizedSet(mutableSetOf<Int>())
            val base = AppModule.baseClient(checkNotNull(AppVersion.parse("1.2.3")), { FakeMobileConfigRepository() }, CoroutineScope(Dispatchers.Unconfined))
                .newBuilder().addNetworkInterceptor { waits += it.readTimeoutMillis(); it.proceed(it.request()) }.build()
            val repository = repository(AppModule.twoFactorApi(AppModule.publicRetrofit(configuration, base)))
            var sent: List<Instant?> = emptyList()
            suspend fun ask(status: Int, body: String): AuthResult {
                server.answer = status to body
                sent = emptyList()
                return repository.requestTwoFactorRecovery("t1") { sent = listOf(it) }
            }

            assertEquals(AuthResult.Success, ask(200, """{"executeAt":"2026-12-24T10:00:00.000Z","later":1}"""))
            assertEquals(listOf<Instant?>(executeAt), sent)
            assertEquals("a time that cannot be read is still a sent letter", AuthResult.Success, ask(200, """{"executeAt":"soon"}"""))
            assertEquals(listOf<Instant?>(null), sent)

            assertEquals(AuthResult.TwoFactorExpired, ask(401, challengeInvalid))
            assertEquals(AuthResult.TwoFactorExpired, ask(401, "{}"))
            assertEquals(AuthResult.RecoveryUnavailable, ask(409, """{"code":"auth.two_factor_recovery_unavailable"}"""))
            assertEquals(AuthResult.RecoveryMailUnavailable, ask(503, """{"code":"service.unavailable"}"""))
            assertEquals(AuthResult.RateLimited(21_600), ask(429, """{"code":"auth.too_many_two_factor_recovery_requests","retryAfterSeconds":21600}"""))
            assertEquals(AuthResult.RecoveryFailed, ask(400, """{"code":"validation.failed"}"""))
            assertEquals("it may have failed after the letter", AuthResult.RecoveryUnconfirmed, ask(500, "<html>"))
            assertEquals(AuthResult.RecoveryUnconfirmed, ask(200, "<html>"))
            assertTrue(sent.isEmpty())

            assertEquals(setOf("/api/auth/login/two-factor/recovery"), server.received.map { it.path }.toSet())
            assertEquals("""{"ticket":"t1"}""", server.received.first().body)
            assertEquals(setOf(null), server.received.map { it.authorization }.toSet())
            assertEquals("the server sends the letter before it answers", setOf(20_000), waits)
            assertEquals("no refresh and no sign-out", Tokens("a1", "r1"), store.tokens.value)
        }
    }

    /** One answer at a time on a loopback socket. */
    private class LoopbackApi : AutoCloseable {
        class Received(val path: String, val authorization: String?, val body: String)

        private val listener = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val url = "http://127.0.0.1:${listener.localPort}"
        val received: MutableList<Received> = Collections.synchronizedList(mutableListOf())

        @Volatile
        var answer: Pair<Int, String> = 404 to "{}"

        init {
            Thread {
                while (!listener.isClosed) {
                    try {
                        listener.accept().use { socket ->
                            val reader = socket.getInputStream().bufferedReader(Charsets.ISO_8859_1)
                            val path = (reader.readLine() ?: return@use).split(' ')[1]
                            val headers = generateSequence { reader.readLine()?.ifEmpty { null } }
                                .associate { it.substringBefore(':').lowercase() to it.substringAfter(':').trim() }
                            val body = String(CharArray(headers["content-length"]?.toInt() ?: 0) { reader.read().toChar() })
                            received += Received(path, headers["authorization"], body)
                            val (status, text) = answer
                            socket.getOutputStream().write(
                                "HTTP/1.1 $status X\r\nContent-Type: application/json\r\nContent-Length: ${text.length}\r\nConnection: close\r\n\r\n$text"
                                    .toByteArray(Charsets.ISO_8859_1),
                            )
                        }
                    } catch (_: IOException) {
                        // The client went away, or the test is over.
                    }
                }
            }.apply { isDaemon = true }.start()
        }

        override fun close() = listener.close()
    }
}
