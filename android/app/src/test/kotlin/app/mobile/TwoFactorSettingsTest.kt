package app.mobile

import app.mobile.auth.AccountCleanup
import app.mobile.auth.MissingCodes
import app.mobile.auth.Reauthentication
import app.mobile.auth.SetupStep
import app.mobile.auth.Tokens
import app.mobile.auth.TwoFactorFailure
import app.mobile.auth.TwoFactorQuestion
import app.mobile.auth.TwoFactorSettings
import app.mobile.auth.TwoFactorState
import app.mobile.auth.TwoFactorStatus
import app.mobile.auth.TwoFactorTask
import app.mobile.auth.twoFactorCodeOf
import app.mobile.di.AppModule
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Two-factor authentication (UL-717): the setup, turning it off, new codes, and what a lost answer leaves behind. */
class TwoFactorSettingsTest {
    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val server = FakeSecurityServer()
    private val clock = ElapsedClock()
    private val sessions = FakeSessionsApi()
    private val devices = deviceSessions(store, sessions)
    private val two = twoFactorSettings(store, server, clock, devices)
    private val state: TwoFactorState get() = two.state.value

    private fun toCode() {
        server.recent = true
        two.enter()
        two.openSetup()
        two.start()
        two.connected()
        assertEquals(SetupStep.VERIFY, state.step)
    }

    private fun on() {
        server.turnOn()
        two.enter()
    }

    private fun answer(question: TwoFactorQuestion, password: String = ACCOUNT_PASSWORD, code: String = APP_CODE) {
        two.ask(question)
        two.answer(question, password, code)
    }

    private suspend fun nextAccount() = store.signIns.change {
        two.onSignOut()
        store.save(Tokens("b1", "s1"))
    }

    /** The answer of [request] is lost, after its effect or before it. */
    private fun lose(request: String, done: Boolean) {
        val lost: suspend (String) -> Unit = { if (it == request) throw SocketTimeoutException() }
        if (done) server.after = lost else server.before = lost
    }

    private fun loseNothing() {
        server.before = {}
        server.after = {}
    }

    @Test
    fun theStatusShowsWhetherItIsOnAndHowManyCodesAreLeft() {
        on()
        assertEquals(TwoFactorStatus(true, 10), state.status)
        server.enabled = false
        server.codes = emptyList()
        two.onReturned()
        assertEquals(TwoFactorStatus(false, 0), state.status)
    }

    @Test
    fun theSetupAsksForAProofOnceAndEndsWithTheCodes() {
        devices.enter()
        val lists = sessions.lists
        two.enter()
        two.openSetup()
        two.start()
        assertNotNull(two.reauthentication.state.value)
        assertNull(state.key)
        two.reauthentication.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals(SetupStep.CONNECT, state.step)
        assertEquals(server.pending, state.key!!.secret)
        assertEquals(2, server.sent("setup"))

        two.connected()
        two.confirm(APP_CODE)
        assertEquals(server.codes, state.codes!!.codes)
        assertTrue(state.codes!!.turnedOn)
        assertNull("the key goes with the setup", state.key)
        assertNull(state.step)
        assertEquals(TwoFactorStatus(true, 10), state.status)
        assertEquals("the others were signed out", lists + 1, sessions.lists)
        two.closeCodes()
        assertNull(state.codes)
        assertNull(state.missing)
    }

    @Test
    fun aWindowThatEndedMeanwhileIsAskedForAgainAtTheCode() {
        toCode()
        server.recent = false
        two.confirm(APP_CODE)
        two.reauthentication.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals(server.codes, state.codes!!.codes)
    }

    @Test
    fun aRefusalRightAfterTheProofIsAFailure() {
        two.enter()
        two.openSetup()
        server.before = { if (it == "setup") throw refusal(403, "auth.reauth_required") }
        two.start()
        two.reauthentication.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals(TwoFactorFailure.NOT_CONFIRMED, state.failure)
        assertEquals(2, server.sent("setup"))
        assertNull(state.task)
    }

    @Test
    fun aDeclinedProofLeavesTheStepAsItWas() {
        two.enter()
        two.openSetup()
        two.start()
        two.reauthentication.cancel()
        assertEquals(SetupStep.INTRO, state.step)
        assertNull(state.failure)
        assertNull(state.task)
    }

    @Test
    fun aWrongCodeKeepsTheKeyAndAllowsAnotherOne() {
        toCode()
        val key = state.key
        two.confirm("000000")
        assertEquals(TwoFactorFailure.WRONG_CODE, state.failure)
        assertEquals(SetupStep.VERIFY, state.step)
        two.back()
        assertEquals(SetupStep.CONNECT, state.step)
        assertEquals(key, state.key)
        two.back()
        two.start()
        assertEquals("the same key, without a request", key, state.key)
        assertEquals(1, server.sent("setup"))
        two.connected()
        two.confirm(APP_CODE)
        assertNotNull(state.codes)
    }

    @Test
    fun anExpiredSetupStartsAgainWithANewKey() {
        for (code in listOf("auth.two_factor_setup_expired", "auth.two_factor_setup_not_started")) {
            toCode()
            val key = state.key!!.secret
            server.before = { if (it == "confirm") throw refusal(409, code) }
            two.confirm(APP_CODE)
            assertEquals(TwoFactorFailure.SETUP_EXPIRED, state.failure)
            assertEquals(SetupStep.INTRO, state.step)
            assertNull(state.key)
            loseNothing()
            two.start()
            assertTrue(state.key!!.secret != key)
            two.leave()
        }
    }

    @Test
    fun anAccountWithoutAPasswordIsToldAndNotAskedForAProof() {
        server.hasPassword = false
        two.enter()
        two.openSetup()
        two.start()
        assertEquals(TwoFactorFailure.PASSWORD_REQUIRED, state.failure)
        assertNull(two.reauthentication.state.value)
    }

    @Test
    fun turningItOffTakesThePasswordAndACode() {
        on()
        answer(TwoFactorQuestion.TURN_OFF, password = "wrong")
        assertEquals(TwoFactorFailure.WRONG_PASSWORD, state.failure)
        two.answer(TwoFactorQuestion.TURN_OFF, ACCOUNT_PASSWORD, "000000")
        assertEquals(TwoFactorFailure.WRONG_CODE, state.failure)
        assertEquals("still on", TwoFactorStatus(true, 10), state.status)
        assertEquals("the dialog stays", TwoFactorQuestion.TURN_OFF, state.question)

        two.answer(TwoFactorQuestion.TURN_OFF, ACCOUNT_PASSWORD, server.codes.first())
        assertEquals(TwoFactorStatus(false, 0), state.status)
        assertNull(state.question)
        assertTrue(state.turnedOff)
    }

    @Test
    fun newCodesReplaceTheOldOnes() {
        on()
        val old = server.codes
        answer(TwoFactorQuestion.NEW_CODES)
        assertEquals(server.codes, state.codes!!.codes)
        assertTrue(old != state.codes!!.codes)
        assertFalse(state.codes!!.turnedOn)
        assertNull(state.question)
        two.ask(TwoFactorQuestion.TURN_OFF)
        assertNull("the codes are closed first", state.question)
        server.enabled = false
        two.reload()
        two.openSetup()
        assertNull(state.step)
        two.closeCodes()
        two.openSetup()
        assertEquals(SetupStep.INTRO, state.step)
    }

    @Test
    fun anAdministratorCannotTurnItOff() {
        on()
        server.admin = true
        answer(TwoFactorQuestion.TURN_OFF)
        assertEquals(TwoFactorFailure.LOCKED, state.failure)
        assertNull(state.question)
        assertTrue(state.status!!.enabled)
        two.ask(TwoFactorQuestion.NEW_CODES)
        assertNull("no old news", state.failure)
    }

    @Test
    fun aRateLimitIsWaitedOutAlsoOverAClosedDialogAndAVisit() {
        on()
        server.before = { if (it == "disable") throw refusal(429, "auth.too_many_two_factor_attempts", 900) }
        answer(TwoFactorQuestion.TURN_OFF)
        assertEquals(TwoFactorFailure.RATE_LIMITED, state.failure)
        assertEquals(clock.elapsed + 900_000, state.manageRetryAt)
        assertNull("the setup has a limit of its own", state.setupRetryAt)
        loseNothing()
        two.leave()
        two.enter()
        answer(TwoFactorQuestion.NEW_CODES)
        assertEquals(0, server.sent("codes"))
        clock.elapsed += 900_000
        two.answer(TwoFactorQuestion.NEW_CODES, ACCOUNT_PASSWORD, APP_CODE)
        assertNotNull(state.codes)
    }

    @Test
    fun theSetupsRateLimitIsWaitedOut() {
        toCode()
        server.before = { if (it == "confirm") throw refusal(429, "auth.too_many_two_factor_attempts", 30) }
        two.confirm("000000")
        assertEquals(TwoFactorFailure.RATE_LIMITED, state.failure)
        two.confirm(APP_CODE)
        assertEquals(1, server.sent("confirm"))
        assertEquals(clock.elapsed + 30_000, state.setupRetryAt)
    }

    @Test
    fun aLostAnswerToTheCodeLeadsToNewCodes() {
        toCode()
        lose("confirm", done = true)
        two.confirm(APP_CODE)
        assertEquals(MissingCodes.TURNED_ON, state.missing)
        assertEquals(TwoFactorStatus(true, 10), state.status)
        assertNull(state.step)
        assertNull(state.key)
        assertNull(state.failure)
        assertEquals(1, server.sent("confirm"))

        two.leave()
        two.enter()
        assertEquals("until it is settled", MissingCodes.TURNED_ON, state.missing)
        answer(TwoFactorQuestion.NEW_CODES)
        assertNull(state.missing)
        assertEquals(server.codes, state.codes!!.codes)
    }

    @Test
    fun aCodeThatNeverArrivedCanBeSentAgain() {
        toCode()
        lose("confirm", done = false)
        two.confirm(APP_CODE)
        assertEquals(TwoFactorFailure.OFFLINE, state.failure)
        assertEquals(SetupStep.VERIFY, state.step)
        loseNothing()
        two.confirm(APP_CODE)
        assertNotNull(state.codes)
        assertNull(state.missing)
    }

    @Test
    fun withoutAnAnswerAndAStatusItIsNotClearUntilAReadTells() {
        toCode()
        server.after = { throw IOException() }
        two.confirm(APP_CODE)
        assertEquals(TwoFactorFailure.UNCONFIRMED, state.failure)
        assertEquals(SetupStep.VERIFY, state.step)
        assertNull(state.missing)
        loseNothing()
        two.reload()
        assertEquals(MissingCodes.TURNED_ON, state.missing)
        assertNull(state.step)
    }

    @Test
    fun aLostAnswerIsRememberedWhenTheSetupIsClosed() {
        toCode()
        server.after = { throw IOException() }
        two.confirm(APP_CODE)
        two.leave()
        loseNothing()
        two.enter()
        assertEquals(MissingCodes.TURNED_ON, state.missing)
    }

    @Test
    fun aCodeSentAgainAfterALostAnswerThatHadWorkedLeadsToNewCodes() {
        toCode()
        server.after = { throw IOException() }
        two.confirm(APP_CODE)
        loseNothing()
        server.before = { if (it == "status") throw IOException() }
        two.confirm(APP_CODE)
        assertEquals("the server says already on", MissingCodes.TURNED_ON, state.missing)
        assertTrue(state.status!!.enabled)
        assertNull(state.step)
        loseNothing()
        two.reload()
        assertEquals(10, state.status!!.codesLeft)
    }

    @Test
    fun turnedOnElsewhereTheCountOfCodesIsReadAfterTheRefusal() {
        toCode()
        server.turnOn()
        two.confirm(APP_CODE)
        assertEquals(TwoFactorStatus(true, 10), state.status)
        assertEquals(MissingCodes.TURNED_ON, state.missing)
    }

    @Test
    fun aRefusalAfterTheScreenWasLeftDoesNotKeepTheKey() {
        toCode()
        val gate = CompletableDeferred<Unit>()
        server.before = { if (it == "confirm") gate.await() }
        two.confirm("000000")
        two.leave()
        assertNotNull("the answer may still bring the codes", state.key)
        gate.complete(Unit)
        assertEquals(TwoFactorState(), state)
    }

    @Test
    fun enteringTwiceReadsOnce() {
        two.enter()
        two.enter()
        assertEquals(1, server.sent("status"))
    }

    /** The lost request may still be on its way: a second one that never left settles nothing. */
    @Test
    fun aLostAnswerStaysRememberedOverAnotherTryThatFailed() {
        toCode()
        lose("confirm", done = false)
        two.confirm(APP_CODE)
        server.before = { if (it == "confirm") throw UnknownHostException() }
        two.confirm(APP_CODE)
        two.leave()
        loseNothing()
        server.turnOn()
        two.enter()
        assertEquals(MissingCodes.TURNED_ON, state.missing)
    }

    /** A declined proof brings no answer, so it cannot settle the one that was lost before. */
    @Test
    fun aLostAnswerStaysRememberedOverADeclinedProof() {
        for (leaves in listOf(true, false)) {
            server.enabled = false
            toCode()
            server.after = { throw IOException() }
            two.confirm(APP_CODE)
            assertEquals(TwoFactorFailure.UNCONFIRMED, state.failure)
            loseNothing()
            server.recent = false
            // The server asks for the proof first.
            two.confirm(APP_CODE)
            assertNotNull(two.reauthentication.state.value)
            if (!leaves) two.reauthentication.cancel()
            two.leave()
            assertNull(two.reauthentication.state.value)
            two.enter()
            assertEquals("made and never shown", MissingCodes.TURNED_ON, state.missing)
            answer(TwoFactorQuestion.NEW_CODES)
            assertNull(state.missing)
            two.closeCodes()
            two.leave()
        }
    }

    @Test
    fun aReadDuringTheProofCountsOnceItIsDeclined() {
        toCode()
        server.recent = false
        two.confirm(APP_CODE)
        server.turnOn()
        two.reload()
        two.onReturned()
        assertEquals("nothing is read during a change", 1, server.sent("status"))
        two.reauthentication.cancel()
        two.onReturned()
        assertEquals(MissingCodes.TURNED_ON, state.missing)
        assertNull(state.step)
    }

    @Test
    fun aReadThatWasOutCountsOnceTheProofIsDeclined() {
        toCode()
        val read = CompletableDeferred<Unit>()
        server.before = { if (it == "status") read.await() }
        two.reload()
        server.recent = false
        two.confirm(APP_CODE)
        server.turnOn()
        read.complete(Unit)
        assertEquals("the codes may still come", SetupStep.VERIFY, state.step)
        two.reauthentication.cancel()
        assertEquals(MissingCodes.TURNED_ON, state.missing)
        assertNull(state.step)
    }

    /** Also when the code itself is refused or lost, and no other read gets through. */
    @Test
    fun aReadThatWasOutCountsOnceTheCodeHasFailed() {
        for (error in listOf(refusal(429, "auth.too_many_two_factor_attempts", 30), IOException())) {
            server.enabled = false
            toCode()
            val read = CompletableDeferred<Unit>()
            val code = CompletableDeferred<Unit>()
            server.before = {
                if (it == "status") read.await()
                if (it == "confirm") code.await().also { throw error }
            }
            two.reload()
            two.confirm(APP_CODE)
            server.turnOn()
            read.complete(Unit)
            assertEquals(SetupStep.VERIFY, state.step)
            server.before = { if (it == "status") throw IOException() }
            code.complete(Unit)
            assertEquals(MissingCodes.TURNED_ON, state.missing)
            assertNull(state.step)
            loseNothing()
            server.enabled = false
            two.reload()
            two.leave()
            clock.elapsed += 60_000
        }
    }

    @Test
    fun aStepBackClosesTheDialogOfTheSetup() {
        two.enter()
        two.openSetup()
        two.start()
        assertNotNull(two.reauthentication.state.value)
        two.back()
        assertNull(two.reauthentication.state.value)
        assertNull(state.task)
        assertNull(state.step)
    }

    @Test
    fun aRefusedSetupThatWasLeftAsksNothing() {
        for (leave in listOf(two::back, two::leave)) {
            two.enter()
            two.openSetup()
            val gate = CompletableDeferred<Unit>()
            server.before = { if (it == "setup") gate.await() }
            two.start()
            leave()
            gate.complete(Unit)
            assertNull(two.reauthentication.state.value)
            two.enter()
            assertNull(two.reauthentication.state.value)
            assertNull(state.task)
            loseNothing()
        }
    }

    @Test
    fun aSetupsWaitIsKeptWhenTheStepWasClosed() {
        for (leave in listOf(two::back, two::leave)) {
            two.enter()
            two.openSetup()
            val gate = CompletableDeferred<Unit>()
            server.before = {
                if (it == "setup") {
                    gate.await()
                    throw refusal(429, "auth.too_many_two_factor_attempts", 600)
                }
            }
            two.start()
            leave()
            gate.complete(Unit)
            assertNull("no error of a closed step", state.failure)
            assertNull(state.step)
            two.enter()
            two.openSetup()
            assertEquals(clock.elapsed + 600_000, state.setupRetryAt)
            assertNull(state.manageRetryAt)
            val sent = server.sent("setup")
            two.start()
            assertEquals("nothing is sent before its end", sent, server.sent("setup"))
            two.leave()
            clock.elapsed += 600_000
        }
    }

    @Test
    fun aRefusedCodeWhoseScreenWasLeftAsksNothing() {
        toCode()
        server.recent = false
        val gate = CompletableDeferred<Unit>()
        server.before = { if (it == "confirm") gate.await() }
        two.confirm(APP_CODE)
        two.leave()
        gate.complete(Unit)
        assertNull(two.reauthentication.state.value)
        assertEquals(TwoFactorState(), state)
    }

    @Test
    fun aLostAnswerToNewCodesSaysThatTheOldOnesMayBeGone() {
        for (done in listOf(true, false)) {
            on()
            lose("codes", done)
            answer(TwoFactorQuestion.NEW_CODES)
            assertEquals(MissingCodes.MAYBE_REPLACED, state.missing)
            assertNull(state.question)
            assertNull(state.codes)
            loseNothing()
            answer(TwoFactorQuestion.NEW_CODES)
            assertNull(state.missing)
            two.closeCodes()
            two.leave()
        }
    }

    @Test
    fun aRequestForNewCodesThatNeverLeftChangedNothing() {
        on()
        server.before = { throw UnknownHostException() }
        answer(TwoFactorQuestion.NEW_CODES)
        assertNull(state.missing)
        assertEquals(TwoFactorFailure.OFFLINE, state.failure)
        assertEquals(TwoFactorQuestion.NEW_CODES, state.question)
    }

    @Test
    fun afterALostAnswerToTurningOffTheStatusTells() {
        on()
        lose("disable", done = false)
        answer(TwoFactorQuestion.TURN_OFF)
        assertEquals(TwoFactorFailure.OFFLINE, state.failure)
        assertTrue(state.status!!.enabled)
        assertFalse(state.turnedOff)

        loseNothing()
        server.before = { if (it == "status") throw IOException() }
        server.after = { throw IOException() }
        two.answer(TwoFactorQuestion.TURN_OFF, ACCOUNT_PASSWORD, APP_CODE)
        assertEquals(TwoFactorFailure.UNCONFIRMED, state.failure)
        loseNothing()
        two.reload()
        assertFalse(state.status!!.enabled)
        assertNull(state.question)
        assertNull(state.failure)

        server.turnOn()
        two.reload()
        lose("disable", done = true)
        answer(TwoFactorQuestion.TURN_OFF)
        assertTrue(state.turnedOff)
        assertNull(state.question)
    }

    @Test
    fun whatIsOffAlreadyCountsAsTurnedOff() {
        on()
        two.ask(TwoFactorQuestion.TURN_OFF)
        server.enabled = false
        two.answer(TwoFactorQuestion.TURN_OFF, ACCOUNT_PASSWORD, APP_CODE)
        assertTrue(state.turnedOff)
        assertFalse(state.status!!.enabled)
    }

    @Test
    fun turnedOnElsewhereTheOpenSetupEnds() {
        toCode()
        server.turnOn()
        two.onReturned()
        assertNull(state.step)
        assertNull(state.key)
        assertEquals(MissingCodes.TURNED_ON, state.missing)
    }

    /** The server has turned it on, the codes are still under way: a read of that time must not end the setup. */
    @Test
    fun aReadDuringTheConfirmationDoesNotTakeTheCodes() {
        toCode()
        val read = CompletableDeferred<Unit>()
        val answer = CompletableDeferred<Unit>()
        server.before = { if (it == "status") read.await() }
        server.after = { if (it == "confirm") answer.await() }
        two.reload()
        two.confirm(APP_CODE)
        read.complete(Unit)
        assertEquals(SetupStep.VERIFY, state.step)
        assertTrue(state.status!!.enabled)
        two.back()
        assertEquals("not closed either", SetupStep.VERIFY, state.step)
        answer.complete(Unit)
        assertEquals(server.codes, state.codes!!.codes)
        assertNull(state.missing)
    }

    @Test
    fun aReadAskedBeforeAChangeDoesNotBringTheOldStatusBack() {
        on()
        val old = CompletableDeferred<Unit>()
        server.after = { if (it == "status") old.await() }
        two.reload()
        server.after = {}
        answer(TwoFactorQuestion.TURN_OFF)
        old.complete(Unit)
        assertEquals(TwoFactorStatus(false, 0), state.status)
        assertFalse(state.loading)
    }

    @Test
    fun aReadOfTheNextVisitIsNotDroppedByAnOldRefusal() {
        two.enter()
        two.openSetup()
        val setup = CompletableDeferred<Unit>()
        server.recent = true
        server.before = { if (it == "setup") setup.await() }
        two.start()
        two.leave()
        val read = CompletableDeferred<Unit>()
        server.after = { if (it == "status") read.await() }
        two.enter()
        setup.complete(Unit)
        assertNull("the setup was left", state.key)
        assertNull(state.step)
        read.complete(Unit)
        assertEquals(TwoFactorStatus(false, 0), state.status)
    }

    @Test
    fun codesNotSavedYetOutliveAVisitToAnotherTabAndTheKeyDoesNot() {
        toCode()
        two.leave()
        assertEquals(TwoFactorState(), state)

        toCode()
        val gate = CompletableDeferred<Unit>()
        server.after = { gate.await() }
        two.confirm(APP_CODE)
        two.leave()
        gate.complete(Unit)
        assertEquals(server.codes, state.codes!!.codes)
        assertNull(state.key)
        server.after = {}
        two.enter()
        assertNotNull(state.codes)
        two.closeCodes()
        two.leave()
        assertEquals(TwoFactorState(), state)
    }

    @Test
    fun leavingClosesTheDialogAndSendsNothing() {
        two.enter()
        two.openSetup()
        two.start()
        two.leave()
        assertNull(two.reauthentication.state.value)
        assertEquals(TwoFactorState(), state)
        assertEquals(1, server.sent("setup"))
    }

    @Test
    fun oneChangeAtATimeAndEachOnlyAfterItsQuestion() {
        on()
        two.answer(TwoFactorQuestion.TURN_OFF, ACCOUNT_PASSWORD, APP_CODE)
        two.confirm(APP_CODE)
        two.start()
        assertEquals(listOf("status"), server.requests)
        val gate = CompletableDeferred<Unit>()
        server.before = { gate.await() }
        answer(TwoFactorQuestion.TURN_OFF)
        two.dismissQuestion()
        assertEquals(TwoFactorTask.TURN_OFF, state.task)
        answer(TwoFactorQuestion.TURN_OFF)
        answer(TwoFactorQuestion.NEW_CODES)
        two.openSetup()
        gate.complete(Unit)
        assertEquals(listOf("status", "disable"), server.requests)
    }

    @Test
    fun aRefusedStatusIsNotShown() {
        for (status in listOf(403, 404)) {
            loseNothing()
            on()
            two.reload()
            two.ask(TwoFactorQuestion.TURN_OFF)
            server.before = { throw httpError(status) }
            two.reload()
            assertNull(state.status)
            assertNull(state.question)
            assertEquals(TwoFactorFailure.GENERAL, state.loadFailure)
        }
        server.before = { throw IOException() }
        two.reload()
        assertEquals(TwoFactorFailure.OFFLINE, state.loadFailure)
    }

    @Test
    fun aSignOutClearsTheKeyTheCodesAndTheWaits() = runTest {
        toCode()
        nextAccount()
        assertEquals(TwoFactorState(), state)

        toCode()
        two.confirm(APP_CODE)
        nextAccount()
        assertEquals(TwoFactorState(), state)
    }

    @Test
    fun aSignOutForgetsALostAnswerAndClosesTheDialog() = runTest {
        toCode()
        server.after = { throw IOException() }
        two.confirm(APP_CODE)
        loseNothing()
        nextAccount()
        two.enter()
        assertTrue(state.status!!.enabled)
        assertNull("the next account's codes are not missing", state.missing)

        server.enabled = false
        server.recent = false
        two.reload()
        two.openSetup()
        two.start()
        assertNotNull(two.reauthentication.state.value)
        nextAccount()
        assertNull(two.reauthentication.state.value)
        assertEquals("the first setup and the refused one", 2, server.sent("setup"))
    }

    /** A code of the last account that is still out keeps nothing open for the next one. */
    @Test
    fun aSignOutEndsTheWaitForTheCodes() = runTest {
        toCode()
        val gate = CompletableDeferred<Unit>()
        server.before = { if (it == "confirm") gate.await() }
        two.confirm(APP_CODE)
        nextAccount()
        toCode()
        server.turnOn()
        two.reload()
        assertNull(state.step)
        assertEquals(MissingCodes.TURNED_ON, state.missing)
        gate.complete(Unit)
    }

    @Test
    fun aSessionTheServerEndsClearsThemToo() {
        AccountCleanup(store.signIns, FakeCurrentUserDao(), setOf(two), CoroutineScope(Dispatchers.Unconfined)).start()
        toCode()
        store.rotate("r1", null)
        assertEquals(TwoFactorState(), state)
    }

    @Test
    fun lateAnswersOfTheLastAccountAreDropped() = runTest {
        for (request in listOf("setup", "confirm", "codes", "disable", "status")) {
            val store = MemoryTokenStore(Tokens("a1", "r1"))
            val server = FakeSecurityServer().apply { recent = true }
            val two = twoFactorSettings(store, server)
            val gate = CompletableDeferred<Unit>()
            if (request in listOf("codes", "disable")) server.turnOn()
            server.after = { if (it == request) gate.await() }
            two.enter()
            two.openSetup()
            two.start()
            two.connected()
            two.confirm(APP_CODE)
            val question = if (request == "codes") TwoFactorQuestion.NEW_CODES else TwoFactorQuestion.TURN_OFF
            if (request in listOf("codes", "disable")) {
                two.ask(question)
                two.answer(question, ACCOUNT_PASSWORD, APP_CODE)
            }
            assertEquals(1, server.sent(request))
            store.signIns.change {
                two.onSignOut()
                store.save(Tokens("b1", "s1"))
            }
            val sent = server.requests.size
            gate.complete(Unit)
            assertEquals(request, TwoFactorState(), two.state.value)
            assertEquals("$request: nothing more is sent", sent, server.requests.size)
        }
    }

    @Test
    fun nothingPrintsASecret() {
        toCode()
        val key = state.key!!
        assertFalse(key.secret in state.toString())
        assertFalse(key.secret in "$key")
        two.confirm(APP_CODE)
        assertFalse(state.codes!!.codes.first() in state.toString())
    }

    @Test
    fun aTypedCodeIsSentAsTheServerTakesIt() {
        assertEquals("123456", twoFactorCodeOf(" 123 456 "))
        assertEquals("abcd-ef23", twoFactorCodeOf("abcdef23"))
        assertEquals("ABCD-EF23", twoFactorCodeOf("ABCD-EF23"))
        for (wrong in listOf("", "12345", "1234567", "ABCD-EF2", "ABCD_EF23", "ABCDEF01")) assertNull(wrong, twoFactorCodeOf(wrong))
    }

    /** Over the app's own clients: a proxy that lost the answer asks for the request again at once. */
    @Test
    fun aChangeIsSentOnceAlsoWhenA503AsksForItAgain() {
        for (question in TwoFactorQuestion.entries) {
            var on = true
            RepeatingServer(store, repeated = "POST", onRepeated = { on = question != TwoFactorQuestion.TURN_OFF }) { """{"enabled":$on,"recoveryCodesRemaining":10}""" }.use { proxy ->
                val reauth = Reauthentication(AppModule.reauthApi(proxy.regular), AppModule.singleShotReauthApi(proxy.singleShot), store.signIns, clock, CoroutineScope(Dispatchers.Unconfined))
                val two = TwoFactorSettings(
                    AppModule.twoFactorSettingsApi(proxy.regular), AppModule.singleShotTwoFactorApi(proxy.singleShot), reauth, devices, store.signIns, clock,
                    CoroutineScope(Dispatchers.Unconfined),
                )
                two.enter()
                fun await(what: (TwoFactorState) -> Boolean) = runBlocking { withTimeout(10_000) { two.state.first(what) } }
                await { it.status != null }
                two.ask(question)
                await { it.question != null }
                two.answer(question, ACCOUNT_PASSWORD, APP_CODE)
                val end = await { it.task == null && (it.turnedOff || it.missing != null) }
                assertEquals(question == TwoFactorQuestion.TURN_OFF, end.turnedOff)
                assertEquals(1, proxy.requests.count { it.startsWith("POST") })
            }
        }
    }

    /**
     * Any order of taps, held, lost and refused answers, visits and accounts. Nothing of another account is ever shown,
     * and codes the app has made without showing them are always told of.
     */
    @Test
    fun whateverTheOrderNoSecretIsAnothersAndNoCodesAreLostSilently() = runTest {
        repeat(200) { seed ->
            val random = Random(seed)
            val say = "seed $seed"
            val store = MemoryTokenStore(Tokens("a0", "r0"))
            var server = FakeSecurityServer("ACCA")
            val clock = ElapsedClock()
            val held = mutableListOf<CompletableDeferred<Unit>>()
            fun step(vararg statuses: Int): suspend (String) -> Unit = {
                if (random.nextInt(3) == 0) CompletableDeferred<Unit>().also(held::add).await()
                when (random.nextInt(9)) {
                    0 -> throw SocketTimeoutException()
                    1 -> throw httpError(statuses.random(random))
                }
            }
            val before = step(400, 403, 429, 500)
            // What has worked is not refused; its answer can only be lost.
            val after = step(500, 502)
            val routed = RoutedSecurityServer { server }
            val two = routed.settings(store, clock)
            server.before = before
            server.after = after
            var account = 0
            var taps = 0
            var seen = emptyList<String>()
            // Half of them begin at the code: few random orders get that far.
            if (seed % 2 == 0) {
                server.before = {}
                server.after = {}
                server.recent = true
                two.enter()
                two.openSetup()
                two.start()
                two.connected()
                server.before = before
                server.after = after
                taps += 1
            }
            suspend fun look() {
                val state = two.state.value
                state.key?.let { assertTrue("$say: this account's key", it.secret.startsWith(server.name)) }
                state.codes?.let {
                    assertTrue("$say: this account's codes", it.codes.first().startsWith(server.name))
                    seen = it.codes
                }
                assertTrue("$say: a step without its key", state.step == null || state.step == SetupStep.INTRO || state.key != null)
                assertFalse("$say: codes and a setup", state.codes != null && state.step != null)
                if (state.turnedOff) assertFalse("$say: said to be off", server.enabled && state.status?.enabled != true)
            }
            repeat(60) {
                val state = two.state.value
                when (random.nextInt(20)) {
                    0, 1 -> two.enter()
                    2 -> if (random.nextInt(3) == 0) two.leave()
                    3 -> two.onReturned()
                    4 -> two.openSetup()
                    5, 6 -> two.start().also { taps += 1 }
                    7 -> two.connected()
                    8, 9 -> two.confirm(if (random.nextInt(4) == 0) "000000" else APP_CODE).also { taps += 1 }
                    10 -> two.back()
                    11 -> two.ask(TwoFactorQuestion.entries.random(random))
                    12 -> state.question?.let { two.answer(it, ACCOUNT_PASSWORD, APP_CODE) }.also { taps += 1 }
                    13 -> two.reauthentication.confirmPassword(ACCOUNT_PASSWORD)
                    14 -> if (random.nextInt(3) == 0) two.reauthentication.cancel() else two.closeCodes()
                    15 -> if (random.nextInt(4) == 0) {
                        account += 1
                        store.signIns.change {
                            two.onSignOut()
                            store.save(Tokens("a$account", "r$account"))
                        }
                        server = FakeSecurityServer("ACC${'A' + account}").also {
                            it.before = before
                            it.after = after
                        }
                        seen = emptyList()
                        taps = 0
                    }
                    16 -> clock.elapsed += 30_000
                    17, 18 -> server.recent = false
                    else -> if (held.isNotEmpty()) held.removeAt(random.nextInt(held.size)).complete(Unit)
                }
                look()
                val changes = server.requests.count { it in setOf("setup", "confirm", "disable", "codes") }
                assertTrue("$say: one request a tap, and one more after a proof", changes <= taps + server.sent("proof"))
            }
            while (held.isNotEmpty()) held.removeAt(random.nextInt(held.size)).complete(Unit)
            server.before = {}
            server.after = {}
            two.reauthentication.cancel()
            look()
            two.enter()
            two.reload()
            look()
            val state = two.state.value
            assertNull(say, state.task)
            assertFalse(say, state.loading)
            assertEquals(say, server.enabled, state.status?.enabled)
            if (server.enabled && server.codes != seen) assertNotNull("$say: codes made and never shown", state.missing)
            if (!server.enabled) assertNull(say, state.missing)
        }
    }
}
