package app.mobile

import app.mobile.realtime.UnconfirmedRows
import app.mobile.workspace.MemberProblem
import app.mobile.workspace.MembersFailure
import app.mobile.workspace.WorkspaceMembersState
import app.mobile.workspace.WorkspaceRole
import java.io.IOException
import java.net.ConnectException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val LIMIT = UnconfirmedRows.LIMIT_MS

/** The people of a workspace: every event against every state (UL-627). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WorkspaceMembersRepositoryTest {
    private val all = listOf("Me OWNER", "Ann ADMIN", "Bob MEMBER", "cid MEMBER")
    private val ann = userId("Ann")
    private val bob = userId("Bob")

    /** With [isOpen] the connection is up, the list is on screen and read. */
    private fun world(isOpen: Boolean = true, test: suspend TestScope.(MembersWorld) -> Unit) = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val world = MembersWorld(scope)
            world.workspaces.refresh()
            world.connect()
            runCurrent()
            if (isOpen) {
                world.members.show(world.team)
                runCurrent()
                assertEquals(all, world.rows())
                world.asked.clear()
            }
            test(world)
        } finally {
            scope.cancel()
        }
    }

    private fun TestScope.later(millis: Long) {
        advanceTimeBy(millis)
        runCurrent()
    }

    private val MembersWorld.problem get() = state.notice?.problem

    // Reading

    @Test
    fun aVisitReadsOnce() = world(isOpen = false) { world ->
        world.held += "people"
        world.members.show(world.team)
        runCurrent()
        world.members.show(world.team)
        runCurrent()
        assertEquals(WorkspaceMembersState(), world.state)
        world.release("people")
        runCurrent()
        assertEquals(1, world.count("people"))
        assertEquals(1, world.count("own"))
        assertEquals(all, world.rows())
        assertEquals(WorkspaceRole.OWNER, world.state.viewerRole)
    }

    @Test
    fun rowsNeedBothAnswers() = world(isOpen = false) { world ->
        world.held += "own"
        world.members.show(world.team)
        runCurrent()
        assertNull(world.rows())
        world.fail("own", httpError(500))
        world.release("own")
        runCurrent()
        assertNotNull(world.rows())
        world.members.refresh(world.team)
        runCurrent()
        // The rows of before, and a word.
        assertEquals(all, world.rows())
        assertEquals(MembersFailure.FAILED, world.state.failure)
        world.members.refresh(world.team)
        runCurrent()
        assertNull(world.state.failure)
    }

    @Test
    fun aHiddenListIsReadWhenItComesBack() = world { world ->
        world.members.hide(world.team)
        world.roles["Bob"] = "ADMIN"
        world.hearChanged()
        runCurrent()
        later(60_000)
        assertEquals("nobody looks", 0, world.count("people"))
        assertNull(world.state.viewerRole)
        world.members.show(world.team)
        runCurrent()
        assertEquals(1, world.count("people"))
        assertTrue("Bob ADMIN" in world.rows()!!)
    }

    @Test
    fun aPullReads() = world { world ->
        world.held += "people"
        world.members.refresh(world.team)
        world.members.refresh(world.team)
        runCurrent()
        assertTrue(world.state.isPulled)
        assertEquals(all, world.rows())
        world.release("people")
        runCurrent()
        assertFalse(world.state.isPulled)
        assertEquals(1, world.count("people"))
    }

    @Test
    fun aFailedReadKeepsRowsOnlyWithoutDoubt() = world { world ->
        world.fail("people", httpError(500))
        world.members.refresh(world.team)
        runCurrent()
        assertEquals(all, world.rows())
        assertEquals(MembersFailure.FAILED, world.state.failure)
        world.disconnect()
        world.fail("people", IOException("no route"))
        world.members.refresh(world.team)
        runCurrent()
        assertNull("without a connection nobody knows", world.rows())
        assertEquals(MembersFailure.FAILED, world.state.failure)
        later(600_000)
        assertEquals("nothing is repeated by itself", 2, world.count("people"))
    }

    @Test
    fun aBareRefusalClosesNothing() = world { world ->
        for (error in listOf(bareError(403), bareError(404), refusal(403, "auth.email_not_verified"))) {
            world.fail("people", error)
            world.members.refresh(world.team)
            runCurrent()
            assertEquals(all, world.rows())
            assertEquals(MembersFailure.FAILED, world.state.failure)
            assertFalse(world.closed.isRefusedWorkspace("team"))
        }
    }

    @Test
    fun aRefusedReadClosesTheWorkspace() {
        for (name in listOf("people", "own")) world { world ->
            world.fail(name, refusal(403, "workspace.read_forbidden"))
            // The list of the chats, which is read after it, would open it again.
            repeat(5) { world.fail("chats", refusal(404, "workspace.not_found")) }
            world.members.refresh(world.team)
            runCurrent()
            assertNull(world.rows())
            assertNull(world.state.viewerRole)
            assertEquals(MembersFailure.WORKSPACE_GONE, world.state.failure)
            assertTrue(world.closed.isRefusedWorkspace("team"))
        }
    }

    @Test
    fun aRestedReadGoesOnce() = world { world ->
        world.fail("people", httpError(429, """{"retryAfterMs":30000}"""))
        world.members.refresh(world.team)
        runCurrent()
        repeat(3) { world.hearChanged() }
        later(29_000)
        assertEquals(1, world.count("people"))
        later(1_001)
        assertEquals(2, world.count("people"))
        later(600_000)
        assertEquals(2, world.count("people"))
        // A press does not wait.
        world.fail("people", httpError(429, """{"retryAfterMs":30000}"""))
        world.members.refresh(world.team)
        runCurrent()
        world.members.refresh(world.team)
        runCurrent()
        assertEquals(4, world.count("people"))
        assertNull(world.state.failure)
        later(60_000)
        assertEquals(4, world.count("people"))
    }

    // The connection

    @Test
    fun afterAConnectRowsOfBeforeStayTwoSeconds() = world { world ->
        world.held += "people"
        world.disconnect()
        later(60_000)
        assertEquals(all, world.rows())
        world.connect()
        later(LIMIT - 1)
        assertEquals(all, world.rows())
        later(1)
        assertNull(world.rows())
        assertNull(world.state.viewerRole)
        world.release("people")
        runCurrent()
        assertEquals(all, world.rows())
        later(60_000)
        assertEquals("read again in time", all, world.rows())
    }

    @Test
    fun afterAConnectAFailedReadTakesTheRows() = world { world ->
        world.disconnect()
        world.fail("people", httpError(503))
        world.connect()
        runCurrent()
        assertNull(world.rows())
        assertEquals(MembersFailure.FAILED, world.state.failure)
    }

    @Test
    fun afterAConnectAnAnswerOfBeforeSaysNothing() = world { world ->
        world.held += "people"
        world.members.refresh(world.team)
        runCurrent()
        world.disconnect()
        world.roles -= "Bob"
        world.held.clear()
        world.connect()
        runCurrent()
        assertFalse("Bob MEMBER" in world.rows()!!)
        world.release("people")
        runCurrent()
        assertFalse("Bob MEMBER" in world.rows()!!)
        later(60_000)
        assertNotNull("read in time", world.rows())
    }

    /** The connect comes at any moment of the answer of before, also too late to stop it. */
    @Test
    fun anAnswerThatMeetsTheConnectConfirmsNothing() {
        var met = 0
        for (moment in 1..40) world { world ->
            world.held += "people"
            world.members.refresh(world.team)
            runCurrent()
            val old = world.asked.last { it.name == "people" }
            var reads = 0
            world.tokens.onSessionRead = {
                if (++reads == moment) {
                    met += 1
                    world.members.connected()
                }
            }
            old.gate.complete(Unit)
            runCurrent()
            world.tokens.onSessionRead = {}
            if (reads < moment) return@world
            // The read of the connect has no answer yet.
            later(LIMIT)
            if (world.count("people") == 2) assertNull("$moment", world.rows())
        }
        assertTrue("$met", met > 1)
    }

    @Test
    fun hiddenRowsGoWithAConnect() = world { world ->
        world.members.hide(world.team)
        world.disconnect()
        world.connect()
        runCurrent()
        assertNull(world.rows())
        assertEquals(0, world.count("people"))
    }

    @Test
    fun aWriteOutlivesAConnect() = world { world ->
        world.held += setOf("role", "people")
        world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
        runCurrent()
        world.disconnect()
        world.connect()
        later(LIMIT)
        assertNull(world.rows())
        assertNotNull(world.state.busy)
        world.release("role")
        runCurrent()
        assertNull(world.state.busy)
        world.release("people")
        runCurrent()
        assertTrue("Bob ADMIN" in world.rows()!!)
        assertEquals(1, world.count("role"))
    }

    @Test
    fun aChangedRightIsReadAgain() = world { world ->
        world.roles["Me"] = "MEMBER"
        world.held += "own"
        world.hearChanged("other")
        runCurrent()
        assertEquals(WorkspaceRole.OWNER, world.state.viewerRole)
        world.hearChanged()
        runCurrent()
        assertNull("unknown until it is read", world.state.viewerRole)
        world.members.remove(world.team, bob)
        runCurrent()
        assertEquals(0, world.count("remove"))
        world.release("own")
        runCurrent()
        assertEquals(WorkspaceRole.MEMBER, world.state.viewerRole)
        assertEquals(1, world.count("own"))
    }

    // Changing

    @Test
    fun aRoleChanges() = world { world ->
        world.held += "role"
        world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
        runCurrent()
        assertEquals("nothing before the answer", all, world.rows())
        assertEquals(bob, world.state.busy?.userId)
        world.release("role")
        runCurrent()
        assertEquals(listOf("Me OWNER", "Ann ADMIN", "Bob ADMIN", "cid MEMBER"), world.rows())
        assertNull(world.state.busy)
        assertNull(world.state.notice)
        assertEquals(1, world.count("role"))
        assertEquals("no read after it", 0, world.count("people"))
    }

    @Test
    fun aRemovalTakesTheRow() = world { world ->
        world.held += "remove"
        world.members.remove(world.team, ann)
        runCurrent()
        assertEquals(all, world.rows())
        world.release("remove")
        runCurrent()
        assertEquals(all - "Ann ADMIN", world.rows())
        assertEquals(0, world.count("people"))
    }

    @Test
    fun oneChangeAtATime() = world { world ->
        world.held += "role"
        repeat(2) { world.members.setRole(world.team, bob, WorkspaceRole.ADMIN) }
        world.members.remove(world.team, ann)
        runCurrent()
        assertEquals(listOf("role"), world.asked.map { it.name })
    }

    @Test
    fun nothingIsSentWithoutTheRight() = world { world ->
        world.members.setRole(world.team, bob, WorkspaceRole.MEMBER)
        world.members.setRole(world.team, bob, WorkspaceRole.OWNER)
        world.members.remove(world.team, "$ME")
        world.members.remove(world.team, userId("Nobody"))
        world.roles["Me"] = "ADMIN"
        world.members.refresh(world.team)
        runCurrent()
        world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
        world.members.remove(world.team, ann)
        // A role that this app does not know.
        world.roles["Me"] = "GUEST"
        world.members.refresh(world.team)
        runCurrent()
        world.members.remove(world.team, bob)
        runCurrent()
        assertEquals(0, world.count("role") + world.count("remove"))
    }

    /** The two answers of a read can be of two moments: the reader's own row may have another role than the reader. */
    @Test
    fun nobodyChangesThemself() = world { world ->
        world.roles["Me"] = "MEMBER"
        world.ownRole = "OWNER"
        world.hearChanged()
        runCurrent()
        assertTrue("Me MEMBER" in world.rows()!!)
        assertEquals(WorkspaceRole.OWNER, world.state.viewerRole)
        world.members.remove(world.team, "$ME")
        world.members.setRole(world.team, "$ME", WorkspaceRole.ADMIN)
        runCurrent()
        assertEquals(0, world.count("role") + world.count("remove"))
    }

    @Test
    fun nobodyIsChangedWhileTheReaderIsNotKnown() = world { world ->
        world.signOut()
        world.signIn("next", isKnown = false)
        val next = world.team.copy(signIn = world.tokens.signIns.current!!)
        world.members.show(next)
        runCurrent()
        assertEquals(all, world.rows(next))
        world.members.remove(next, bob)
        runCurrent()
        assertEquals(0, world.count("remove"))
        world.tokens.noteUser("$ME")
        world.members.remove(next, bob)
        runCurrent()
        assertEquals(1, world.count("remove"))
    }

    @Test
    fun aReadFromBeforeTheWriteSaysNothing() = world { world ->
        for (isRemoval in listOf(false, true)) {
            world.held += "people"
            world.members.refresh(world.team)
            runCurrent()
            val old = world.asked.last { it.name == "people" }
            if (isRemoval) world.members.remove(world.team, ann) else world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
            runCurrent()
            val mine = world.rows()
            old.gate.complete(Unit)
            runCurrent()
            assertEquals(mine, world.rows())
            assertTrue("the next one is out", world.asked.last { it.name == "people" } !== old)
            world.release("people")
            runCurrent()
            assertEquals(mine, world.rows())
        }
        assertEquals(listOf("Me OWNER", "Bob ADMIN", "cid MEMBER"), world.rows())
        assertEquals(4, world.count("people"))
    }

    @Test
    fun aForbiddenWriteTakesTheRightAndReadsOnce() {
        for (isRemoval in listOf(false, true)) world { world ->
            world.roles["Me"] = "MEMBER"
            world.held += "people"
            if (isRemoval) world.members.remove(world.team, bob) else world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
            runCurrent()
            assertNull(world.state.viewerRole)
            assertEquals(all, world.rows())
            assertEquals(MemberProblem.FORBIDDEN, world.problem)
            world.release("people")
            later(600_000)
            assertEquals(1, world.count("people"))
            assertEquals(WorkspaceRole.MEMBER, world.state.viewerRole)
            assertEquals(MemberProblem.FORBIDDEN, world.problem)
        }
    }

    /** The read after a refusal fails too: that is the end of it. */
    @Test
    fun theReadAfterARefusalIsOne() = world { world ->
        world.roles["Me"] = "MEMBER"
        world.fail("people", httpError(500), httpError(500))
        world.members.remove(world.team, bob)
        later(600_000)
        assertEquals(1, world.count("people"))
        assertNull(world.state.viewerRole)
        assertEquals(MembersFailure.FAILED, world.state.failure)
    }

    @Test
    fun aChangedMemberIsReadOnce() = world { world ->
        world.fail("remove", refusal(409, "workspace.member_changed"))
        world.roles["Bob"] = "ADMIN"
        world.members.remove(world.team, bob)
        later(600_000)
        assertEquals(MemberProblem.CHANGED, world.problem)
        assertEquals(1, world.count("people"))
        assertEquals(1, world.count("remove"))
        assertTrue("Bob ADMIN" in world.rows()!!)
        assertEquals(WorkspaceRole.OWNER, world.state.viewerRole)
    }

    @Test
    fun somebodyWhoLeftGoes() {
        for (isRemoval in listOf(false, true)) world { world ->
            world.roles -= "Bob"
            world.held += "people"
            if (isRemoval) world.members.remove(world.team, bob) else world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
            runCurrent()
            assertEquals(all - "Bob MEMBER", world.rows())
            assertEquals(MemberProblem.LEFT, world.problem)
            assertFalse(world.closed.isRefusedWorkspace("team"))
            world.release("people")
            later(600_000)
            assertEquals(1, world.count("people"))
            assertEquals(MemberProblem.LEFT, world.problem)
        }
    }

    @Test
    fun aRepeatedRemovalIsDone() = world { world ->
        // It gets there after the read that follows the lost answer.
        world.fail("remove", httpError(503))
        world.members.remove(world.team, bob)
        runCurrent()
        assertEquals(MemberProblem.UNKNOWN, world.problem)
        assertEquals(all, world.rows())
        world.roles -= "Bob"
        world.members.remove(world.team, bob)
        runCurrent()
        assertNull(world.state.notice)
        assertEquals(all - "Bob MEMBER", world.rows())
        assertEquals(2, world.count("people"))
    }

    @Test
    fun aWriteThatFindsNoWorkspaceClosesIt() = world { world ->
        world.isMember = false
        world.members.remove(world.team, bob)
        later(600_000)
        assertTrue(world.closed.isRefusedWorkspace("team"))
        assertNull(world.rows())
        assertEquals(WorkspaceMembersState(failure = MembersFailure.WORKSPACE_GONE), world.state)
        assertEquals(0, world.count("people"))
    }

    @Test
    fun aLostAnswerIsReadOnce() {
        for (error in listOf(httpError(500), httpError(408), bareError(403), bareError(404), IOException("reset"))) {
            for (isRemoval in listOf(false, true)) world { world ->
                val name = if (isRemoval) "remove" else "role"
                fun act() = if (isRemoval) world.members.remove(world.team, bob) else world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
                // Not done.
                world.fail(name, error)
                act()
                later(600_000)
                assertEquals("$error", MemberProblem.UNKNOWN, world.problem)
                assertEquals(all, world.rows())
                assertEquals(1, world.count(name))
                assertEquals(1, world.count("people"))
                assertEquals(WorkspaceRole.OWNER, world.state.viewerRole)
                // Done: the list says it, and there is nothing more to say.
                world.lose(name, if (error is IOException) IOException("reset") else httpError(500))
                world.held += "people"
                act()
                runCurrent()
                assertEquals(MemberProblem.UNKNOWN, world.problem)
                world.release("people")
                later(600_000)
                assertNull(world.state.notice)
                assertFalse("Bob MEMBER" in world.rows()!!)
                assertEquals(2, world.count(name))
                assertEquals(2, world.count("people"))
            }
        }
    }

    /** The server had done it, and refuses the same role again. */
    @Test
    fun aRepeatedRoleIsDone() = world { world ->
        world.lose("role", httpError(500))
        world.fail("people", httpError(500))
        world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
        runCurrent()
        assertEquals(all, world.rows())
        world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
        runCurrent()
        assertEquals(2, world.count("role"))
        assertNull(world.state.notice)
        assertTrue("Bob ADMIN" in world.rows()!!)
        assertEquals(WorkspaceRole.OWNER, world.state.viewerRole)
    }

    @Test
    fun anAnswerThatTakesTooLongIsLost() = world { world ->
        world.held += "remove"
        world.members.remove(world.team, bob)
        later(29_000)
        assertNotNull(world.state.busy)
        later(1_001)
        assertNull(world.state.busy)
        // The server had done it, and the read shows that.
        assertNull(world.state.notice)
        assertEquals(all - "Bob MEMBER", world.rows())
        assertEquals(1, world.count("remove"))
    }

    @Test
    fun whatNeverLeftIsNotRead() = world { world ->
        world.fail("role", ConnectException("refused"))
        world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
        later(600_000)
        assertEquals(MemberProblem.OFFLINE, world.problem)
        assertEquals(0, world.count("people"))
        assertEquals(1, world.count("role"))
        // A removal that never left is none that may be done.
        world.fail("remove", ConnectException("refused"))
        world.members.remove(world.team, bob)
        runCurrent()
        world.roles -= "Bob"
        world.members.remove(world.team, bob)
        runCurrent()
        assertEquals(MemberProblem.LEFT, world.problem)
    }

    @Test
    fun aLimitedWriteRests() = world { world ->
        world.fail("role", httpError(429, """{"retryAfterMs":30000}"""))
        world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
        runCurrent()
        assertEquals(MemberProblem.RATE_LIMITED, world.problem)
        assertFalse(world.state.canChange)
        world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
        later(29_000)
        assertEquals(listOf("role"), world.asked.map { it.name })
        later(1_001)
        assertTrue(world.state.canChange)
        world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
        runCurrent()
        assertEquals(2, world.count("role"))
        assertTrue("Bob ADMIN" in world.rows()!!)
    }

    @Test
    fun aRefusalOfTheAccountTakesNoRight() {
        for (error in listOf(refusal(403, "auth.email_not_verified"), refusal(400, "validation.failed"), refusal(404, "resource.not_found"))) world { world ->
            world.fail("remove", error)
            world.members.remove(world.team, bob)
            runCurrent()
            assertEquals(MemberProblem.FAILED, world.problem)
            assertEquals(WorkspaceRole.OWNER, world.state.viewerRole)
            assertEquals(all, world.rows())
            assertEquals(0, world.count("people"))
        }
    }

    // The workspace is refused

    @Test
    fun aRefusalElsewhereHidesAll() = world { world ->
        world.fail("role", httpError(500))
        world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
        runCurrent()
        assertNotNull(world.state.notice)
        world.isMember = false
        world.refuseElsewhere()
        runCurrent()
        assertEquals(WorkspaceMembersState(failure = MembersFailure.WORKSPACE_GONE), world.state)
    }

    @Test
    fun aRefusedWorkspaceIsNotAsked() = world { world ->
        world.isMember = false
        world.refuseElsewhere()
        runCurrent()
        world.members.show(world.team)
        world.members.remove(world.team, bob)
        world.hearChanged()
        world.disconnect()
        world.connect()
        runCurrent()
        assertEquals(0, world.count("people") + world.count("own") + world.count("remove"))
        // "Try again" asks for the chats, and that alone opens it.
        val chats = world.count("chats")
        world.members.refresh(world.team)
        runCurrent()
        assertEquals(chats + 1, world.count("chats"))
        assertEquals(0, world.count("people"))
        assertEquals(MembersFailure.WORKSPACE_GONE, world.state.failure)
    }

    @Test
    fun aWorkspaceThatIsBackIsReadOnce() = world { world ->
        world.isMember = false
        world.refuseElsewhere()
        runCurrent()
        assertNull(world.rows())
        world.isMember = true
        world.members.refresh(world.team)
        later(60_000)
        assertFalse(world.closed.isRefusedWorkspace("team"))
        assertEquals(all, world.rows())
        assertNull(world.state.failure)
        assertEquals(1, world.count("people"))
    }

    /** Refused and open again while the read is out: its answer can be of before. */
    @Test
    fun aReadFromBeforeARefusalSaysNothing() = world { world ->
        world.held += "people"
        world.members.refresh(world.team)
        runCurrent()
        val old = world.asked.last { it.name == "people" }
        world.refuseElsewhere()
        world.conversations.refresh("team")
        old.gate.complete(Unit)
        runCurrent()
        assertNull(world.rows())
        world.release("people")
        runCurrent()
        assertEquals(all, world.rows())
        assertEquals(2, world.count("people"))
    }

    @Test
    fun anAnswerFromBeforeARefusalSaysNothing() = world { world ->
        for (error in listOf(null, refusal(403, "workspace.member_remove_forbidden"), httpError(500))) {
            world.held += "remove"
            error?.let { world.fail("remove", it) }
            world.members.remove(world.team, if (error == null) ann else bob)
            runCurrent()
            world.refuseElsewhere()
            world.conversations.refresh("team")
            runCurrent()
            val rows = world.rows()
            world.release("remove")
            runCurrent()
            assertNull("$error", world.state.notice)
            assertNull(world.state.busy)
            assertEquals(WorkspaceRole.OWNER, world.state.viewerRole)
            assertEquals(rows, world.rows())
        }
    }

    /** The answers are taken in before anybody here has heard of the refusal, and the workspace is open again by then. */
    @Test
    fun aRefusalThatNobodyHasHeardOfCounts() {
        for (isWrite in listOf(false, true)) runTest {
            val slow = TestCoroutineScheduler()
            val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
            val world = MembersWorld(scope, membersScope = CoroutineScope(scope.coroutineContext + StandardTestDispatcher(slow)))
            fun run() = repeat(5) {
                runCurrent()
                slow.runCurrent()
            }
            world.workspaces.refresh()
            world.connect()
            world.members.show(world.team)
            run()
            assertEquals(all, world.rows())
            val name = if (isWrite) "remove" else "people"
            world.held += name
            if (isWrite) {
                world.fail("remove", refusal(403, "workspace.member_remove_forbidden"))
                world.members.remove(world.team, bob)
            } else {
                world.members.refresh(world.team)
            }
            run()
            val old = world.asked.last { it.name == name }
            world.held += "people"
            old.gate.complete(Unit)
            world.refuseElsewhere()
            world.conversations.refresh("team")
            assertFalse(world.closed.isRefusedWorkspace("team"))
            run()
            assertNull("write $isWrite", world.rows())
            assertNull(world.state.notice)
            world.release("people")
            run()
            assertEquals(all, world.rows())
            scope.cancel()
        }
    }

    @Test
    fun aWriteDoesNotLeaveAfterARefusal() = world { world ->
        world.members.remove(world.team, bob)
        // The workspace is refused and open again while the request waits for its turn.
        world.refuseElsewhere()
        world.conversations.refresh("team")
        runCurrent()
        assertEquals(0, world.count("remove"))
        assertNull(world.state.busy)
    }

    /** The request has its token and waits for a connection when the reader signs out. */
    @Test
    fun aWriteWithoutAConnectionDoesNotOutliveTheSignIn() {
        for (name in listOf("role", "remove")) world { world ->
            val connection = CompletableDeferred<Unit>()
            world.unconnected[name] = connection
            if (name == "role") world.members.setRole(world.team, bob, WorkspaceRole.ADMIN) else world.members.remove(world.team, bob)
            runCurrent()
            world.signOut()
            connection.complete(Unit)
            runCurrent()
            assertEquals(0, world.count(name))
            assertEquals("MEMBER", world.roles["Bob"])
        }
    }

    /** The answer was lost, the list could not be read, and the next try came to nothing: no word of that is left once the list shows what was asked for. */
    @Test
    fun aFailureAfterALostAnswerGoesWithTheList() {
        for (isRemoval in listOf(false, true)) for (failure in listOf(ConnectException("refused"), refusal(429, "rate_limited", 5), refusal(400, "validation_failed"))) world { world ->
            val name = if (isRemoval) "remove" else "role"
            fun act() = if (isRemoval) world.members.remove(world.team, bob) else world.members.setRole(world.team, bob, WorkspaceRole.ADMIN)
            world.lose(name, IOException("reset"))
            world.fail("people", httpError(500))
            act()
            runCurrent()
            world.fail(name, failure)
            act()
            runCurrent()
            assertEquals(all, world.rows())
            assertNotNull(world.state.notice)
            world.members.refresh(world.team)
            runCurrent()
            assertEquals(if (isRemoval) all - "Bob MEMBER" else all.map { if (it == "Bob MEMBER") "Bob ADMIN" else it }, world.rows())
            assertNull("$name $failure", world.state.notice)
        }
    }

    // Another place

    @Test
    fun anAnswerAfterASwitchStaysInItsWorkspace() = world { world ->
        world.held += "remove"
        world.members.remove(world.team, bob)
        runCurrent()
        world.members.hide(world.team)
        world.members.show(world.other)
        runCurrent()
        assertNull(world.members.stateWithBlocked(world.other).value.busy)
        world.roles["Me"] = "MEMBER"
        world.release("remove")
        runCurrent()
        assertTrue("its own read was asked before", "Bob MEMBER" !in world.rows(world.other)!!)
        assertNull(world.members.stateWithBlocked(world.other).value.notice)
        assertEquals(1, world.count("people", "other"))
        assertEquals(0, world.count("people", "team"))
        assertEquals(all - "Bob MEMBER", world.rows())
    }

    @Test
    fun nothingOutlivesTheSignIn() = world { world ->
        world.held += setOf("remove", "people")
        world.members.remove(world.team, bob)
        world.members.refresh(world.team)
        runCurrent()
        val shown = world.members.stateWithBlocked(world.team)
        world.signOut()
        assertEquals("for a screen that still looks", WorkspaceMembersState(), shown.value)
        world.signIn("next")
        val next = world.team.copy(signIn = world.tokens.signIns.current!!)
        world.members.show(next)
        // The place of before is nobody's.
        world.members.show(world.team)
        world.release("remove")
        world.asked.filter { it.name == "people" }[0].gate.complete(Unit)
        runCurrent()
        assertEquals(WorkspaceMembersState(), world.state)
        assertEquals(WorkspaceMembersState(), world.members.stateWithBlocked(next).value)
        world.release("people")
        runCurrent()
        assertNotNull(world.rows(next))
        assertNull(world.members.stateWithBlocked(next).value.busy)
        assertNull(world.rows())
    }

    @Test
    fun aNewVisitForgetsOldWords() = world { world ->
        world.fail("remove", ConnectException("refused"))
        world.members.remove(world.team, bob)
        runCurrent()
        world.members.hide(world.team)
        world.members.show(world.team)
        runCurrent()
        assertNotNull("a rotation keeps them", world.state.notice)
        world.members.start(world.team)
        assertNull(world.state.notice)
    }
}
