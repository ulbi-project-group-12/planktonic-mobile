package app.mobile

import app.mobile.push.PendingPushOpen
import app.mobile.ui.workspace.WorkspaceMembersViewModel
import app.mobile.workspace.MemberChange
import app.mobile.workspace.MemberProblem
import app.mobile.workspace.MembersFailure
import app.mobile.workspace.WorkspaceRole
import androidx.lifecycle.viewModelScope
import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The owner hands the workspace over: every outcome, and everything that can come in between (UL-1019). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WorkspaceTransferTest {
    private val before = listOf("Me OWNER", "Ann ADMIN", "Bob MEMBER", "cid MEMBER")
    private val after = listOf("Me ADMIN", "Ann ADMIN", "Bob OWNER", "cid MEMBER")
    private val bob = userId("Bob")
    private val ann = userId("Ann")
    private val toBob = MemberChange.Transfer(bob, "Bob")

    /** The list of "team" is on screen and read. [isRecent]: the server asks for no proof. */
    private fun world(isRecent: Boolean = true, test: suspend TestScope.(MembersWorld) -> Unit) = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val world = MembersWorld(scope)
            world.security.recent = isRecent
            world.workspaces.refresh()
            world.connect()
            runCurrent()
            world.members.show(world.team)
            runCurrent()
            assertEquals(before, world.rows())
            world.asked.clear()
            test(world)
        } finally {
            scope.cancel()
        }
    }

    private fun TestScope.later(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    private fun TestScope.press(world: MembersWorld, person: String = bob) {
        world.members.transfer(world.team, person)
        runCurrent()
    }

    private val MembersWorld.question get() = members.reauthentication.state.value
    private val MembersWorld.problem get() = state.notice?.problem

    // Done

    @Test
    fun theRolesChangeWithTheAnswerAndAreReadOnce() = world { world ->
        world.held += setOf("transfer", "people")
        press(world)
        assertEquals("nothing before the server said it", before, world.rows())
        assertEquals(toBob, world.state.busy)
        assertNull(world.state.handedOver)
        world.release("transfer")
        runCurrent()
        assertEquals(after, world.rows())
        assertEquals(WorkspaceRole.ADMIN, world.state.viewerRole)
        assertEquals(toBob, world.state.handedOver)
        assertNull(world.state.busy)
        world.release("people")
        later(60_000)
        assertEquals(after, world.rows())
        assertEquals(WorkspaceRole.ADMIN, world.state.viewerRole)
        assertEquals(toBob, world.state.handedOver)
        for (name in listOf("transfer", "people", "own")) assertEquals(name, 1, world.count(name))
        assertTrue(world.security.requests.isEmpty())
    }

    /** As any other admin from then on. */
    @Test
    fun theFormerOwnerHasNoRightOfTheOwnerLeft() = world { world ->
        press(world)
        press(world, ann)
        world.members.setRole(world.team, ann, WorkspaceRole.MEMBER)
        world.members.remove(world.team, ann)
        runCurrent()
        assertEquals(1, world.count("transfer"))
        assertEquals(0, world.count("role") + world.count("remove"))
    }

    @Test
    fun onePressIsOneRequest() = world { world ->
        world.held += "transfer"
        repeat(3) { world.members.transfer(world.team, bob) }
        world.members.transfer(world.team, ann)
        world.members.remove(world.team, ann)
        runCurrent()
        assertEquals(listOf("transfer"), world.asked.map { it.name })
    }

    @Test
    fun nothingIsSentWithoutTheRight() = world { world ->
        press(world, userId("Me"))
        for (role in listOf("ADMIN", "MEMBER", "GUEST")) {
            world.ownRole = role
            world.members.refresh(world.team)
            runCurrent()
            press(world)
        }
        world.ownRole = null
        world.roles["Bob"] = "GUEST"
        world.members.refresh(world.team)
        runCurrent()
        press(world)
        assertEquals(0, world.count("transfer"))
        press(world, ann)
        assertEquals(1, world.count("transfer"))
    }

    @Test
    fun theWordOfATransferGoesWhenItIsNotTrueAnyMore() = world { world ->
        press(world)
        assertEquals(toBob, world.state.handedOver)
        // Bob gives it back.
        world.roles += mapOf("Me" to "OWNER", "Bob" to "ADMIN")
        world.hearChanged()
        runCurrent()
        assertNull(world.state.handedOver)
        press(world)
        assertEquals(toBob, world.state.handedOver)
        world.members.start(world.team)
        assertNull("a new visit", world.state.handedOver)
    }

    // The event

    /** Every role of the reader that the screen could have shown, in order. */
    private fun TestScope.rolesSeen(world: MembersWorld) = mutableListOf<WorkspaceRole?>().also { seen ->
        world.members.stateWithBlocked(world.team).onEach { if (seen.isEmpty() || seen.last() != it.viewerRole) seen += it.viewerRole }.launchIn(CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)))
    }

    @Test
    fun theEventOfTheTransferBeforeItsAnswerBringsNoReadOfItsOwn() = world { world ->
        val seen = rolesSeen(world)
        world.held += "transfer"
        press(world)
        world.hearChanged()
        runCurrent()
        assertEquals(0, world.count("people"))
        world.release("transfer")
        later(1_000)
        assertEquals(1, world.count("people"))
        assertEquals(listOf(WorkspaceRole.OWNER, WorkspaceRole.ADMIN), seen)
        // The next one is of something else.
        world.held += "people"
        world.hearChanged()
        runCurrent()
        assertNull(world.state.viewerRole)
    }

    @Test
    fun theEventOfTheTransferAfterItsAnswerTakesNoControls() = world { world ->
        val seen = rolesSeen(world)
        press(world)
        world.hearChanged()
        later(1_000)
        assertEquals(listOf(WorkspaceRole.OWNER, WorkspaceRole.ADMIN), seen)
        assertEquals("the answer's, and the event's", 2, world.count("people"))
        // Only one is waited for.
        world.held += "people"
        world.roles["Me"] = "MEMBER"
        world.hearChanged()
        runCurrent()
        assertNull(world.state.viewerRole)
    }

    @Test
    fun aLaterEventOrOneAfterAConnectIsNotTheTransfers() {
        for (between in listOf<TestScope.(MembersWorld) -> Unit>({ later(10_000) }, { it.connect() }, { it.members.hide(it.team) })) world { world ->
            press(world)
            between(world)
            runCurrent()
            assertEquals(WorkspaceRole.ADMIN, world.state.viewerRole)
            world.held += "people"
            world.hearChanged()
            runCurrent()
            assertNull(world.state.viewerRole)
        }
    }

    /** The reader's role changed, and the transfer came to nothing: what the event said still counts. */
    @Test
    fun anEventIsNotLostWithATransferThatFailed() {
        for (failure in listOf(ConnectException("refused"), refusal(429, "rate_limited", 5), refusal(409, "workspace.member_changed"), httpError(500))) world { world ->
            world.fail("transfer", failure)
            world.held += "transfer"
            press(world)
            world.hearChanged()
            world.held += "people"
            world.release("transfer")
            runCurrent()
            assertEquals("$failure", 1, world.count("people"))
            assertNull("$failure", world.state.viewerRole)
            world.release("people")
            runCurrent()
            assertEquals(WorkspaceRole.OWNER, world.state.viewerRole)
        }
    }

    // Confirm it's you

    @Test
    fun theTransferGoesOnceMoreAfterTheProof() = world(isRecent = false) { world ->
        press(world)
        assertNotNull(world.question)
        assertEquals(toBob, world.state.busy)
        assertEquals(before, world.rows())
        // However long the reader takes: the time limit is the request's.
        later(5 * 60_000)
        world.members.reauthentication.confirmPassword("wrong")
        runCurrent()
        assertEquals(1, world.count("transfer"))
        world.members.reauthentication.confirmPassword(ACCOUNT_PASSWORD)
        runCurrent()
        assertNull(world.question)
        assertEquals(2, world.count("transfer"))
        assertEquals(after, world.rows())
        assertEquals(1, world.count("people"))
    }

    @Test
    fun aSecondDemandIsAFailureAndNoLoop() = world(isRecent = false) { world ->
        world.fail("transfer", refusal(403, "auth.reauth_required"), refusal(403, "auth.reauth_required"))
        press(world)
        world.members.reauthentication.confirmPassword(ACCOUNT_PASSWORD)
        later(60_000)
        assertNull(world.question)
        assertEquals(2, world.count("transfer"))
        assertEquals(MemberProblem.NOT_CONFIRMED, world.problem)
        assertNull(world.state.busy)
        assertEquals(WorkspaceRole.OWNER, world.state.viewerRole)
        assertEquals(0, world.count("people"))
        press(world)
        assertEquals(after, world.rows())
    }

    @Test
    fun aCancelSendsNothingAndSaysNothing() = world(isRecent = false) { world ->
        press(world)
        world.members.reauthentication.cancel()
        runCurrent()
        assertNull(world.question)
        assertNull(world.state.busy)
        assertNull(world.state.notice)
        assertTrue(world.state.canChange)
        assertEquals(1, world.count("transfer"))
        assertEquals(0, world.count("people"))
        assertEquals(before, world.rows())
        press(world)
        assertNotNull("it can be asked again", world.question)
    }

    /** At any moment: the question is open, or the proof has just been given and the repeat is not out yet. */
    @Test
    fun whoeverLeavesTheTransferSendsNothingMore() {
        val ends = listOf<suspend (MembersWorld) -> Unit>(
            { it.members.endTransfer(it.team) },
            { it.members.leaveTransfers() },
            { it.refuseElsewhere() },
            { it.signOut() },
            {
                it.signOut()
                it.signIn("b1")
            },
        )
        for ((index, end) in ends.withIndex()) for (isProven in listOf(false, true)) world(isRecent = false) { world ->
            press(world)
            assertNotNull(world.question)
            if (isProven) {
                world.security.after = { if (it == "proof") end(world) }
                world.members.reauthentication.confirmPassword(ACCOUNT_PASSWORD)
            } else {
                end(world)
            }
            runCurrent()
            assertNull("$index $isProven", world.question)
            world.security.recent = true
            later(60_000)
            assertEquals("$index $isProven", 1, world.count("transfer"))
            assertEquals("OWNER", world.roles["Me"])
            assertNull(world.members.stateWithBlocked(world.team).value.busy)
            assertNull(world.members.stateWithBlocked(world.team).value.notice)
        }
    }

    /** The proof is accepted, and the repeat waits for its turn when the reader closes the dialog. */
    @Test
    fun theRepeatDoesNotLeaveAfterTheEnd() = world(isRecent = false) { world ->
        press(world)
        // The dialog closes as the proof is accepted, before the repeat is resumed.
        world.members.reauthentication.state.onEach { if (it == null) world.members.endTransfer(world.team) }
            .launchIn(CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)))
        world.members.reauthentication.confirmPassword(ACCOUNT_PASSWORD)
        runCurrent()
        assertEquals(1, world.count("transfer"))
        assertNull(world.state.busy)
        assertNull(world.state.notice)
    }

    @Test
    fun aQuestionThatNobodyWaitsForIsNotAsked() {
        for (end in listOf<suspend (MembersWorld) -> Unit>({ it.members.endTransfer(it.team) }, { it.members.leaveTransfers() }, { it.refuseElsewhere() })) world(isRecent = false) { world ->
            world.held += "transfer"
            press(world)
            end(world)
            world.release("transfer")
            runCurrent()
            assertNull(world.question)
            assertTrue(world.security.requests.isEmpty())
            assertEquals(1, world.count("transfer"))
            assertNull(world.state.busy)
            assertNull(world.state.notice)
        }
    }

    /** The workspace is refused and open again while the request waits for its turn, and nobody here has heard of it. */
    @Test
    fun aTransferDoesNotLeaveAfterARefusal() = world { world ->
        world.members.transfer(world.team, bob)
        world.refuseElsewhere()
        world.conversations.refresh("team")
        runCurrent()
        assertEquals(0, world.count("transfer"))
        assertNull(world.state.busy)
        assertNull(world.state.notice)
    }

    /** What came while the first try was out is news: nothing was done. */
    @Test
    fun anEventDuringTheTryThatAskedForAProofIsNews() = world(isRecent = false) { world ->
        world.held += setOf("transfer", "people")
        press(world)
        world.hearChanged()
        world.release("transfer")
        runCurrent()
        assertNotNull(world.question)
        assertNull(world.state.viewerRole)
        assertEquals(1, world.count("people"))
        // And one while the question is open.
        world.release("people")
        runCurrent()
        world.hearChanged()
        runCurrent()
        assertEquals(2, world.count("people"))
    }

    /** Somebody else took the workspace meanwhile: the server decides, and the reader is told. */
    @Test
    fun aRightThatIsLostAtTheQuestionIsToldByTheServer() = world(isRecent = false) { world ->
        press(world)
        world.roles += mapOf("Me" to "ADMIN", "Ann" to "OWNER")
        world.members.reauthentication.confirmPassword(ACCOUNT_PASSWORD)
        runCurrent()
        assertEquals(MemberProblem.FORBIDDEN, world.problem)
        assertEquals(listOf("Me ADMIN", "Ann OWNER", "Bob MEMBER", "cid MEMBER"), world.rows())
        assertEquals(1, world.count("people"))
    }

    // Refusals

    @Test
    fun aForbiddenTransferTakesTheControlsAndReadsOnce() = world { world ->
        world.roles += mapOf("Me" to "MEMBER", "Ann" to "OWNER")
        world.held += "people"
        press(world)
        assertEquals(MemberProblem.FORBIDDEN, world.problem)
        assertNull(world.state.viewerRole)
        world.release("people")
        later(60_000)
        assertEquals(WorkspaceRole.MEMBER, world.state.viewerRole)
        assertEquals(MemberProblem.FORBIDDEN, world.problem)
        assertEquals(1, world.count("people"))
        assertEquals(1, world.count("transfer"))
    }

    /** The dialog is open as long as the transfer is out or has a word: without both, and without the right, it would close. */
    @Test
    fun theWordIsThereBeforeTheTransferIsOver() = world { world ->
        world.roles += mapOf("Me" to "MEMBER", "Ann" to "OWNER")
        var isLost = false
        world.members.stateWithBlocked(world.team).onEach { if (it.viewerRole != WorkspaceRole.OWNER && it.busy == null && it.notice == null) isLost = true }
            .launchIn(CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler)))
        press(world)
        assertEquals(MemberProblem.FORBIDDEN, world.problem)
        assertFalse(isLost)
    }

    @Test
    fun somebodyWhoLeftGetsNothing() = world { world ->
        world.roles -= "Bob"
        press(world)
        later(60_000)
        assertEquals(MemberProblem.LEFT, world.problem)
        assertEquals(toBob, world.state.notice?.change)
        assertEquals(listOf("Me OWNER", "Ann ADMIN", "cid MEMBER"), world.rows())
        assertEquals(1, world.count("people"))
        assertFalse(world.closed.isRefusedWorkspace("team"))
    }

    @Test
    fun aWorkspaceThatIsNotThereCloses() = world { world ->
        world.isMember = false
        press(world)
        later(60_000)
        assertEquals(MembersFailure.WORKSPACE_GONE, world.state.failure)
        assertNull(world.rows())
        assertNull(world.state.busy)
        assertNull(world.state.notice)
        assertTrue(world.closed.isRefusedWorkspace("team"))
        assertEquals(0, world.count("people"))
    }

    @Test
    fun aRoleThatChangedMeanwhileIsReadAndTheTransferCanBeRepeated() = world { world ->
        world.fail("transfer", refusal(409, "workspace.member_changed"))
        world.roles["Bob"] = "ADMIN"
        press(world)
        later(60_000)
        assertEquals(MemberProblem.CHANGED, world.problem)
        assertEquals(1, world.count("people"))
        assertTrue("Bob ADMIN" in world.rows()!!)
        press(world)
        assertEquals(after, world.rows())
        assertNull(world.state.notice)
    }

    // No answer

    @Test
    fun aLostAnswerToATransferThatWasDoneIsToldByTheList() {
        for (loss in listOf(IOException("reset"), httpError(502))) world { world ->
            world.held += "people"
            world.lose("transfer", loss)
            press(world)
            assertEquals(MemberProblem.UNKNOWN, world.problem)
            assertEquals("nothing is shown as changed", before, world.rows())
            assertNull(world.state.handedOver)
            world.release("people")
            later(60_000)
            assertEquals(after, world.rows())
            assertNull(world.state.notice)
            assertEquals(toBob, world.state.handedOver)
            assertEquals(1, world.count("people"))
            assertEquals("never by itself", 1, world.count("transfer"))
        }
    }

    /** The list could not be read either. The former owner, an admin by now, gets the same answer, and is asked for no proof. */
    @Test
    fun theRepeatAfterALostAnswerIsDone() = world { world ->
        world.lose("transfer", IOException("reset"))
        world.fail("people", httpError(500))
        press(world)
        world.security.recent = false
        assertEquals(MemberProblem.UNKNOWN, world.problem)
        assertEquals(before, world.rows())
        press(world)
        assertEquals(2, world.count("transfer"))
        assertNull(world.question)
        assertEquals(after, world.rows())
        assertEquals(toBob, world.state.handedOver)
        assertNull(world.state.notice)
    }

    /** The transfer to Bob is done, its answer is lost, and the list could not be read after it. */
    private fun TestScope.loseTransfer(world: MembersWorld) {
        world.lose("transfer", IOException("reset"))
        world.fail("people", httpError(500))
        press(world)
        assertEquals(MemberProblem.UNKNOWN, world.problem)
        assertEquals(before, world.rows())
        world.asked.clear()
    }

    private fun assertHandedOver(world: MembersWorld, rows: List<String> = after) {
        assertEquals(rows, world.rows())
        assertNull("${world.state.notice}", world.state.notice)
        assertEquals(toBob, world.state.handedOver)
    }

    /** Whoever it is for, and also in a dialog that was opened anew: an earlier try may have handed it over. */
    @Test
    fun aTryThatComesToNothingAfterALostAnswerDoesNotSayThatNothingWasDone() {
        val failures = listOf(ConnectException("refused"), refusal(429, "rate_limited", 5), refusal(400, "validation_failed"))
        for (failure in failures) for (person in listOf(bob, ann)) for (isReopened in listOf(false, true)) world { world ->
            loseTransfer(world)
            if (isReopened) world.members.endTransfer(world.team)
            world.fail("transfer", failure)
            world.held += "people"
            press(world, person)
            assertEquals("$failure", MemberProblem.UNKNOWN, world.problem)
            val isOffline = failure is ConnectException
            assertEquals("$failure", if (isOffline) 0 else 1, world.count("people"))
            if (isOffline) world.connect()
            world.release("people")
            runCurrent()
            assertHandedOver(world)
        }
    }

    /** Once a list shows that the lost one was not done, the next failure is told as what it is. */
    @Test
    fun aListAskedForLaterEndsTheDoubt() = world { world ->
        world.fail("transfer", IOException("reset"), ConnectException("refused"))
        world.fail("people", httpError(500))
        press(world)
        world.members.refresh(world.team)
        runCurrent()
        assertEquals(before, world.rows())
        press(world)
        assertEquals(MemberProblem.OFFLINE, world.problem)
        assertFalse(world.state.notice!!.isUnclear)
    }

    @Test
    fun aRefusalAfterALostAnswerDoesNotSayThatNothingWasDone() {
        // Bob has it, and has made the former owner a member, or has passed it on.
        for (roles in listOf(mapOf("Me" to "MEMBER"), mapOf("Bob" to "ADMIN", "Ann" to "OWNER"))) world { world ->
            loseTransfer(world)
            world.roles += roles
            world.held += "people"
            press(world)
            assertEquals(MemberProblem.FORBIDDEN, world.problem)
            assertTrue(world.state.notice!!.isUnclear)
            world.release("people")
            runCurrent()
            assertEquals("its own word goes only when Bob has it", "Ann" in roles, world.state.notice != null)
            assertNull(world.state.handedOver)
        }
        for ((failure, problem) in listOf(refusal(404, "workspace.member_not_found") to MemberProblem.LEFT, refusal(409, "workspace.member_changed") to MemberProblem.CHANGED)) world { world ->
            loseTransfer(world)
            world.fail("transfer", failure)
            world.held += "people"
            press(world, ann)
            assertEquals(problem, world.problem)
            assertTrue(world.state.notice!!.isUnclear)
            world.release("people")
            runCurrent()
            assertHandedOver(world)
        }
    }

    @Test
    fun theProofAfterALostAnswerLeavesTheDoubt() {
        for (isCancelled in listOf(true, false)) world { world ->
            loseTransfer(world)
            world.security.recent = false
            world.fail("transfer", refusal(403, "auth.reauth_required"), refusal(403, "auth.reauth_required"))
            world.held += "people"
            press(world)
            assertNotNull(world.question)
            if (isCancelled) world.members.reauthentication.cancel() else world.members.reauthentication.confirmPassword(ACCOUNT_PASSWORD)
            runCurrent()
            assertEquals(if (isCancelled) MemberProblem.UNKNOWN else MemberProblem.NOT_CONFIRMED, world.problem)
            if (!isCancelled) assertTrue(world.state.notice!!.isUnclear)
            assertEquals(1, world.count("people"))
            world.release("people")
            runCurrent()
            assertHandedOver(world)
        }
        // Whoever closed the dialog is told nothing more.
        world { world ->
            loseTransfer(world)
            world.fail("transfer", refusal(403, "auth.reauth_required"))
            world.held += "people"
            press(world)
            world.members.endTransfer(world.team)
            runCurrent()
            assertNull(world.state.notice)
        }
    }

    /** Also without a lost answer: somebody else's transfer, or the reader's on another device. */
    @Test
    fun noWordOfAFailureStaysWhenTheListShowsTheNewOwner() {
        for (failure in listOf(ConnectException("refused"), refusal(429, "rate_limited", 5))) world { world ->
            world.fail("transfer", failure)
            press(world)
            assertNotNull(world.state.notice)
            world.roles += mapOf("Me" to "ADMIN", "Bob" to "OWNER")
            world.connect()
            runCurrent()
            assertHandedOver(world)
        }
    }

    @Test
    fun aLostAnswerToATransferThatWasNotDoneLeavesTheWord() = world { world ->
        world.fail("transfer", IOException("reset"))
        press(world)
        later(60_000)
        assertEquals(before, world.rows())
        assertEquals(MemberProblem.UNKNOWN, world.problem)
        assertEquals(1, world.count("people"))
        press(world)
        assertEquals(after, world.rows())
    }

    @Test
    fun anAnswerThatTakesTooLongIsLost() = world { world ->
        world.held += "transfer"
        press(world)
        later(29_999)
        assertNotNull(world.state.busy)
        later(1)
        assertNull(world.state.busy)
        assertEquals(1, world.count("people"))
        assertEquals("the list shows that it was done", toBob, world.state.handedOver)
    }

    @Test
    fun whatNeverLeftOrWasTooMuchIsNotRead() = world { world ->
        world.fail("transfer", ConnectException("refused"), refusal(429, "rate_limited", 5))
        press(world)
        assertEquals(MemberProblem.OFFLINE, world.problem)
        press(world)
        assertEquals(MemberProblem.RATE_LIMITED, world.problem)
        press(world)
        assertEquals("it rests", 2, world.count("transfer"))
        assertEquals(0, world.count("people"))
        assertEquals(before, world.rows())
        later(5_000)
        press(world)
        assertEquals(after, world.rows())
    }

    // Left

    @Test
    fun anAnswerAfterTheDialogWasClosedIsToldInTheList() {
        world { world ->
            world.held += "transfer"
            press(world)
            world.members.endTransfer(world.team)
            world.release("transfer")
            runCurrent()
            assertEquals(after, world.rows())
            assertEquals(toBob, world.state.handedOver)
        }
        world { world ->
            world.fail("transfer", refusal(409, "workspace.member_changed"))
            world.held += "transfer"
            press(world)
            world.members.endTransfer(world.team)
            world.release("transfer")
            runCurrent()
            assertEquals(MemberProblem.CHANGED, world.problem)
            // The next dialog begins without it.
            world.members.endTransfer(world.team)
            assertNull(world.state.notice)
        }
    }

    @Test
    fun theDialogTakesNoWordOfAnotherChange() = world { world ->
        world.fail("remove", ConnectException("refused"))
        world.members.remove(world.team, bob)
        runCurrent()
        world.members.endTransfer(world.team)
        assertEquals(MemberProblem.OFFLINE, world.problem)
    }

    @Test
    fun anAnswerFromBeforeARefusalSaysNothing() = world { world ->
        world.held += "transfer"
        press(world)
        world.refuseElsewhere()
        world.conversations.refresh("team")
        world.release("transfer")
        runCurrent()
        assertNull(world.state.handedOver)
        assertNull(world.state.busy)
        assertEquals("from the list", after, world.rows())
    }

    @Test
    fun nothingOutlivesTheSignIn() = world { world ->
        world.held += "transfer"
        press(world)
        world.signOut()
        world.signIn("b1")
        world.release("transfer")
        runCurrent()
        assertNull(world.state.handedOver)
        assertNull(world.state.busy)
        assertNull(world.rows())
    }

    /** The request has its token and waits for a connection when the reader signs out. */
    @Test
    fun aTransferWithoutAConnectionDoesNotOutliveTheSignIn() = world { world ->
        val connection = CompletableDeferred<Unit>()
        world.unconnected["transfer"] = connection
        press(world)
        world.signOut()
        connection.complete(Unit)
        runCurrent()
        assertEquals(0, world.count("transfer"))
        assertEquals("OWNER", world.roles["Me"])
    }

    // The screen of one workspace

    private fun screen(isRecent: Boolean, test: suspend TestScope.(MembersWorld, WorkspaceMembersViewModel) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val world = MembersWorld(scope)
        world.security.recent = isRecent
        val model = WorkspaceMembersViewModel(world.workspaces, world.members, world.conversations, PendingPushOpen(), world.tokens.signIns)
        try {
            world.workspaces.refresh()
            world.connect()
            runCurrent()
            model.show()
            runCurrent()
            world.asked.clear()
            test(world, model)
        } finally {
            model.viewModelScope.cancel()
            scope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    /** "other" has the same people and the same rights. */
    @Test
    fun anotherWorkspaceEndsTheTransferAndGetsNone() = screen(isRecent = false) { world, model ->
        model.transfer(world.team, bob)
        runCurrent()
        assertNotNull(model.reauthentication.state.value)
        world.workspaces.select("other")
        runCurrent()
        assertNull(model.reauthentication.state.value)
        model.show()
        runCurrent()
        world.security.recent = true
        // The dialog of "team" is still on screen for a moment.
        model.transfer(world.team, bob)
        later(60_000)
        assertEquals(1, world.count("transfer"))
        assertEquals(0, world.count("transfer", "other"))
        model.transfer(world.other, bob)
        runCurrent()
        assertEquals(1, world.count("transfer", "other"))
    }

    @Test
    fun theAnswerStaysInItsWorkspace() = screen(isRecent = true) { world, model ->
        world.held += "transfer"
        model.transfer(world.team, bob)
        runCurrent()
        world.workspaces.select("other")
        world.members.hide(world.team)
        runCurrent()
        val other = world.members.stateWithBlocked(world.other)
        world.release("transfer")
        runCurrent()
        assertNull(other.value.handedOver)
        assertEquals(toBob, world.state.handedOver)
        assertEquals("nobody looks at it", 0, world.count("people"))
    }

    @Test
    fun theDialogOfAnotherWorkspaceClosesNothingHere() = screen(isRecent = false) { world, model ->
        model.transfer(world.team, bob)
        runCurrent()
        model.endTransfer(world.other)
        runCurrent()
        assertNotNull(model.reauthentication.state.value)
        model.endTransfer(world.team)
        runCurrent()
        assertNull(model.reauthentication.state.value)
    }

    @Test
    fun aScreenThatGoesEndsTheTransfer() = screen(isRecent = false) { world, model ->
        model.transfer(world.team, bob)
        runCurrent()
        model.leave()
        runCurrent()
        assertNull(model.reauthentication.state.value)
        assertNull(world.state.busy)
        assertEquals(1, world.count("transfer"))
    }
}
