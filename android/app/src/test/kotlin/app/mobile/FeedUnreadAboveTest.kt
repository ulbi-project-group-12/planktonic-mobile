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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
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

    private suspend fun opened(lastReadSeq: String = "40", unreadCount: Int = 160, server: () -> Unit = {}): FeedViewModel {
        api.seed(200)
        server()
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = lastReadSeq, unreadCount = unreadCount))
        }
        conversations.refresh("team")
        return FeedViewModel(messages, workspaces, FakeRealtime(), conversations, tokens, Clock { 1_765_000_000_000L }, CoroutineScope(Dispatchers.Main))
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
    fun theEndOfAWindowIsNotTakenForTheLiveEnd() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        // Room's run reaches the live end from here on; the window of the next jump does not.
        viewModel.jumpToLatest()
        advanceUntilIdle()
        jumpedAhead(viewModel)

        assertEquals(160, viewModel.unreadAbove.value?.count)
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
        // The window that has the row stays on screen: Room's rows start far below it.
        assertTrue(viewModel.items.value.orEmpty().any { it.seq == 41L })
        assertEquals(viewModel.jumpToken.value, viewModel.firstUnreadToken.value)
    }

    private fun ownOnServer(seqs: LongRange) {
        for (seq in seqs) api.server[seq.toInt() - 1] = serverMessage(seq, author = ME)
    }

    @Test
    fun goToFirstUnreadPassesOwnMessagesEvenMoreThanAPageOfThem() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened(unreadCount = 60)
        collectItems(viewModel)
        advanceUntilIdle()
        ownOnServer(41L..140L)
        viewModel.jumpTo(180)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs((180L..185L).toSet())
        runCurrent()

        viewModel.jumpToFirstUnread()
        advanceUntilIdle()

        assertEquals(141L, viewModel.jumpSeq.value)
        assertEquals(viewModel.jumpToken.value, viewModel.firstUnreadToken.value)
        assertTrue(viewModel.items.value.orEmpty().any { it.seq == 141L && !it.own })
    }

    @Test
    fun aCountWithNoForeignMessageBehindItOpensTheEndAndIsAskedAbout() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        var settlements = 0
        backgroundScope.launch { conversations.countSettlementRequests.collect { settlements++ } }
        val viewModel = opened(lastReadSeq = "189", unreadCount = 2) { ownOnServer(190L..200L) }
        collectItems(viewModel)
        advanceUntilIdle()

        assertNull(viewModel.firstUnreadSeq.value)
        assertNull(viewModel.jumpSeq.value)
        assertFalse(viewModel.navigationLoading.value)
        assertEquals(1, settlements)
    }

    @Test
    fun aJumpThatTookOverIsNotTheFirstUnreadOne() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpTo(120)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs((120L..125L).toSet())
        runCurrent()

        viewModel.jumpToFirstUnread()
        viewModel.jumpTo(150)
        advanceUntilIdle()

        assertEquals(150L, viewModel.jumpSeq.value)
        assertTrue(viewModel.firstUnreadToken.value != viewModel.jumpToken.value)
    }

    @Test
    fun aNewVisitToTheSameRowsReadsOnPastOwnMessages() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened(lastReadSeq = "197", unreadCount = 2) { ownOnServer(199L..199L) }
        viewModel.setReadingActive(true)
        collectItems(viewModel)
        advanceUntilIdle()

        // The same view model opens the channel again; Room has nothing new to say.
        viewModel.open(channel)
        advanceUntilIdle()
        // The own 199 is never half on screen itself.
        viewModel.noteVisibleSeqs(setOf(198L, 200L))
        advanceTimeBy(1_100)
        advanceUntilIdle()

        assertEquals("200", readStateApi.marks.last().second)
    }

    @Test
    fun theLastMarkOfAVisitIsSentThoughAnotherChannelOpened() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened(lastReadSeq = "197", unreadCount = 3)
        viewModel.setReadingActive(true)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(198L))
        advanceTimeBy(300)
        viewModel.noteVisibleSeqs(setOf(198L, 199L))
        advanceTimeBy(1_001)
        // 199 is read, and its mark waits for the pause after the one before it.
        assertEquals(listOf(CHANNEL to "198"), readStateApi.marks)
        viewModel.open(idOf("elsewhere").toString())
        advanceUntilIdle()

        assertEquals(CHANNEL to "199", readStateApi.marks.last())
    }

    @Test
    fun theNextUserStartsFromTheirOwnPointer() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened(lastReadSeq = "197", unreadCount = 3)
        viewModel.setReadingActive(true)
        collectItems(viewModel)
        advanceUntilIdle()

        tokens.save(app.mobile.auth.Tokens("other", "other"))
        runCurrent()
        // The old rows are still on screen and nothing is known about the new user's pointer.
        viewModel.noteVisibleSeqs(setOf(198L, 199L, 200L))
        advanceTimeBy(5_000)
        advanceUntilIdle()

        assertTrue(readStateApi.marks.isEmpty())
    }

    @Test
    fun markAllReadOfAFeedAtItsEndIsBoundedByThePress() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened(lastReadSeq = "150", unreadCount = 50)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpToLatest()
        advanceUntilIdle()
        viewModel.noteVisibleSeqs((198L..200L).toSet())
        runCurrent()
        api.listFailure = { IOException("no lookup is needed") }

        viewModel.markAllRead()
        // The press has been made; this one came after it.
        conversations.applyMessage(channel, 201, own = false)
        api.server += serverMessage(201)
        advanceUntilIdle()

        assertEquals(listOf(CHANNEL to "200"), readStateApi.marks)
        assertEquals(true, viewModel.markAllOutcome.value?.ok)
    }

    @Test
    fun markAllReadAtAnEndThatMissedMessagesLeadsToThem() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened(lastReadSeq = "150", unreadCount = 50)
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpToLatest()
        advanceUntilIdle()
        viewModel.noteVisibleSeqs((198L..200L).toSet())
        // Two messages nobody told the device about, on a connection that stayed up.
        api.server += (201L..202L).map { serverMessage(it) }
        readStateApi.answer = { id, seq -> app.mobile.api.models.ChannelMarkRead200Response(id, seq, 0, 202 - seq.toInt()) }

        viewModel.markAllRead()
        advanceUntilIdle()
        assertEquals(listOf(CHANNEL to "200"), readStateApi.marks)
        assertEquals(202L, viewModel.items.value?.last()?.seq)

        // The bar counts the missed one above the screen, and a second press clears everything.
        viewModel.noteVisibleSeqs(setOf(202L))
        runCurrent()
        assertEquals(1, viewModel.unreadAbove.value?.count)
        viewModel.markAllRead()
        advanceUntilIdle()
        assertEquals(CHANNEL to "202", readStateApi.marks.last())
        assertEquals(0, conversations.unreadCount(channel))
    }

    @Test
    fun aLiveMessageIsNotTakenForAMissedOne() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened(lastReadSeq = "200", unreadCount = 0)
        collectItems(viewModel)
        advanceUntilIdle()
        var reads = 0
        api.beforeList = { _, _, _ -> reads++ }

        for (seq in 201L..205L) {
            api.server += serverMessage(seq)
            conversations.applyMessage(channel, seq, own = false)
            advanceUntilIdle()
            messages.receiveLive(LiveMessageKind.NEW, serverMessage(seq))
            advanceUntilIdle()
        }

        assertEquals(0, reads)
        assertEquals(205L, viewModel.items.value?.last()?.seq)
    }

    @Test
    fun theNewestLiveMessageKnownAtThePressBoundsASlowLookup() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        jumpedAhead(viewModel)
        conversations.applyMessage(channel, 201, own = false)
        runCurrent()

        viewModel.markAllRead()
        // The feed hears of 201 late: it was known at the press. 202 and 203 were not.
        messages.receiveLive(LiveMessageKind.NEW, serverMessage(201))
        api.server += (201L..203L).map { serverMessage(it) }
        advanceUntilIdle()

        assertEquals(listOf(CHANNEL to "201"), readStateApi.marks)
    }

    @Test
    fun aMarkThatLeavesTheBarUpCanBePressedAgain() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        jumpedAhead(viewModel)
        readStateApi.answer = { id, _ -> app.mobile.api.models.ChannelMarkRead200Response(id, "60", 0, 140) }

        viewModel.markAllRead()
        advanceUntilIdle()

        assertEquals(false, viewModel.unreadAbove.value?.marking)
        assertEquals(false, viewModel.unreadAbove.value?.failed)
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
