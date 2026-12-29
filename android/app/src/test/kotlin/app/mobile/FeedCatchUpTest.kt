package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.MessagesList200ResponseMessagesInnerAttachmentsInner
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelClosure
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.feed.EditProblem
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.OffsetDateTime

/** An open feed makes up by itself for events it learns it has lost, and says so while it cannot (UL-893). */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedCatchUpTest {
    private val tokens = signedInStore()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
        projects = { listOf(project("CORE")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val api = FakeMessagesApi(pageSize = 50)
    private val dao = FakeMessageDao()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1L }, tokens.signIns)
    private val channelsApi = FakeChannelsApi()
    private val conversations = ConversationRepository(FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns)
    private val channel = CHANNEL.toString()
    private lateinit var sync: RealtimeSync
    private lateinit var realtime: FakeRealtime
    private val viewModels = mutableListOf<FeedViewModel>()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** The app's coroutines, with the connection up unless [connected] is false. */
    private fun runFeedTest(connected: Boolean = true, test: suspend TestScope.() -> Unit) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val job = SupervisorJob()
        sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
        realtime = FakeRealtime(if (connected) ConnectionState.CONNECTED else ConnectionState.RECONNECTING, sync::onState)
        workspaces.refresh()
        try {
            test()
        } finally {
            // A feed that repeats a read would keep the test from ending, also one whose assertion failed.
            viewModels.forEach { it.viewModelScope.cancel() }
            job.cancel()
        }
    }

    /** What the server's list says of the channel. */
    private suspend fun listed(lastRead: Long, unread: Int) {
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "$lastRead", unreadCount = unread)) }
        conversations.refresh("team")
    }

    private fun TestScope.opened(beforeOpen: () -> Unit = {}): FeedViewModel {
        val viewModel = FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1L })
        viewModels += viewModel
        beforeOpen()
        viewModel.open(channel)
        viewModel.noteShown()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceTimeBy(1_000)
        return viewModel
    }

    private fun drop() {
        realtime.state.value = ConnectionState.RECONNECTING
    }

    /** As the client does: the catch-up first, whatever becomes of it. */
    private suspend fun connect() {
        realtime.state.value = ConnectionState.SYNCING
        runCatching { sync.onConnected() }
        realtime.state.value = ConnectionState.CONNECTED
    }

    /** The server gets messages up to [last], and nobody here hears of them. */
    private fun lost(last: Long) {
        api.server += (api.server.size + 1L..last).map { serverMessage(it) }
    }

    private suspend fun live(message: MessagesList200ResponseMessagesInner, name: String = "message:new") = sync.onEvent(
        name,
        buildJsonObject {
            put("message", Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), message))
        },
    )

    private fun holdAnswer(): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        api.afterList = {
            api.afterList = null
            gate.await()
        }
        return gate
    }

    private fun FeedViewModel.seqs() = items.value.orEmpty().map { it.seq }

    // 1

    @Test
    fun afterAReconnectAMessageWhoseEventWasLostIsReadWithoutTheReader() = runFeedTest {
        api.seed(10)
        listed(lastRead = 10, unread = 0)
        val viewModel = opened()
        drop()
        runCurrent()
        connect()
        advanceTimeBy(5_000)

        lost(11)
        listed(lastRead = 10, unread = 1)
        advanceTimeBy(5_000)

        assertEquals((1L..11L).toList(), viewModel.seqs())
    }

    @Test
    fun aFeedRepairedAfterAFailedReconnectIsCurrentAgain() = runFeedTest {
        api.seed(10)
        listed(lastRead = 10, unread = 0)
        val viewModel = opened()
        drop()
        runCurrent()
        api.listFailure = { IOException("timeout") }
        connect()
        runCurrent()
        api.listFailure = null
        advanceTimeBy(10_000)

        lost(11)
        listed(lastRead = 10, unread = 1)
        advanceTimeBy(5_000)

        assertEquals((1L..11L).toList(), viewModel.seqs())
    }

    // 2

    @Test
    fun aFeedThatCannotCatchUpSaysSoAndRepeatsByItself() = runFeedTest {
        api.seed(10)
        val viewModel = opened()
        assertFalse(viewModel.syncFailed.value)
        api.listFailure = { IOException("timeout") }
        lost(12)
        live(api.server.last())
        advanceTimeBy(5_000)
        assertEquals("12 does not stand next to 10", (1L..10L).toList(), viewModel.seqs())
        assertTrue(viewModel.syncFailed.value)

        api.listFailure = null
        advanceTimeBy(60_000)
        assertEquals((1L..12L).toList(), viewModel.seqs())
        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun theButtonReadsAtOnce() = runFeedTest {
        api.seed(10)
        val viewModel = opened()
        api.listFailure = { IOException("timeout") }
        lost(12)
        live(api.server.last())
        advanceTimeBy(300_000)
        assertTrue(viewModel.syncFailed.value)

        api.listFailure = null
        viewModel.refresh()
        runCurrent()
        assertEquals((1L..12L).toList(), viewModel.seqs())
        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun aFailedRefreshIsRepeatedAndItsErrorGoes() = runFeedTest {
        api.seed(10)
        val viewModel = opened()
        api.listFailure = { IOException("timeout") }
        viewModel.refresh()
        advanceTimeBy(1_000)
        assertTrue(viewModel.syncFailed.value)

        lost(11)
        api.listFailure = null
        advanceTimeBy(10_000)
        assertEquals((1L..11L).toList(), viewModel.seqs())
        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun aChannelThatCouldNotBeOpenedLoadsWithTheConnection() = runFeedTest(connected = false) {
        api.seed(10)
        api.listFailure = { IOException("offline") }
        val viewModel = opened()
        assertTrue(viewModel.syncFailed.value)

        api.listFailure = null
        connect()
        runCurrent()
        assertEquals((1L..10L).toList(), viewModel.seqs())
        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun nothingIsRepeatedWithoutAConnection() = runFeedTest {
        api.seed(10)
        messages.refreshLatest(channel)
        api.listFailure = { IOException("timeout") }
        lost(12)
        live(api.server.last())
        advanceTimeBy(60_000)
        assertTrue(api.listArgs.size > 2)

        // In the background and without a network the connection is closed.
        realtime.state.value = ConnectionState.OFFLINE
        runCurrent()
        api.listArgs.clear()
        advanceTimeBy(3_600_000)
        assertEquals(emptyList<Any>(), api.listArgs)

        connect()
        runCurrent()
        assertEquals("the connect has asked, and the repeat waits", 1, api.listArgs.size - api.accessQuestions.size)
        advanceTimeBy(2_001)
        assertEquals(2, api.listArgs.size - api.accessQuestions.size)
    }

    @Test
    fun manyFeedsThatAreBehindAskAFewAtATime() = runFeedTest {
        val others = (1..20).map { idOf("other:$it") }
        for (id in others) {
            api.server += serverMessage(1).copy(channelId = id, id = idOf("first of $id"), clientMsgId = idOf("client of $id"))
            messages.refreshLatest("$id")
        }
        var out = 0
        var most = 0
        api.beforeList = { _, _, _ ->
            most = maxOf(most, ++out)
            delay(5_000)
            out -= 1
        }
        for (id in others) {
            api.server += (2L..3L).map { serverMessage(it).copy(channelId = id, id = idOf("$it of $id"), clientMsgId = idOf("client $it of $id")) }
            live(api.server.last())
        }
        advanceTimeBy(60_000)
        assertEquals(4, most)
        assertTrue(messages.behind.value.isEmpty())
    }

    @Test
    fun theErrorGoesForAChannelThatWasBehindBeforeItWasOpened() = runFeedTest {
        api.seed(10)
        messages.refreshLatest(channel)
        drop()
        lost(11)
        api.listFailure = { IOException("timeout") }
        connect()
        // The view model looks at the failures before the screen opens the channel, whose first read fails too.
        val viewModel = opened(beforeOpen = { runCurrent() })
        assertTrue(viewModel.syncFailed.value)

        api.listFailure = null
        advanceTimeBy(300_000)
        assertEquals((1L..11L).toList(), viewModel.seqs())
        assertFalse(viewModel.syncFailed.value)
    }

    // 3

    @Test
    fun aRefusedChannelIsAskedForAgainWithGrowingPausesByOneQuestionAtATime() = runFeedTest {
        api.seed(10)
        val viewModel = opened()
        drop()
        lost(11)
        api.listFailure = { httpError(403) }
        connect()
        advanceTimeBy(30_000)
        assertEquals(ChannelClosure.REFUSED, viewModel.closure.value)
        assertNull(viewModel.items.value)
        api.listArgs.clear()
        api.accessQuestions.clear()
        advanceTimeBy(1_800_000)
        // Nothing else asks for it.
        assertEquals(api.accessQuestions.size, api.listArgs.size)
        assertTrue("${api.accessQuestions.size} in half an hour", api.accessQuestions.size in 4..7)

        api.listFailure = null
        advanceTimeBy(610_000)
        assertEquals((1L..11L).toList(), viewModel.seqs())
        assertFalse(viewModel.syncFailed.value)
    }

    // 4

    @Test
    fun aFirstLoadThatWasOutWhileTheConnectionCameUpMissesNothing() = runFeedTest(connected = false) {
        api.seed(10)
        val answer = holdAnswer()
        val viewModel = opened()
        lost(11)
        connect()
        runCurrent()
        answer.complete(Unit)
        advanceTimeBy(1_000)

        assertEquals((1L..11L).toList(), viewModel.seqs())
    }

    @Test
    fun aWindowsLastPageThatWasOutWhileTheConnectionCameUpMissesNothing() = runFeedTest {
        api.seed(150)
        listed(lastRead = 10, unread = 140)
        val viewModel = opened()
        assertTrue(viewModel.hasMoreAfter.value)
        drop()
        runCurrent()
        val answer = holdAnswer()
        viewModel.loadNewer()
        runCurrent()
        lost(151)
        connect()
        runCurrent()
        answer.complete(Unit)
        advanceTimeBy(5_000)

        assertEquals(151L, viewModel.seqs().last())
    }

    @Test
    fun aWindowThatJoinedDuringTheCatchUpIsCurrentAfterIt() = runFeedTest {
        api.seed(150)
        listed(lastRead = 10, unread = 140)
        val viewModel = opened()
        drop()
        runCurrent()
        // The catch-up is under way, and passes over a channel that Room does not have.
        realtime.state.value = ConnectionState.SYNCING
        runCurrent()
        viewModel.loadNewer()
        advanceTimeBy(1_000)
        realtime.state.value = ConnectionState.CONNECTED
        runCurrent()

        lost(151)
        listed(lastRead = 150, unread = 1)
        advanceTimeBy(5_000)
        assertEquals(151L, viewModel.seqs().last())
    }

    // 5

    @Test
    fun aMessageDeletedUnheardDoesNotStayInAWindow() = runFeedTest {
        api.seed(400)
        listed(lastRead = 400, unread = 0)
        val viewModel = opened()
        viewModel.jumpTo(100)
        advanceTimeBy(1_000)
        assertTrue(viewModel.windowActive.value)
        drop()
        runCurrent()
        api.server[79] = serverMessage(80, body = "").copy(version = 2, deletedAt = OffsetDateTime.parse("2026-12-03T10:00:00Z"))
        connect()
        advanceTimeBy(5_000)

        val row = viewModel.items.value.orEmpty().single { it.seq == 80L }
        assertTrue(row.deleted)
        assertEquals("", row.body)
    }

    // 6

    private suspend fun TestScope.scrolledUpAndMissed(last: Long): FeedViewModel {
        api.seed(100)
        listed(lastRead = 100, unread = 0)
        val viewModel = opened()
        viewModel.noteVisibleSeqs((90L..100L).toSet())
        viewModel.noteVisibleSeqs((60L..70L).toSet())
        advanceTimeBy(1_000)
        assertEquals(0, viewModel.newBelowCount.value)
        drop()
        runCurrent()
        lost(last)
        connect()
        advanceTimeBy(5_000)
        return viewModel
    }

    @Test
    fun aReaderWhoScrolledUpKeepsThePlaceWhenMoreThanAPageWasMissed() = runFeedTest {
        val viewModel = scrolledUpAndMissed(last = 300)
        assertEquals((51L..100L).toList(), viewModel.seqs())
        assertTrue(viewModel.hasMoreAfter.value)
        assertEquals(200, viewModel.newBelowCount.value)
        assertEquals("Room has the newest page", 251L, dao.minSeq(channel))

        // The way down closes the gap, and the feed is the live one again.
        repeat(5) {
            viewModel.loadNewer()
            advanceTimeBy(1_000)
        }
        assertEquals((51L..300L).toList(), viewModel.seqs())
        assertFalse(viewModel.windowActive.value)
    }

    @Test
    fun theRowsKeptForTheReaderAreReadAgainAndKeepUnsentMessages() = runFeedTest {
        api.seed(100)
        listed(lastRead = 100, unread = 0)
        val viewModel = opened()
        viewModel.noteVisibleSeqs((60L..70L).toSet())
        messages.send(channel, "unsent")
        dao.setStatus(ME.toString(), dao.messages.value.single { it.seq == null }.clientMsgId, MessageStatus.FAILED)
        advanceTimeBy(1_000)
        drop()
        runCurrent()
        lost(300)
        api.server[64] = serverMessage(65, body = "").copy(version = 2, deletedAt = OffsetDateTime.parse("2026-12-03T10:00:00Z"))
        connect()
        advanceTimeBy(5_000)

        assertEquals((51L..100L).toList() + null, viewModel.seqs())
        assertTrue(viewModel.items.value.orEmpty().single { it.seq == 65L }.deleted)
    }

    @Test
    fun theNumberCountsWhatWasCaughtUpBelowTheReader() = runFeedTest {
        val viewModel = scrolledUpAndMissed(last = 120)
        assertEquals((51L..120L).toList(), viewModel.seqs())
        assertEquals(20, viewModel.newBelowCount.value)
        assertFalse(viewModel.windowActive.value)
    }

    @Test
    fun aReaderAtTheEndFollowsIt() = runFeedTest {
        api.seed(100)
        listed(lastRead = 100, unread = 0)
        val viewModel = opened()
        viewModel.noteVisibleSeqs((90L..100L).toSet())
        advanceTimeBy(1_000)
        drop()
        runCurrent()
        lost(300)
        connect()
        advanceTimeBy(5_000)
        assertEquals((251L..300L).toList(), viewModel.seqs())
        assertFalse(viewModel.windowActive.value)
    }

    @Test
    fun theWayToTheNewestMessagesLeavesNoOldRows() = runFeedTest {
        val viewModel = scrolledUpAndMissed(last = 300)
        viewModel.jumpToLatest()
        advanceTimeBy(1_000)
        assertEquals((251L..300L).toList(), viewModel.seqs())
        assertFalse(viewModel.windowActive.value)
        assertEquals(0, viewModel.newBelowCount.value)
    }

    @Test
    fun rowsKeptAfterALateRepairAreReadAgainToo() = runFeedTest {
        api.seed(100)
        listed(lastRead = 100, unread = 0)
        val viewModel = opened()
        viewModel.loadOlder()
        advanceTimeBy(1_000)
        viewModel.noteVisibleSeqs((10L..15L).toSet())
        advanceTimeBy(1_000)
        drop()
        runCurrent()
        lost(300)
        // Far from the screen: the check of what the reader sees does not reach it.
        api.server[89] = serverMessage(90, body = "").copy(version = 2, deletedAt = OffsetDateTime.parse("2026-12-03T10:00:00Z"))
        // Only the catch-up gets through at first, and only after the connection says connected.
        api.listFailure = { IOException("timeout") }
        connect()
        runCurrent()
        api.listFailure = null
        api.listFailureFor = { _, _, around -> IOException("timeout").takeIf { around != null && !viewModel.windowActive.value } }
        advanceTimeBy(120_000)

        assertEquals((1L..100L).toList(), viewModel.seqs())
        assertTrue(viewModel.items.value.orEmpty().single { it.seq == 90L }.deleted)
    }

    /** A deletion more than a page away from the reader, once Room has a new run and before the screen has looked at it. */
    private suspend fun TestScope.deletedInTheInstantOfTheReplacement(whileHidden: Boolean = false): FeedViewModel {
        api.seed(200)
        val viewModel = opened()
        repeat(3) {
            viewModel.loadOlder()
            advanceTimeBy(1_000)
        }
        viewModel.noteVisibleSeqs((10L..15L).toSet())
        advanceTimeBy(1_000)
        if (whileHidden) viewModel.noteHidden()
        lost(400)
        messages.refreshLatest(channel)
        api.server[179] = serverMessage(180, body = "").copy(version = 2, deletedAt = OffsetDateTime.parse("2026-12-03T10:00:00Z"))
        live(api.server[179], "message:deleted")
        advanceTimeBy(5_000)
        return viewModel
    }

    @Test
    fun aDeletionInTheInstantOfTheReplacementReachesTheKeptRows() = runFeedTest {
        val viewModel = deletedInTheInstantOfTheReplacement()
        assertEquals((1L..200L).toList(), viewModel.seqs())
        assertTrue(viewModel.items.value.orEmpty().single { it.seq == 180L }.deleted)
    }

    @Test
    fun aDeletionInTheInstantOfAReplacementOffTheScreenReachesTheKeptRowsLater() = runFeedTest {
        val viewModel = deletedInTheInstantOfTheReplacement(whileHidden = true)
        assertFalse(viewModel.items.value.orEmpty().single { it.seq == 180L }.deleted)
        viewModel.noteShown()
        advanceTimeBy(5_000)
        assertTrue(viewModel.items.value.orEmpty().single { it.seq == 180L }.deleted)
    }

    /** All of [last] messages are in Room, and the reader is a little above their end. */
    private suspend fun TestScope.scrolledUpInAll(last: Int): FeedViewModel {
        api.seed(last)
        listed(lastRead = last.toLong(), unread = 0)
        val viewModel = opened()
        repeat((last - 1) / 50) {
            viewModel.loadOlder()
            advanceTimeBy(1_000)
        }
        assertEquals((1L..last).toList(), viewModel.seqs())
        viewModel.noteVisibleSeqs((last - 50L..last - 40L).toSet())
        advanceTimeBy(1_000)
        return viewModel
    }

    private fun deleteUnheard(seq: Int) {
        api.server[seq - 1] = serverMessage(seq.toLong(), body = "").copy(version = 2, deletedAt = OffsetDateTime.parse("2026-12-03T10:00:00Z"))
    }

    /** The pages down get through, those that read the old rows again do not. */
    private fun failRereads() {
        api.listFailureFor = { _, before, around -> IOException("timeout").takeIf { before != null || around != null } }
    }

    /** Every text Room gets for [seq] from now on. */
    private fun TestScope.textsInRoom(seq: Long): Set<String> {
        val texts = mutableSetOf<String>()
        backgroundScope.launch { dao.messages.collect { rows -> rows.filter { it.seq == seq }.mapTo(texts) { it.body } } }
        return texts
    }

    private fun TestScope.closeTheGap(viewModel: FeedViewModel) = repeat(5) {
        viewModel.loadNewer()
        advanceTimeBy(1_000)
    }

    /** The rows join Room by themselves once they are read again, and the text of [seq] never comes there. */
    private fun TestScope.joinsWithout(viewModel: FeedViewModel, seq: Long, last: Long, texts: Set<String>) {
        api.listFailureFor = null
        advanceTimeBy(120_000)
        assertFalse(viewModel.windowActive.value)
        assertEquals((1L..last).toList(), viewModel.seqs())
        assertTrue(viewModel.items.value.orEmpty().single { it.seq == seq }.deleted)
        assertTrue(dao.messages.value.single { it.seq == seq }.deleted)
        assertEquals(setOf(""), texts)
    }

    @Test
    fun aTextDeletedDuringTheGapIsNotWrittenBackWhenTheGapCloses() = runFeedTest {
        val viewModel = scrolledUpInAll(200)
        drop()
        runCurrent()
        lost(300)
        deleteUnheard(20)
        failRereads()
        connect()
        advanceTimeBy(1_000)
        val texts = textsInRoom(20)
        closeTheGap(viewModel)
        assertEquals((1L..300L).toList(), viewModel.seqs())
        assertEquals("Room has no copy yet", emptySet<String>(), texts)
        api.listArgs.clear()
        advanceTimeBy(60_000)
        assertEquals("one re-read, with its pauses", 4, api.listArgs.count { (_, _, around) -> around == "150" })

        joinsWithout(viewModel, seq = 20, last = 300, texts)
    }

    @Test
    fun rowsKeptOverAnotherReconnectAreReadAgainBeforeTheyJoin() = runFeedTest {
        val viewModel = scrolledUpInAll(200)
        drop()
        runCurrent()
        lost(300)
        connect()
        advanceTimeBy(5_000)
        drop()
        runCurrent()
        deleteUnheard(20)
        failRereads()
        connect()
        advanceTimeBy(1_000)
        val texts = textsInRoom(20)
        closeTheGap(viewModel)
        assertEquals("Room has no copy yet", emptySet<String>(), texts)

        joinsWithout(viewModel, seq = 20, last = 300, texts)
    }

    @Test
    fun aPageAskedForBeforeAReconnectIsReadAgainBeforeItJoins() = runFeedTest {
        val viewModel = scrolledUpInAll(200)
        drop()
        runCurrent()
        lost(400)
        connect()
        advanceTimeBy(5_000)
        val answer = holdAnswer()
        viewModel.loadNewer()
        runCurrent()
        drop()
        runCurrent()
        deleteUnheard(210)
        connect()
        advanceTimeBy(5_000)
        failRereads()
        val texts = textsInRoom(210)
        answer.complete(Unit)
        advanceTimeBy(1_000)
        closeTheGap(viewModel)
        assertEquals("Room has no copy yet", emptySet<String>(), texts)

        joinsWithout(viewModel, seq = 210, last = 400, texts)
    }

    @Test
    fun anOlderPageAskedForBeforeAReconnectIsReadAgainBeforeItJoins() = runFeedTest {
        val viewModel = scrolledUpAndMissed(last = 300)
        val answer = holdAnswer()
        viewModel.loadOlder()
        runCurrent()
        drop()
        runCurrent()
        deleteUnheard(20)
        connect()
        advanceTimeBy(5_000)
        failRereads()
        val texts = textsInRoom(20)
        answer.complete(Unit)
        advanceTimeBy(1_000)
        closeTheGap(viewModel)
        assertEquals("Room has no copy yet", emptySet<String>(), texts)

        joinsWithout(viewModel, seq = 20, last = 300, texts)
    }

    @Test
    fun aLongKeptHistoryIsReadToItsEndOnlyForTheJoin() = runFeedTest {
        val viewModel = scrolledUpInAll(2_600)
        drop()
        runCurrent()
        lost(2_800)
        deleteUnheard(20)
        connect()
        advanceTimeBy(5_000)
        assertFalse("further than a re-read goes", viewModel.items.value.orEmpty().single { it.seq == 20L }.deleted)
        val texts = textsInRoom(20)
        closeTheGap(viewModel)

        joinsWithout(viewModel, seq = 20, last = 2_800, texts)
    }

    @Test
    fun aJoinThatBeginsToWaitAfterTheLastPageIsReadForToo() = runFeedTest {
        val viewModel = scrolledUpInAll(1_300)
        drop()
        runCurrent()
        lost(1_500)
        deleteUnheard(20)
        // The re-read ends with the unsettled files beyond its limit, and that answer takes its time.
        val file = MessagesList200ResponseMessagesInnerAttachmentsInner(
            fileId = idOf("file"), height = null, mime = "image/png", name = "image.png", propertySize = 12_345, status = "PENDING", width = null,
        )
        dao.messages.value = dao.messages.value.map { row ->
            if (row.seq == 100L) messages.entityFromWire(serverMessage(100).copy(attachments = listOf(file))) else row
        }
        val files = CompletableDeferred<Unit>()
        var filesAsked = false
        api.beforeList = { _, _, around ->
            if (around == "100") {
                filesAsked = true
                files.await()
            }
        }
        connect()
        advanceTimeBy(5_000)
        assertTrue(filesAsked)
        val texts = textsInRoom(20)
        closeTheGap(viewModel)

        joinsWithout(viewModel, seq = 20, last = 1_500, texts)
    }

    /** The app's own scope has more than one thread: a repair may start before the constructor is over. */
    @Test
    fun aRepairThatStartsWithTheAppFindsTheConnection() = runFeedTest {
        api.seed(10)
        messages.refreshLatest(channel)
        api.listFailure = { IOException("timeout") }
        lost(12)
        live(api.server.last())
        assertTrue(channel in messages.behind.value)
        val failures = mutableListOf<Throwable>()
        val job = SupervisorJob()
        val scope = CoroutineScope(job + UnconfinedTestDispatcher(testScheduler) + CoroutineExceptionHandler { _, failure -> failures += failure })
        RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope)
        runCurrent()
        job.cancel()
        assertEquals(emptyList<Throwable>(), failures)
    }

    @Test
    fun aJumpToTheNewestMessagesKeepsNoOldPlace() = runFeedTest {
        api.seed(100)
        listed(lastRead = 100, unread = 0)
        val viewModel = opened()
        viewModel.noteVisibleSeqs((60L..70L).toSet())
        lost(300)
        viewModel.jumpToLatest()
        advanceTimeBy(1_000)
        assertEquals((251L..300L).toList(), viewModel.seqs())
        assertFalse(viewModel.windowActive.value)
    }

    @Test
    fun aWindowAtTheEndHearsOfWhatRoomCaughtUp() = runFeedTest {
        api.seed(100)
        val viewModel = opened()
        // The window reaches the end, and does not touch the run that Room has.
        lost(250)
        viewModel.jumpTo(240)
        advanceTimeBy(1_000)
        viewModel.noteVisibleSeqs((240L..250L).toSet())
        assertTrue(viewModel.windowActive.value)
        assertFalse(viewModel.hasMoreAfter.value)
        drop()
        runCurrent()
        lost(420)
        connect()
        advanceTimeBy(5_000)

        assertTrue(viewModel.hasMoreAfter.value)
        assertEquals(170, viewModel.newBelowCount.value)
        repeat(3) {
            viewModel.loadNewer()
            advanceTimeBy(1_000)
        }
        assertEquals(420L, viewModel.seqs().last())
    }

    @Test
    fun anOpenEditHearsThatItsMessageIsGoneInTheKeptRows() = runFeedTest {
        api.seed(100)
        api.server[64] = serverMessage(65, author = ME)
        listed(lastRead = 100, unread = 0)
        val viewModel = opened()
        viewModel.noteVisibleSeqs((60L..70L).toSet())
        viewModel.startEdit(viewModel.items.value.orEmpty().single { it.seq == 65L })
        viewModel.setEditText("typed")
        drop()
        runCurrent()
        lost(300)
        api.server[64] = serverMessage(65, author = ME, body = "").copy(version = 2, deletedAt = OffsetDateTime.parse("2026-12-03T10:00:00Z"))
        connect()
        advanceTimeBy(5_000)

        assertEquals("typed", viewModel.editing.value?.text)
        assertEquals(EditProblem.GONE, viewModel.editing.value?.problem)
    }

    @Test
    fun theRowsOfARemovedChannelAreNotKept() = runFeedTest {
        api.seed(100)
        val viewModel = opened()
        viewModel.noteVisibleSeqs((60L..70L).toSet())
        advanceTimeBy(1_000)
        lost(300)
        // Back before the screen has seen it go.
        messages.removeChannels(listOf(channel))
        messages.refreshLatest(channel)
        advanceTimeBy(5_000)
        assertEquals((251L..300L).toList(), viewModel.seqs())
        assertFalse(viewModel.windowActive.value)
    }

    // 7

    @Test
    fun aMessageAboveAGapDoesNotHoldUpTheNextEvents() = runFeedTest {
        api.seed(10)
        val viewModel = opened()
        val answer = holdAnswer()
        lost(12)
        val event = launch { live(api.server.last()) }
        runCurrent()
        assertTrue("the event is done while the read is out", event.isCompleted)
        answer.complete(Unit)
        advanceTimeBy(1_000)
        assertEquals((1L..12L).toList(), viewModel.seqs())
    }

    @Test
    fun theLookForMissedMessagesIsRepeatedWhenRowsCameMeanwhile() = runFeedTest {
        api.seed(10)
        listed(lastRead = 10, unread = 0)
        val viewModel = opened()
        val gate = CompletableDeferred<Unit>()
        dao.beforeSeqs = {
            dao.beforeSeqs = {}
            gate.await()
        }
        listed(lastRead = 10, unread = 1)
        runCurrent()
        // The reader's own message from another device comes while Room is asked; the one after it is lost.
        api.server += serverMessage(11, author = ME)
        live(api.server.last())
        lost(12)
        listed(lastRead = 11, unread = 1)
        runCurrent()
        assertEquals(11L, viewModel.seqs().last())
        gate.complete(Unit)
        advanceTimeBy(1_000)
        assertEquals((1L..12L).toList(), viewModel.seqs())
    }
}
