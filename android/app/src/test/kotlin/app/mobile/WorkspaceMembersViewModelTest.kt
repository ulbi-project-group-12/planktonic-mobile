package app.mobile

import app.mobile.chats.OpenResult
import app.mobile.push.PendingPushOpen
import app.mobile.ui.workspace.MemberConversation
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
            assertEquals(4, model.state.value.people?.size)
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
        repeat(2) { model.message(bob) }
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

    @Test
    fun aNewerWishWins() = screen { world, model ->
        world.held += "direct"
        model.message(bob)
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
            model.message(bob)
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
        model.message(bob)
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
            model.message(bob)
            runCurrent()
            assertEquals(MemberConversation.Failed(result), model.conversation.value)
        }
        assertEquals(0, world.count("people"))
        // Somebody who is out of the workspace: the list is read again, and the workspace stays.
        world.roles -= "Bob"
        model.message(bob)
        runCurrent()
        assertEquals(MemberConversation.Failed(OpenResult.Forbidden), model.conversation.value)
        assertEquals(1, world.count("people"))
        assertEquals(3, model.state.value.people?.size)
        assertFalse(world.closed.isRefusedWorkspace("team"))
        assertNull(waiting)
    }

    @Test
    fun theListIsOfTheWorkspaceThatIsOpen() = screen { world, model ->
        world.held += "people"
        world.workspaces.select("other")
        runCurrent()
        assertNull(model.state.value.people)
        model.show()
        runCurrent()
        assertEquals(1, world.count("people", "other"))
        world.signOut()
        runCurrent()
        assertNull(model.place.value)
        assertNull(model.state.value.people)
    }

    @Test
    fun theWishIsTakenOnceAndGoesWithTheWorkspace() = screen { world, model ->
        world.fail("remove", ConnectException("refused"))
        model.remove(bob.userId)
        runCurrent()
        assertNotNull(model.state.value.notice)
        model.wishOpen()
        runCurrent()
        assertNull(model.state.value.notice)
        assertTrue(model.takeWish())
        assertFalse(model.takeWish())
        model.wishOpen()
        world.workspaces.select("other")
        runCurrent()
        assertFalse(model.wish.value)
    }
}
