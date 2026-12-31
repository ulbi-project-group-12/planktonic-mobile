package app.mobile

import app.mobile.auth.ReauthFailure
import app.mobile.auth.ReauthLetter
import app.mobile.auth.ReauthMethod
import app.mobile.auth.Tokens
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException

/** "Confirm it's you" (UL-717): one action asks, and is repeated once. */
class ReauthenticationTest {
    private val store = MemoryTokenStore(Tokens("a1", "r1"))
    private val server = FakeSecurityServer()
    private val clock = ElapsedClock()
    private val reauth = reauthentication(store, server, clock)
    private val state get() = reauth.state.value

    private var actions = 0
    private var outcome: Any? = "none yet"

    /** An action of some screen; it works once the window is open. */
    private fun act(action: suspend () -> String = { if (server.recent) "done" else throw refusal(403, "auth.reauth_required") }) =
        CoroutineScope(Dispatchers.Unconfined).launch {
            outcome = try {
                store.signIns.boundOr("signed out") {
                    reauth.confirmed(this) {
                        actions += 1
                        action()
                    }
                }
            } catch (error: Exception) {
                error
            }
        }

    @Test
    fun anActionThatNeedsNoProofAsksNothing() {
        server.recent = true
        act()
        assertEquals("done", outcome)
        assertNull(state)
        assertTrue(server.requests.isEmpty())
    }

    @Test
    fun aRefusedActionAsksOnceAndIsThenRepeated() {
        act()
        assertEquals("none yet", outcome)
        assertEquals(ReauthMethod.PASSWORD, state!!.method)
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals("done", outcome)
        assertEquals(2, actions)
        assertNull(state)
    }

    @Test
    fun aSecondRefusalRightAfterIsAFailureAndNoLoop() {
        act { throw refusal(403, "auth.reauth_required") }
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        assertTrue(outcome is HttpException)
        assertEquals(2, actions)
        assertNull(state)
        assertEquals(1, server.sent("proof"))
    }

    @Test
    fun anotherRefusalIsTheCallersAndCanStillBeRead() {
        act { throw refusal(403, "auth.two_factor_invalid") }
        assertNull(state)
        assertTrue("two_factor_invalid" in (outcome as HttpException).response()!!.errorBody()!!.string())
        act { throw refusal(409, "auth.reauth_required") }
        assertNull("only a 403", state)
    }

    @Test
    fun aCancelledDialogRepeatsNothing() {
        act()
        reauth.cancel()
        assertNull(outcome)
        assertNull(state)
        assertEquals(1, actions)
    }

    @Test
    fun aProofThatIsConfirmedAfterTheCancelRepeatsNothing() {
        act()
        val gate = CompletableDeferred<Unit>()
        server.after = { gate.await() }
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals("one at a time", 1, server.sent("proof"))
        reauth.cancel()
        gate.complete(Unit)
        assertNull(outcome)
        assertEquals(1, actions)
    }

    @Test
    fun anOldProofsRefusalIsNotShownInTheNextDialog() {
        act()
        val gate = CompletableDeferred<Unit>()
        server.before = { if (it == "proof") gate.await() }
        reauth.confirmPassword("wrong")
        reauth.cancel()
        act()
        gate.complete(Unit)
        assertNull(state!!.failure)
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals("done", outcome)
    }

    /** The waits and the letter are the account's, not the dialog's. */
    @Test
    fun aLateAnswerOfAClosedDialogReachesTheOneOpenNow() {
        server.hasPassword = false
        var gate = CompletableDeferred<Unit>()
        server.after = { if (it == "letter") gate.await() }
        act()
        reauth.sendCode()
        reauth.cancel()
        act()
        assertNull(state!!.letter)
        gate.complete(Unit)
        assertEquals(ReauthLetter.SENT, state!!.letter)
        assertEquals(clock.elapsed + 60_000, state!!.resendAt)

        gate = CompletableDeferred()
        server.before = {
            if (it == "proof") {
                gate.await()
                throw refusal(429, "auth.too_many_reauth_attempts", 600)
            }
        }
        reauth.confirmCode(LETTER_CODE)
        reauth.cancel()
        act()
        gate.complete(Unit)
        assertEquals(clock.elapsed + 600_000, state!!.retryAt)
        assertNull("the failure was the other one's", state!!.failure)
        assertFalse(state!!.busy)
        reauth.confirmCode(LETTER_CODE)
        assertEquals("nothing is sent before its end", 1, server.sent("proof"))
    }

    @Test
    fun aLetterThatIsUsedOrTooOldIsNotOfferedInTheOpenDialog() {
        server.hasPassword = false
        act()
        reauth.sendCode()
        val gate = CompletableDeferred<Unit>()
        server.after = { if (it == "proof") gate.await() }
        reauth.confirmCode(LETTER_CODE)
        reauth.cancel()
        act { throw refusal(403, "auth.reauth_required") }
        assertEquals(ReauthLetter.SENT, state!!.letter)
        gate.complete(Unit)
        assertNull("used", state!!.letter)
        reauth.cancel()

        clock.elapsed += 60_000
        act { throw refusal(403, "auth.reauth_required") }
        reauth.sendCode()
        clock.elapsed += 10 * 60_000
        server.before = { throw UnknownHostException() }
        reauth.sendCode()
        assertNull("too old, and no other was sent", state!!.letter)
    }

    @Test
    fun aWrongPasswordKeepsTheDialogOpen() {
        act()
        reauth.confirmPassword("wrong")
        assertEquals(ReauthFailure.WRONG, state!!.failure)
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals("done", outcome)
    }

    @Test
    fun anAccountWithoutAPasswordGetsALetter() {
        server.hasPassword = false
        act()
        assertEquals(ReauthMethod.EMAIL_CODE, state!!.method)
        assertNull("not sent unasked", state!!.letter)
        reauth.sendCode()
        assertEquals(ReauthLetter.SENT, state!!.letter)
        assertEquals(clock.elapsed + 60_000, state!!.resendAt)
        reauth.sendCode()
        assertEquals("the wait is not over", 1, server.sent("letter"))
        reauth.confirmCode(" $LETTER_CODE ")
        assertEquals("done", outcome)
    }

    @Test
    fun aLetterSentBeforeTheDialogWasClosedIsStillKnownUntilItsCodeEnds() {
        server.hasPassword = false
        act()
        reauth.sendCode()
        reauth.cancel()
        act()
        assertEquals(ReauthLetter.SENT, state!!.letter)
        assertEquals(clock.elapsed + 60_000, state!!.resendAt)
        reauth.cancel()
        clock.elapsed += 10 * 60_000
        act()
        assertNull(state!!.letter)
    }

    @Test
    fun aLostAnswerToTheLetterStillOffersTheField() {
        server.hasPassword = false
        act()
        server.after = { throw SocketTimeoutException() }
        reauth.sendCode()
        assertEquals(ReauthLetter.MAYBE_SENT, state!!.letter)
        assertEquals(ReauthFailure.OFFLINE, state!!.failure)

        reauth.cancel()
        reauth.reset()
        server.after = {}
        act()
        server.before = { throw UnknownHostException() }
        reauth.sendCode()
        assertNull("it never left", state!!.letter)
    }

    @Test
    fun aLetterRefusedForASentOneOffersTheFieldAndWaits() {
        server.hasPassword = false
        act()
        server.before = { throw refusal(429, "auth.too_many_reauth_codes", 40) }
        reauth.sendCode()
        assertEquals(ReauthLetter.MAYBE_SENT, state!!.letter)
        assertEquals(ReauthFailure.TOO_MANY_LETTERS, state!!.failure)
        assertEquals(clock.elapsed + 40_000, state!!.resendAt)
        assertNull("a code can be tried", state!!.retryAt)
    }

    @Test
    fun aServerWithoutMailSaysSo() {
        server.hasPassword = false
        act()
        server.before = { throw refusal(503, "auth.reauth_code_unavailable") }
        reauth.sendCode()
        assertEquals(ReauthFailure.MAIL_UNAVAILABLE, state!!.failure)
        assertNull("no letter is on its way", state!!.letter)
    }

    @Test
    fun tooManyAttemptsWaitAlsoOverAClosedDialog() {
        act()
        server.before = { if (it == "proof") throw refusal(429, "auth.too_many_reauth_attempts", 600) }
        reauth.confirmPassword("wrong")
        assertEquals(ReauthFailure.TOO_MANY_ATTEMPTS, state!!.failure)
        server.before = {}
        reauth.cancel()
        act()
        assertEquals(clock.elapsed + 600_000, state!!.retryAt)
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals("nothing is sent before its end", 1, server.sent("proof"))
        clock.elapsed += 600_000
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals("done", outcome)
    }

    /** The code of a letter works once: sent again it would be wrong. */
    @Test
    fun afterALostAnswerTheServerTellsWhetherItIsConfirmed() {
        act()
        server.after = { if (it == "proof") throw IOException() }
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals("done", outcome)

        server.recent = false
        server.after = {}
        server.before = { if (it == "proof") throw IOException() }
        outcome = "none yet"
        act()
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals("none yet", outcome)
        assertEquals(ReauthFailure.OFFLINE, state!!.failure)
        assertFalse(state!!.busy)
    }

    @Test
    fun anAccountThatConfirmsTheOtherWayByNowGetsTheOtherField() {
        server.hasPassword = false
        act()
        server.hasPassword = true
        reauth.sendCode()
        assertEquals(ReauthMethod.PASSWORD, state!!.method)
        assertEquals(ReauthFailure.OTHER_METHOD, state!!.failure)
        server.hasPassword = false
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals(ReauthMethod.EMAIL_CODE, state!!.method)
    }

    @Test
    fun aMethodThatCannotBeReadCanBeReadAgain() {
        server.before = { throw IOException() }
        act()
        assertNull(state!!.method)
        assertEquals(ReauthFailure.OFFLINE, state!!.failure)
        reauth.confirmPassword(ACCOUNT_PASSWORD)
        assertEquals(0, server.sent("proof"))
        server.before = {}
        reauth.reload()
        assertEquals(ReauthMethod.PASSWORD, state!!.method)
        assertNull(state!!.failure)
    }

    @Test
    fun aSignOutClosesItAndNothingIsRepeatedForTheNextAccount() = runTest {
        server.hasPassword = false
        act()
        reauth.sendCode()
        val gate = CompletableDeferred<Unit>()
        server.after = { gate.await() }
        reauth.confirmCode(LETTER_CODE)
        store.signIns.change {
            reauth.reset()
            store.save(Tokens("b1", "s1"))
        }
        assertNull(state)
        assertNull("as if declined", outcome)
        gate.complete(Unit)
        assertNull(outcome)
        assertEquals(1, actions)

        server.after = {}
        server.recent = false
        act()
        assertNull("the letter was the last one's", state!!.letter)
        assertNull(state!!.resendAt)
    }

    @Test
    fun aCancelledCallerTakesItsDialogAlong() {
        val job = act()
        assertTrue(state != null)
        job.cancel()
        assertNull(state)
    }

    @Test
    fun aLateAnswerShortensNoLongerWaitForLetters() {
        server.hasPassword = false
        val gate = CompletableDeferred<Unit>()
        server.after = { if (it == "letter") gate.await() }
        act()
        reauth.sendCode()
        reauth.cancel()
        act()
        server.before = { if (it == "letter") throw refusal(429, "auth.too_many_reauth_codes", 7_200) }
        reauth.sendCode()
        val long = state!!.resendAt!!
        gate.complete(Unit)
        assertEquals(long, state!!.resendAt)
    }

    @Test
    fun aLateAnswerShortensNoLongerWaitForProofs() {
        server.hasPassword = false
        val gate = CompletableDeferred<Unit>()
        act()
        server.before = {
            if (it == "proof") {
                gate.await()
                throw httpError(429)
            }
        }
        reauth.confirmCode("111111")
        reauth.cancel()
        act()
        server.before = { if (it == "proof") throw refusal(429, "auth.too_many_reauth_attempts", 900) }
        reauth.confirmCode("111111")
        val long = state!!.retryAt!!
        gate.complete(Unit)
        assertEquals(long, state!!.retryAt)
    }

    @Test
    fun aLateProofHidesNoNewerLetter() {
        server.hasPassword = false
        val gate = CompletableDeferred<Unit>()
        // The action is refused whatever the window says: the late proof has opened it on the server.
        val refused = suspend { throw refusal(403, "auth.reauth_required") }
        act(refused)
        reauth.sendCode()
        server.after = { if (it == "proof") gate.await() }
        reauth.confirmCode(LETTER_CODE)
        reauth.cancel()
        act(refused)
        clock.elapsed += 60_000
        reauth.sendCode()
        gate.complete(Unit)
        assertEquals(ReauthLetter.SENT, state!!.letter)
    }
}
