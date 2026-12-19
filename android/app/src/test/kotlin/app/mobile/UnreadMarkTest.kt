package app.mobile

import app.mobile.auth.AccountLock
import app.mobile.api.models.ChannelMarkRead200Response
import app.mobile.auth.Tokens
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.ConnectionState
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException

/** The read mark: foreground, visible for one unbroken second (UL-779). Virtual time, no sleeps. */
@OptIn(ExperimentalCoroutinesApi::class)
class UnreadMarkTest {
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), workspaceApi, FakeInviteApi())
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(FakeMessageDao(), FakeMessagesApi(), workspaceApi, users, FakeSendScheduler(), Clock { 1_765_000_000_000L })
    private val channelsApi = FakeChannelsApi()
    private val readStateApi = FakeReadStateApi()
    private val tokens = signedInStore()
    private val conversations = ConversationRepository(FakeConversationDao(), channelsApi, workspaceApi, users, readStateApi, tokens, AccountLock())
    private val realtime = FakeRealtime()
    private val channel = CHANNEL.toString()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** The channel open, its list row read to seq 10 with newer messages above it. */
    private suspend fun opened(): FeedViewModel {
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "10", unreadCount = 5)) }
        conversations.refresh("team")
        return FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1_765_000_000_000L }).also { it.open(channel) }
    }

    private fun marks() = readStateApi.marks.map { it.second }

    @Test
    fun oneUnbrokenSecondOfTheNewestVisibleMessageMarksIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()

        viewModel.noteVisibleSeqs(setOf(11L, 12L))
        runCurrent()
        advanceTimeBy(999)
        runCurrent()
        assertEquals(emptyList<String>(), marks())

        advanceTimeBy(1)
        runCurrent()

        // The lower row's pause posts nothing: reading the highest one covers it.
        assertEquals(listOf("12"), marks())
        assertEquals(ChannelUnread(12, 3, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun timeBeforeTheForegroundDoesNotCount() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        advanceUntilIdle()

        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()
        // Half a second: a pause already running here would end too early below.
        advanceTimeBy(500)
        runCurrent()
        assertEquals(emptyList<String>(), marks())

        viewModel.setReadingActive(true)
        runCurrent()
        advanceTimeBy(999)
        runCurrent()
        assertEquals(emptyList<String>(), marks())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("11"), marks())
    }

    @Test
    fun leavingTheForegroundRestartsTheSecond() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()
        advanceTimeBy(500)
        runCurrent()

        viewModel.setReadingActive(false)
        // Shorter than the rest of the pause: one left running would end after the return.
        advanceTimeBy(200)
        runCurrent()
        assertEquals(emptyList<String>(), marks())

        viewModel.setReadingActive(true)
        runCurrent()
        advanceTimeBy(999)
        runCurrent()
        assertEquals(emptyList<String>(), marks())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("11"), marks())
    }

    @Test
    fun scrollingAwayCancelsThePause() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()
        advanceTimeBy(500)
        runCurrent()

        viewModel.noteVisibleSeqs(emptySet())
        runCurrent()
        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()

        // Without the cancellation the first pause would post here, half a second early.
        advanceTimeBy(499)
        runCurrent()
        assertEquals(emptyList<String>(), marks())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(emptyList<String>(), marks())
        advanceTimeBy(499)
        runCurrent()
        assertEquals(emptyList<String>(), marks())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("11"), marks())
    }

    @Test
    fun theHighestRowLeavingDoesNotRestartAContinuouslyVisibleRow() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(11L, 12L))
        runCurrent()
        advanceTimeBy(500)
        runCurrent()

        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()
        advanceTimeBy(499)
        runCurrent()
        assertEquals(emptyList<String>(), marks())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("11"), marks())
    }

    @Test
    fun aRowThatWaitedItsSecondBelowANewerOneIsMarkedWhenThatOneLeaves() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()
        advanceTimeBy(900)
        viewModel.noteVisibleSeqs(setOf(11L, 12L))
        advanceTimeBy(200)
        runCurrent()
        assertEquals(emptyList<String>(), marks())

        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()

        assertEquals(listOf("11"), marks())
    }

    @Test
    fun aRowThatLeftTheScreenNeedsAWholeSecondAgain() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()
        advanceTimeBy(900)
        viewModel.noteVisibleSeqs(setOf(11L, 12L))
        advanceTimeBy(200)
        runCurrent()

        viewModel.noteVisibleSeqs(setOf(12L))
        viewModel.noteVisibleSeqs(setOf(11L))
        advanceTimeBy(999)
        runCurrent()
        assertEquals(emptyList<String>(), marks())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("11"), marks())
    }

    @Test
    fun aFailedMarkIsTriedAgainWhenAnOlderRowScrollsIn() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        readStateApi.answer = { _, _ -> throw IOException("offline") }
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(12L))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("12"), marks())

        viewModel.noteVisibleSeqs(setOf(11L, 12L))
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(listOf("12", "12"), marks())
    }

    @Test
    fun aQuickScrollUpAfterAFailedMarkSendsNoBurst() = noBurst((20L downTo 11L).toList())

    @Test
    fun norWhenTheOlderRowsFinishedTheirSecondFirst() = noBurst((11L..20L).toList())

    private fun noBurst(visible: List<Long>) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        readStateApi.answer = { _, _ -> throw IOException("offline") }
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(visible)
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("20"), marks())

        for (top in 19L downTo 12L) {
            viewModel.noteVisibleSeqs((top downTo 11L).toList())
            advanceTimeBy(50)
            runCurrent()
        }
        assertEquals(listOf("20"), marks())

        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("20", "12"), marks())
    }

    @Test
    fun anOlderVisibleRowIsNeverMarkedBack() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        conversations.applyRead(channel, 12)

        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(emptyList<String>(), marks())
        assertEquals(12L, conversations.observeUnread(channel).first()?.lastReadSeq)
    }

    @Test
    fun aFailedMarkIsNotRetriedUntilTheReconnectTrigger() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        readStateApi.answer = { _, _ -> throw IOException("offline") }
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("11"), marks())

        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf("11"), marks())

        realtime.state.value = ConnectionState.RECONNECTING
        runCurrent()
        realtime.state.value = ConnectionState.CONNECTED
        runCurrent()
        advanceTimeBy(999)
        runCurrent()
        assertEquals(listOf("11"), marks())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("11", "11"), marks())
    }

    @Test
    fun anAccountChangeBeforeThePauseEndsDropsThePendingMark() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()

        tokens.save(Tokens("other-access", "other-refresh"))
        advanceTimeBy(5_000)
        runCurrent()

        assertEquals(emptyList<String>(), marks())
    }

    @Test
    fun aLateAnswerOfTheOldAccountIsNotWritten() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        readStateApi.answer = { channelId, seq ->
            tokens.save(Tokens("other-access", "other-refresh"))
            ChannelMarkRead200Response(channelId = channelId, lastReadSeq = seq, mentionCount = 0, unreadCount = 0)
        }
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()

        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(listOf("11"), marks())
        assertEquals(ChannelUnread(10, 5, 0), conversations.observeUnread(channel).first())
    }
}
