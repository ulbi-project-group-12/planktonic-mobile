package app.mobile

import app.mobile.auth.SessionApi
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.SerializationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

/** The read mark: foreground, visible for one unbroken second (UL-779). Virtual time, no sleeps. */
@OptIn(ExperimentalCoroutinesApi::class)
class UnreadMarkTest {
    private val tokens = signedInStore()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(FakeMessageDao(), SessionApi(FakeMessagesApi()), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1_765_000_000_000L }, tokens.signIns)
    private val channelsApi = FakeChannelsApi()
    private val readStateApi = FakeReadStateApi()
    private val conversations = ConversationRepository(FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(readStateApi), tokens.signIns, closed = messages.closedChannels)
    private val realtime = FakeRealtime(onState = messages::noteConnection)
    private val channel = CHANNEL.toString()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** The channel open, its list row read to seq 10 with newer messages above it. */
    private suspend fun opened(): FeedViewModel {
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "10", unreadCount = 5)) }
        conversations.refresh("team")
        // The last mark of a visit goes out in the application's scope: in virtual time as well.
        val application = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        return FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1_765_000_000_000L }, application).also { it.open(channel) }
    }

    private fun marks() = readStateApi.marks.map { it.second }

    /**
     * [runTest] for a server that fails marks: it answers again at the end, whatever the outcome. A
     * mark repeated for ever would keep [runTest] from finishing.
     */
    private fun runFailingTest(body: suspend TestScope.() -> Unit) = runTest {
        val works = readStateApi.answer
        try {
            body()
        } finally {
            readStateApi.answer = works
        }
    }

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

        // The contiguous frontier may first prove 11; the pause between marks holds 12 briefly.
        assertEquals(listOf("11"), marks())
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf("11", "12"), marks())
        assertEquals(ChannelUnread(12, 0, 0), conversations.observeUnread(channel).first())
    }

    /** A mark that is refused because of the channel closes it, and nothing in a closed channel counts as read (UL-1055). */
    @Test
    fun aClosedChannelIsNotRead() = runFailingTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        readStateApi.answer = { _, _ -> throw noChannel() }
        viewModel.noteVisibleSeqs(setOf(11L))
        advanceTimeBy(1_100)
        runCurrent()
        assertEquals(listOf("11"), marks())
        assertTrue(channel in messages.closedChannels)
        readStateApi.answer = { _, _ -> throw httpError(503) }
        viewModel.noteVisibleSeqs(setOf(11L, 12L))
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf("11"), marks())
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
    fun aCoveredFeedReadsNothingAndTheSecondStartsAgainAfterIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(11L))
        advanceTimeBy(900)

        viewModel.setFeedCovered(true)
        advanceTimeBy(60_000)
        // A return to the app under the same dialog uncovers nothing.
        viewModel.setReadingActive(false)
        viewModel.setReadingActive(true)
        advanceTimeBy(60_000)
        assertEquals(emptyList<String>(), marks())

        viewModel.setFeedCovered(false)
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
    fun aRowWhoseSecondFinishedStaysReadWhenANewerRowLeaves() = runTest {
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

        // 11 was continuously visible for its whole second: leaving the screen cannot unsee it.
        assertEquals(listOf("11"), marks())
        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()
        assertEquals(listOf("11"), marks())
    }

    @Test
    fun aRowThatLeftBeforeItsSecondNeedsAWholeSecondAgain() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(11L))
        runCurrent()
        advanceTimeBy(900)
        runCurrent()

        viewModel.noteVisibleSeqs(emptySet())
        viewModel.noteVisibleSeqs(setOf(11L))
        advanceTimeBy(999)
        runCurrent()
        assertEquals(emptyList<String>(), marks())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("11"), marks())
    }

    @Test
    fun aRowSeenBeyondAGapIsSentOnlyWhenTheStretchReachesIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(12L))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(emptyList<String>(), marks())

        // 12 is already seen. Once contiguous 11 finishes its pause, 12 needs no new one.
        viewModel.noteVisibleSeqs(setOf(11L, 12L))
        advanceTimeBy(1_000)
        runCurrent()

        assertEquals(listOf("12"), marks())
    }

    @Test
    fun aQuickScrollUpAfterAFailedMarkSendsNoBurst() = runFailingTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        readStateApi.answer = { _, _ -> throw httpError(409) }
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        // Descending insertion completes the higher rows first; when 11 finishes the whole
        // contiguous stretch is already proven and one frontier mark fails.
        viewModel.noteVisibleSeqs((20L downTo 11L).toList())
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("20"), marks())

        for (top in 19L downTo 12L) {
            viewModel.noteVisibleSeqs((top downTo 11L).toList())
            advanceTimeBy(50)
            runCurrent()
        }
        advanceTimeBy(5_000)
        runCurrent()
        assertEquals(listOf("20"), marks())

        realtime.state.value = ConnectionState.RECONNECTING
        runCurrent()
        realtime.state.value = ConnectionState.CONNECTED
        runCurrent()
        assertEquals(listOf("20", "20"), marks())
    }

    @Test
    fun lowerRowsMayMarkTheFrontierBeforeTheRememberedTop() = runFailingTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        readStateApi.answer = { _, _ -> throw IOException("offline") }
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        // Ascending completion is the opposite order: 11 is a valid contiguous frontier already.
        // It fails; the stretch reaches 20 during the pause, and that newer frontier is one new request.
        viewModel.noteVisibleSeqs((11L..20L).toList())
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("11"), marks())

        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(listOf("11"), marks())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf("11", "20"), marks())
        advanceTimeBy(3_999)
        runCurrent()
        assertEquals(listOf("11", "20"), marks())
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

    /** 11 is on screen and its mark has just failed as [answer] says. */
    private suspend fun TestScope.failedMark(error: () -> Exception): FeedViewModel {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        readStateApi.answer = { _, _ -> throw error() }
        val viewModel = opened()
        viewModel.setReadingActive(true)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(11L))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("11"), marks())
        return viewModel
    }

    private fun TestScope.reconnect() {
        realtime.state.value = ConnectionState.RECONNECTING
        runCurrent()
        realtime.state.value = ConnectionState.CONNECTED
        runCurrent()
    }

    @Test
    fun aMarkThatMayPassLaterIsRepeatedAfterThePauseAndAtOnceOnAReconnect() = runFailingTest {
        failedMark { IOException("offline") }
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(1, marks().size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, marks().size)

        advanceTimeBy(1_000)
        reconnect()
        assertEquals(3, marks().size)
        // From two seconds again, not from eight.
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(4, marks().size)
    }

    @Test
    fun onlyAnAnswerThatMayChangeIsAskedForAgain() = runFailingTest {
        failedMark { httpError(503) }
        for (code in listOf(500, 401, 408, 429, 403, 404)) {
            // A 403 or 404 only of a proxy (UL-1100).
            readStateApi.answer = { _, _ -> throw if (code in 403..404) bareError(code) else httpError(code) }
            readStateApi.marks.clear()
            // Past the half second between two marks.
            advanceTimeBy(501)
            reconnect()
            advanceTimeBy(2_000)
            runCurrent()
            assertEquals("$code", 2, marks().size)
        }
        for (code in listOf(400, 403, 404, 409, 422)) {
            // Not about the channel, which would close it.
            readStateApi.answer = { _, _ -> throw httpError(code, """{"code":"message.not_found"}""") }
            readStateApi.marks.clear()
            // Past the half second between two marks.
            advanceTimeBy(501)
            reconnect()
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals("$code", 1, marks().size)
        }
    }

    @Test
    fun anAnswerThatCannotBeReadIsNotAskedForAgain() = runFailingTest {
        failedMark { SerializationException("a page, not JSON") }
        advanceTimeBy(120_000)
        runCurrent()
        assertEquals(1, marks().size)
        reconnect()
        assertEquals(2, marks().size)
    }

    @Test
    fun comingBackToTheAppSendsAtOnceAndStartsFromTwoSeconds() = runFailingTest {
        val viewModel = failedMark { IOException("offline") }
        advanceTimeBy(6_500)
        assertEquals(3, marks().size)
        viewModel.setReadingActive(false)
        viewModel.setReadingActive(true)
        runCurrent()
        assertEquals(4, marks().size)
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(4, marks().size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(5, marks().size)
    }

    @Test
    fun aClosedDialogDoesNotEndThePause() = runFailingTest {
        val viewModel = failedMark { IOException("offline") }
        viewModel.setFeedCovered(true)
        viewModel.setFeedCovered(false)
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(1, marks().size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2, marks().size)
    }

    @Test
    fun aWorkspaceSwitchDuringThePauseSendsWhatWasReadOnce() = runFailingTest {
        workspaceApi.list = { listOf(workspace("team"), workspace("other")) }
        val viewModel = failedMark { IOException("offline") }
        viewModel.noteVisibleSeqs(setOf(11L, 12L))
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf("11"), marks())

        readStateApi.answer = { id, seq -> ChannelMarkRead200Response(channelId = id, lastReadSeq = seq, mentionCount = 0, unreadCount = 0) }
        workspaces.switchTo("other")
        runCurrent()
        // The channel is the one that was read, whatever workspace is open now.
        assertEquals(listOf(CHANNEL to "11", CHANNEL to "12"), readStateApi.marks)
        assertEquals(12L, conversations.observeUnread(channel).first()?.lastReadSeq)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(2, marks().size)
    }

    @Test
    fun anAccountChangeBeforeTheLastMarkOfAVisitGoesOutDropsIt() = runFailingTest {
        val viewModel = failedMark { IOException("offline") }
        viewModel.noteVisibleSeqs(setOf(11L, 12L))
        advanceTimeBy(1_000)
        runCurrent()

        readStateApi.answer = { id, seq -> ChannelMarkRead200Response(channelId = id, lastReadSeq = seq, mentionCount = 0, unreadCount = 0) }
        // Leaving asks for the mark of 12; the account is another one before that work has started.
        viewModel.open(idOf("elsewhere").toString())
        tokens.save(Tokens("other-access", "other-refresh"))
        runCurrent()
        assertEquals(listOf("11"), marks())
    }

    @Test
    fun signOutSendsNothingLater() = runFailingTest {
        failedMark { IOException("offline") }
        tokens.save(null)
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, marks().size)
    }

    @Test
    fun anAccountChangeDuringThePauseSendsNothingLater() = runFailingTest {
        failedMark { IOException("offline") }
        tokens.save(Tokens("other-access", "other-refresh"))
        advanceTimeBy(60_000)
        runCurrent()
        assertEquals(1, marks().size)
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
