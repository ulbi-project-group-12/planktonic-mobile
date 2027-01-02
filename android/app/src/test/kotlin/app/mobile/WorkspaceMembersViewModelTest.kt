package app.mobile

import app.mobile.chats.OpenResult
import app.mobile.push.PendingPushOpen
import app.mobile.tasks.Place
import app.mobile.ui.workspace.MemberConversation
import app.mobile.ui.workspace.ShownMembers
import app.mobile.ui.workspace.WorkspaceMembersViewModel
import app.mobile.workspace.WorkspaceMember
import app.mobile.workspace.WorkspaceRole
import java.net.ConnectException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import androidx.lifecycle.viewModelScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The list of the workspace that is open, and the way from it to a conversation (UL-627). */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class WorkspaceMembersViewModelTest {
    private val bob = WorkspaceMember(userId("Bob"), "Bob", WorkspaceRole.MEMBER)
    private val conversation = "${idOf("dm:Bob")}"
    private val openings = PendingPushOpen()

    private fun screen(test: suspend TestScope.(MembersWorld, WorkspaceMembersViewModel) -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val world = MembersWorld(scope)
        val model = WorkspaceMembersViewModel(world.workspaces, world.members, world.conversations, openings, world.tokens.signIns)
        try {
            world.workspaces.refresh()
            world.connect()
            runCurrent()
            model.show()
            runCurrent()
            assertEquals(4, model.shown.value.state.people?.size)
            world.asked.clear()
            test(world, model)
        } finally {
            model.viewModelScope.cancel()
            scope.cancel()
            runCurrent()
            Dispatchers.resetMain()
        }
    }

    private val waiting get() = openings.openings.waiting.value

    @Test
    fun aMessageOpensTheConversationOnce() = screen { world, model ->
        // It is in the list before the next read of that answers.
        world.held += setOf("direct", "chats")
        repeat(2) { model.message(world.team, bob) }
        runCurrent()
        assertEquals(MemberConversation.Opening, model.conversation.value)
        assertNull(waiting)
        world.release("direct")
        runCurrent()
        assertEquals(1, world.count("direct"))
        assertEquals(conversation, waiting?.channelId)
        assertTrue(openings.openings.take(waiting!!, world.tokens.signIns.current, "team"))
        assertNull(model.conversation.value)
        assertTrue(world.conversations.isListed("team", conversation))
    }

    /** UL-1109: neither from a row that has the mark, nor from one that the list has marked since. */
    @Test
    fun nobodyWritesToSomebodyBlocked() = screen { world, model ->
        model.message(world.team, bob.copy(isBlocked = true))
        runCurrent()
        world.blocked += "Bob"
        model.refresh(world.team)
        runCurrent()
        model.message(world.team, bob)
        runCurrent()
        assertEquals(0, world.count("direct"))
        assertNull(model.conversation.value)
    }

    @Test
    fun aNewerWishWins() = screen { world, model ->
        world.held += "direct"
        model.message(world.team, bob)
        runCurrent()
        openings.openings.ask()
        world.release("direct")
        runCurrent()
        assertNull(waiting)
    }

    @Test
    fun aConversationThatIsNotReadyWhenTheScreenGoesOpensNowhere() {
        for (leave in listOf<suspend (MembersWorld, WorkspaceMembersViewModel) -> Unit>(
            { _, model -> model.leave() },
            { world, _ -> world.workspaces.select("other") },
            { world, _ -> world.signOut() },
        )) screen { world, model ->
            world.held += "direct"
            model.message(world.team, bob)
            runCurrent()
            leave(world, model)
            runCurrent()
            world.release("direct")
            runCurrent()
            assertNull(waiting)
            assertNull(model.conversation.value)
        }
    }

    @Test
    fun anAnswerFromBeforeARefusalOpensNothing() = screen { world, model ->
        world.held += "direct"
        model.message(world.team, bob)
        runCurrent()
        world.refuseElsewhere()
        world.conversations.refresh("team")
        world.release("direct")
        runCurrent()
        assertNull(waiting)
        assertNull(model.conversation.value)
    }

    @Test
    fun whyAConversationDidNotOpenIsTold() = screen { world, model ->
        world.fail("direct", ConnectException("refused"), httpError(500))
        for (result in listOf(OpenResult.Offline, OpenResult.Unavailable)) {
            model.message(world.team, bob)
            runCurrent()
            assertEquals(MemberConversation.Failed(result), model.conversation.value)
        }
        assertEquals(0, world.count("people"))
        // Somebody who is out of the workspace: the list is read again, and the workspace stays.
        world.roles -= "Bob"
        model.message(world.team, bob)
        runCurrent()
        assertEquals(MemberConversation.Failed(OpenResult.Forbidden), model.conversation.value)
        assertEquals(1, world.count("people"))
        assertEquals(3, model.shown.value.state.people?.size)
        assertFalse(world.closed.isRefusedWorkspace("team"))
        assertNull(waiting)
    }

    @Test
    fun theListIsOfTheWorkspaceThatIsOpen() = screen { world, model ->
        world.held += "people"
        world.workspaces.select("other")
        runCurrent()
        assertNull(model.shown.value.state.people)
        model.show()
        runCurrent()
        assertEquals(1, world.count("people", "other"))
        world.signOut()
        runCurrent()
        assertNull(model.place.value)
        assertNull(model.shown.value.state.people)
    }

    /** The rows or the question of "team" are still on screen, and "other" is open already, with the same people and the same rights. */
    @Test
    fun whatIsPressedInOneWorkspaceIsNotDoneInTheNext() = screen { world, model ->
        world.workspaces.select("other")
        runCurrent()
        model.show()
        runCurrent()
        assertEquals(ShownMembers(world.other, world.members.stateWithBlocked(world.other).value), model.shown.value)
        assertTrue(model.shown.value.state.people!!.any { it.userId == bob.userId })
        world.asked.clear()
        for (press in listOf<(Place) -> Unit>({ model.remove(it, bob.userId) }, { model.setRole(it, bob.userId, WorkspaceRole.ADMIN) }, { model.message(it, bob) }, model::refresh)) {
            press(world.team)
            runCurrent()
            assertEquals(emptyList<String>(), world.asked.map { "${it.name} ${it.slug}" })
            assertNull(model.conversation.value)
        }
        // The same of the one that is open.
        model.setRole(world.other, bob.userId, WorkspaceRole.ADMIN)
        runCurrent()
        assertEquals(1, world.count("role", "other"))
    }

    @Test
    fun theWishIsTakenOnceAndGoesWithTheWorkspace() = screen { world, model ->
        world.fail("remove", ConnectException("refused"))
        model.remove(world.team, bob.userId)
        runCurrent()
        assertNotNull(model.shown.value.state.notice)
        model.wishOpen()
        runCurrent()
        assertNull(model.shown.value.state.notice)
        assertTrue(model.takeWish())
        assertFalse(model.takeWish())
        model.wishOpen()
        world.workspaces.select("other")
        runCurrent()
        assertFalse(model.wish.value)
    }
}
