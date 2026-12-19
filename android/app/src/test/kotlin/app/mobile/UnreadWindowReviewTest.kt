package app.mobile

import app.mobile.auth.AccountLock
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import app.mobile.ui.feed.FeedItem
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
import java.time.OffsetDateTime

/** The second review round of the unread window: visits, joins, retries, outbox and the count. */
@OptIn(ExperimentalCoroutinesApi::class)
class UnreadWindowReviewTest {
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
    private val realtime = FakeRealtime()
    private val channel = CHANNEL.toString()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun opened(lastReadSeq: String, unreadCount: Int, visitId: String? = null): FeedViewModel {
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = lastReadSeq, unreadCount = unreadCount))
        }
        conversations.refresh("team")
        return FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1_765_000_000_000L })
            .also { if (visitId == null) it.open(channel) else it.open(channel, visitId) }
    }

    private fun kotlinx.coroutines.test.TestScope.collectItems(viewModel: FeedViewModel) {
        backgroundScope.launch { viewModel.items.collect {} }
    }

    @Test
    fun openingTheSameChannelAgainStartsAFreshVisit() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()

        api.server += (201L..203L).map { serverMessage(it) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "200", unreadCount = 3))
        }
        conversations.refresh("team")
        advanceUntilIdle()
        viewModel.open(channel)
        advanceUntilIdle()

        assertEquals(201L, viewModel.firstUnreadSeq.value)
        assertEquals(201L, viewModel.jumpSeq.value)
    }

    @Test
    fun aWindowDoesNotJoinARunUntilTheirJoinReachesTheLiveEnd() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(70)
        messages.refreshLatest(channel)
        while (dao.minSeq(channel)!! > 1) messages.loadOlder(channel)
        api.server += (71L..200L).map { serverMessage(it) }

        val viewModel = opened("70", 130)
        collectItems(viewModel)
        advanceUntilIdle()

        assertTrue("the window must not disappear into a stale run", viewModel.windowActive.value)
        var guard = 0
        while ((viewModel.items.value?.last()?.seq ?: 0) < 200L && guard++ < 4) {
            viewModel.loadNewer()
            advanceUntilIdle()
        }
        assertEquals(200L, viewModel.items.value?.last()?.seq)
        assertFalse(viewModel.hasMoreAfter.value)
    }

    @Test
    fun aCountWithoutTheReadersOwnMessagesDoesNotEndTheFeedEarly() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        messages.refreshLatest(channel)
        while (dao.minSeq(channel)!! > 150) messages.loadOlder(channel)
        api.server += (201L..500L).map { serverMessage(it) }

        // 460 messages above the pointer, most of them the reader's own: the count is only 105.
        val viewModel = opened("40", 105)
        collectItems(viewModel)
        advanceUntilIdle()
        var guard = 0
        while (viewModel.hasMoreAfter.value && guard++ < 10) {
            viewModel.loadNewer()
            advanceUntilIdle()
        }

        assertEquals(500L, viewModel.items.value?.last()?.seq)
    }

    /** Changes own message 95 in a window, lets the window join Room, and only then answers. */
    private suspend fun TestScope.changeDuringAJoin(
        failure: Throwable?,
        change: (FeedViewModel, FeedItem) -> Unit,
    ): FeedViewModel {
        api.seed(200)
        api.server[94] = serverMessage(95, author = ME)
        val viewModel = opened("100", 100)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpTo(95)
        advanceUntilIdle()
        val answer = CompletableDeferred<Unit>()
        api.changeFailure = {
            answer.await()
            failure
        }
        change(viewModel, row95(viewModel))
        runCurrent()
        repeat(2) {
            viewModel.loadNewer()
            advanceUntilIdle()
        }
        assertFalse("the window must join while the request is out", viewModel.windowActive.value)
        answer.complete(Unit)
        advanceUntilIdle()
        return viewModel
    }

    private fun row95(viewModel: FeedViewModel): FeedItem =
        viewModel.items.value?.firstOrNull { it.seq == 95L } ?: error("message 95 is not shown")

    @Test
    fun aRefusedDeleteIsUndoneWhenItsWindowJoinedMeanwhile() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = changeDuringAJoin(IOException("offline")) { model, item -> model.delete(item) }
        assertFalse(row95(viewModel).deleted)
        assertEquals("m95", row95(viewModel).body)
    }

    @Test
    fun aRefusedEditIsUndoneWhenItsWindowJoinedMeanwhile() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = changeDuringAJoin(IOException("offline")) { model, item ->
            model.startEdit(item)
            model.saveEdit("edited")
        }
        assertEquals("m95", row95(viewModel).body)
    }

    @Test
    fun anAcceptedEditReachesRoomWhenItsWindowJoinedMeanwhile() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = changeDuringAJoin(null) { model, item ->
            model.startEdit(item)
            model.saveEdit("edited")
        }
        assertEquals("edited", row95(viewModel).body)
        assertEquals(api.server[94].version, dao.find(ME.toString(), row95(viewModel).clientMsgId)?.version)
    }

    @Test
    fun aRefreshRecoversAFeedWhoseJoinedRunWasReplacedUnseen() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        advanceUntilIdle()
        repeat(2) {
            viewModel.loadNewer()
            advanceUntilIdle()
        }
        api.server += (201L..400L).map { serverMessage(it) }
        messages.refreshLatest(channel)
        collectItems(viewModel)
        advanceUntilIdle()

        viewModel.refresh()
        advanceUntilIdle()

        assertEquals(400L, viewModel.items.value?.last()?.seq)
    }

    @Test
    fun aFailedBackToLatestOffersTheNextPageAgain() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(300)
        val viewModel = opened("40", 260)
        collectItems(viewModel)
        advanceUntilIdle()
        api.listFailure = { IOException("offline") }
        viewModel.loadNewer()
        advanceUntilIdle()
        assertTrue(viewModel.newerFailed.value)

        viewModel.jumpToLatest()
        advanceUntilIdle()

        assertTrue(viewModel.newerFailed.value)
    }

    @Test
    fun scrollingUpAfterTheEndDoesNotCountTheSameMessagesAgain() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("197", 3)
        collectItems(viewModel)
        advanceUntilIdle()

        viewModel.noteVisibleSeqs(setOf(198L, 199L, 200L))
        viewModel.noteVisibleSeqs(setOf(194L, 195L, 196L))
        assertEquals(0, viewModel.newBelowCount.value)

        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        advanceUntilIdle()
        assertEquals(1, viewModel.newBelowCount.value)
    }

    @Test
    fun retryAfterAFailedFirstLoadReturnsToTheSameFirstUnread() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        api.listFailure = { IOException("offline") }
        val viewModel = opened("170", 30)
        collectItems(viewModel)
        advanceUntilIdle()
        assertTrue(viewModel.syncFailed.value)

        api.listFailure = null
        viewModel.refresh()
        advanceUntilIdle()

        assertEquals(171L, viewModel.firstUnreadSeq.value)
        assertEquals(171L, viewModel.jumpSeq.value)
    }

    @Test
    fun aPendingSendFromAWindowIsShownAndKeepsItsRetry() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        api.listFailure = { IOException("offline") }

        assertTrue(viewModel.send("mine"))
        advanceUntilIdle()

        val own = viewModel.items.value?.firstOrNull { it.body == "mine" }
        assertEquals(MessageStatus.PENDING, own?.status)
        assertTrue(own?.own == true)

        messages.failPending(channel)
        advanceUntilIdle()
        val failed = viewModel.items.value?.firstOrNull { it.body == "mine" }
        assertEquals(MessageStatus.FAILED, failed?.status)
        viewModel.retry(failed ?: error("the failed send is not shown"))
        advanceUntilIdle()
        assertEquals(MessageStatus.PENDING, viewModel.items.value?.firstOrNull { it.body == "mine" }?.status)
    }

    @Test
    fun retryAfterAFailedWindowLoadReturnsToTheSameFirstUnread() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        api.listFailureFor = { _, _, aroundSeq ->
            if (aroundSeq != null) IOException("offline") else null
        }
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        assertTrue(viewModel.syncFailed.value)

        api.listFailureFor = null
        viewModel.refresh()
        advanceUntilIdle()

        assertEquals(41L, viewModel.firstUnreadSeq.value)
        assertEquals(41L, viewModel.jumpSeq.value)
    }

    @Test
    fun theCountIsTheUnreadAndLiveTailBelowTheReader() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(500)
        val viewModel = opened("340", 160)
        collectItems(viewModel)
        advanceUntilIdle()

        assertEquals(341L, viewModel.jumpSeq.value)
        assertEquals(159, viewModel.newBelowCount.value)
        viewModel.noteVisibleSeqs((341L..350L).toSet())
        assertEquals(150, viewModel.newBelowCount.value)

        messages.receiveLive(LiveMessageKind.NEW, serverMessage(501))
        advanceUntilIdle()
        assertEquals(151, viewModel.newBelowCount.value)
    }

    @Test
    fun openingInRoomsRunCountsTheUnreadRowsBelowTheFirstOne() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("197", 3)
        collectItems(viewModel)
        advanceUntilIdle()

        assertEquals(198L, viewModel.jumpSeq.value)
        assertEquals(2, viewModel.newBelowCount.value)
        viewModel.noteVisibleSeqs(setOf(198L, 199L))
        assertEquals(1, viewModel.newBelowCount.value)
    }

    @Test
    fun pagingHistoryDownNeverRaisesTheNewBelowCount() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs((80L..90L).toSet())
        assertEquals(110, viewModel.newBelowCount.value)

        viewModel.loadNewer()
        advanceUntilIdle()

        assertEquals(110, viewModel.newBelowCount.value)
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        advanceUntilIdle()
        assertEquals(111, viewModel.newBelowCount.value)
    }

    @Test
    fun theSameVisitIdDoesNotOpenAgainButANewOneDoes() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0, visitId = "rotation")
        collectItems(viewModel)
        advanceUntilIdle()
        api.server += (201L..203L).map { serverMessage(it) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "200", unreadCount = 3))
        }
        conversations.refresh("team")
        advanceUntilIdle()

        viewModel.open(channel, "rotation")
        advanceUntilIdle()
        assertNull(viewModel.firstUnreadSeq.value)

        viewModel.open(channel, "next-entry")
        advanceUntilIdle()
        assertEquals(201L, viewModel.firstUnreadSeq.value)
        assertEquals(201L, viewModel.jumpSeq.value)
    }

    @Test
    fun jumpingBackWhenEverythingWasReadDoesNotCountHistoryAsNewBelow() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()

        viewModel.jumpTo(100)
        advanceUntilIdle()

        assertEquals(0, viewModel.newBelowCount.value)
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        advanceUntilIdle()
        assertEquals(1, viewModel.newBelowCount.value)
    }

    @Test
    fun jumpingBackBeforeTheFirstUnreadDoesNotCountReadHistoryAsNewBelow() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        assertEquals(159, viewModel.newBelowCount.value)

        viewModel.jumpTo(20)
        advanceUntilIdle()

        assertEquals(160, viewModel.newBelowCount.value)
    }

    @Test
    fun aReadMarkDoesNotRemoveTheVisitsUnreadTailFromTheCount() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        conversationDao.applyRead(channel, 90, serverUnread = 110, serverMentions = 0)
        advanceUntilIdle()

        viewModel.jumpTo(20)
        advanceUntilIdle()

        assertEquals(160, viewModel.newBelowCount.value)
    }

    /** Holds the [read]th read of Room's seqs from now on until the returned gate opens. */
    private fun holdSeqsRead(read: Int): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        var reads = 0
        dao.beforeSeqs = { if (++reads == read) gate.await() }
        return gate
    }

    @Test
    fun aLiveMessageDuringAJoinIsNotLost() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.loadNewer()
        advanceUntilIdle()
        val room = holdSeqsRead(1)
        viewModel.loadNewer()
        runCurrent()
        api.server += serverMessage(201)
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        runCurrent()
        room.complete(Unit)
        advanceUntilIdle()

        assertTrue("the arrival is still below the window", viewModel.hasMoreAfter.value)
        assertTrue(viewModel.loadNewer())
        advanceUntilIdle()
        assertEquals(201L, viewModel.items.value?.last()?.seq)
        assertFalse(viewModel.hasMoreAfter.value)
    }

    @Test
    fun aLiveEditDuringAJoinIsNotLost() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.loadNewer()
        advanceUntilIdle()
        // The second read is past the point where the join chose the rows to store.
        val room = holdSeqsRead(2)
        viewModel.loadNewer()
        runCurrent()
        val edited = serverMessage(195, body = "edited").copy(
            editedAt = OffsetDateTime.parse("2026-12-02T10:00:00Z"),
            version = 2,
        )
        messages.receiveLive(LiveMessageKind.UPDATED, edited)
        runCurrent()
        room.complete(Unit)
        advanceUntilIdle()

        assertFalse("the window joined", viewModel.windowActive.value)
        assertEquals("edited", viewModel.items.value?.first { it.seq == 195L }?.body)
    }

    @Test
    fun aLiveMessageDuringAJumpFromAWindowIsNotLost() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        val answer = CompletableDeferred<Unit>()
        api.beforeList = { _, _, aroundSeq -> if (aroundSeq != null) answer.await() }
        viewModel.jumpTo(180)
        runCurrent()
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        runCurrent()
        // The page was read before the message was written.
        answer.complete(Unit)
        advanceUntilIdle()
        api.server += serverMessage(201)

        assertTrue("the arrival is still below the window", viewModel.hasMoreAfter.value)
        viewModel.loadNewer()
        advanceUntilIdle()
        assertEquals(201L, viewModel.items.value?.last()?.seq)
    }

    @Test
    fun aLiveMessageDuringAJumpsJoinIsNotLost() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        // The first read looks for the target in Room, the second one is the join's.
        val room = holdSeqsRead(2)
        viewModel.jumpTo(180)
        runCurrent()
        api.server += serverMessage(201)
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        runCurrent()
        room.complete(Unit)
        advanceUntilIdle()

        assertTrue("the arrival is still below the window", viewModel.hasMoreAfter.value)
        viewModel.loadNewer()
        advanceUntilIdle()
        assertEquals(201L, viewModel.items.value?.last()?.seq)
    }

    @Test
    fun aWindowDoesNotJoinARunThatMissedMessagesWhileDisconnected() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        while (dao.minSeq(channel)!! > 105) messages.loadOlder(channel)

        realtime.state.value = ConnectionState.RECONNECTING
        advanceUntilIdle()
        api.server += (201L..400L).map { serverMessage(it) }
        realtime.state.value = ConnectionState.CONNECTED
        advanceUntilIdle()
        // The window touches the stored run, which ended at 200 before the connection was lost.
        viewModel.jumpTo(60)
        advanceUntilIdle()

        assertTrue("the run is not known to reach the live end", viewModel.hasMoreAfter.value)
        assertTrue(viewModel.windowActive.value)
    }

    @Test
    fun anAnswerDuringAJoinReachesRoomEvenWhenTheReaderLeftTheWindow() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        api.server[94] = serverMessage(95, author = ME)
        val viewModel = opened("100", 100)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpTo(95)
        advanceUntilIdle()
        val answer = CompletableDeferred<Unit>()
        api.changeFailure = {
            answer.await()
            null
        }
        val own = row95(viewModel)
        viewModel.startEdit(own)
        viewModel.saveEdit("edited")
        runCurrent()
        // The join has chosen its rows, with the copy from before the edit, but not stored them.
        val room = holdSeqsRead(2)
        viewModel.loadNewer()
        runCurrent()
        viewModel.jumpToLatest()
        runCurrent()
        assertFalse("the reader left the window", viewModel.windowActive.value)
        answer.complete(Unit)
        runCurrent()
        room.complete(Unit)
        advanceUntilIdle()

        val stored = dao.find(ME.toString(), own.clientMsgId)
        assertEquals("edited", stored?.body)
        assertEquals(api.server[94].version, stored?.version)
    }

    @Test
    fun aRefreshAlsoLoadsTheNewerPageThatFailed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(500)
        val viewModel = opened("40", 460)
        collectItems(viewModel)
        advanceUntilIdle()
        api.listFailure = { IOException("offline") }
        viewModel.loadNewer()
        advanceUntilIdle()
        assertTrue(viewModel.newerFailed.value)

        val pagesAsked = mutableListOf<String>()
        api.beforeList = { afterSeq, _, _ -> if (afterSeq != null) pagesAsked += afterSeq }
        viewModel.refresh()
        advanceUntilIdle()
        assertTrue("a failed refresh leaves the retry", viewModel.newerFailed.value)
        assertEquals("and asks for nothing more", emptyList<String>(), pagesAsked)

        api.listFailure = null
        viewModel.refresh()
        advanceUntilIdle()

        assertFalse(viewModel.newerFailed.value)
        assertFalse(viewModel.syncFailed.value)
        assertEquals(190L, viewModel.items.value?.last()?.seq)
    }

    @Test
    fun aJumpThatWaitedForAJoinDoesNotReplaceANewerNavigation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(500)
        val viewModel = opened("40", 460)
        collectItems(viewModel)
        advanceUntilIdle()
        // Reads: the next page's join, then the jump's look for its target in Room.
        val room = holdSeqsRead(1)
        viewModel.loadNewer()
        runCurrent()
        viewModel.jumpTo(300)
        runCurrent()
        viewModel.jumpToLatest()
        runCurrent()
        room.complete(Unit)
        advanceUntilIdle()

        assertFalse("the older jump must not bring its window back", viewModel.windowActive.value)
        assertNull(viewModel.jumpSeq.value)
        assertEquals(500L, viewModel.items.value?.last()?.seq)
    }
}
