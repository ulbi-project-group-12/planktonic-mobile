package app.mobile

import app.mobile.auth.AccountLock
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The unread-above bar over the real repositories and view model (UL-789). */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedUnreadAboveTest {
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), workspaceApi, FakeInviteApi())
    private val api = FakeMessagesApi(pageSize = 3)
    private val dao = FakeMessageDao()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(dao, api, workspaceApi, users, FakeSendScheduler(), Clock { 1_765_000_000_000L })
    private val channelsApi = FakeChannelsApi()
    private val readStateApi = FakeReadStateApi()
    private val tokens = signedInStore()
    private val conversationDao = FakeConversationDao()
    private val conversations = ConversationRepository(conversationDao, channelsApi, workspaceApi, users, readStateApi, tokens, AccountLock())
    private val channel = CHANNEL.toString()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun opened(lastReadSeq: String = "40", unreadCount: Int = 160): FeedViewModel {
        api.seed(200)
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = lastReadSeq, unreadCount = unreadCount))
        }
        conversations.refresh("team")
        return FeedViewModel(messages, workspaces, FakeRealtime(), conversations, tokens, Clock { 1_765_000_000_000L })
            .also { it.open(channel) }
    }

    private fun TestScope.collectItems(viewModel: FeedViewModel) {
        backgroundScope.launch { viewModel.items.collect {} }
    }

    private suspend fun TestScope.jumpedAhead(viewModel: FeedViewModel) {
        viewModel.jumpTo(100)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs((100L..105L).toSet())
        runCurrent()
    }

    @Test
    fun aForwardJumpShowsTheBarAndLoadingTheGapMakesItsCountExact() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        jumpedAhead(viewModel)

        // Positions 41..50 are not loaded yet: the channel total is the safe lower error direction.
        assertEquals(160, viewModel.unreadAbove.value?.count)

        viewModel.loadOlder()
        advanceUntilIdle()

        assertEquals(59, viewModel.unreadAbove.value?.count)
    }

    @Test
    fun goToFirstUnreadUsesTheLoadedRowInsteadOfANetworkJump() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        jumpedAhead(viewModel)
        viewModel.loadOlder()
        advanceUntilIdle()
        api.listFailure = { IOException("offline") }

        viewModel.jumpToFirstUnread()
        advanceUntilIdle()

        assertEquals(41L, viewModel.jumpSeq.value)
        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun markAllReadStopsBelowAMessageThatArrivedDuringTheEndLookup() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        jumpedAhead(viewModel)
        val lookupStarted = CompletableDeferred<Unit>()
        val releaseLookup = CompletableDeferred<Unit>()
        api.beforeList = { after, before, around ->
            if (after == null && before == null && around == null) {
                lookupStarted.complete(Unit)
                releaseLookup.await()
            }
        }

        viewModel.markAllRead()
        runCurrent()
        assertTrue(lookupStarted.isCompleted)
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        api.server += serverMessage(201)
        releaseLookup.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(CHANNEL to "200"), readStateApi.marks)
        assertNull(viewModel.unreadAbove.value)
    }

    @Test
    fun aFailedMarkAllKeepsTheBarAndTryAgainMarksTheSameVisit() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        jumpedAhead(viewModel)
        readStateApi.answer = { _, _ -> throw IOException("offline") }

        viewModel.markAllRead()
        advanceUntilIdle()

        assertEquals(160, viewModel.unreadAbove.value?.count)
        assertTrue(viewModel.unreadAbove.value?.failed == true)
        assertFalse(viewModel.unreadAbove.value?.marking == true)

        readStateApi.answer = { channelId, seq -> app.mobile.api.models.ChannelMarkRead200Response(channelId, seq, 0, 0) }
        viewModel.markAllRead()
        advanceUntilIdle()

        assertEquals(listOf(CHANNEL to "200", CHANNEL to "200"), readStateApi.marks)
        assertNull(viewModel.unreadAbove.value)
    }

    @Test
    fun aReadFromAnotherDeviceRecountsWhatIsSkippedAboveTheScreen() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        jumpedAhead(viewModel)
        assertEquals(160, viewModel.unreadAbove.value?.count)

        conversations.applyRead(channel, 70, unreadCount = 130, mentionCount = 0)
        advanceUntilIdle()

        // Rows 71..99 are all loaded and foreign: exact, and not a seq distance from 130.
        assertEquals(29, viewModel.unreadAbove.value?.count)
    }
}
