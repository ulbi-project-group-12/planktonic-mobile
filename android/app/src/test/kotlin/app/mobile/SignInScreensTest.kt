package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.chats.DepartedChats
import app.mobile.auth.SessionApi
import app.mobile.auth.SignOutHook
import app.mobile.auth.Tokens
import app.mobile.chats.NewGroups
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.SavedRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.push.PendingPushOpen
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.ui.chats.NewMessageState
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.saved.SavedViewModel
import app.mobile.ui.workspace.WorkspaceFormState
import app.mobile.ui.workspace.WorkspaceViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The activity keeps its view models across accounts: the next user sees nothing of the last one's work (UL-783). */
@OptIn(ExperimentalCoroutinesApi::class)
class SignInScreensTest {
    private val tokens = signedInStore()
    private val invites = FakeInviteApi()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada")) }
    }
    private val pendingInvite = PendingInvite()
    private val workspaces =
        WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), pendingInvite, SessionApi(workspaceApi), SessionApi(invites), tokens.signIns)
    private val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
    private val api = FakeMessagesApi().apply { server += serverMessage(1, author = ME) }
    private val messages = MessageRepository(
        FakeMessageDao(), SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1_765_000_000_000L }, tokens.signIns,
    )
    private val conversations = ConversationRepository(
        FakeConversationDao(), SessionApi(FakeChannelsApi()), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
    )

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun signInAsAnother() = tokens.signIns.change {
        listOf<SignOutHook>(messages, conversations, workspaces).forEach { it.onSignOut() }
        tokens.save(Tokens("next", "next-refresh"))
    }

    @Test
    fun theNextUserGetsTheirOwnWorkspacesAndNoFormOfTheLastOne() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = WorkspaceViewModel(workspaces, pendingInvite, tokens.signIns)
        backgroundScope.launch { viewModel.state.collect {} }
        advanceUntilIdle()
        assertEquals(listOf("team"), viewModel.state.value?.workspaces?.map { it.slug })

        workspaceApi.get = { throw IOException("offline") }
        viewModel.select("team")
        viewModel.startCreate()
        advanceUntilIdle()
        assertNotNull(viewModel.form.value.result)
        workspaceApi.list = { listOf(workspace("theirs")) }
        signInAsAnother()
        advanceUntilIdle()

        assertEquals(listOf("theirs"), viewModel.state.value?.workspaces?.map { it.slug })
        assertTrue(viewModel.state.value?.synced == true)
        assertEquals(WorkspaceFormState(), viewModel.form.value)
        assertFalse(viewModel.creating.value)
        viewModel.viewModelScope.cancel()
    }

    /** The server answers a choice of a workspace late, and the user has opened a conversation meanwhile: they stay there. */
    @Test
    fun aLateAnswerToAChoiceMovesNobodyFromWhatTheyOpenedSince() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        workspaceApi.list = { listOf(workspace("team"), workspace("other")) }
        val pushOpen = app.mobile.push.PendingPushOpen()
        val viewModel = WorkspaceViewModel(workspaces, pendingInvite, tokens.signIns, pushOpen)
        backgroundScope.launch { viewModel.state.collect {} }
        advanceUntilIdle()
        val answer = workspaceApi.get
        for ((opens, expected) in listOf(true to "team", false to "other")) {
            val gate = kotlinx.coroutines.CompletableDeferred<Unit>()
            workspaceApi.get = { gate.await().let { _ -> answer(it) } }
            viewModel.select("other")
            advanceUntilIdle()
            if (opens) pushOpen.openings.go("team")
            gate.complete(Unit)
            advanceUntilIdle()
            assertEquals(expected, viewModel.state.value?.current?.slug)
            assertEquals(WorkspaceFormState(), viewModel.form.value)
        }
        viewModel.viewModelScope.cancel()
    }

    /** The workspaces and the invitation were off screen when the account changed: their first value is not the last one's. */
    @Test
    fun theNextUserNeverSeesTheWorkspacesOrTheInvitationOfTheLastOne() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = WorkspaceViewModel(workspaces, pendingInvite, tokens.signIns)
        pendingInvite.set("token")
        val screen = backgroundScope.launch { viewModel.state.collect {} }
        val sheet = backgroundScope.launch { viewModel.invite.collect {} }
        advanceUntilIdle()
        screen.cancel()
        sheet.cancel()
        advanceTimeBy(60_000)
        assertEquals("the same person has them at once", listOf("team"), viewModel.state.value?.workspaces?.map { it.slug })
        assertNotNull(viewModel.invite.value)

        signInAsAnother()
        assertNull(viewModel.state.value)
        assertNull(viewModel.invite.value)
        viewModel.viewModelScope.cancel()
    }

    /** Room fails to say who reads: no crash, the last answer stays for the same person, and Room is asked again. */
    @Test
    fun whoReadsTheSavedListIsAskedAgainWhenRoomFails() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val saved = SavedRepository(messages, conversations, SessionApi(FakeSavedApi(api.server)), tokens.signIns, backgroundScope)
        users.onRead = { throw IOException("Room") }
        val viewModel = SavedViewModel(saved, messages, workspaces, tokens.signIns)
        // Or the retries would go on for ever at the end of a test that fails.
        try {
            advanceTimeBy(1_000)
            assertNull(viewModel.readerId.value)
            users.onRead = {}
            advanceTimeBy(6_000)
            assertEquals("$ME", viewModel.readerId.value)

            users.onRead = { throw IOException("Room") }
            users.user.value = users.user.value?.copy(name = "Me too")
            advanceTimeBy(6_000)
            assertEquals("$ME", viewModel.readerId.value)
            tokens.save(Tokens("next", "next"))
            runCurrent()
            assertNull(viewModel.readerId.value)
        } finally {
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun aListThatFailedForTheLastUserSaysNothingToTheNext() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        workspaces.refresh()
        workspaceApi.projects = { throw IOException("offline") }
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), tokens.signIns, NewGroups(SessionApi(FakeChannelsApi()), tokens.signIns), DepartedChats())
        advanceUntilIdle()
        viewModel.startNewMessage()
        advanceUntilIdle()
        assertTrue(viewModel.syncFailed.value && viewModel.newMessage.value is NewMessageState.Ready)

        signInAsAnother()
        advanceUntilIdle()

        assertFalse(viewModel.syncFailed.value || viewModel.refreshing.value)
        assertNull(viewModel.newMessage.value)
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun aRefusedDeleteOfTheLastUserIsNoNoticeForTheNext() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        workspaces.refresh()
        for (late in listOf(false, true)) {
            val viewModel = FeedViewModel(messages, workspaces, FakeRealtime(), conversations, tokens, Clock { 1_765_000_000_000L })
            users.user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC")
            viewModel.open(CHANNEL.toString())
            backgroundScope.launch { viewModel.items.collect {} }
            advanceUntilIdle()
            val answer = CompletableDeferred<Unit>()
            api.changeFailure = {
                answer.await()
                httpError(403)
            }
            viewModel.delete(viewModel.items.value.orEmpty().single())
            advanceUntilIdle()
            if (!late) answer.complete(Unit)
            advanceUntilIdle()
            assertEquals("late: $late", !late, viewModel.notice.value != null)

            signInAsAnother()
            answer.complete(Unit)
            advanceUntilIdle()

            assertNull("late: $late", viewModel.notice.value)
            assertFalse("late: $late", viewModel.syncFailed.value)
            viewModel.viewModelScope.cancel()
        }
    }
}
