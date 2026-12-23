package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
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

/** The unread-above bar over the real repositories and view model (UL-789). */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedUnreadAboveTest {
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
        return FeedViewModel(messages, workspaces, FakeRealtime(onState = messages::noteConnection), conversations, tokens, Clock { 1_765_000_000_000L }, CoroutineScope(Dispatchers.Main))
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

    /** The newest page cannot be read while the channel opens, so this visit knows of no end. */
    private suspend fun TestScope.openedWithoutAnEnd(count: Int, server: () -> Unit = {}): FeedViewModel {
        api.listFailureFor = { after, before, around -> IOException("timeout").takeIf { after == null && before == null && around == null } }
        val viewModel = opened(unreadCount = count, server = server)
        collectItems(viewModel)
        advanceUntilIdle()
        jumpedAhead(viewModel)
        api.listFailureFor = null
        return viewModel
    }

    @Test
    fun markAllReadFromAHistoryWindowKeepsTheEndTheVisitHasSeen() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        viewModel.jumpToLatest()
        advanceUntilIdle()
        jumpedAhead(viewModel)

        viewModel.markAllRead()
        // It came after the press, and no event has told about it.
        api.server += serverMessage(201)
        advanceUntilIdle()

        assertEquals(listOf(CHANNEL to "200"), readStateApi.marks)
    }

    @Test
    fun markAllReadWithoutAKnownEndStopsWhereTheServersCountProvesMessages() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        // 60 of the messages are the reader's own, so the count reaches only 140.
        val viewModel = openedWithoutAnEnd(count = 100) {
            (141..200).forEach { api.server[it - 1] = serverMessage(it.toLong(), author = if (it <= 190) ME else idOf("user:Ada")) }
        }
        readStateApi.answer = { id, seq ->
            app.mobile.api.models.ChannelMarkRead200Response(id, seq, 0, api.server.count { it.authorId != ME && it.seq.toLong() > seq.toLong() })
        }
        viewModel.noteVisibleSeqs(setOf(149L))
        runCurrent()

        viewModel.markAllRead()
        api.server += serverMessage(201)
        advanceUntilIdle()

        assertEquals(CHANNEL to "149", readStateApi.marks.single())
        assertEquals(true, viewModel.markAllOutcome.value?.ok)
        assertEquals("11 messages are still unread", false, viewModel.markAllOutcome.value?.all)

        // The bar is there for the rest, and the end the server named is known at the second press.
        viewModel.jumpToLatest()
        advanceUntilIdle()
        viewModel.noteVisibleSeqs(setOf(201L))
        runCurrent()
        assertTrue((viewModel.unreadAbove.value?.count ?: 0) > 0)
        viewModel.markAllRead()
        advanceUntilIdle()
        assertEquals(CHANNEL to "201", readStateApi.marks.last())
        assertEquals(true, viewModel.markAllOutcome.value?.all)
    }

    @Test
    fun markAllReadReachesWhatTheServersCountProvesPastThePagesSeen() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = openedWithoutAnEnd(count = 160)

        viewModel.markAllRead()
        api.server += serverMessage(201)
        advanceUntilIdle()

        assertEquals(listOf(CHANNEL to "200"), readStateApi.marks)
    }

    @Test
    fun markAllReadDoesNotTrustACountThatIsTooHigh() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        workspaces.refresh()
        // Stored by an earlier run of the app, one too high, and no list has been read since.
        conversationDao.insert(
            listOf(
                ConversationEntity(
                    "team", channel, ConversationKind.CHANNEL, "general", isPrivate = false, active = true, projectKey = "CORE",
                    projectName = "Core", position = 0, lastReadSeq = 40, unreadCount = 161, mentionCount = 0,
                ),
            ),
        )
        api.listFailureFor = { after, before, around -> IOException("timeout").takeIf { after == null && before == null && around == null } }
        val viewModel = FeedViewModel(messages, workspaces, FakeRealtime(onState = messages::noteConnection), conversations, tokens, Clock { 1_765_000_000_000L }, CoroutineScope(Dispatchers.Main))
        viewModel.open(channel)
        collectItems(viewModel)
        advanceUntilIdle()
        jumpedAhead(viewModel)
        api.listFailureFor = null

        viewModel.markAllRead()
        api.server += serverMessage(201)
        advanceUntilIdle()

        // The last message the visit has seen; the next press reaches the end found meanwhile.
        assertEquals(listOf(CHANNEL to "149"), readStateApi.marks)
    }

    @Test
    fun theEndFoundByOnePressServesTheNext() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = openedWithoutAnEnd(count = 100) {
            (101..160).forEach { api.server[it - 1] = serverMessage(it.toLong(), author = ME) }
        }
        readStateApi.answer = { _, _ -> throw IOException("offline") }
        viewModel.markAllRead()
        advanceUntilIdle()
        viewModel.markAllRead()
        advanceUntilIdle()

        assertEquals(listOf("149", "200"), readStateApi.marks.map { it.second })
    }

    @Test
    fun aPressStaysOutWhileItsBarIsAway() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        jumpedAhead(viewModel)
        val answer = CompletableDeferred<Unit>()
        readStateApi.answer = { id, seq -> answer.await(); app.mobile.api.models.ChannelMarkRead200Response(id, seq, 0, 0) }
        viewModel.markAllRead()
        runCurrent()

        viewModel.noteVisibleSeqs(setOf(41L))
        runCurrent()
        assertNull(viewModel.unreadAbove.value)
        viewModel.noteVisibleSeqs((100L..105L).toSet())
        runCurrent()
        assertEquals(true, viewModel.unreadAbove.value?.marking)
        viewModel.markAllRead()
        answer.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, readStateApi.marks.size)
        assertNull(viewModel.unreadAbove.value)
    }

    /** One press from anywhere, with messages, failures and counts of any kind around it. */
    private fun pressAtRandom(random: Random) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        fun newest() = api.server.maxOf { it.seq.toLong() }
        fun arrive(told: Boolean) {
            val seq = newest() + 1
            val own = random.nextInt(3) == 0
            api.server += serverMessage(seq, author = if (own) ME else idOf("user:Ada"))
            if (told) backgroundScope.launch {
                conversations.applyMessage(channel, seq, own)
                messages.receiveLive(LiveMessageKind.NEW, api.server.first { it.seq.toLong() == seq })
            }
        }
        val pointer = random.nextLong(20, 180)
        fun unreadAfter(seq: Long) = api.server.count { it.authorId != ME && it.seq.toLong() > seq }
        var leftAtAnswer = 0
        readStateApi.answer = { id, seq ->
            delay(random.nextLong(200))
            leftAtAnswer = unreadAfter(seq.toLong())
            app.mobile.api.models.ChannelMarkRead200Response(id, seq, 0, unreadAfter(seq.toLong()))
        }
        api.seed(200)
        repeat(random.nextInt(120)) { i -> random.nextInt(200).let { api.server[it] = serverMessage(it + 1L, author = ME) } }
        val seeded = api.server.toList()
        api.omitHasMoreAfter = random.nextBoolean()
        val down = random.nextBoolean()
        api.listFailureFor = { after, before, around -> IOException("timeout").takeIf { down && after == null && before == null && around == null } }
        api.server.clear()
        val viewModel = opened("$pointer", seeded.count { it.authorId != ME && it.seq.toLong() > pointer }) {
            api.server.clear()
            api.server += seeded
        }
        collectItems(viewModel)
        advanceUntilIdle()
        if (random.nextBoolean()) viewModel.jumpToLatest()
        advanceUntilIdle()
        repeat(random.nextInt(3)) { arrive(told = random.nextBoolean()) }
        // A late event of a message the list has counted.
        if (random.nextBoolean()) conversations.applyMessage(channel, newest(), own = false)
        advanceUntilIdle()
        viewModel.jumpTo(random.nextLong(pointer + 1, newest() + 1))
        advanceUntilIdle()
        viewModel.items.value?.mapNotNull { it.seq }?.maxOrNull()?.let { viewModel.noteVisibleSeqs(setOf(it)) }
        runCurrent()
        api.beforeList = { _, _, _ -> delay(random.nextLong(200)) }
        api.listFailureFor = null
        if (viewModel.unreadAbove.value == null) return@runTest

        val atPress = newest()
        viewModel.markAllRead()
        repeat(3) {
            arrive(told = random.nextBoolean())
            advanceTimeBy(random.nextLong(200))
        }
        advanceUntilIdle()
        presses += 1
        val mark = readStateApi.marks.single().second.toLong()
        assertTrue("$mark is past $atPress, the newest at the press", mark <= atPress)
        assertTrue("$mark is not past $pointer", mark > pointer)
        if (leftAtAnswer > 0) assertEquals("$leftAtAnswer are left", false, viewModel.markAllOutcome.value?.all)
    }

    private var presses = 0

    @Test
    fun noPressReachesAMessageThatCameAfterIt() {
        val pressed = (1..300).sumOf { seed ->
            FeedUnreadAboveTest().run {
                try {
                    pressAtRandom(Random(seed))
                } catch (failure: AssertionError) {
                    throw AssertionError("seed $seed: ${failure.message}", failure)
                }
                presses
            }
        }
        assertTrue("pressed $pressed times", pressed > 150)
    }

    @Test
    fun aBarThatHidesEveryRowStaysAndAnEmptyScreenHasNone() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        collectItems(viewModel)
        advanceUntilIdle()
        jumpedAhead(viewModel)
        val shown = viewModel.unreadAbove.value?.count

        viewModel.noteVisibleSeqs(emptySet(), first = 100)
        viewModel.setReadingActive(true)
        advanceTimeBy(5_000)
        assertEquals(shown, viewModel.unreadAbove.value?.count)
        assertTrue("a hidden row is not read", readStateApi.marks.isEmpty())

        viewModel.noteVisibleSeqs(emptySet())
        runCurrent()
        assertNull(viewModel.unreadAbove.value)
    }
}
