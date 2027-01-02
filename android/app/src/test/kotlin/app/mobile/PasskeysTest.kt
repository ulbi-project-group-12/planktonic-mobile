package app.mobile

import app.mobile.auth.PasskeySettings
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.first
import app.mobile.di.AppModule
import app.mobile.api.infrastructure.Serializer
import app.mobile.auth.AuthRepository
import app.mobile.auth.AuthResult
import app.mobile.auth.PasskeyApi
import app.mobile.auth.PasskeyFlags
import app.mobile.auth.PasskeyListAnswer
import app.mobile.auth.PasskeyOutcome
import app.mobile.auth.PasskeyPrompt
import app.mobile.auth.PasskeyRepository
import app.mobile.auth.PasskeyStart
import app.mobile.auth.PasskeysFailure
import app.mobile.auth.PasskeysState
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.ui.auth.Notice
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.time.Instant
import kotlin.random.Random
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private const val SEEDS = 100
private const val ONE_PASSKEY =
    """{"passkeys":[{"id":"x","name":"X","createdAt":null,"lastUsedAt":null}],"reauthentication":{"password":false,"code":false}}"""
private const val ATTESTATION = """{"id":"aWQ","rawId":"aWQ","type":"public-key","response":{"clientDataJSON":"Y2Q","attestationObject":"YW8"}}"""

private fun json(text: String) = Json.parseToJsonElement(text) as JsonObject

private fun repository(store: MemoryTokenStore) = AuthRepository(
    store, FakeCurrentUserDao(), FakeLoginApi { error("unused") }, FakeRegisterApi(), SessionApi(FakeMeApi { me(verified = true) }),
    FakeEmailVerificationApi(), SessionApi(FakeEmailVerificationApi()), SessionApi(FakeLogoutApi()), FakeTwoFactorApi(), FakeEmailLinkApi(),
    FakeEmailLinkSignInApi(), SessionApi(FakeUsersApi()), FakeAppLanguage(), emptySet(), store.signIns,
)

/** The account's passkeys (UL-719): what is removed, what the list says after it, and whose it is. */
@OptIn(ExperimentalCoroutinesApi::class)
class PasskeysTest {
    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val server = FakePasskeysServer()
    private val clock = ElapsedClock()
    private val settings = passkeySettings(store, server, clock)
    private val state: PasskeysState get() = settings.state.value
    private val shown get() = state.passkeys?.map { it.id }
    private val passkeys = PasskeyRepository(FakePasskeyApi(), SessionApi(server), store.signIns, store, repository(store), settings)

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private fun remove(id: String, password: String = ACCOUNT_PASSWORD, code: String = APP_CODE) {
        val passkey = state.passkeys!!.single { it.id == id }
        settings.ask(passkey)
        settings.remove(passkey, password, code)
    }

    private suspend fun nextAccount() = store.signIns.change {
        settings.onSignOut()
        store.save(Tokens("b1", "s1"))
    }

    @Test
    fun theListIsAsSent() {
        settings.enter()
        assertEquals(listOf("laptop", "phone"), shown)
        val laptop = state.passkeys!![0]
        assertEquals(Instant.parse("2026-11-02T10:00:00Z"), laptop.createdAt)
        assertEquals(Instant.parse("2026-12-01T09:00:00Z"), laptop.lastUsedAt)
        assertTrue(laptop.synced)
        assertTrue(state.passkeys!![1].neverUsed)
        assertFalse(state.passkeys!![1].synced)
    }

    @Test
    fun aDateThatCannotBeReadAndAMissingFlagKeepTheList() {
        val answer = Serializer.kotlinxSerializationJson.decodeFromString<PasskeyListAnswer>(
            """{"passkeys":[{"id":"a","name":"A","createdAt":"yesterday","lastUsedAt":"2026-13-45"},{"id":"b","name":"B","createdAt":"2026-11-02T10:00:00+02:00","lastUsedAt":null,"backedUp":true,"new":1}],"reauthentication":{"password":false,"code":false,"recentSignIn":true}}""",
        )
        server.rows = answer.passkeys
        settings.enter()
        val (a, b) = state.passkeys!!
        assertNull(a.createdAt)
        assertNull(a.lastUsedAt)
        assertFalse("used, only the day is unreadable", a.neverUsed)
        assertFalse(a.synced)
        assertEquals(Instant.parse("2026-11-02T08:00:00Z"), b.createdAt)
    }

    @Test
    fun removingSendsOnlyTheNamedProofAndNeverNull() {
        val cases = listOf(
            PasskeyFlags(password = true, code = false) to """{"password":"$ACCOUNT_PASSWORD"}""",
            PasskeyFlags(password = false, code = true) to """{"code":"$APP_CODE"}""",
            PasskeyFlags(password = true, code = true) to """{"password":"$ACCOUNT_PASSWORD","code":"$APP_CODE"}""",
            PasskeyFlags(password = false, code = false) to "{}",
        )
        server.recent = true
        for ((flags, body) in cases) {
            server.flags = flags
            server.rows = listOf(passkey("one"))
            server.bodies.clear()
            settings.enter()
            settings.reload()
            remove("one", code = " 123 456 ")
            assertEquals(json(body), server.bodies.single())
            assertEquals(emptyList<String>(), shown)
        }
    }

    @Test
    fun removingReloadsTheListAndSaysSo() {
        settings.enter()
        remove("laptop")
        assertEquals(listOf("phone"), shown)
        assertEquals(2, server.sent("list"))
        assertEquals("Laptop", state.gone?.name)
        assertTrue(state.gone!!.removed)
        assertNull(state.question)
        assertNull(state.removing)
    }

    @Test
    fun aPasskeyThatIsAlreadyGoneCountsAsRemoved() {
        settings.enter()
        server.rows = server.rows.drop(1)
        remove("laptop")
        assertTrue(state.gone!!.removed)
        assertEquals(listOf("phone"), shown)
        assertNull(state.failure)
    }

    @Test
    fun another404IsAFailureAndKeepsIt() {
        settings.enter()
        server.before = { if (it == "delete") throw httpError(404) }
        remove("laptop")
        assertNull(state.gone)
        assertEquals(PasskeysFailure.GENERAL, state.failure)
        assertEquals(listOf("laptop", "phone"), shown)
    }

    @Test
    fun aRefusedProofKeepsThePasskeyAndSaysWhy() {
        settings.enter()
        remove("laptop", password = "wrong")
        assertEquals(PasskeysFailure.WRONG_PASSWORD, state.failure)
        assertEquals("laptop", state.question?.id)
        assertNull(state.gone)
        assertNull(state.removing)

        server.flags = PasskeyFlags(password = false, code = true)
        settings.remove(state.question!!, ACCOUNT_PASSWORD, "000000")
        assertEquals("the flags of the last read name the body", PasskeysFailure.WRONG_CODE, state.failure)
        settings.dismissQuestion()

        server.flags = PasskeyFlags(password = false, code = false)
        settings.reload()
        remove("laptop")
        assertEquals(PasskeysFailure.SIGN_IN_AGAIN, state.failure)
        assertEquals(listOf("laptop", "phone"), shown)
    }

    @Test
    fun aRefusedProofReadsWhatIsAskedForAgain() {
        settings.enter()
        server.flags = PasskeyFlags(password = true, code = true)
        remove("laptop")
        assertEquals(PasskeyFlags(password = true, code = true), state.proof)
    }

    @Test
    fun whatTheAccountIsNotAskedForIsNotSentAndAMissingAnswerSendsNothing() {
        settings.enter()
        remove("laptop", password = "")
        server.flags = PasskeyFlags(password = false, code = true)
        settings.reload()
        settings.remove(state.question!!, "", "12")
        assertEquals(0, server.sent("delete"))
    }

    @Test
    fun anUnclearAnswerNeverSaysRemovedAndIsNotRepeated() {
        for (lost in listOf(SocketTimeoutException(), httpError(500), httpError(408), SerializationException("a Wi-Fi page"))) {
            server.rows = listOf(passkey("one"), passkey("two"))
            server.requests.clear()
            server.before = { if (it == "delete") throw lost }
            settings.enter()
            settings.reload()
            remove("one")
            assertEquals("$lost", 1, server.sent("delete"))
            assertNull("$lost", state.gone)
            assertEquals("$lost", "one", state.unconfirmed?.id)
            assertNull("$lost", state.question)
            assertEquals("$lost", listOf("one", "two"), shown)
            server.before = {}
            settings.reload()
            assertNull("$lost: the list told it", state.unconfirmed)
        }
    }

    @Test
    fun anUnclearAnswerThatTheListShowsToHaveWorkedSaysOnlyThatItIsGone() {
        settings.enter()
        server.after = { if (it == "delete") throw SocketTimeoutException() }
        remove("laptop")
        assertEquals(listOf("phone"), shown)
        assertFalse(state.gone!!.removed)
        assertNull(state.unconfirmed)
    }

    @Test
    fun aReadThatFailsAfterAnUnclearAnswerKeepsTheQuestionOpenUntilOneSucceeds() {
        settings.enter()
        server.after = { if (it == "delete") throw httpError(502) }
        server.before = { if (it == "list") throw IOException() }
        remove("laptop")
        assertEquals("laptop", state.unconfirmed?.id)
        assertNull(state.gone)
        server.before = {}
        settings.reload()
        assertNull(state.unconfirmed)
        assertEquals("Laptop", state.gone?.name)
    }

    @Test
    fun aNewerReadThatSettlesFirstTellsThatThePasskeyIsGone() {
        settings.enter()
        val late = CompletableDeferred<Unit>()
        server.after = { if (it == "delete") throw SocketTimeoutException() }
        server.before = { if (it == "list") late.await() }
        remove("laptop")
        server.before = {}
        settings.addEnded()
        late.complete(Unit)
        assertNull(state.unconfirmed)
        assertEquals("Laptop", state.gone?.name)
        assertFalse(state.gone!!.removed)
    }

    @Test
    fun aReadThatSupersedesTheRemovalsOwnLeavesNoStaleDoubt() {
        settings.enter()
        val held = CompletableDeferred<Unit>()
        var reads = 0
        server.after = {
            if (it == "delete") throw SocketTimeoutException()
            if (it == "list" && reads++ == 0) held.await()
        }
        remove("laptop")
        settings.addEnded()
        held.complete(Unit)
        assertNull(state.unconfirmed)
    }

    @Test
    fun aListAskedBeforeTheRemovalDoesNotTellThatThePasskeyIsGone() {
        settings.enter()
        server.rows = server.rows.drop(1)
        val old = state.passkeys!![0]
        settings.reload()
        server.rows = listOf(passkey("laptop", "Laptop")) + server.rows
        server.before = {
            if (it == "delete") throw SocketTimeoutException()
            if (it == "list") throw IOException()
        }
        settings.ask(old)
        settings.remove(old, ACCOUNT_PASSWORD, "")
        assertEquals("laptop", state.unconfirmed?.id)
        assertNull(state.gone)
    }

    @Test
    fun aPromptThatGivesNothingToSendStillReadsTheListOnce() = runTest {
        settings.enter()
        for (outcome in listOf(PasskeyOutcome.Cancelled, PasskeyOutcome.Failed("x"), PasskeyOutcome.Answered("not json"))) {
            server.requests.clear()
            server.rows = server.rows + passkey("elsewhere${outcome.hashCode()}")
            val result = passkeys.register(outcome)
            assertEquals("$outcome", if (outcome == PasskeyOutcome.Cancelled) AuthResult.PasskeyCancelled else AuthResult.PasskeyUnavailable, result)
            assertEquals("$outcome", listOf("list"), server.requests)
            assertEquals("$outcome", server.rows.map { it.id }, shown)
        }
    }

    @Test
    fun aRefusalThatComesAfterTheScreenWasLeftIsStillWaitedOutAndShowsNothing() = runTest {
        val viewModel = viewModel()
        settings.enter()
        val first = CompletableDeferred<Unit>()
        server.before = {
            if (it == "options") {
                first.await()
                throw refusal(429, "auth.too_many_two_factor_attempts", 900)
            }
        }
        viewModel.addPasskey("p", "")
        viewModel.leaveAddPasskey()
        settings.leave()
        val second = CompletableDeferred<Unit>()
        server.before = { if (it == "options") second.await() }
        viewModel.addPasskey(ACCOUNT_PASSWORD, "")
        first.complete(Unit)
        advanceUntilIdle()
        assertEquals(clock.elapsed + 900_000, state.addRetryAt)
        assertTrue("the newer attempt is still out", viewModel.addPasskeyForm.value.busy)
        assertNull(viewModel.addPasskeyForm.value.result)
        second.complete(Unit)
        advanceUntilIdle()
        assertTrue(viewModel.passkeyPrompt.value is PasskeyPrompt.Create)
    }

    @Test
    fun aSignOutCancelsAlsoTheRequestsOfAVisitThatWasLeft() = runTest {
        store.save(Tokens("a1", "r1"))
        val viewModel = viewModel()
        var cancelled = 0
        server.before = {
            if (it == "options") {
                try {
                    awaitCancellation()
                } catch (e: CancellationException) {
                    cancelled += 1
                    throw e
                }
            }
        }
        viewModel.addPasskey("p", "")
        viewModel.leaveAddPasskey()
        viewModel.addPasskey("p", "")
        advanceUntilIdle()
        assertEquals("leaving ends no request", 0, cancelled)
        viewModel.signOut()
        advanceUntilIdle()
        assertEquals(2, cancelled)
    }

    @Test
    fun aRefusalOfTheNewPasskeyItselfIsWaitedOut() = runTest {
        settings.enter()
        server.before = { if (it == "register") throw refusal(429, "auth.too_many_two_factor_attempts", 60) }
        assertEquals(AuthResult.RateLimited(60), passkeys.register(PasskeyOutcome.Answered("""{"id":"aWQ"}""")))
        assertEquals(clock.elapsed + 60_000, state.addRetryAt)
        assertEquals(clock.elapsed + 60_000, state.removeRetryAt)
    }

    @Test
    fun removalIsSentOnceThroughOkHttp() {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        RepeatingServer(store, repeated = "POST") { ONE_PASSKEY }.use { server ->
            val settings = PasskeySettings(AppModule.passkeyApi(server.regular), AppModule.singleShotPasskeyApi(server.singleShot), store.signIns, ElapsedClock(), CoroutineScope(Dispatchers.Unconfined))
            fun await(wanted: (PasskeysState) -> Boolean) = runBlocking { withTimeout(10_000) { settings.state.first(wanted) } }
            settings.enter()
            await { it.passkeys != null }
            settings.ask(settings.state.value.passkeys!![0])
            // The thread of the answer may still hold the sign-in lock, and the question waits for it.
            settings.remove(await { it.question != null }.question!!, "", "")
            val end = await { it.removing == null && it.question == null }
            assertEquals("x", end.unconfirmed?.id)
            assertEquals(1, server.requests.count { it.startsWith("POST") })
        }
    }

    @Test
    fun addingIsSentOnceThroughOkHttp() {
        val store = MemoryTokenStore(Tokens("a1", "r1"))
        RepeatingServer(store, repeated = "POST") { ONE_PASSKEY }.use { server ->
            val api = AppModule.singleShotPasskeyApi(server.singleShot)
            val settings = PasskeySettings(AppModule.passkeyApi(server.regular), api, store.signIns, ElapsedClock(), CoroutineScope(Dispatchers.Unconfined))
            val passkeys = PasskeyRepository(FakePasskeyApi(), api, store.signIns, store, repository(store), settings)
            fun posts() = server.requests.count { it.startsWith("POST") }
            runBlocking { withTimeout(20_000) { passkeys.registrationOptions("p", "123456") } }
            assertEquals(1, posts())
            val result = runBlocking { withTimeout(20_000) { passkeys.register(PasskeyOutcome.Answered("""{"id":"aWQ"}""")) } }
            assertEquals(2, posts())
            assertEquals(AuthResult.PasskeyUnconfirmed, result)
        }
    }

    @Test
    fun aRequestThatNeverLeftIsAFailureOfTheDialog() {
        settings.enter()
        server.before = { if (it == "delete") throw UnknownHostException() }
        remove("laptop")
        assertEquals(PasskeysFailure.OFFLINE, state.failure)
        assertNull(state.unconfirmed)
        assertEquals(1, server.sent("list"))
    }

    @Test
    fun aListAskedBeforeTheAnswerNeverBringsARemovedPasskeyBack() {
        settings.enter()
        val old = CompletableDeferred<Unit>()
        server.after = { if (it == "list") old.await() }
        settings.reload()
        server.after = {}
        server.before = { if (it == "list") throw IOException() }
        remove("laptop")
        old.complete(Unit)
        assertEquals(listOf("phone"), shown)
    }

    /** The old read is waiting for the lock when the removal's answer lets go of it, before the next read is asked. */
    @Test
    fun aListThatComesInRightAfterTheAnswerDoesNotBringItBackEvenForAMoment() {
        settings.enter()
        val old = CompletableDeferred<Unit>()
        server.after = { if (it == "list") old.await() }
        settings.reload()
        server.after = {}
        val seen = mutableListOf<PasskeysState>()
        val watching = CoroutineScope(Dispatchers.Unconfined).launch {
            settings.state.collect {
                seen += it
                if (it.gone != null) old.complete(Unit)
            }
        }
        remove("laptop")
        watching.cancel()
        assertTrue(old.isCompleted)
        assertTrue(seen.dropWhile { it.gone == null }.none { state -> state.passkeys.orEmpty().any { it.id == "laptop" } })
    }

    @Test
    fun aSecondTapSendsNothing() {
        settings.enter()
        val gate = CompletableDeferred<Unit>()
        server.before = { if (it == "delete") gate.await() }
        remove("laptop")
        settings.remove(state.question!!, ACCOUNT_PASSWORD, "")
        gate.complete(Unit)
        assertEquals(1, server.sent("delete"))
    }

    @Test
    fun aWaitHoldsOverAClosedDialogAndAnotherVisit() {
        settings.enter()
        server.before = { if (it == "delete") throw refusal(429, "auth.too_many_two_factor_attempts", 900) }
        remove("laptop")
        assertEquals(PasskeysFailure.RATE_LIMITED, state.failure)
        val until = clock.elapsed + 900_000
        assertEquals(until, state.removeRetryAt)
        assertEquals("adding counts in the same budget", until, state.addRetryAt)
        settings.dismissQuestion()
        settings.leave()
        settings.enter()
        assertEquals(until, state.removeRetryAt)
        remove("laptop")
        assertEquals("nothing is sent during the wait", 1, server.sent("delete"))
        clock.elapsed = until
        server.before = {}
        remove("laptop")
        assertEquals(listOf("phone"), shown)
    }

    @Test
    fun aWaitNamedWhileTheScreenWasLeftStillHoldsAndALaterShorterOneShortensNothing() = runTest {
        settings.enter()
        val gate = CompletableDeferred<Unit>()
        server.before = {
            if (it == "delete") {
                gate.await()
                throw refusal(429, "auth.too_many_two_factor_attempts", 60)
            }
        }
        remove("laptop")
        settings.leave()
        store.signIns.bound { settings.addRefused(this, 900_000, shared = true) }
        gate.complete(Unit)
        assertEquals(clock.elapsed + 900_000, state.removeRetryAt)
        assertNull(state.failure)
        assertNull(state.removing)
    }

    @Test
    fun whatComesOfARemovalIsNoNewsForTheNextVisit() {
        settings.enter()
        val gate = CompletableDeferred<Unit>()
        server.before = { if (it == "delete") gate.await() }
        remove("laptop")
        settings.leave()
        assertNull("the next visit starts without the old list", shown)
        settings.enter()
        assertEquals("one removal at a time, also over two visits", "laptop", state.removing)
        gate.complete(Unit)
        assertEquals(listOf("phone"), shown)
        assertNull(state.gone)
        assertNull(state.removing)
    }

    @Test
    fun aListRefusedShowsNothingOfTheAccountUntilARead() {
        settings.enter()
        server.before = { if (it == "list") throw httpError(403) }
        settings.reload()
        assertNull(shown)
        assertNull(state.proof)
        assertEquals(PasskeysFailure.GENERAL, state.loadFailure)
        server.before = {}
        settings.reload()
        assertEquals(listOf("laptop", "phone"), shown)
    }

    @Test
    fun aSignOutEmptiesTheListAndLateAnswersOfTheLastAccountChangeNothing() = runTest {
        settings.enter()
        val answer = CompletableDeferred<Unit>()
        server.before = {
            if (it == "delete") {
                answer.await()
                throw refusal(429, "auth.too_many_two_factor_attempts", 900)
            }
        }
        remove("laptop")
        val list = CompletableDeferred<Unit>()
        server.after = { if (it == "list") list.await() }
        settings.leave()
        settings.enter()
        nextAccount()
        assertEquals(PasskeysState(), state)

        server.after = {}
        server.rows = listOf(passkey("bobs"))
        settings.enter()
        val before = state
        val lists = server.sent("list")
        answer.complete(Unit)
        list.complete(Unit)
        assertEquals(before, state)
        assertEquals(lists, server.sent("list"))
    }

    @Test
    fun anAddedPasskeyIsReadAtOnceAndAnOlderReadDoesNotHideIt() = runTest {
        settings.enter()
        val old = CompletableDeferred<Unit>()
        server.after = { if (it == "list") old.await() }
        settings.reload()
        server.after = {}
        assertEquals(AuthResult.Success, passkeys.register(PasskeyOutcome.Answered(ATTESTATION)))
        old.complete(Unit)
        assertEquals(listOf("laptop", "phone", "new1"), shown)
    }

    @Test
    fun aLostAnswerToANewPasskeySaysSoAndReadsTheList() = runTest {
        for (lost in listOf(SocketTimeoutException(), httpError(500), SerializationException("a Wi-Fi page"))) {
            settings.enter()
            server.requests.clear()
            server.after = { if (it == "register") throw lost }
            assertEquals("$lost", AuthResult.PasskeyUnconfirmed, passkeys.register(PasskeyOutcome.Answered(ATTESTATION)))
            assertEquals("$lost", 1, server.sent("register"))
            assertEquals("$lost", server.rows.map { it.id }, shown)
        }
        server.after = {}
        server.before = { if (it == "register") throw UnknownHostException() }
        assertEquals(AuthResult.Offline, passkeys.register(PasskeyOutcome.Answered(ATTESTATION)))
        server.before = { if (it == "register") throw refusal(503, "auth.passkeys_unavailable") }
        assertEquals(AuthResult.PasskeyUnavailable, passkeys.register(PasskeyOutcome.Answered(ATTESTATION)))
    }

    @Test
    fun addingToldToSignInAgainSaysSo() = runTest {
        server.flags = PasskeyFlags(password = false, code = false)
        assertEquals(PasskeyStart.Failed(AuthResult.PasskeyNeedsSignIn), passkeys.registrationOptions("", ""))
    }

    @Test
    fun aWaitOfAddingHoldsRemovalOnlyWhenTheyShareIt() = runTest {
        settings.enter()
        server.before = { if (it == "options") throw refusal(429, "auth.too_many_passkey_requests", 600) }
        assertEquals(PasskeyStart.Failed(AuthResult.RateLimited(600)), passkeys.registrationOptions("p", ""))
        assertEquals(clock.elapsed + 600_000, state.addRetryAt)
        assertNull(state.removeRetryAt)

        server.before = { if (it == "options") throw refusal(429, "auth.too_many_two_factor_attempts", 900) }
        passkeys.registrationOptions("p", "")
        assertEquals(clock.elapsed + 900_000, state.addRetryAt)
        assertEquals(clock.elapsed + 900_000, state.removeRetryAt)
    }

    private fun viewModel() = authViewModel(repository(store), store, passkeys = passkeys)

    @Test
    fun leavingTheScreenDropsAPromptOnItsWayButNotAPasskeyOnItsWay() = runTest {
        val viewModel = viewModel()
        val options = CompletableDeferred<Unit>()
        server.flags = PasskeyFlags(password = false, code = false)
        server.recent = true
        server.before = { if (it == "options") options.await() }
        viewModel.addPasskey("", "")
        viewModel.leaveAddPasskey()
        options.complete(Unit)
        advanceUntilIdle()
        assertNull(viewModel.passkeyPrompt.value)
        assertFalse(viewModel.addPasskeyForm.value.busy)

        server.before = {}
        viewModel.addPasskey("", "")
        advanceUntilIdle()
        assertTrue(viewModel.passkeyPrompt.value is PasskeyPrompt.Create)
        viewModel.leaveAddPasskey()
        assertNull("no prompt over another screen", viewModel.passkeyPrompt.value)

        viewModel.addPasskey("", "")
        advanceUntilIdle()
        val registered = CompletableDeferred<Unit>()
        server.before = { if (it == "register") registered.await() }
        viewModel.onPasskeyAnswered(PasskeyOutcome.Answered(ATTESTATION))
        viewModel.leaveAddPasskey()
        assertTrue(viewModel.addPasskeyForm.value.busy)
        registered.complete(Unit)
        advanceUntilIdle()
        assertEquals(Notice.PASSKEY_ADDED, viewModel.notice.value)
        assertFalse(viewModel.addPasskeyForm.value.busy)
        viewModel.leaveAddPasskey()
        assertNull(viewModel.notice.value)
    }

    @Test
    fun whateverTheOrderNoRemovedPasskeyComesBackAndTheEndIsTrue() = runTest {
        repeat(SEEDS) { seed ->
            val random = Random(seed)
            val say = "seed $seed"
            val store = MemoryTokenStore(Tokens("a1", "r1"))
            val server = FakePasskeysServer(passkey("a0"), passkey("b0"), passkey("c0"))
            server.flags = PasskeyFlags(password = true, code = false)
            val removed = mutableSetOf<String>()
            val api = object : PasskeyApi by server {
                override suspend fun delete(id: String, body: JsonObject) = server.delete(id, body).also { removed += id }
            }
            val clock = ElapsedClock()
            val settings = passkeySettings(store, api, clock)
            val adding = PasskeyRepository(FakePasskeyApi(), SessionApi(api), store.signIns, store, repository(store), settings)
            val held = mutableListOf<CompletableDeferred<Unit>>()
            val step: suspend (String) -> Unit = {
                if (random.nextInt(3) > 0) CompletableDeferred<Unit>().also(held::add).await()
                when (random.nextInt(9)) {
                    0 -> throw SocketTimeoutException()
                    1 -> throw httpError(listOf(400, 403, 429, 500).random(random))
                }
            }
            server.before = step
            server.after = step
            var account = 0
            repeat(50) {
                val now = settings.state.value
                when (random.nextInt(14)) {
                    0 -> settings.enter()
                    1 -> if (random.nextInt(3) == 0) settings.leave()
                    2 -> settings.reload()
                    3 -> settings.onReturned()
                    4, 5 -> now.passkeys?.randomOrNull(random)?.let(settings::ask)
                    6, 7 -> now.question?.let { settings.remove(it, if (random.nextInt(4) == 0) "wrong" else ACCOUNT_PASSWORD, "") }
                    8 -> settings.dismissQuestion()
                    9 -> CoroutineScope(Dispatchers.Unconfined).launch { adding.register(PasskeyOutcome.Answered(ATTESTATION)) }
                    10 -> clock.elapsed += 120_000
                    11 -> if (random.nextInt(4) == 0) {
                        account += 1
                        store.signIns.change {
                            settings.onSignOut()
                            store.save(Tokens("a$account", "r$account"))
                        }
                        server.rows = listOf(passkey("a$account"), passkey("b$account"), passkey("c$account"))
                    }
                    else -> if (held.isNotEmpty()) held.removeAt(random.nextInt(held.size)).complete(Unit)
                }
                val after = settings.state.value
                val ids = after.passkeys.orEmpty().map { it.id }
                assertTrue("$say: $ids shows what was removed, $removed", ids.none { it in removed })
                assertTrue("$say: only this account's", ids.none { account > 0 && it in (0 until account).flatMap { n -> listOf("a$n", "b$n", "c$n") } })
                after.gone?.let { gone -> assertTrue("$say: gone and shown", ids.none { it == gone.name }) }
                after.gone?.takeIf { it.removed }?.let { gone -> assertTrue("$say: said removed", server.rows.none { it.id == gone.name }) }
            }
            server.before = {}
            server.after = {}
            while (held.isNotEmpty()) held.removeAt(random.nextInt(held.size)).complete(Unit)
            settings.enter()
            settings.reload()
            val end = settings.state.value
            assertEquals(say, server.rows.map { it.id }, end.passkeys?.map { it.id })
            assertNull(say, end.removing)
            assertNull(say, end.unconfirmed)
            assertFalse(say, end.loading)
        }
    }
}
