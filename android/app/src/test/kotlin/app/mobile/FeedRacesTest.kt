package app.mobile

import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.auth.AccountLock
import app.mobile.chats.ChangeResult
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import java.time.OffsetDateTime
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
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

/** Live events, refused changes and failed reads that meet each other in one feed (UL-795). */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedRacesTest {
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), workspaceApi, FakeInviteApi())
    private val api = FakeMessagesApi(pageSize = 3)
    private val dao = FakeMessageDao()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(dao, api, workspaceApi, users, FakeSendScheduler(), Clock { 1_765_000_000_000L })
    private val channelsApi = FakeChannelsApi()
    private val readStateApi = FakeReadStateApi()
    private val tokens = signedInStore()
    private val conversations = ConversationRepository(FakeConversationDao(), channelsApi, workspaceApi, users, readStateApi, tokens, AccountLock())
    private val channel = CHANNEL.toString()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** The app's coroutines beside the connection, which repair a feed by themselves. */
    private fun withSync(test: suspend TestScope.() -> Unit) = runTest {
        val job = SupervisorJob()
        RealtimeSync(messages, conversations, workspaces, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
        try {
            test()
        } finally {
            job.cancel()
        }
    }

    private suspend fun stored() = messages.observe(channel).first()

    private suspend fun seqs() = stored().map { it.seq }

    private suspend fun shown(seq: Long) = stored().single { it.seq == seq }

    private suspend fun live(message: MessagesList200ResponseMessagesInner, kind: LiveMessageKind = LiveMessageKind.NEW) {
        // As the connection does: one event that fails does not end it.
        runCatching { messages.receiveLive(kind, message) }
    }

    /** Holds the next answer of the message list, which the server has given already. */
    private fun holdAnswer(): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        api.afterList = {
            api.afterList = null
            gate.await()
        }
        return gate
    }

    private fun edited(seq: Long, version: Int = 2) = serverMessage(seq, body = "edited").copy(version = version)

    private fun deleted(seq: Long) = serverMessage(seq, body = "").copy(version = 2, deletedAt = OffsetDateTime.parse("2026-12-03T10:00:00Z"))

    // 1: live changes outside the stored run.

    @Test
    fun aLiveChangeOfAMessageThatIsNotStoredLeavesNoHole() = runTest {
        api.seed(20)
        messages.refreshLatest(channel)

        api.server[4] = edited(5)
        live(api.server[4], LiveMessageKind.UPDATED)
        api.server[5] = deleted(6)
        live(api.server[5], LiveMessageKind.DELETED)
        assertEquals(listOf(18L, 19L, 20L), seqs())

        while (dao.minSeq(channel)!! > 5) messages.loadOlder(channel)
        assertEquals("edited", shown(5).body)
        assertTrue(shown(6).deleted)
    }

    @Test
    fun aLiveChangeOfAMessageOnAPageThatIsOutIsNotLost() = runTest {
        api.seed(20)
        messages.refreshLatest(channel)
        val answer = holdAnswer()
        val older = launch { messages.loadOlder(channel) }
        runCurrent()
        live(edited(16), LiveMessageKind.UPDATED)
        live(deleted(17), LiveMessageKind.DELETED)
        answer.complete(Unit)
        older.join()

        assertEquals((15L..20L).toList(), seqs())
        assertEquals("edited", shown(16).body)
        assertTrue(shown(17).deleted)
    }

    // 2, 3, 5: refused changes go back to the server's last copy.

    private suspend fun ownMessage(): MessageEntity {
        api.server += serverMessage(1, author = ME, body = "confirmed")
        messages.refreshLatest(channel)
        return stored().single()
    }

    @Test
    fun twoRefusedEditsInARowLeaveTheConfirmedText() = runTest {
        val mine = ownMessage()
        val answer = CompletableDeferred<Unit>()
        api.changeFailure = {
            answer.await()
            IOException("offline")
        }
        launch { assertEquals(ChangeResult.Offline, messages.edit(mine.authorId, mine.clientMsgId, "first")) }
        runCurrent()
        launch { assertEquals(ChangeResult.Offline, messages.edit(mine.authorId, mine.clientMsgId, "second")) }
        runCurrent()
        assertEquals("second", shown(1).body)
        answer.complete(Unit)
        advanceUntilIdle()

        assertEquals(mine, shown(1))
    }

    @Test
    fun anEditRefusedAfterAnAcceptedOneLeavesTheAcceptedText() = runTest {
        val mine = ownMessage()
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        api.changeFailure = {
            first.await()
            null
        }
        launch { messages.edit(mine.authorId, mine.clientMsgId, "first") }
        runCurrent()
        api.changeFailure = {
            second.await()
            IOException("offline")
        }
        launch { messages.edit(mine.authorId, mine.clientMsgId, "second") }
        runCurrent()
        first.complete(Unit)
        runCurrent()
        second.complete(Unit)
        advanceUntilIdle()

        assertEquals("first" to 2, shown(1).body to shown(1).version)
    }

    @Test
    fun anEditFromElsewhereDuringARefusedDeleteShowsOnceItIsRefused() = runTest {
        val mine = ownMessage()
        val answer = CompletableDeferred<Unit>()
        api.changeFailure = {
            answer.await()
            httpError(403)
        }
        launch { messages.delete(mine.authorId, mine.clientMsgId) }
        runCurrent()
        live(serverMessage(1, author = ME, body = "by a moderator").copy(version = 2), LiveMessageKind.UPDATED)
        assertTrue("still being deleted", shown(1).deleted)
        answer.complete(Unit)
        advanceUntilIdle()

        assertFalse(shown(1).deleted)
        assertEquals("by a moderator", shown(1).body)
    }

    // 4: live events during the first load.

    @Test
    fun aMessageThatComesDuringTheFirstLoadIsInTheFeed() = runTest {
        api.seed(5)
        val answer = holdAnswer()
        val load = launch { messages.refreshLatest(channel) }
        runCurrent()
        live(edited(4), LiveMessageKind.UPDATED)
        api.server += serverMessage(6)
        live(serverMessage(6))
        answer.complete(Unit)
        load.join()

        assertEquals(listOf(3L, 4L, 5L, 6L), seqs())
        assertEquals("edited", shown(4).body)
    }

    @Test
    fun theFirstMessageOfAChannelThatLoadsEmptyIsInTheFeed() = runTest {
        val answer = holdAnswer()
        val load = launch { messages.refreshLatest(channel) }
        runCurrent()
        api.server += serverMessage(1)
        live(serverMessage(1))
        answer.complete(Unit)
        load.join()
        assertEquals(listOf(1L), seqs())
    }

    @Test
    fun aMessageMissedDuringTheFirstLoadComesWithTheNextOne() = withSync {
        api.seed(5)
        val answer = holdAnswer()
        val load = launch { messages.refreshLatest(channel) }
        runCurrent()
        // Nobody said that there is a 6.
        api.server += listOf(serverMessage(6), serverMessage(7))
        live(serverMessage(7))
        answer.complete(Unit)
        load.join()
        runCurrent()
        assertEquals(listOf(3L, 4L, 5L, 6L, 7L), seqs())
    }

    // 7: a gap after a refresh.

    @Test
    fun aRefreshBelowALiveMessageLeavesNoHoleAndWhatIsMissingComesByItself() = withSync {
        api.seed(200)
        messages.refreshLatest(channel)
        val answer = holdAnswer()
        val refresh = launch { messages.refreshLatest(channel) }
        runCurrent()
        api.server += listOf(serverMessage(201), serverMessage(202))
        var reads = 0
        api.listFailureFor = { _, _, _ ->
            reads++
            IOException("timeout")
        }
        live(serverMessage(202))
        answer.complete(Unit)
        refresh.join()
        runCurrent()
        assertEquals("202 must not stand next to 200", listOf(198L, 199L, 200L), seqs())

        advanceTimeBy(600_000)
        assertTrue("a bounded pause between the reads: $reads in ten minutes", reads in 10..20)
        api.listFailureFor = null
        advanceTimeBy(60_001)
        assertEquals((198L..202L).toList(), seqs())
    }

    @Test
    fun aRepairedFeedAsksForNothingMore() = withSync {
        api.seed(3)
        messages.refreshLatest(channel)
        api.server += (4L..6L).map { serverMessage(it) }
        var reads = 0
        api.beforeList = { _, _, _ -> reads++ }
        var fail = true
        api.listFailureFor = { _, _, _ -> IOException("timeout").takeIf { fail } }
        live(serverMessage(6))
        fail = false
        advanceTimeBy(60_000)
        assertEquals((1L..6L).toList(), seqs())
        val done = reads
        advanceTimeBy(600_000)
        assertEquals(done, reads)
    }

    @Test
    fun aCatchUpThatFailsOnALiveConnectionIsRepeated() = withSync {
        api.seed(3)
        messages.refreshLatest(channel)
        api.server += serverMessage(4)
        api.listFailure = { IOException("timeout") }
        runCatching { messages.catchUpAll() }
        runCurrent()
        api.listFailure = null
        advanceTimeBy(60_000)
        assertEquals((1L..4L).toList(), seqs())
    }

    @Test
    fun anOwnMessageSentAboveAGapIsSentAndTheGapFills() = withSync {
        api.seed(3)
        messages.refreshLatest(channel)
        api.server += serverMessage(4)
        messages.send(channel, "mine")
        messages.drain(channel)
        assertEquals(MessageStatus.SENT, stored().last().status)
        runCurrent()
        assertEquals((1L..5L).toList(), seqs())
        assertEquals(1, api.createRequests.size)
    }

    // 6, 8, 9: history windows.

    private suspend fun TestScope.opened(lastRead: Long, unread: Int, connection: ConnectionState = ConnectionState.CONNECTED): FeedViewModel {
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "$lastRead", unreadCount = unread)) }
        conversations.refresh("team")
        val viewModel = FeedViewModel(messages, workspaces, FakeRealtime(connection), conversations, tokens, Clock { 1_765_000_000_000L })
        viewModel.open(channel)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        return viewModel
    }

    private fun FeedViewModel.row(seq: Long): FeedItem = items.value?.firstOrNull { it.seq == seq } ?: error("message $seq is not shown")

    @Test
    fun aWindowHidesAMessageWhoseDeletionIsStillOut() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(500)
        api.server[497] = serverMessage(498, author = ME)
        val viewModel = opened(500, 0)
        val answer = CompletableDeferred<Unit>()
        api.changeFailure = {
            answer.await()
            IOException("offline")
        }
        viewModel.delete(viewModel.row(498))
        runCurrent()
        assertTrue(viewModel.row(498).deleted)
        // The channel starts over far above, so 498 is only in the window that opens now.
        api.server += (501L..1_000L).map { serverMessage(it) }
        messages.refreshLatest(channel)
        api.server[497] = api.server[497].copy(body = "by a moderator", version = 2)
        viewModel.jumpTo(498)
        advanceUntilIdle()

        assertTrue(viewModel.windowActive.value)
        assertTrue("its deletion is still out", viewModel.row(498).deleted)
        answer.complete(Unit)
        advanceUntilIdle()
        assertFalse(viewModel.row(498).deleted)
        assertEquals("by a moderator", viewModel.row(498).body)
    }

    @Test
    fun aWindowShowsTheLaterCopyThatRoomGot() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(500)
        messages.refreshLatest(channel)
        // Offline Room's run is not known to reach the end, so the window that overlaps it stays apart.
        val viewModel = opened(500, 0, ConnectionState.OFFLINE)
        viewModel.jumpTo(449)
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)
        assertEquals("m498", viewModel.row(498).body)

        // The events were lost; a refresh brings the copies into Room.
        api.server[497] = edited(498)
        viewModel.refresh()
        advanceUntilIdle()
        assertTrue("the window stays", viewModel.windowActive.value)
        assertEquals("edited", viewModel.row(498).body)

        api.server[497] = deleted(498).copy(version = 3)
        viewModel.refresh()
        advanceUntilIdle()
        assertTrue(viewModel.row(498).deleted)
    }

    @Test
    fun aJumpPastTheEndLeadsToTheEndAndReadingGoesOn() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        api.seed(200)
        val viewModel = opened(199, 1)
        viewModel.setReadingActive(true)
        viewModel.jumpTo(900)
        advanceUntilIdle()

        assertNull("the end", viewModel.jumpSeq.value)
        assertFalse(viewModel.navigationLoading.value)
        assertEquals(200L, viewModel.items.value?.last()?.seq)
        viewModel.noteVisibleSeqs(setOf(200L))
        advanceTimeBy(5_000)
        assertEquals(listOf(CHANNEL to "200"), readStateApi.marks)
    }

    /**
     * Everything at once on one channel: messages whose events may be lost, edits and deletions,
     * refused and cancelled changes, reads that fail. Compared with the server's own rows.
     */
    private fun raceAtRandom(random: Random) = withSync {
        fun newest() = api.server.maxOf { it.seq.toLong() }
        val changes = mutableListOf<Job>()
        api.seed(30)
        repeat(30) { if (random.nextInt(3) == 0) api.server[it] = serverMessage(it + 1L, author = ME) }
        var down = false
        api.beforeList = { _, _, _ -> delay(random.nextLong(300)) }
        api.afterList = { delay(random.nextLong(300)) }
        api.listFailureFor = { _, _, _ -> IOException("timeout").takeIf { down && random.nextBoolean() } }
        api.changeFailure = {
            delay(random.nextLong(300))
            listOf(null, IOException("offline"), httpError(403), httpError(500))[random.nextInt(4)]
        }
        fun serverChange(deletes: Boolean) {
            val index = random.nextInt(api.server.size)
            val old = api.server[index]
            if (old.deletedAt != null) return
            val next = if (deletes) {
                old.copy(body = "", deletedAt = OffsetDateTime.parse("2026-12-03T10:00:00Z"), version = old.version + 1)
            } else {
                old.copy(body = "v${old.version + 1}", version = old.version + 1)
            }
            api.server[index] = next
            backgroundScope.launch {
                delay(random.nextLong(100))
                live(next, if (deletes) LiveMessageKind.DELETED else LiveMessageKind.UPDATED)
            }
        }
        launch { runCatching { messages.refreshLatest(channel) } }
        repeat(60) {
            down = random.nextInt(3) == 0
            when (random.nextInt(9)) {
                0, 1 -> serverMessage(newest() + 1).let { message ->
                    api.server += message
                    if (random.nextInt(3) > 0) backgroundScope.launch { live(message) }
                }
                2 -> serverChange(deletes = false)
                3 -> serverChange(deletes = true)
                4 -> launch { runCatching { messages.refreshLatest(channel) } }
                5 -> launch { runCatching { messages.loadOlder(channel) } }
                6, 7 -> stored().filter { it.authorId == ME.toString() && !it.deleted }.randomOrNull(random)?.let { mine ->
                    changes += launch {
                        if (random.nextBoolean()) messages.edit(mine.authorId, mine.clientMsgId, "mine $it") else messages.delete(mine.authorId, mine.clientMsgId)
                    }
                }
                else -> changes.randomOrNull(random)?.cancel()
            }
            advanceTimeBy(random.nextLong(200))
            val confirmed = seqs().filterNotNull()
            confirmed.zipWithNext().forEach { (a, b) -> assertEquals("no hole in $confirmed", a + 1, b) }
        }
        down = false
        // One message whose event arrives shows everything lost before it.
        api.server += serverMessage(newest() + 1)
        live(api.server.last())
        changes.forEach { it.join() }
        advanceTimeBy(200_000)
        assertEquals("the end arrives by itself", newest(), seqs().last())
        val server = api.server.associateBy { it.seq.toLong() }
        for (row in stored()) {
            assertEquals("message ${row.seq}", messages.entityFromWire(server.getValue(row.seq!!)), row)
        }
    }

    @Test
    fun whateverRacesTheFeedEndsAsTheServerHasIt() {
        for (seed in 1..400) {
            try {
                FeedRacesTest().raceAtRandom(Random(seed))
            } catch (failure: Throwable) {
                throw AssertionError("seed $seed: ${failure.message}", failure)
            }
        }
    }
}
