package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.EditProblem
import app.mobile.ui.feed.LatestText
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import java.time.OffsetDateTime
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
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

/** The second review round of the unread window: visits, joins, retries, outbox and the count. */
@OptIn(ExperimentalCoroutinesApi::class)
class UnreadWindowReviewTest {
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
    private val readStateApi = FakeReadStateApi()
    private val conversationDao = FakeConversationDao()
    private val conversations = ConversationRepository(conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(readStateApi), tokens.signIns)
    private val realtime = FakeRealtime(onState = messages::noteConnection)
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

    /** The run on the device ends at 200 and has the first unread message, 199; the server is at [end]. */
    private suspend fun openedBehindTheServer(end: Long): FeedViewModel {
        api.seed(200)
        messages.refreshLatest(channel)
        api.server += (201L..end).map { serverMessage(it) }
        return opened("198", (end - 198).toInt())
    }

    @Test
    fun anOpeningWhoseFirstUnreadIsStoredStillReadsTheNewestMessages() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val answer = CompletableDeferred<Unit>()
        val viewModel = openedBehindTheServer(202)
        api.beforeList = { _, _, _ -> answer.await() }
        viewModel.setReadingActive(true)
        collectItems(viewModel)
        advanceTimeBy(30_000)

        // The stored rows show at once; nothing is read until the opening position is known.
        assertEquals(200L, viewModel.items.value?.last()?.seq)
        viewModel.noteVisibleSeqs(setOf(199L, 200L))
        advanceTimeBy(30_000)
        assertTrue(readStateApi.marks.isEmpty())

        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals(202L, viewModel.items.value?.last()?.seq)
        assertEquals(199L, viewModel.jumpSeq.value)
        assertEquals(199L, viewModel.firstUnreadSeq.value)
        assertFalse(viewModel.syncFailed.value)
        assertTrue(readStateApi.marks.isEmpty())
    }

    @Test
    fun anOpeningFarBehindTheServerGoesOnToItsEnd() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = openedBehindTheServer(300)
        collectItems(viewModel)
        advanceUntilIdle()

        assertEquals(199L, viewModel.jumpSeq.value)
        assertTrue(viewModel.items.value.orEmpty().any { it.seq == 199L })
        assertTrue("the feed must not end at the stored run", viewModel.hasMoreAfter.value)
        var guard = 0
        while (viewModel.hasMoreAfter.value && guard++ < 5) {
            viewModel.loadNewer()
            advanceUntilIdle()
        }
        assertEquals(300L, viewModel.items.value?.last()?.seq)
    }

    @Test
    fun anOfflineOpeningShowsTheStoredFirstUnreadWithTheUsualError() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = openedBehindTheServer(230)
        api.listFailure = { IOException("offline") }
        collectItems(viewModel)
        advanceUntilIdle()

        assertEquals(199L, viewModel.jumpSeq.value)
        assertEquals(200L, viewModel.items.value?.last()?.seq)
        assertTrue(viewModel.syncFailed.value)
        assertFalse(viewModel.navigationLoading.value)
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
        shown: (FeedItem) -> Boolean,
        change: (FeedViewModel, FeedItem) -> Unit,
    ): FeedViewModel {
        api.seed(200)
        api.server[94] = serverMessage(95, author = ME)
        messages.refreshLatest(channel)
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
        assertTrue("the change shows at once", shown(row95(viewModel)))
        repeat(2) {
            viewModel.loadNewer()
            advanceUntilIdle()
        }
        assertFalse("the window must join while the request is out", viewModel.windowActive.value)
        assertTrue("the change still shows after the join", shown(row95(viewModel)))
        assertEquals("but Room has only what the server confirmed", "m95", dao.find(ME.toString(), row95(viewModel).clientMsgId)?.body)
        answer.complete(Unit)
        advanceUntilIdle()
        return viewModel
    }

    private fun row95(viewModel: FeedViewModel): FeedItem =
        viewModel.items.value?.firstOrNull { it.seq == 95L } ?: error("message 95 is not shown")

    @Test
    fun aRefusedDeleteIsUndoneWhenItsWindowJoinedMeanwhile() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = changeDuringAJoin(IOException("offline"), { it.deleted }) { model, item -> model.delete(item) }
        assertFalse(row95(viewModel).deleted)
        assertEquals("m95", row95(viewModel).body)
    }

    @Test
    fun aRefusedDeleteGoesBackToTheLiveEditThatItsWindowJoinedWith() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        api.server[59] = serverMessage(60, author = ME)
        // Room has not loaded the channel: only the window knows of the live edit.
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        fun mine() = viewModel.items.value?.firstOrNull { it.seq == 60L } ?: error("message 60 is not shown")
        val answer = CompletableDeferred<Unit>()
        api.changeFailure = {
            answer.await()
            IOException("offline")
        }
        viewModel.delete(mine())
        runCurrent()
        api.server[59] = serverMessage(60, author = ME, body = "later").copy(version = 2)
        messages.receiveLive(LiveMessageKind.UPDATED, api.server[59])
        advanceUntilIdle()
        repeat(2) {
            viewModel.loadNewer()
            advanceUntilIdle()
        }
        assertFalse("the window must join while the request is out", viewModel.windowActive.value)
        answer.complete(Unit)
        advanceUntilIdle()
        assertFalse(mine().deleted)
        assertEquals("later", mine().body)
    }

    @Test
    fun aRefusedEditIsUndoneWhenItsWindowJoinedMeanwhile() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = changeDuringAJoin(IOException("offline"), { it.body == "edited" }) { model, item ->
            model.startEdit(item)
            model.saveEdit("edited")
        }
        assertEquals("m95", row95(viewModel).body)
    }

    @Test
    fun anAcceptedEditReachesRoomWhenItsWindowJoinedMeanwhile() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = changeDuringAJoin(null, { it.body == "edited" }) { model, item ->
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

        api.createFailure = { IOException("offline") }
        messages.drain(channel, last = true)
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
    fun retryOfAJumpWhoseTargetIsStoredByNowClearsItsErrorOnly() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(500)
        val viewModel = opened("500", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        api.listFailureFor = { _, _, _ -> IOException("offline") }
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.jumpTo(500)
        advanceUntilIdle()
        assertEquals("placed in the stored rows", 500L, viewModel.jumpSeq.value)
        assertTrue("a jump inside the stored rows does not hide another error", viewModel.syncFailed.value)

        viewModel.jumpTo(300)
        advanceUntilIdle()
        assertTrue(viewModel.syncFailed.value)
        val stored = (300L..500L).map { messages.entityFromWire(serverMessage(it)) }
        assertTrue(messages.joinWindow(channel, stored, hasMoreBefore = true))
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(300L, viewModel.jumpSeq.value)
        assertFalse(viewModel.windowActive.value)
        // The newest page is still owed.
        api.listFailureFor = null
        assertTrue(messages.repair(channel))
        runCurrent()
        assertFalse("the jump was placed", viewModel.syncFailed.value)
    }

    @Test
    fun aRetriedJumpLeavesALaterPagesError() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(500)
        val viewModel = opened("500", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        api.listFailureFor = { _, _, around -> if (around != null) IOException("offline") else null }
        viewModel.jumpTo(300)
        advanceUntilIdle()
        val stored = (300L..500L).map { messages.entityFromWire(serverMessage(it)) }
        assertTrue(messages.joinWindow(channel, stored, hasMoreBefore = true))
        api.listFailureFor = { _, before, _ -> if (before != null) IOException("offline") else null }
        viewModel.loadOlder()
        advanceUntilIdle()
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(300L, viewModel.jumpSeq.value)
        assertTrue("the older page still failed", viewModel.syncFailed.value)
        viewModel.refresh()
        advanceUntilIdle()
        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun retryOfAFailedOpeningClearsItsErrorWhenTheMessagesAreStoredByNow() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        api.listFailure = { IOException("offline") }
        val viewModel = opened("197", 3)
        collectItems(viewModel)
        advanceUntilIdle()
        assertTrue(viewModel.syncFailed.value)
        val stored = (190L..200L).map { messages.entityFromWire(serverMessage(it)) }
        assertTrue(messages.joinWindow(channel, stored, hasMoreBefore = true))
        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(198L, viewModel.jumpSeq.value)
        // Until then nobody has read what the server has after them.
        api.listFailure = null
        assertTrue(messages.repair(channel))
        runCurrent()
        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun openingInRoomsRunCountsPastTheReadersOwnMessages() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(103)
        // Unread are 102 and 103 only: the server leaves the reader's own message out.
        api.server[100] = serverMessage(101, author = ME)
        val viewModel = opened("100", 2)
        collectItems(viewModel)
        advanceUntilIdle()
        assertEquals(102L, viewModel.jumpSeq.value)
        // The pill counts strictly below the row the reader is placed on: only 103 is below 102.
        assertEquals(1, viewModel.newBelowCount.value)
    }

    @Test
    fun theListsEndDoesNotClearAMessageThatIsNotShownYet() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        runCurrent()
        viewModel.clearNewBelow(200)
        assertEquals(1, viewModel.newBelowCount.value)
        viewModel.clearNewBelow(201)
        assertEquals(0, viewModel.newBelowCount.value)
    }

    @Test
    fun aJoinThatWaitedOutARemovalAndAJumpStoresNothing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.loadNewer()
        advanceUntilIdle()
        // The first read only asks whether the window may join.
        val room = holdSeqsRead(1)
        viewModel.loadNewer()
        runCurrent()
        messages.removeChannels(listOf(channel))
        api.listFailure = { IOException("removed") }
        viewModel.jumpToLatest()
        room.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptyList<Long>(), dao.messages.value.map { it.seq })
        assertNull(dao.history(channel))
    }

    @Test
    fun aLiveEditDuringAJoinReachesRoomEvenWhenTheWindowMayNotJoinAgain() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.loadNewer()
        advanceUntilIdle()
        assertNull("Room has not loaded the channel, so it ignores live changes", dao.history(channel))
        // The join has chosen its rows before the first read; the second one is inside its write.
        val check = holdSeqsRead(1)
        viewModel.loadNewer()
        runCurrent()
        messages.receiveLive(LiveMessageKind.UPDATED, serverMessage(195, body = "edited").copy(version = 2))
        val write = holdSeqsRead(1)
        check.complete(Unit)
        runCurrent()
        // The window does not reach the end any more.
        val live = launch { messages.receiveLive(LiveMessageKind.NEW, serverMessage(201)) }
        runCurrent()
        write.complete(Unit)
        live.join()
        advanceUntilIdle()
        assertTrue(viewModel.hasMoreAfter.value)
        assertEquals("edited", dao.messages.value.first { it.seq == 195L }.body)
    }

    @Test
    fun aJoinedWindowWhoseRunWasReplacedUnseenGivesWayToRoom() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        advanceUntilIdle()
        repeat(2) {
            viewModel.loadNewer()
            advanceUntilIdle()
        }
        assertFalse("joined, but nobody has seen Room's rows yet", viewModel.hasMoreAfter.value)
        // Long offline: the catch-up starts the run over from the newest page.
        api.server += (201L..500L).map { serverMessage(it) }
        messages.catchUp(channel)
        collectItems(viewModel)
        advanceUntilIdle()
        assertEquals(dao.seqs(channel), viewModel.items.value?.map { it.seq })
        assertEquals(500L, viewModel.items.value?.last()?.seq)
        assertFalse(viewModel.windowActive.value)
    }

    @Test
    fun twoRefusedEditsGoBackToTheLiveOneBetweenThem() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = windowWithOwn95()
        val answer = CompletableDeferred<Unit>()
        api.changeFailure = {
            answer.await()
            IOException("offline")
        }
        viewModel.startEdit(row95(viewModel))
        viewModel.saveEdit("first")
        runCurrent()
        messages.receiveLive(LiveMessageKind.UPDATED, serverMessage(95, author = ME, body = "live").copy(version = 2))
        runCurrent()
        assertEquals("live", row95(viewModel).body)
        val live = messages.entityFromWire(serverMessage(95, author = ME, body = "live").copy(version = 2))
        backgroundScope.launch { messages.editWindow(live, "second") }
        runCurrent()
        assertEquals("second", row95(viewModel).body)
        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals("live", row95(viewModel).body)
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
        conversationDao.writeUnread(channel, ChannelUnread(90, 110, 0))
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
        // Room takes it once the join is done.
        val live = launch { messages.receiveLive(LiveMessageKind.UPDATED, edited) }
        runCurrent()
        room.complete(Unit)
        live.join()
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
        // Room's newest rows are seeded explicitly; the opening no longer chooses them by count.
        messages.refreshLatest(channel)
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
        // A message Room already has: this jump needs neither the network nor the join to end.
        viewModel.jumpTo(199)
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

    @Test
    fun aLaterEditFromElsewhereShowsOverTheOneMadeInTheWindow() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = changeDuringAJoin(null, { it.body == "edited" }) { model, item ->
            model.startEdit(item)
            model.saveEdit("edited")
        }
        val later = api.server[94].copy(body = "elsewhere", version = api.server[94].version + 1)
        messages.receiveLive(LiveMessageKind.UPDATED, later)
        advanceUntilIdle()
        assertEquals("elsewhere", row95(viewModel).body)
    }

    @Test
    fun aDeleteAfterTheJoinShowsInsteadOfTheEdit() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = changeDuringAJoin(null, { it.body == "edited" }) { model, item ->
            model.startEdit(item)
            model.saveEdit("edited")
        }
        val answer = CompletableDeferred<Unit>()
        api.changeFailure = {
            answer.await()
            null
        }
        viewModel.delete(row95(viewModel))
        advanceUntilIdle()
        assertTrue("before the server answers", row95(viewModel).deleted)
        answer.complete(Unit)
        advanceUntilIdle()
        assertTrue(row95(viewModel).deleted)
    }

    @Test
    fun aSecondEditAfterTheJoinShowsInsteadOfTheFirst() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = changeDuringAJoin(null, { it.body == "edited" }) { model, item ->
            model.startEdit(item)
            model.saveEdit("edited")
        }
        val answer = CompletableDeferred<Unit>()
        api.changeFailure = {
            answer.await()
            null
        }
        viewModel.startEdit(row95(viewModel))
        viewModel.saveEdit("edited twice")
        advanceUntilIdle()
        assertEquals("edited twice", row95(viewModel).body)
        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals("edited twice", row95(viewModel).body)
        assertNull(viewModel.editing.value)
    }

    private suspend fun TestScope.windowWithOwn95(): FeedViewModel {
        api.seed(500)
        api.server[94] = serverMessage(95, author = ME)
        val viewModel = opened("94", 406)
        collectItems(viewModel)
        advanceUntilIdle()
        assertTrue(viewModel.hasMoreAfter.value)
        return viewModel
    }

    @Test
    fun savingTheSameTextInAWindowDoesNotMarkItEdited() = runTest {
        // Unconfined: every state the row passes through is seen, not only the last one.
        Dispatchers.setMain(UnconfinedTestDispatcher(testScheduler))
        val viewModel = windowWithOwn95()
        val seen = mutableListOf<Boolean>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            viewModel.items.collect { items -> items?.firstOrNull { it.seq == 95L }?.let { seen += it.edited } }
        }
        viewModel.startEdit(row95(viewModel))
        assertTrue(viewModel.saveEdit("m95"))
        advanceUntilIdle()
        assertTrue(seen.isNotEmpty())
        assertFalse(seen.any { it })
        assertFalse(row95(viewModel).edited)
        assertNull(viewModel.editing.value)
        assertTrue(api.updates.isEmpty())
    }

    @Test
    fun anEditConflictInAWindowShowsTheLatestTextAndTheNextSaveWorks() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = windowWithOwn95()
        // Changed on another device; the live event was missed.
        api.server[94] = api.server[94].copy(body = "elsewhere", version = 2)
        viewModel.startEdit(row95(viewModel))
        viewModel.saveEdit("edited")
        advanceUntilIdle()
        assertEquals("elsewhere", row95(viewModel).body)
        assertEquals(EditProblem.CONFLICT, viewModel.editing.value?.problem)
        assertEquals(LatestText(2, "elsewhere"), viewModel.editing.value?.latest)

        assertTrue(viewModel.saveEdit("edited", reviewed = 2))
        advanceUntilIdle()
        assertEquals("edited", row95(viewModel).body)
        assertEquals("edited", api.server[94].body)
        assertNull(viewModel.editing.value)
    }

    @Test
    fun anEditConflictWhoseLatestTextCannotBeReadDoesNotClaimToShowIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = windowWithOwn95()
        api.server[94] = api.server[94].copy(body = "elsewhere", version = 2)
        api.listFailure = { IOException("offline") }
        viewModel.startEdit(row95(viewModel))
        viewModel.saveEdit("edited")
        advanceUntilIdle()
        assertEquals("m95", row95(viewModel).body)
        assertTrue(viewModel.editing.value?.latestFailed == true)

        api.listFailure = null
        viewModel.readLatestText()
        advanceUntilIdle()
        assertEquals("elsewhere", row95(viewModel).body)
        assertEquals(LatestText(2, "elsewhere"), viewModel.editing.value?.latest)
        assertEquals("edited", viewModel.editing.value?.text)
    }

    @Test
    fun aRefreshOvertakenByAJumpDoesNotAnswerForIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(500)
        val viewModel = opened("40", 460)
        collectItems(viewModel)
        advanceUntilIdle()
        val latest = CompletableDeferred<Unit>()
        api.beforeList = { after, before, around ->
            if (after == null && before == null && around == null) {
                latest.await()
                throw IOException("offline")
            }
        }
        viewModel.refresh()
        runCurrent()
        viewModel.jumpTo(300)
        advanceUntilIdle()
        latest.complete(Unit)
        advanceUntilIdle()
        assertEquals(300L, viewModel.jumpSeq.value)
        // The newest page is still owed, whoever asked for it.
        api.beforeList = null
        assertTrue(messages.repair(channel))
        runCurrent()
        assertFalse("the jump succeeded", viewModel.syncFailed.value)
    }

    @Test
    fun aJumpDoesNotWaitForThePagesOfTheWindowItLeaves() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(900)
        val viewModel = opened("400", 500)
        collectItems(viewModel)
        advanceUntilIdle()
        val old = CompletableDeferred<Unit>()
        api.beforeList = { after, before, _ -> if (after != null || before != null) old.await() }
        viewModel.loadNewer()
        viewModel.loadOlder()
        runCurrent()
        viewModel.jumpTo(700)
        runCurrent()
        assertFalse(viewModel.loadingNewer.value)
        assertFalse(viewModel.loadingOlder.value)
        api.beforeList = null
        assertTrue(viewModel.loadNewer())
        viewModel.loadOlder()
        advanceUntilIdle()
        assertEquals((550L..849L).toList(), viewModel.items.value?.map { it.seq })
        old.complete(Unit)
        advanceUntilIdle()
        assertEquals((550L..849L).toList(), viewModel.items.value?.map { it.seq })
    }

    /** Jumps to 400 again from a window paged both ways; [page] asks for more while the jump is out. */
    private suspend fun TestScope.jumpToTheSameMessageAgain(page: (FeedViewModel) -> Unit): FeedViewModel {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(900)
        val viewModel = opened("399", 501)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.loadNewer()
        viewModel.loadOlder()
        advanceUntilIdle()
        val pages = CompletableDeferred<Unit>()
        api.beforeList = { after, before, _ -> if (after != null || before != null) pages.await() }
        viewModel.jumpTo(400)
        page(viewModel)
        advanceUntilIdle()
        val fresh = viewModel.items.value?.map { it.seq }
        pages.complete(Unit)
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)
        assertEquals("the page of the old window is dropped", fresh, viewModel.items.value?.map { it.seq })
        return viewModel
    }

    @Test
    fun aNewerPageOfTheOldWindowLeavesNoHoleInTheSameJumpsNewOne() = runTest {
        val viewModel = jumpToTheSameMessageAgain { assertTrue(it.loadNewer()) }
        assertTrue("and can be asked for again", viewModel.loadNewer())
    }

    @Test
    fun anOlderPageOfTheOldWindowLeavesNoHoleInTheSameJumpsNewOne() = runTest {
        val viewModel = jumpToTheSameMessageAgain { it.loadOlder() }
        assertFalse(viewModel.loadingOlder.value)
    }

    @Test
    fun anOlderPageThatClosesTheGapJoinsTheWindow() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(70)
        messages.refreshLatest(channel)
        while (dao.minSeq(channel)!! > 1) messages.loadOlder(channel)
        api.server += (71L..200L).map { serverMessage(it) }
        val viewModel = opened("70", 130)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpTo(160)
        advanceUntilIdle()
        assertTrue("a gap is left", viewModel.windowActive.value)

        viewModel.loadOlder()
        advanceUntilIdle()

        assertFalse(viewModel.windowActive.value)
        assertEquals((1L..200L).toList(), dao.seqs(channel))
        assertEquals((1L..200L).toList(), viewModel.items.value?.map { it.seq })
    }

    @Test
    fun anOpeningOvertakenByAJumpDoesNotClearItsCount() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(205)
        // Reads: the newest page's two, the known end's, then the one that puts the reader there.
        val end = holdSeqsRead(4)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpTo(60)
        advanceUntilIdle()
        assertEquals(5, viewModel.newBelowCount.value)

        end.complete(Unit)
        advanceUntilIdle()

        assertEquals(5, viewModel.newBelowCount.value)
    }

    @Test
    fun aWayToTheEndOvertakenByAJumpDoesNotClearItsCount() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        // Reads: the newest page's two, then the one that puts the reader at the end.
        val end = holdSeqsRead(3)
        viewModel.jumpToLatest()
        advanceUntilIdle()
        viewModel.jumpTo(60)
        advanceUntilIdle()
        assertEquals(140, viewModel.newBelowCount.value)

        end.complete(Unit)
        advanceUntilIdle()

        assertEquals(140, viewModel.newBelowCount.value)
    }

    @Test
    fun aPageWhoseJoinEndsLateKeepsANewerFailure() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(500)
        val viewModel = opened("40", 460)
        collectItems(viewModel)
        advanceUntilIdle()
        val join = holdSeqsRead(1)
        viewModel.loadNewer()
        advanceUntilIdle()
        api.listFailure = { IOException("offline") }
        viewModel.jumpToLatest()
        advanceUntilIdle()
        assertTrue(viewModel.newerFailed.value)

        join.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.newerFailed.value)
    }

    @Test
    fun aJumpDuringASendKeepsTheFeed() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        val stored = CompletableDeferred<Unit>()
        dao.afterUpsert = { stored.await() }
        assertTrue(viewModel.send("hello"))
        runCurrent()
        dao.afterUpsert = {}
        viewModel.jumpTo(60)
        advanceUntilIdle()
        stored.complete(Unit)
        advanceUntilIdle()

        assertTrue(dao.messages.value.any { it.body == "hello" })
        assertEquals(60L, viewModel.jumpSeq.value)
        assertTrue(viewModel.windowActive.value)
    }

    @Test
    fun aMessageDeliveredBelowAWindowStaysShownUntilTheFeedReachesIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(300)
        val viewModel = opened("40", 260)
        collectItems(viewModel)
        advanceUntilIdle()
        api.listFailure = { IOException("offline") }
        viewModel.send("mine")
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)
        api.listFailure = null
        messages.drain(channel)
        advanceUntilIdle()

        val own = viewModel.items.value?.last()
        assertEquals("mine", own?.body)
        assertEquals(MessageStatus.SENT, own?.status)
        assertNull("not a row that can be read", own?.seq)
        viewModel.jumpToLatest()
        advanceUntilIdle()
        assertEquals(listOf(301L), viewModel.items.value?.filter { it.body == "mine" }?.map { it.seq })
    }

    @Test
    fun aMessageBelowAWindowIsNoRowToReadWhileItsChangesAreAnswered() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(300)
        val viewModel = opened("40", 260)
        collectItems(viewModel)
        advanceUntilIdle()
        api.listFailure = { IOException("offline") }
        viewModel.send("mine")
        advanceUntilIdle()
        api.listFailure = null
        messages.drain(channel)
        advanceUntilIdle()
        fun mine() = viewModel.items.value?.last() ?: error("nothing is shown")
        val first = CompletableDeferred<Unit>()
        api.changeFailure = { first.await(); null }
        viewModel.startEdit(mine())
        viewModel.saveEdit("first")
        runCurrent()
        for (delete in listOf(false, true)) {
            if (!delete) {
                first.complete(Unit)
                advanceUntilIdle()
            }
            api.changeFailure = { awaitCancellation() }
            if (delete) {
                backgroundScope.launch { messages.delete(ME.toString(), mine().clientMsgId) }
            } else {
                viewModel.startEdit(mine())
                viewModel.saveEdit("second")
            }
            runCurrent()
            assertEquals("edited on the server", 2, api.server.last().version)
            assertTrue(viewModel.windowActive.value)
            assertEquals(delete, mine().deleted)
            assertNull("not a row that can be read", mine().seq)
        }
    }

    @Test
    fun aDeliveredMessageThatAWindowReachedIsNotRepeatedBelowAnotherOne() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(150)
        val viewModel = opened("40", 110)
        collectItems(viewModel)
        advanceUntilIdle()
        api.listFailure = { IOException("offline") }
        viewModel.send("mine")
        advanceUntilIdle()
        api.listFailure = null
        messages.drain(channel)
        api.server += (152L..400L).map { serverMessage(it) }
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(400))
        advanceUntilIdle()
        viewModel.loadNewer()
        advanceUntilIdle()
        assertEquals(listOf(151L), viewModel.items.value?.filter { it.body == "mine" }?.map { it.seq })
        assertTrue(viewModel.hasMoreAfter.value)

        viewModel.jumpTo(350)
        advanceUntilIdle()

        assertTrue(viewModel.windowActive.value)
        assertEquals(emptyList<FeedItem>(), viewModel.items.value?.filter { it.body == "mine" })
    }

    @Test
    fun aRunReadWhileTheConnectionDroppedIsNotCurrent() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        while (dao.minSeq(channel)!! > 105) messages.loadOlder(channel)
        val answer = CompletableDeferred<Unit>()
        api.afterList = {
            api.afterList = null
            answer.await()
        }
        viewModel.refresh()
        runCurrent()
        realtime.state.value = ConnectionState.RECONNECTING
        runCurrent()
        api.server += (201L..400L).map { serverMessage(it) }
        realtime.state.value = ConnectionState.CONNECTED
        runCurrent()
        answer.complete(Unit)
        advanceUntilIdle()
        viewModel.jumpTo(60)
        advanceUntilIdle()

        assertTrue("the run is not known to reach the live end", viewModel.hasMoreAfter.value)
        assertTrue(viewModel.windowActive.value)
    }

    @Test
    fun aMessageSentBeforeLeavingItsChannelDoesNotMoveTheNextOne() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()

        assertTrue(viewModel.send("hello"))
        viewModel.open(idOf("channel:other").toString())
        advanceUntilIdle()

        assertTrue(dao.messages.value.any { it.body == "hello" && it.channelId == channel })
        assertEquals(0, viewModel.ownSendToken.value)
    }

    @Test
    fun aRetriedNewerPageClearsItsOwnErrorOnly() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(500)
        val viewModel = opened("40", 460)
        collectItems(viewModel)
        advanceUntilIdle()
        api.listFailure = { IOException("offline") }
        viewModel.loadNewer()
        advanceUntilIdle()
        assertTrue(viewModel.syncFailed.value)
        api.listFailure = null
        viewModel.loadNewer()
        advanceUntilIdle()
        assertFalse("the page's own error goes with it", viewModel.syncFailed.value)

        api.listFailure = { IOException("offline") }
        viewModel.loadNewer()
        advanceUntilIdle()
        viewModel.refresh()
        advanceUntilIdle()
        api.listFailure = null
        viewModel.loadNewer()
        advanceUntilIdle()
        assertTrue("the refresh still failed", viewModel.syncFailed.value)

        viewModel.refresh()
        advanceUntilIdle()
        api.listFailure = { IOException("offline") }
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.loadNewer()
        advanceUntilIdle()
        api.listFailure = null
        viewModel.loadNewer()
        advanceUntilIdle()
        assertTrue("an error from before the page stays too", viewModel.syncFailed.value)
    }

    /** [read] asks for a page with message [seq], which changes live before the older answer comes. */
    private suspend fun TestScope.changeWhileAPageIsOut(seq: Long, read: (FeedViewModel) -> Unit): FeedItem? {
        api.server.clear()
        dao.clear()
        api.beforeList = null
        api.seed(900)
        val viewModel = opened("400", 500)
        collectItems(viewModel)
        advanceUntilIdle()
        val page = CompletableDeferred<Unit>()
        api.beforeList = { _, _, _ -> page.await() }
        read(viewModel)
        runCurrent()
        val deletedAt = OffsetDateTime.parse("2026-12-02T10:00:00Z")
        messages.receiveLive(LiveMessageKind.DELETED, serverMessage(seq).copy(body = "", deletedAt = deletedAt, version = 3))
        messages.receiveLive(LiveMessageKind.UPDATED, serverMessage(seq).copy(body = "late copy", version = 2))
        runCurrent()
        page.complete(Unit)
        advanceUntilIdle()
        return viewModel.items.value?.firstOrNull { it.seq == seq }
    }

    @Test
    fun aLiveChangeWinsOverThePageThatWasOut() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        assertEquals("newer", true, changeWhileAPageIsOut(500) { it.loadNewer() }?.deleted)
        assertEquals("older", true, changeWhileAPageIsOut(300) { it.loadOlder() }?.deleted)
        assertEquals("around", true, changeWhileAPageIsOut(700) { it.jumpTo(700) }?.deleted)
    }

    @Test
    fun anOpeningWithoutAnEndInThePageStillAsksForTheNewestMessage() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(260)
        // The reader's own messages are not in the count, which would put the end at 200.
        (201..260).forEach { api.server[it - 1] = serverMessage(it.toLong(), author = ME) }
        val viewModel = opened("149", 51)
        collectItems(viewModel)
        advanceUntilIdle()

        assertEquals(150L, viewModel.jumpSeq.value)
        assertEquals(260 - 150, viewModel.newBelowCount.value)
        assertTrue(viewModel.windowActive.value)
    }

    @Test
    fun ownMessagesUpToTheEndDoNotKeepAskingForTheSamePage() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        (190..200).forEach { api.server[it - 1] = serverMessage(it.toLong(), author = ME) }
        api.omitHasMoreAfter = true
        val around = mutableListOf<String>()
        api.beforeList = { _, _, seq ->
            if (seq != null) around += seq
            check(around.size < 20) { "endless paging" }
        }
        val viewModel = opened("189", 1)
        collectItems(viewModel)
        advanceUntilIdle()

        assertEquals(listOf("190", "201"), around)
        assertFalse(viewModel.navigationLoading.value)
        assertFalse(viewModel.syncFailed.value)
        assertEquals(200L, viewModel.items.value?.last()?.seq)
    }

    @Test
    fun anOpeningOnTheNewestPageIsTheLiveEnd() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("197", 3)
        collectItems(viewModel)
        advanceUntilIdle()
        assertEquals(198L, viewModel.jumpSeq.value)

        // Nobody told the device about 201; the answer to a mark does.
        api.server += serverMessage(201)
        conversations.applyRead(channel, 200, unreadCount = 1, mentionCount = 0)
        advanceUntilIdle()

        assertEquals(201L, viewModel.items.value?.last()?.seq)
    }

    @Test
    fun aRetryThatFindsItsMessageInTheNewestPageClearsTheError() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        api.listFailure = { IOException("offline") }
        val viewModel = opened("197", 3)
        collectItems(viewModel)
        advanceUntilIdle()
        assertTrue(viewModel.syncFailed.value)

        api.listFailure = null
        viewModel.refresh()
        advanceUntilIdle()

        assertEquals(198L, viewModel.jumpSeq.value)
        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun aConnectionLostBetweenAWindowAndItsJoinLeavesNoMessageOut() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val page = CompletableDeferred<Unit>()
        var latestReads = 0
        api.beforeList = { after, before, around ->
            // The first read of the newest page fails: only the window can join.
            if (after == null && before == null && around == null && latestReads++ == 0) throw IOException("timeout")
        }
        api.afterList = { page.await() }
        val viewModel = opened("197", 3)
        collectItems(viewModel)
        advanceUntilIdle()
        realtime.state.value = ConnectionState.OFFLINE
        runCurrent()
        api.server += serverMessage(201)
        realtime.state.value = ConnectionState.CONNECTED
        runCurrent()
        api.afterList = null
        page.complete(Unit)
        advanceUntilIdle()

        assertEquals(201L, viewModel.items.value?.last()?.seq)
    }

    /** Opens a read channel at 200 and tells about 201 only through its read state, while the opening is out. */
    private suspend fun TestScope.missedWhileOpening(reads: MutableList<Unit>): FeedViewModel {
        api.seed(200)
        val page = CompletableDeferred<Unit>()
        api.beforeList = { _, _, _ ->
            reads += Unit
            // A request loop ends here, for the count of the reads to tell.
            if (reads.size > 20) awaitCancellation()
        }
        api.afterList = { page.await() }
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        conversations.applyRead(channel, 200, unreadCount = 0, mentionCount = 0)
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "200", unreadCount = 1)) }
        conversations.refresh("team")
        advanceUntilIdle()
        assertTrue(viewModel.navigationLoading.value)
        api.afterList = null
        page.complete(Unit)
        return viewModel
    }

    @Test
    fun aMessageMissedDuringAnOpeningIsReadAfterIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val reads = mutableListOf<Unit>()
        val viewModel = missedWhileOpening(reads)
        api.server += serverMessage(201)
        advanceUntilIdle()

        assertEquals(201L, viewModel.items.value?.last()?.seq)
        assertEquals("the opening and one more", 2, reads.size)
    }

    @Test
    fun aCountThatNoMessageExplainsAsksOnlyOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val reads = mutableListOf<Unit>()
        val viewModel = missedWhileOpening(reads)
        advanceUntilIdle()
        // Rows come again without a new one, and the reader asks by hand.
        viewModel.refresh()
        advanceUntilIdle()

        assertEquals("the opening, one more and the refresh", 3, reads.size)
        assertEquals(200L, viewModel.items.value?.last()?.seq)

        // Another state is another question.
        api.server += (201L..202L).map { serverMessage(it) }
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "200", unreadCount = 2)) }
        conversations.refresh("team")
        advanceUntilIdle()
        assertEquals(202L, viewModel.items.value?.last()?.seq)
        assertEquals(4, reads.size)
    }

    @Test
    fun aMessageMissedWhileTheMissedEndIsReadIsNotForgotten() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        suspend fun told(unread: Int) {
            channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "200", unreadCount = unread)) }
            conversations.refresh("team")
            advanceUntilIdle()
        }
        val page = CompletableDeferred<Unit>()
        api.afterList = { page.await() }
        told(1)
        api.server += (201L..202L).map { serverMessage(it) }
        told(2)
        api.afterList = null
        page.complete(Unit)
        advanceUntilIdle()

        assertEquals(202L, viewModel.items.value?.last()?.seq)
    }

    /** [read] asks for the newest page; 201 comes after its answer, so it changes no row and only the count knows. */
    private suspend fun TestScope.missedBehindAnAnswer(before: () -> Unit, read: (FeedViewModel) -> Unit) {
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        before()
        runCurrent()
        val page = CompletableDeferred<Unit>()
        api.afterList = { page.await() }
        read(viewModel)
        runCurrent()
        api.server += serverMessage(201)
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "200", unreadCount = 1)) }
        conversations.refresh("team")
        runCurrent()
        api.afterList = null
        page.complete(Unit)
        advanceUntilIdle()

        assertEquals(201L, viewModel.items.value?.last()?.seq)
    }

    @Test
    fun aMessageMissedDuringAWayToTheEndIsReadAfterIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        missedBehindAnAnswer(before = {}) { it.jumpToLatest() }
    }

    @Test
    fun aMessageMissedDuringARefreshIsReadAfterIt() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        // After a drop the feed is not known to be current until the refresh answers.
        missedBehindAnAnswer(before = { realtime.state.value = ConnectionState.OFFLINE }) {
            realtime.state.value = ConnectionState.CONNECTED
            it.refresh()
        }
    }

    @Test
    fun aMissedMessageThatARefreshBringsIsNotAskedForAgain() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        realtime.state.value = ConnectionState.OFFLINE
        runCurrent()
        realtime.state.value = ConnectionState.CONNECTED
        api.server += serverMessage(201)
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "200", unreadCount = 1)) }
        conversations.refresh("team")
        advanceUntilIdle()
        var reads = 0
        api.beforeList = { _, _, _ -> reads++ }

        viewModel.refresh()
        advanceUntilIdle()

        assertEquals(201L, viewModel.items.value?.last()?.seq)
        assertEquals(1, reads)
    }

    @Test
    fun aRoomFailureWhileLookingForAMissedMessageIsNoCrash() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        api.server += (201L..202L).map { serverMessage(it) }
        for (unread in 1..2) {
            dao.beforeSeqs = { if (unread == 1) throw IllegalStateException("disk full") }
            channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "200", unreadCount = unread)) }
            conversations.refresh("team")
            advanceUntilIdle()
        }

        assertEquals(202L, viewModel.items.value?.last()?.seq)
    }

    /** Without a connection the last row is not known to be the end: what is unread past it comes with the reconnect. */
    @Test
    fun aFeedThatMayHaveMissedMessagesAsksForNoneByItself() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        realtime.state.value = ConnectionState.OFFLINE
        runCurrent()
        var reads = 0
        api.beforeList = { _, _, _ -> reads++ }

        api.server += serverMessage(201)
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "200", unreadCount = 1)) }
        conversations.refresh("team")
        advanceUntilIdle()
        assertEquals(0, reads)

        viewModel.refresh()
        advanceUntilIdle()
        assertEquals(1, reads)
        assertEquals(201L, viewModel.items.value?.last()?.seq)
    }
}
