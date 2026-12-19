package app.mobile

import app.mobile.auth.AccountLock
import app.mobile.auth.Tokens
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
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val currentWorkspace = MemoryCurrentWorkspaceStore()
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), currentWorkspace, PendingInvite(), workspaceApi, FakeInviteApi())
    private val api = FakeMessagesApi(pageSize = 3)
    private val dao = FakeMessageDao()
    private val scheduler = FakeSendScheduler()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(dao, api, workspaceApi, users, scheduler, Clock { 1_765_000_000_000L })
    private val channelsApi = FakeChannelsApi()
    private val readStateApi = FakeReadStateApi()
    private val tokens = signedInStore()
    private val conversationDao = FakeConversationDao()
    private val conversations = ConversationRepository(conversationDao, channelsApi, workspaceApi, users, readStateApi, tokens, AccountLock())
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
        return FeedViewModel(messages, workspaces, FakeRealtime(), conversations, tokens, Clock { 1_765_000_000_000L })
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
    fun aLiveMessageWaitsBelowAWindowAndIsCountedOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened("40", 160)
        collectItems(viewModel)
        advanceUntilIdle()

        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        runCurrent()

        assertEquals(111, viewModel.newBelowCount.value)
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
        conversationDao.applyRead(channel, 100, serverUnread = 100, serverMentions = 0)

        val recreated = FeedViewModel(messages, workspaces, FakeRealtime(), conversations, tokens, Clock { 1_765_000_000_000L })
        collectItems(recreated)
        recreated.open(channel)
        advanceUntilIdle()

        assertEquals(101L, recreated.firstUnreadSeq.value)
        assertEquals(101L, recreated.jumpSeq.value)
        assertEquals(0, recreated.newBelowCount.value)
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
