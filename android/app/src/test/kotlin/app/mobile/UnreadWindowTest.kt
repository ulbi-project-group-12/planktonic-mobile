package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.CurrentUserEntity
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
import java.io.IOException
import java.time.OffsetDateTime

/** The first-unread window, its live count, paging down, jumps and read suppression (UL-780). */
@OptIn(ExperimentalCoroutinesApi::class)
class UnreadWindowTest {
    private val tokens = signedInStore()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val currentWorkspace = MemoryCurrentWorkspaceStore()
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), currentWorkspace, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val api = FakeMessagesApi(pageSize = 3)
    private val dao = FakeMessageDao()
    private val scheduler = FakeSendScheduler()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, scheduler, Clock { 1_765_000_000_000L }, tokens.signIns)
    private val channelsApi = FakeChannelsApi()
    private val readStateApi = FakeReadStateApi()
    private val conversationDao = FakeConversationDao()
    private val conversations = ConversationRepository(conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(readStateApi), tokens.signIns, closed = messages.closedChannels)
    private val channel = CHANNEL.toString()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun opened(lastReadSeq: String, unreadCount: Int): FeedViewModel {
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = lastReadSeq, unreadCount = unreadCount))
        }
        conversations.refresh("team")
        return FeedViewModel(messages, workspaces, FakeRealtime(onState = messages::noteConnection), conversations, tokens, Clock { 1_765_000_000_000L }, CoroutineScope(SupervisorJob() + Dispatchers.Main))
            .also { it.open(channel) }
    }

    private fun kotlinx.coroutines.test.TestScope.collectItems(viewModel: FeedViewModel) {
        backgroundScope.launch { viewModel.items.collect {} }
    }

    @Test
    fun aChannelWithUnreadBeyondTheNewestPageOpensInAWindowAtTheFrozenFirstUnread() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()

        assertTrue(viewModel.windowActive.value)
        assertEquals(41L, viewModel.firstUnreadSeq.value)
        assertEquals(41L, viewModel.jumpSeq.value)
        assertEquals(1L, viewModel.items.value?.first()?.seq)
        assertEquals(90L, viewModel.items.value?.last()?.seq)
        assertTrue(viewModel.hasMoreAfter.value)
    }

    @Test
    fun unreadInTheNewestPageNeedsNoWindow() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("197", 3)
        collectItems(viewModel)
        advanceUntilIdle()

        assertFalse(viewModel.windowActive.value)
        assertEquals(198L, viewModel.jumpSeq.value)
        assertEquals(listOf(198L, 199L, 200L), viewModel.items.value?.map { it.seq })
    }

    @Test
    fun everythingReadOpensAtTheEnd() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()

        assertFalse(viewModel.windowActive.value)
        assertNull(viewModel.firstUnreadSeq.value)
        assertNull(viewModel.jumpSeq.value)
        assertEquals(listOf(198L, 199L, 200L), viewModel.items.value?.map { it.seq })
    }

    @Test
    fun pagingDoesNotSupersedeTheOpeningJump() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        messages.refreshLatest(channel)
        val aroundStarted = CompletableDeferred<Unit>()
        val releaseAround = CompletableDeferred<Unit>()
        api.beforeList = { _, _, around ->
            if (around == "41") {
                aroundStarted.complete(Unit)
                releaseAround.await()
            }
        }
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        runCurrent()
        assertTrue(aroundStarted.isCompleted)

        viewModel.loadOlder()
        runCurrent()
        releaseAround.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.windowActive.value)
        assertEquals(41L, viewModel.jumpSeq.value)
        assertTrue(viewModel.items.value?.any { it.seq == 41L } == true)
    }

    @Test
    fun pagingDoesNotEndTheReadSuppressionOfAJumpStillOut() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        messages.refreshLatest(channel)
        val aroundStarted = CompletableDeferred<Unit>()
        val releaseAround = CompletableDeferred<Unit>()
        api.beforeList = { _, _, around ->
            if (around == "41") {
                aroundStarted.complete(Unit)
                releaseAround.await()
            }
        }
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        runCurrent()
        assertTrue(aroundStarted.isCompleted)
        viewModel.setReadingActive(true)

        viewModel.loadOlder()
        runCurrent()
        viewModel.noteVisibleSeqs(setOf(198L))
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(emptyList<Pair<java.util.UUID, String>>(), readStateApi.marks)

        releaseAround.complete(Unit)
        advanceUntilIdle()
        assertEquals(emptyList<Pair<java.util.UUID, String>>(), readStateApi.marks)
        viewModel.noteVisibleSeqs((41L..198L).toSet())
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        // The first frontier goes at once; the catch-up to 198 follows the bounded send pause.
        advanceTimeBy(500)
        runCurrent()
        assertEquals(listOf(CHANNEL to "41", CHANNEL to "198"), readStateApi.marks)
    }

    @Test
    fun aLiveMessageWaitsBelowAWindowAndIsCountedOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()

        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        runCurrent()

        assertEquals(160, viewModel.newBelowCount.value)
        assertEquals(90L, viewModel.items.value?.last()?.seq)
    }

    @Test
    fun loadingDownJoinsRoomOnceWithoutDuplicatesOrAHole() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()

        viewModel.loadNewer()
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)
        viewModel.loadNewer()
        advanceUntilIdle()

        assertFalse(viewModel.windowActive.value)
        assertEquals((1L..200L).toList(), viewModel.items.value?.map { it.seq })
        assertEquals((1L..200L).toList(), dao.seqs(channel))
    }

    @Test
    fun loadingUpJoinsTheWindowWithoutDuplicatesOrAHole() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(300)
        val viewModel = opened("300", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpTo(100)
        advanceUntilIdle()
        assertEquals(50L, viewModel.items.value?.first()?.seq)
        assertTrue(viewModel.hasMoreBefore.value)

        viewModel.loadOlder()
        advanceUntilIdle()

        assertEquals((1L..149L).toList(), viewModel.items.value?.map { it.seq })
        assertFalse(viewModel.hasMoreBefore.value)
    }

    @Test
    fun loadingDownJoinsAnExistingRunAsSoonAsTheyTouchEvenBeforeTheLiveEnd() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(400)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        // Room's newest run is seqs 398-400. The first downward page ends at 399: it touches
        // that run although seq 400 is still beyond the page answer.
        viewModel.jumpTo(250)
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)

        viewModel.loadNewer()
        advanceUntilIdle()

        assertFalse(viewModel.windowActive.value)
        assertEquals(dao.seqs(channel), dao.seqs(channel).distinct().sorted())
        assertTrue(dao.seqs(channel).zipWithNext().all { (seq, next) -> next == seq + 1 })
    }

    @Test
    fun liveEditsAndDeletionsChangeMessagesShownInAWindow() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        val now = OffsetDateTime.parse("2026-12-01T11:00:00Z")

        messages.receiveLive(LiveMessageKind.UPDATED, serverMessage(41).copy(body = "edited", editedAt = now, version = 2))
        runCurrent()
        assertEquals("edited", viewModel.items.value?.single { it.seq == 41L }?.body)
        assertTrue(viewModel.items.value?.single { it.seq == 41L }?.edited == true)

        messages.receiveLive(LiveMessageKind.DELETED, serverMessage(41).copy(body = "", deletedAt = now, version = 3))
        runCurrent()
        assertTrue(viewModel.items.value?.single { it.seq == 41L }?.deleted == true)
    }

    @Test
    fun theUsersOwnEditAndDeleteChangeAWindowCopy() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        api.server[40] = serverMessage(41, author = ME)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        val item = viewModel.items.value?.single { it.seq == 41L } ?: error("missing item")

        viewModel.startEdit(item)
        assertTrue(viewModel.saveEdit("mine edited"))
        advanceUntilIdle()
        assertEquals("mine edited", viewModel.items.value?.single { it.seq == 41L }?.body)
        assertEquals(2, api.server.single { it.seq == "41" }.version)

        viewModel.delete(viewModel.items.value?.single { it.seq == 41L } ?: error("missing edited item"))
        advanceUntilIdle()
        assertTrue(viewModel.items.value?.single { it.seq == 41L }?.deleted == true)
    }

    @Test
    fun aRefusedDeleteOfAWindowCopyBringsTheMessageBack() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        api.server[40] = serverMessage(41, author = ME)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        api.changeFailure = { IOException("offline") }

        viewModel.delete(viewModel.items.value?.single { it.seq == 41L } ?: error("missing item"))
        advanceUntilIdle()

        val item = viewModel.items.value?.single { it.seq == 41L }
        assertFalse(item?.deleted == true)
        assertEquals("m41", item?.body)
    }

    @Test
    fun jumpToOpensAroundTheRequestedSeq() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()

        viewModel.jumpTo(50)
        advanceUntilIdle()

        assertTrue(viewModel.windowActive.value)
        assertEquals(50L, viewModel.jumpSeq.value)
        assertTrue(viewModel.items.value?.any { it.seq == 50L } == true)
        assertNull(viewModel.firstUnreadSeq.value)
    }

    @Test
    fun aLateAnswerOfAnOlderJumpChangesNothing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        api.beforeList = { _, _, around ->
            if (around == "50") {
                firstStarted.complete(Unit)
                releaseFirst.await()
            }
        }
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()

        viewModel.jumpTo(50)
        runCurrent()
        assertTrue(firstStarted.isCompleted)
        viewModel.jumpTo(130)
        runCurrent()
        releaseFirst.complete(Unit)
        advanceUntilIdle()

        assertEquals(130L, viewModel.jumpSeq.value)
        assertTrue(viewModel.items.value?.any { it.seq == 130L } == true)
        assertFalse(viewModel.items.value?.any { it.seq == 50L } == true)
    }

    @Test
    fun aLateAnswerOfAnOlderPageLoadChangesNothing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(350)
        val viewModel = opened("350", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpTo(100)
        advanceUntilIdle()
        assertEquals(149L, viewModel.items.value?.last()?.seq)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.beforeList = { afterSeq, _, _ ->
            if (afterSeq == "149") {
                entered.complete(Unit)
                release.await()
            }
        }

        viewModel.loadNewer()
        runCurrent()
        assertTrue(entered.isCompleted)
        val tokenBeforeSecondJump = viewModel.jumpToken.value
        viewModel.jumpTo(100)
        advanceUntilIdle()
        assertTrue(viewModel.jumpToken.value > tokenBeforeSecondJump)
        assertEquals((50L..149L).toList(), viewModel.items.value?.map { it.seq })

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(100L, viewModel.jumpSeq.value)
        assertEquals((50L..149L).toList(), viewModel.items.value?.map { it.seq })
    }

    @Test
    fun olderAndNewerWindowPagesLoadAtTheSameTimeAndBothAreKept() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(350)
        val viewModel = opened("350", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpTo(100)
        advanceUntilIdle()
        assertEquals((50L..149L).toList(), viewModel.items.value?.map { it.seq })
        val olderStarted = CompletableDeferred<Unit>()
        val newerStarted = CompletableDeferred<Unit>()
        val releaseOlder = CompletableDeferred<Unit>()
        val releaseNewer = CompletableDeferred<Unit>()
        api.beforeList = { afterSeq, beforeSeq, _ ->
            if (beforeSeq == "50") {
                olderStarted.complete(Unit)
                releaseOlder.await()
            }
            if (afterSeq == "149") {
                newerStarted.complete(Unit)
                releaseNewer.await()
            }
        }

        viewModel.loadOlder()
        runCurrent()
        assertTrue(olderStarted.isCompleted)
        viewModel.loadNewer()
        runCurrent()
        assertTrue(newerStarted.isCompleted)
        releaseNewer.complete(Unit)
        runCurrent()
        releaseOlder.complete(Unit)
        advanceUntilIdle()

        assertEquals(1L, viewModel.items.value?.first()?.seq)
        assertEquals(249L, viewModel.items.value?.last()?.seq)
        assertTrue(viewModel.windowActive.value)
        assertFalse(viewModel.hasMoreBefore.value)
        assertTrue(viewModel.hasMoreAfter.value)
    }

    @Test
    fun anOlderPageIsKeptWhenTheNewerPageJoinsRoomFirst() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(400)
        val viewModel = opened("400", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpTo(250)
        advanceUntilIdle()
        assertEquals((200L..299L).toList(), viewModel.items.value?.map { it.seq })
        val olderStarted = CompletableDeferred<Unit>()
        val newerStarted = CompletableDeferred<Unit>()
        val releaseOlder = CompletableDeferred<Unit>()
        val releaseNewer = CompletableDeferred<Unit>()
        api.beforeList = { afterSeq, beforeSeq, _ ->
            if (beforeSeq == "200") {
                olderStarted.complete(Unit)
                releaseOlder.await()
            }
            if (afterSeq == "299") {
                newerStarted.complete(Unit)
                releaseNewer.await()
            }
        }

        viewModel.loadOlder()
        runCurrent()
        assertTrue(olderStarted.isCompleted)
        viewModel.loadNewer()
        runCurrent()
        assertTrue(newerStarted.isCompleted)
        releaseNewer.complete(Unit)
        runCurrent()
        assertFalse(viewModel.windowActive.value)
        releaseOlder.complete(Unit)
        advanceUntilIdle()

        assertEquals(100L, viewModel.items.value?.first()?.seq)
        assertEquals(400L, viewModel.items.value?.last()?.seq)
        assertEquals((100L..400L).toList(), dao.seqs(channel))
    }

    @Test
    fun aLateLocalJumpAnswerDoesNotReplaceANewerNavigation() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("200", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        val localReadStarted = CompletableDeferred<Unit>()
        val releaseLocalRead = CompletableDeferred<Unit>()
        var localReads = 0
        dao.beforeSeqs = {
            if (localReads == 0) {
                localReads++
                localReadStarted.complete(Unit)
                releaseLocalRead.await()
            }
        }

        viewModel.jumpTo(198)
        runCurrent()
        assertTrue(localReadStarted.isCompleted)
        viewModel.jumpTo(50)
        advanceUntilIdle()
        assertEquals(50L, viewModel.jumpSeq.value)
        releaseLocalRead.complete(Unit)
        advanceUntilIdle()

        assertEquals(50L, viewModel.jumpSeq.value)
        assertTrue(viewModel.items.value?.any { it.seq == 50L } == true)
    }

    @Test
    fun aNewJumpLeavesTheOldWindowsForwardFailureBehind() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(300)
        val viewModel = opened("300", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpTo(100)
        advanceUntilIdle()
        api.listFailureFor = { afterSeq, _, _ -> if (afterSeq != null) IOException("offline") else null }
        viewModel.loadNewer()
        advanceUntilIdle()
        assertTrue(viewModel.newerFailed.value)

        api.listFailureFor = null
        viewModel.jumpTo(200)
        advanceUntilIdle()

        assertTrue(viewModel.windowActive.value)
        assertFalse(viewModel.newerFailed.value)
    }

    @Test
    fun aSupersededLatestReadStillReleasesRefreshing() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val latestStarted = CompletableDeferred<Unit>()
        val releaseLatest = CompletableDeferred<Unit>()
        var heldLatestReads = 0
        api.beforeList = { afterSeq, beforeSeq, aroundSeq ->
            if (afterSeq == null && beforeSeq == null && aroundSeq == null && heldLatestReads == 0) {
                heldLatestReads++
                latestStarted.complete(Unit)
                releaseLatest.await()
            }
        }
        val viewModel = opened("40", 3)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.refresh()
        runCurrent()
        assertTrue(latestStarted.isCompleted)

        viewModel.jumpTo(100)
        runCurrent()
        assertTrue(viewModel.windowActive.value)
        releaseLatest.complete(Unit)
        advanceUntilIdle()

        assertFalse(viewModel.refreshing.value)
        api.listFailure = { IOException("offline") }
        viewModel.refresh()
        advanceUntilIdle()
        assertTrue(viewModel.syncFailed.value)
        assertFalse(viewModel.refreshing.value)
    }

    @Test
    fun aSupersededHungReadNoLongerBlocksRefresh() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val never = CompletableDeferred<Unit>()
        var hangLatest = true
        api.beforeList = { afterSeq, beforeSeq, aroundSeq ->
            if (hangLatest && afterSeq == null && beforeSeq == null && aroundSeq == null) never.await()
        }
        val viewModel = opened("40", 3)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.refresh()
        runCurrent()
        assertTrue(viewModel.refreshing.value)

        viewModel.jumpTo(100)
        runCurrent()
        assertFalse(viewModel.refreshing.value)

        hangLatest = false
        api.listFailure = { IOException("offline") }
        viewModel.refresh()
        advanceUntilIdle()
        assertTrue(viewModel.syncFailed.value)
    }

    @Test
    fun aSupersededReadCannotHideANewerRefreshIndicator() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val releaseStale = CompletableDeferred<Unit>()
        val releaseNewer = CompletableDeferred<Unit>()
        var latestReads = 0
        api.beforeList = { afterSeq, beforeSeq, aroundSeq ->
            if (afterSeq == null && beforeSeq == null && aroundSeq == null) {
                latestReads++
                if (latestReads == 1) releaseStale.await() else releaseNewer.await()
            }
        }
        val viewModel = opened("40", 3)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.refresh()
        runCurrent()
        assertTrue(viewModel.refreshing.value)

        viewModel.jumpTo(100)
        advanceUntilIdle()
        assertFalse(viewModel.refreshing.value)
        viewModel.refresh()
        runCurrent()
        assertTrue(viewModel.refreshing.value)

        releaseStale.complete(Unit)
        runCurrent()
        assertTrue(viewModel.refreshing.value)
        releaseNewer.complete(Unit)
        advanceUntilIdle()
        assertFalse(viewModel.refreshing.value)
    }

    @Test
    fun aFailedWindowFallsBackToTheEndWithTheSyncErrorAndRetriesItsTarget() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        api.listFailureFor = { _, _, around -> if (around != null) IOException("offline") else null }
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()

        assertFalse(viewModel.windowActive.value)
        assertNull(viewModel.jumpSeq.value)
        assertTrue(viewModel.syncFailed.value)
        assertEquals(listOf(198L, 199L, 200L), viewModel.items.value?.map { it.seq })

        api.listFailureFor = null
        viewModel.refresh()
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)
        assertEquals(41L, viewModel.jumpSeq.value)
        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun rowsPassingDuringAWindowLoadDoNotCountAsRead() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val release = CompletableDeferred<Unit>()
        api.beforeList = { _, _, around -> if (around == "50") release.await() }
        val viewModel = opened("100", 0)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.setReadingActive(true)

        viewModel.jumpTo(50)
        runCurrent()
        viewModel.noteVisibleSeqs(setOf(101L))
        runCurrent()
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(emptyList<Pair<java.util.UUID, String>>(), readStateApi.marks)

        release.complete(Unit)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(101L))
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(CHANNEL to "101"), readStateApi.marks)
    }

    @Test
    fun anOwnSendFromAWindowReturnsToTheEnd() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()

        assertTrue(viewModel.send("mine"))
        advanceUntilIdle()

        assertFalse(viewModel.windowActive.value)
        assertNull(viewModel.jumpSeq.value)
        assertTrue(viewModel.items.value?.last()?.own == true)
    }

    @Test
    fun aRemovedChannelLeavesNoStaleWindowCountOrDivider() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        runCurrent()
        assertTrue(viewModel.newBelowCount.value > 0)

        conversationDao.deleteIds(listOf(channel))
        runCurrent()

        assertFalse(viewModel.windowActive.value)
        assertEquals(0, viewModel.newBelowCount.value)
        assertNull(viewModel.firstUnreadSeq.value)
        assertNull(viewModel.jumpSeq.value)
    }

    @Test
    fun aWorkspaceOrAccountChangeLeavesNoStaleWindowState() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)

        workspaceApi.list = { listOf(workspace("team"), workspace("other")) }
        workspaces.refresh()
        workspaces.switchTo("other")
        runCurrent()
        assertFalse(viewModel.windowActive.value)
        assertNull(viewModel.firstUnreadSeq.value)

        viewModel.jumpTo(50)
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)
        tokens.save(Tokens("other-access", "other-refresh"))
        runCurrent()
        assertFalse(viewModel.windowActive.value)
        assertNull(viewModel.jumpSeq.value)
    }

    @Test
    fun aFeedRecreatedAfterProcessDeathUsesTheCurrentReadStateNotTheOldWindow() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val first = opened("40", 160)
        collectItems(first)
        advanceUntilIdle()
        assertEquals(41L, first.firstUnreadSeq.value)
        conversationDao.writeUnread(channel, ChannelUnread(100, 100, 0))

        val recreated = FeedViewModel(messages, workspaces, FakeRealtime(onState = messages::noteConnection), conversations, tokens, Clock { 1_765_000_000_000L })
        collectItems(recreated)
        recreated.open(channel)
        advanceUntilIdle()

        assertEquals(101L, recreated.firstUnreadSeq.value)
        assertEquals(101L, recreated.jumpSeq.value)
        assertEquals(99, recreated.newBelowCount.value)
    }

    @Test
    fun theFrozenFirstUnreadDoesNotMoveWhenTheReadMarkDoes() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("197", 3)
        collectItems(viewModel)
        advanceUntilIdle()

        conversations.applyRead(channel, 200)
        runCurrent()

        assertEquals(198L, viewModel.firstUnreadSeq.value)
    }
}
