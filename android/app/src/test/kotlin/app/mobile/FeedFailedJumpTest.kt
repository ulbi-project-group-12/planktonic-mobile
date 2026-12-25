package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.ConnectionState
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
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

/** How long a failed jump to a message is remembered (UL-904). `refresh()` is what the return to the screen calls. */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedFailedJumpTest {
    private val tokens = signedInStore()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val api = FakeMessagesApi(pageSize = 3)
    private val dao = FakeMessageDao()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1_765_000_000_000L }, tokens.signIns)
    private val channelsApi = FakeChannelsApi()
    private val conversations = ConversationRepository(FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns)
    private val realtime = FakeRealtime(onState = messages::noteConnection)
    private val channel = CHANNEL.toString()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** At the end of a channel of 200 messages, of which the last three are loaded. */
    private suspend fun TestScope.opened(lastReadSeq: Long = 200): FeedViewModel {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "$lastReadSeq", unreadCount = (200 - lastReadSeq).toInt()))
        }
        conversations.refresh("team")
        val viewModel = FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1_765_000_000_000L }, CoroutineScope(SupervisorJob() + Dispatchers.Main))
        viewModel.open(channel, "visit")
        viewModel.noteShown()
        viewModel.setReadingActive(true)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        return viewModel
    }

    private fun failWindows() {
        api.listFailureFor = { _, _, around -> if (around != null) IOException("offline") else null }
    }

    /** The jump to [seq] fails and the server is well again. */
    private fun TestScope.failedJump(viewModel: FeedViewModel, seq: Long = 195) {
        failWindows()
        viewModel.jumpTo(seq)
        advanceUntilIdle()
        api.listFailureFor = null
        assertTrue(viewModel.syncFailed.value)
        assertNull(viewModel.jumpSeq.value)
        viewModel.noteVisibleSeqs(setOf(199L, 200L))
    }

    private fun shown(viewModel: FeedViewModel) = viewModel.items.value.orEmpty().mapNotNull { it.seq }

    /** What the server was asked for around a message from here on, and whether the list was sent anywhere. */
    private fun TestScope.assertComingBackStays(viewModel: FeedViewModel) {
        val token = viewModel.jumpToken.value
        api.listArgs.clear()
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(emptyList<String>(), api.listArgs.mapNotNull { it.third })
        assertEquals(token, viewModel.jumpToken.value)
        assertFalse(viewModel.syncFailed.value)
    }

    private fun TestScope.assertComingBackJumpsTo(viewModel: FeedViewModel, seq: Long) {
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(seq, viewModel.jumpSeq.value)
        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun scrollingToTheMessageEndsTheJump() = runTest {
        val viewModel = opened()
        failedJump(viewModel)

        while (195L !in shown(viewModel)) {
            viewModel.loadOlder()
            advanceUntilIdle()
        }
        viewModel.noteVisibleSeqs(setOf(194L, 195L, 196L))
        runCurrent()

        val stillFailed = viewModel.syncFailed.value
        assertComingBackStays(viewModel)
        assertFalse(stillFailed)
    }

    @Test
    fun anOwnMessageEndsTheJump() = runTest {
        val viewModel = opened()
        failedJump(viewModel)

        viewModel.send("hello")
        advanceUntilIdle()

        assertEquals(1, viewModel.ownSendToken.value)
        val stillFailed = viewModel.syncFailed.value
        assertComingBackStays(viewModel)
        assertFalse(stillFailed)
    }

    @Test
    fun aMessageThatWasNotStoredKeepsTheJump() = runTest {
        val viewModel = opened()
        failedJump(viewModel)

        dao.upsertFailure = IOException("disk full")
        viewModel.send("hello")
        advanceUntilIdle()
        dao.upsertFailure = null

        assertEquals("hello", viewModel.unsentText.value)
        assertTrue(viewModel.syncFailed.value)
        assertComingBackJumpsTo(viewModel, 195)
    }

    @Test
    fun anOwnMessageWrittenWhileTheJumpLoadsEndsItToo() = runTest {
        val viewModel = opened()
        val release = CompletableDeferred<Unit>()
        api.beforeList = { _, _, around -> if (around != null) release.await() }
        failWindows()
        viewModel.jumpTo(100)
        runCurrent()
        viewModel.send("hello")
        runCurrent()

        release.complete(Unit)
        advanceUntilIdle()
        api.listFailureFor = null

        // The newest page was read, and nobody waits for the target.
        assertFalse(viewModel.syncFailed.value)
        assertComingBackStays(viewModel)
    }

    /** Sends a message while the page around a target is out, then lets that page come. */
    private fun TestScope.sendWhileLoading(viewModel: FeedViewModel, release: CompletableDeferred<Unit>) {
        assertTrue(viewModel.navigationLoading.value)
        viewModel.send("hello")
        runCurrent()
        assertEquals(1, dao.messages.value.count { it.body == "hello" })
        release.complete(Unit)
        advanceUntilIdle()

        assertNull(viewModel.jumpSeq.value)
        assertFalse(viewModel.windowActive.value)
        assertFalse(viewModel.navigationLoading.value)
        assertEquals(1, viewModel.ownSendToken.value)
    }

    private fun holdWindows() = CompletableDeferred<Unit>().also { release ->
        api.beforeList = { _, _, around -> if (around != null) release.await() }
    }

    @Test
    fun anOwnMessageWrittenDuringTheRepeatedJumpKeepsTheReaderAtTheEnd() = runTest {
        val viewModel = opened()
        failedJump(viewModel, seq = 100)
        val release = holdWindows()
        viewModel.refresh()
        runCurrent()

        sendWhileLoading(viewModel, release)
        assertFalse(viewModel.syncFailed.value)
        assertComingBackStays(viewModel)
    }

    @Test
    fun anOwnMessageWrittenDuringTheReadersOwnJumpKeepsThemAtTheEnd() = runTest {
        val viewModel = opened()
        val release = holdWindows()
        viewModel.jumpTo(100)
        runCurrent()

        sendWhileLoading(viewModel, release)
        assertComingBackStays(viewModel)
    }

    @Test
    fun anOwnMessageWrittenWhileTheFirstUnreadLoadsKeepsTheReaderAtTheEnd() = runTest {
        val release = holdWindows()
        val viewModel = opened(lastReadSeq = 40)

        sendWhileLoading(viewModel, release)
        assertComingBackStays(viewModel)
    }

    @Test
    fun anOwnMessageWrittenDuringAJumpWithoutANetworkStillShowsTheEnd() = runTest {
        val viewModel = opened()
        val release = holdWindows()
        viewModel.jumpTo(100)
        runCurrent()
        api.listFailure = { IOException("offline") }

        sendWhileLoading(viewModel, release)
        assertTrue(viewModel.syncFailed.value)
        api.listFailure = null
        assertComingBackStays(viewModel)
    }

    @Test
    fun anOwnMessageWrittenWhileTheEndIsReadInsteadEndsItToo() = runTest {
        val viewModel = opened()
        val release = CompletableDeferred<Unit>()
        failWindows()
        api.beforeList = { after, before, around -> if (after == null && before == null && around == null) release.await() }
        viewModel.jumpTo(100)
        runCurrent()
        assertTrue(viewModel.syncFailed.value)
        viewModel.send("hello")
        runCurrent()

        release.complete(Unit)
        advanceUntilIdle()
        api.listFailureFor = null

        assertFalse(viewModel.syncFailed.value)
        assertComingBackStays(viewModel)
    }

    @Test
    fun aJumpStartedAfterTheSendWasPressedIsNotEndedByIt() = runTest {
        val viewModel = opened()
        failedJump(viewModel)
        val stored = CompletableDeferred<Unit>()
        dao.afterUpsert = { stored.await() }
        viewModel.send("hello")
        runCurrent()
        failWindows()
        viewModel.jumpTo(100)
        runCurrent()
        dao.afterUpsert = {}
        stored.complete(Unit)
        advanceUntilIdle()
        api.listFailureFor = null

        assertEquals(0, viewModel.ownSendToken.value)
        assertComingBackJumpsTo(viewModel, 100)
    }

    @Test
    fun anotherJumpReplacesTheTarget() = runTest {
        val viewModel = opened()
        failedJump(viewModel)

        // Its message is loaded: nothing is read for it.
        viewModel.jumpTo(199)
        advanceUntilIdle()

        assertEquals(199L, viewModel.jumpSeq.value)
        assertFalse(viewModel.syncFailed.value)
        assertComingBackStays(viewModel)
    }

    @Test
    fun backToTheNewestEndsTheJumpAlsoWhenItFails() = runTest {
        val viewModel = opened()
        failedJump(viewModel)

        api.listFailure = { IOException("offline") }
        viewModel.jumpToLatest()
        advanceUntilIdle()
        api.listFailure = null

        assertTrue(viewModel.syncFailed.value)
        assertComingBackStays(viewModel)
    }

    @Test
    fun leavingTheChannelEndsTheJump() = runTest {
        val viewModel = opened()
        failedJump(viewModel)

        viewModel.noteHidden()
        viewModel.open(channel)
        viewModel.noteShown()
        advanceUntilIdle()

        assertComingBackStays(viewModel)
    }

    @Test
    fun aChannelThatLeavesTheListEndsTheJump() = runTest {
        val viewModel = opened()
        failedJump(viewModel)

        channelsApi.channels = { emptyList() }
        conversations.refresh("team")
        advanceUntilIdle()

        assertComingBackStays(viewModel)
    }

    /** The message of the failed jump is loaded, and the list has not moved. */
    private fun TestScope.loadedAbove(viewModel: FeedViewModel) {
        while (195L !in shown(viewModel)) {
            viewModel.loadOlder()
            advanceUntilIdle()
        }
    }

    @Test
    fun aMessageUnderTheViewerIsReachedOnlyWhenTheViewerCloses() = runTest {
        val viewModel = opened()
        failedJump(viewModel)
        loadedAbove(viewModel)

        viewModel.setFeedCovered(true)
        viewModel.noteVisibleSeqs(setOf(194L, 195L, 196L))
        runCurrent()
        assertTrue(viewModel.syncFailed.value)

        viewModel.setFeedCovered(false)
        runCurrent()
        assertFalse(viewModel.syncFailed.value)
        assertComingBackStays(viewModel)
    }

    @Test
    fun aMessageUnderTheUnreadBarIsNotReached() = runTest {
        val viewModel = opened()
        failedJump(viewModel)
        loadedAbove(viewModel)

        viewModel.noteVisibleSeqs(setOf(196L, 197L), first = 195)
        runCurrent()

        assertTrue(viewModel.syncFailed.value)
        assertComingBackJumpsTo(viewModel, 195)
    }

    @Test
    fun theRowsFromBeforeTheJumpDoNotReachItsMessage() = runTest {
        val viewModel = opened()
        viewModel.jumpTo(100)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(99L, 100L, 101L))

        // The list has not told what is on screen since.
        failWindows()
        viewModel.jumpTo(100)
        advanceUntilIdle()
        api.listFailureFor = null

        assertTrue(viewModel.syncFailed.value)
        assertComingBackJumpsTo(viewModel, 100)
    }

    @Test
    fun aRepeatedJumpToALoadedMessageKeepsTheErrorOfTheEnd() = runTest {
        val viewModel = opened()
        realtime.state.value = ConnectionState.OFFLINE
        api.listFailure = { IOException("offline") }
        viewModel.jumpTo(195)
        advanceUntilIdle()
        api.listFailure = null
        loadedAbove(viewModel)

        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(195L, viewModel.jumpSeq.value)
        assertTrue(viewModel.syncFailed.value)

        // "Retry" reads the newest page now.
        assertComingBackStays(viewModel)
    }

    /** The screen goes while a message is on its way to the queue and a jump loads. */
    private fun TestScope.sentWithoutAScreen(viewModel: FeedViewModel): CompletableDeferred<Unit> {
        val window = holdWindows()
        val stored = CompletableDeferred<Unit>()
        viewModel.jumpTo(100)
        runCurrent()
        dao.afterUpsert = { stored.await() }
        viewModel.send("hello")
        runCurrent()
        viewModel.noteHidden()
        dao.afterUpsert = {}
        api.listArgs.clear()
        stored.complete(Unit)
        runCurrent()
        assertEquals(1, dao.messages.value.count { it.body == "hello" })
        assertEquals(emptyList<Triple<String?, String?, String?>>(), api.listArgs)
        return window
    }

    @Test
    fun aMessageStoredAfterTheScreenClosedReadsNothing() = runTest {
        val viewModel = opened(lastReadSeq = 40)
        sentWithoutAScreen(viewModel).complete(Unit)
        advanceUntilIdle()

        assertEquals(emptyList<Triple<String?, String?, String?>>(), api.listArgs)
        // The next visit starts anew, at its first unread message.
        viewModel.open(channel, "next visit")
        viewModel.noteShown()
        advanceUntilIdle()
        assertEquals(41L, viewModel.jumpSeq.value)
    }

    @Test
    fun aMessageStoredDuringARotationLeadsToTheEnd() = runTest {
        val viewModel = opened()
        val window = sentWithoutAScreen(viewModel)
        viewModel.open(channel, "visit")
        viewModel.noteShown()
        window.complete(Unit)
        advanceUntilIdle()

        assertNull(viewModel.jumpSeq.value)
        assertFalse(viewModel.windowActive.value)
        assertComingBackStays(viewModel)
    }

    @Test
    fun aRotationKeepsTheJump() = runTest {
        val viewModel = opened()
        failedJump(viewModel)

        viewModel.noteHidden()
        viewModel.open(channel, "visit")
        viewModel.noteShown()
        advanceUntilIdle()

        assertComingBackJumpsTo(viewModel, 195)
    }

    @Test
    fun aRowTheReaderHasNotSeenKeepsTryAgain() = runTest {
        val viewModel = opened()
        failedJump(viewModel)

        // Loaded above the screen, and the reader has not moved.
        while (195L !in shown(viewModel)) {
            viewModel.loadOlder()
            advanceUntilIdle()
        }
        viewModel.noteVisibleSeqs(setOf(199L, 200L))
        runCurrent()

        assertTrue(viewModel.syncFailed.value)
        assertComingBackJumpsTo(viewModel, 195)
    }

    @Test
    fun aJumpTheReaderLeftAloneIsRepeatedAfterAReconnectOnce() = runTest {
        val viewModel = opened()
        failedJump(viewModel, seq = 100)

        realtime.state.value = ConnectionState.OFFLINE
        runCurrent()
        realtime.state.value = ConnectionState.CONNECTED
        advanceUntilIdle()
        assertTrue(viewModel.syncFailed.value)

        assertComingBackJumpsTo(viewModel, 100)
        assertComingBackStays(viewModel)
    }

    @Test
    fun theErrorStaysWhileTheJumpIsTriedAgain() = runTest {
        val viewModel = opened()
        failedJump(viewModel)
        val release = CompletableDeferred<Unit>()
        api.beforeList = { _, _, around -> if (around != null) release.await() }

        viewModel.refresh()
        runCurrent()
        assertTrue(viewModel.syncFailed.value)

        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(195L, viewModel.jumpSeq.value)
        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun theFirstUnreadMessageIsLookedForAgainAsSuch() = runTest {
        failWindows()
        val viewModel = opened(lastReadSeq = 40)
        assertTrue(viewModel.syncFailed.value)
        // The reader's own message stands there: the place is the one after it.
        api.server[40] = serverMessage(41, author = ME)
        api.listFailureFor = null

        assertComingBackJumpsTo(viewModel, 42)
    }

    @Test
    fun theErrorOfTheEndStaysWhenTheJumpIsOver() = runTest {
        val viewModel = opened()
        // Neither the message nor the newest page could be read.
        realtime.state.value = ConnectionState.OFFLINE
        api.listFailure = { IOException("offline") }
        viewModel.jumpTo(100)
        advanceUntilIdle()
        api.listFailure = null

        viewModel.send("hello")
        advanceUntilIdle()

        assertTrue(viewModel.syncFailed.value)
        assertComingBackStays(viewModel)
    }

    @Test
    fun theErrorGoesWithTheJumpAlsoWithoutALiveConnection() = runTest {
        val viewModel = opened()
        realtime.state.value = ConnectionState.OFFLINE
        failedJump(viewModel)

        viewModel.send("hello")
        advanceUntilIdle()

        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun theErrorOfTheEndGoesWithTheJumpOnceTheEndWasRead() = runTest {
        val viewModel = opened()
        realtime.state.value = ConnectionState.OFFLINE
        api.listFailure = { IOException("offline") }
        viewModel.jumpTo(100)
        advanceUntilIdle()
        api.listFailure = null
        realtime.state.value = ConnectionState.CONNECTED
        messages.refreshLatest(channel)
        advanceUntilIdle()
        assertTrue(viewModel.syncFailed.value)

        viewModel.send("hello")
        advanceUntilIdle()

        assertFalse(viewModel.syncFailed.value)
        assertComingBackStays(viewModel)
    }

    @Test
    fun anErrorOfAnotherReadStaysWhenTheJumpIsOver() = runTest {
        val viewModel = opened()
        failedJump(viewModel)
        api.listFailure = { IOException("offline") }
        viewModel.loadOlder()
        advanceUntilIdle()
        api.listFailure = null

        viewModel.send("hello")
        advanceUntilIdle()

        assertTrue(viewModel.syncFailed.value)
        assertComingBackStays(viewModel)
    }
}
