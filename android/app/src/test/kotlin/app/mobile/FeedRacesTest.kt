package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.chats.ChangeResult
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DrainResult
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.chats.WindowChangeResult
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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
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
import kotlinx.coroutines.yield
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val SEEDS = 400

/** Live events, refused changes and failed reads that meet each other in one feed (UL-795). */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedRacesTest {
    private val tokens = signedInStore()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val api = FakeMessagesApi(pageSize = 3)
    private val dao = FakeMessageDao()
    private val scheduler = FakeSendScheduler()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, scheduler, Clock { 1_765_000_000_000L }, tokens.signIns)
    private val channelsApi = FakeChannelsApi()
    private val readStateApi = FakeReadStateApi()
    private val conversations = ConversationRepository(FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(readStateApi), tokens.signIns, closed = messages.closedChannels)
    private val channel = CHANNEL.toString()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** The app's coroutines beside the connection, which repair a feed by themselves. */
    private fun withSync(test: suspend TestScope.() -> Unit) = runTest {
        val job = SupervisorJob()
        RealtimeSync(messages, conversations, workspaces, tokens.signIns, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
            .onState(ConnectionState.CONNECTED)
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

    @Test
    fun anAccountNeverSeesTheChangesOfTheOneBefore() = runTest {
        val mine = ownMessage()
        // Accepted by the server, but not stored anywhere: the copy of a window.
        messages.editWindow(mine, "accepted")
        api.changeFailure = { awaitCancellation() }
        val out = launch { messages.delete(mine.authorId, mine.clientMsgId) }
        runCurrent()
        assertTrue(shown(1).deleted)

        messages.onSignOut()
        dao.upsert(listOf(mine))
        assertEquals(mine, shown(1))
        assertEquals("confirmed", messages.ownChanges.value.confirmed(mine).body)
        out.cancelAndJoin()
        assertEquals(mine, shown(1))
    }

    @Test
    fun anotherEditFromAnOlderCopyStartsFromTheAcceptedOne() = runTest {
        val mine = ownMessage()
        assertTrue(messages.editWindow(mine, "first") is WindowChangeResult.Done)
        assertEquals("first", shown(1).body)
        assertTrue(messages.editWindow(mine, "second") is WindowChangeResult.Done)
        assertEquals(listOf(1, 2), api.updates.map { it.version })
        assertEquals("second", shown(1).body)
    }

    @Test
    fun anAnswerIsForgottenOnceRoomHasIt() = runTest {
        val mine = ownMessage()
        val texts = mutableListOf<String>()
        backgroundScope.launch { messages.observe(channel).collect { rows -> texts += rows.single().body } }
        runCurrent()
        assertEquals(ChangeResult.Done, messages.edit(mine.authorId, mine.clientMsgId, "accepted"))
        runCurrent()
        assertEquals("the old copy shows as it is: nothing is laid over it", "confirmed", messages.ownChanges.value.over(mine).body)
        assertEquals("accepted", shown(1).body)
        assertEquals("never the old text in between", listOf("confirmed", "accepted"), texts.distinct())
        assertEquals("accepted", texts.last())
    }

    /** Two requests for the same change, of which only the first goes out until it ends with [failure]. */
    private suspend fun TestScope.sameChangeTwice(
        failure: Throwable?,
        window: suspend (MessageEntity) -> Unit,
        room: suspend (MessageEntity) -> ChangeResult,
        cancelFirst: Boolean = false,
    ): ChangeResult? {
        val mine = ownMessage()
        val answer = CompletableDeferred<Unit>()
        api.changeFailure = {
            answer.await()
            failure
        }
        val first = launch { window(mine) }
        runCurrent()
        var second: ChangeResult? = null
        launch { second = room(mine) }
        runCurrent()
        assertNull("the first one is not answered yet", second)
        assertEquals(1, api.updates.size + api.deletes.size)
        if (cancelFirst) first.cancel()
        answer.complete(Unit)
        advanceUntilIdle()
        return second
    }

    private val editInWindow: suspend (MessageEntity) -> Unit = { messages.editWindow(it, "edited") }
    private val editInRoom: suspend (MessageEntity) -> ChangeResult = { messages.edit(it.authorId, it.clientMsgId, "edited") }
    private val deleteInWindow: suspend (MessageEntity) -> Unit = { messages.deleteWindow(it) }
    private val deleteInRoom: suspend (MessageEntity) -> ChangeResult = { messages.delete(it.authorId, it.clientMsgId) }

    @Test
    fun theSameEditAgainEndsAsTheOneThatIsOut() = runTest {
        assertEquals(ChangeResult.Offline, sameChangeTwice(IOException("offline"), editInWindow, editInRoom))
        assertEquals("confirmed", shown(1).body)
        assertEquals(1, api.updates.size)
    }

    @Test
    fun theSameEditAgainIsDoneOnceTheFirstIs() = runTest {
        assertEquals(ChangeResult.Done, sameChangeTwice(null, editInWindow, editInRoom))
        assertEquals("edited" to 2, shown(1).body to shown(1).version)
        assertEquals(1, api.updates.size)
    }

    @Test
    fun theSameEditAgainGoesOutWhenTheFirstWasGivenUp() = runTest {
        assertEquals(ChangeResult.Done, sameChangeTwice(null, editInWindow, editInRoom, cancelFirst = true))
        assertEquals("edited" to 2, shown(1).body to shown(1).version)
    }

    @Test
    fun theSameDeleteAgainEndsAsTheOneThatIsOut() = runTest {
        assertEquals(ChangeResult.Forbidden, sameChangeTwice(httpError(403), deleteInWindow, deleteInRoom))
        assertFalse(shown(1).deleted)
        assertEquals(1, api.deletes.size)
    }

    @Test
    fun anEditOfAMessageBeingDeletedWaitsForTheAnswer() = runTest {
        assertEquals(ChangeResult.Gone, sameChangeTwice(null, deleteInWindow, editInRoom))
        assertTrue(api.updates.isEmpty())
    }

    @Test
    fun aConflictWhoseLatestTextCannotBeReadLeavesTheRowAsItWas() = runTest {
        val mine = ownMessage()
        api.server[0] = api.server[0].copy(body = "elsewhere", version = 2)
        api.listFailure = { IOException("timeout") }
        assertEquals(ChangeResult.Conflict, messages.edit(mine.authorId, mine.clientMsgId, "here"))
        assertEquals("confirmed", shown(1).body)
        api.listFailure = null
        assertEquals(ChangeResult.Conflict, messages.edit(mine.authorId, mine.clientMsgId, "here"))
        assertEquals("elsewhere", shown(1).body)
    }

    // 4: live events during the first load.

    /** Opens a channel that is still empty, and confirms an own message before the empty page arrives. */
    private suspend fun TestScope.openedEmptyWhileSending(others: Int) {
        val answer = holdAnswer()
        val load = launch { messages.refreshLatest(channel) }
        runCurrent()
        api.seed(others)
        messages.send(channel, "mine")
        messages.drain(channel)
        answer.complete(Unit)
        load.join()
    }

    @Test
    fun anEmptyFirstPageBesideAnOwnMessageStillLoadsTheChannel() = runTest {
        openedEmptyWhileSending(others = 0)
        assertFalse(messages.observeHasMoreBefore(channel).first())
        api.server += serverMessage(2)
        live(serverMessage(2))
        assertEquals(listOf(1L, 2L), seqs())
        api.server += listOf(serverMessage(3), serverMessage(4))
        messages.refreshLatest(channel)
        assertEquals((1L..4L).toList(), seqs())
    }

    @Test
    fun anOwnMessageInAnEmptyChannelKnowsOfTheOnesMissedBeforeIt() = runTest {
        messages.refreshLatest(channel)
        api.seed(2)
        messages.send(channel, "mine")
        messages.drain(channel)
        assertTrue(messages.observeHasMoreBefore(channel).first())
        messages.loadOlder(channel)
        assertEquals(listOf(1L, 2L, 3L), seqs())
    }

    @Test
    fun anOwnMessageTakesLiveChangesBeforeTheChannelIsLoaded() = runTest {
        val answer = holdAnswer()
        val load = launch { messages.refreshLatest(channel) }
        runCurrent()
        // Others before it, so the page does not join it.
        api.seed(2)
        messages.send(channel, "mine")
        messages.drain(channel)
        val edited = api.server.last().copy(body = "elsewhere", version = 2)
        api.server[2] = edited
        live(edited, LiveMessageKind.UPDATED)
        answer.complete(Unit)
        load.join()
        assertEquals("elsewhere", shown(3).body)
    }

    @Test
    fun anEmptyFirstPageKnowsOfMessagesBeforeTheOwnOne() = runTest {
        openedEmptyWhileSending(others = 2)
        assertEquals(listOf(3L), seqs())
        assertTrue(messages.observeHasMoreBefore(channel).first())
        messages.loadOlder(channel)
        assertEquals(listOf(1L, 2L, 3L), seqs())
        assertFalse(messages.observeHasMoreBefore(channel).first())
    }

    @Test
    fun anOwnMessageConfirmedDuringTheFirstLoadDoesNotKeepTheFeedOut() = withSync {
        api.seed(5)
        val answer = holdAnswer()
        val load = launch { messages.refreshLatest(channel) }
        runCurrent()
        // Nobody said that there is a 6.
        api.server += serverMessage(6)
        messages.send(channel, "mine")
        messages.drain(channel)
        answer.complete(Unit)
        load.join()
        runCurrent()
        assertEquals(listOf(3L, 4L, 5L, 6L, 7L), seqs())
        assertTrue(messages.observeHasMoreBefore(channel).first())
    }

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
    fun aReadFromBeforeAFailedCatchUpDoesNotEndTheRepair() = withSync {
        api.seed(3)
        messages.refreshLatest(channel)
        val answer = holdAnswer()
        val early = launch { messages.refreshLatest(channel) }
        runCurrent()
        // Missed while away, and the catch-up of the reconnect fails.
        api.server += serverMessage(4)
        api.listFailure = { IOException("timeout") }
        runCatching { messages.catchUpAll() }
        answer.complete(Unit)
        early.join()
        runCurrent()
        api.listFailure = null
        advanceTimeBy(60_000)
        assertEquals((1L..4L).toList(), seqs())
    }

    @Test
    fun aRefusedChannelIsAskedForAgainAtOnceWhenItIsListedOpenedOrReconnected() = runTest {
        val job = SupervisorJob()
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
        try {
            sync.onState(ConnectionState.CONNECTED)
            workspaces.refresh()
            workspaceApi.projects = { listOf(project("CORE")) }
            var listed = false
            channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)).filter { listed } }
            api.seed(3)
            for (code in listOf(403, 404)) {
                for (again in listOf<suspend () -> Unit>(
                    { sync.onEvent("channel:changed", buildJsonObject { put("workspaceSlug", "team") }) },
                    { messages.refreshLatest(channel) },
                    { sync.onConnected() },
                )) {
                    messages.refreshLatest(channel)
                    api.server += serverMessage(api.server.size + 1L)
                    var reads = 0
                    api.accessQuestions.clear()
                    api.listFailure = { reads++; httpError(code) }
                    runCatching { messages.catchUpAll() }
                    advanceTimeBy(500_000)
                    assertEquals("no read soon after the refusal", 1, reads - api.accessQuestions.size)
                    listed = false
                    sync.onEvent("channel:changed", buildJsonObject { put("workspaceSlug", "team") })
                    advanceTimeBy(60_000)
                    assertEquals("nor for a list without it", 1, reads - api.accessQuestions.size)

                    api.listFailure = null
                    listed = true
                    again()
                    advanceTimeBy(60_000)
                    assertEquals(api.server.size.toLong(), seqs().last())
                }
            }
        } finally {
            job.cancel()
        }
    }

    /** A catch-up whose refusal is on its way until the returned gate opens. */
    private fun TestScope.refusedLate(): CompletableDeferred<Unit> {
        val gate = CompletableDeferred<Unit>()
        api.beforeList = { _, _, _ ->
            api.beforeList = null
            gate.await()
            throw httpError(403)
        }
        launch { runCatching { messages.catchUpAll() } }
        runCurrent()
        return gate
    }

    @Test
    fun aLateRefusalDoesNotStopTheRepair() = withSync {
        api.seed(3)
        messages.refreshLatest(channel)
        api.server += serverMessage(4)
        val late = refusedLate()
        late.complete(Unit)
        advanceTimeBy(60_000)
        assertEquals((1L..4L).toList(), seqs())
    }

    /** The channel is read while a refusal is on its way, and then lacks messages: the refusal closes it, and the next read repairs it too. */
    private fun repairedAfterLateRefusal(removed: Boolean) = withSync {
        api.seed(3)
        messages.refreshLatest(channel)
        val late = refusedLate()
        if (removed) messages.removeChannels(listOf(channel))
        messages.refreshLatest(channel)
        api.server += listOf(serverMessage(4), serverMessage(5))
        api.listFailure = { IOException("timeout") }
        runCatching { live(serverMessage(5)) }
        assertEquals(setOf(channel), messages.behind.value)
        late.complete(Unit)
        runCurrent()
        assertTrue(channel in messages.closedChannels)
        api.listFailure = null
        advanceTimeBy(60_000)
        assertFalse(channel in messages.closedChannels)
        assertEquals((1L..5L).toList(), seqs())
    }

    @Test
    fun aRefusalFromBeforeALaterReadDoesNotStopTheRepair() = repairedAfterLateRefusal(removed = false)

    @Test
    fun aRefusalOfARemovedChannelDoesNotStopTheRepairOfTheOneOpenedAgain() = repairedAfterLateRefusal(removed = true)

    @Test
    fun aChannelListedAgainIsReadWhoeverAskedForTheList() = runTest {
        val job = SupervisorJob()
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
        try {
            sync.onState(ConnectionState.CONNECTED)
            workspaces.refresh()
            workspaceApi.projects = { listOf(project("CORE")) }
            val listed = listOf(channel("general").copy(id = CHANNEL))
            api.seed(3)
            messages.refreshLatest(channel)
            for (ask in listOf<suspend () -> Unit>(
                { conversations.refresh("team") },
                { conversations.openDirectMessage("team", idOf("user:Ada").toString()) },
            )) {
                api.server += serverMessage(api.server.size + 1L)
                api.listFailure = { httpError(403) }
                runCatching { messages.catchUpAll() }
                api.listFailure = null
                val first = CompletableDeferred<Unit>()
                channelsApi.channels = { first.await(); listed }
                sync.onEvent("channel:changed", buildJsonObject { put("workspaceSlug", "team") })
                runCurrent()
                // The later request is answered first, and the list of the earlier one is dropped.
                channelsApi.channels = { listed }
                ask()
                first.complete(Unit)
                advanceTimeBy(60_000)
                assertEquals(api.server.size.toLong(), seqs().last())
            }
        } finally {
            job.cancel()
        }
    }

    @Test
    fun aLiveEditIsStoredEvenWhenTheRestCannotBeRead() = runTest {
        ownMessage()
        dao.beforeSeqs = { throw IOException("disk") }
        live(api.server[0].copy(body = "edited", version = 2), LiveMessageKind.UPDATED)
        dao.beforeSeqs = {}
        assertEquals("edited", shown(1).body)
    }

    @Test
    fun aListOfAnotherWorkspaceSaysNothingAboutARefusedChannel() = runTest {
        val job = SupervisorJob()
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
        try {
            workspaces.refresh()
            workspaceApi.projects = { listOf(project("CORE")) }
            channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
            conversations.refresh("other")
            runCurrent()
            sync.onState(ConnectionState.CONNECTED)
            channelsApi.channels = { listOf(channel("random")) }
            api.seed(3)
            messages.refreshLatest(channel)
            var reads = 0
            api.accessQuestions.clear()
            api.listFailure = { reads++; httpError(403) }
            runCatching { messages.catchUpAll() }
            sync.onEvent("channel:changed", buildJsonObject { put("workspaceSlug", "team") })
            advanceTimeBy(60_000)
            assertEquals("the list was read", listOf("random"), conversations.observe("team").first().map { it.name })
            assertEquals("no read of the feed after the refusal", 1, reads - api.accessQuestions.size)
        } finally {
            job.cancel()
        }
    }

    @Test
    fun aRepairOfARemovedChannelLeavesTheOneOpenedAgainToBeRepaired() = runTest {
        val gate = CompletableDeferred<Unit>()
        dao.afterHistory = {
            dao.afterHistory = {}
            gate.await()
        }
        launch { messages.repair(channel) }
        runCurrent()
        launch {
            api.seed(3)
            messages.refreshLatest(channel)
            api.server += listOf(serverMessage(4), serverMessage(5))
            api.listFailure = { IOException("timeout") }
            live(serverMessage(5))
        }
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(setOf(channel), messages.behind.value)
    }

    @Test
    fun aCancelledCatchUpIsNoFailedOne() = runTest {
        api.seed(3)
        messages.refreshLatest(channel)
        val answer = holdAnswer()
        val catchUp = launch { messages.catchUpAll() }
        runCurrent()
        catchUp.cancelAndJoin()
        answer.complete(Unit)
        assertTrue(messages.behind.value.isEmpty())
    }

    // A caller that leaves between a write and what belongs to it.

    /** Runs [write] and cancels it as soon as Room has the rows. */
    private suspend fun TestScope.cancelledAtTheWrite(write: suspend () -> Unit) {
        var reached = false
        val job = launch(start = CoroutineStart.LAZY) { write() }
        suspend fun leave() {
            reached = true
            job.cancel()
            yield()
        }
        dao.afterUpsert = { leave() }
        dao.afterClear = { leave() }
        // Room looks for a cancellation at every call.
        dao.afterSeqs = { yield() }
        job.join()
        dao.afterUpsert = {}
        dao.afterClear = {}
        dao.afterSeqs = {}
        assertTrue(reached)
    }

    @Test
    fun anOwnMessageAndWhatIsMissingBeforeItAreNotedTogether() = runTest {
        messages.refreshLatest(channel)
        api.seed(2)
        messages.send(channel, "mine")
        cancelledAtTheWrite { messages.drain(channel) }
        assertEquals(listOf(3L), seqs())
        assertTrue(messages.observeHasMoreBefore(channel).first())

        api.server += serverMessage(4)
        messages.send(channel, "after a lost one")
        cancelledAtTheWrite { messages.drain(channel) }
        assertEquals(listOf(3L, 5L), seqs())
        assertEquals(setOf(channel), messages.behind.value)
    }

    @Test
    fun anOwnMessageIsNotStoredWithoutWhatIsMissingBeforeIt() = runTest {
        messages.refreshLatest(channel)
        api.seed(2)
        messages.send(channel, "mine")
        // What a process that ends between the two writes leaves, too.
        dao.afterUpsert = { throw IOException("disk") }
        runCatching { messages.drain(channel) }
        dao.afterUpsert = {}
        assertEquals(MessageStatus.PENDING, stored().single().status)
        messages.drain(channel)
        assertEquals(listOf(3L), seqs())
        assertTrue(messages.observeHasMoreBefore(channel).first())
    }

    @Test
    fun anOwnMessageWhoseAnswerIsLostShowsFromItsEventThatOlderOnesExist() = runTest {
        messages.refreshLatest(channel)
        api.seed(2)
        messages.send(channel, "mine")
        api.lostResponse = true
        messages.drain(channel)
        live(api.server.last())
        assertEquals(listOf(3L), seqs())
        assertTrue(messages.observeHasMoreBefore(channel).first())
    }

    @Test
    fun anOwnMessageThatItsEventPutsBelowTheRunDoesNotLeaveAHole() = runTest {
        api.seed(3)
        messages.refreshLatest(channel)
        messages.send(channel, "mine")
        api.lostResponse = true
        messages.drain(channel)
        api.server += (5L..12L).map { serverMessage(it) }
        messages.catchUpAll()
        assertEquals(listOf(10L, 11L, 12L, null), seqs())
        live(api.server[3].copy(body = "edited", version = 2), LiveMessageKind.UPDATED)
        assertEquals(setOf(channel), messages.behind.value)
        assertTrue(messages.repair(channel))
        assertEquals(listOf(10L, 11L, 12L), seqs())
    }

    @Test
    fun aPageOrAWindowStoredAsTheReaderLeavesStillShowsWhatIsMissing() = runTest {
        api.seed(3)
        val rows = api.server.map(messages::entityFromWire)
        for (write in listOf<suspend () -> Unit>(
            { messages.refreshLatest(channel) },
            { messages.joinWindow(channel, rows, hasMoreBefore = false) },
        )) {
            // Not loaded yet: the event only says how far the channel goes.
            live(serverMessage(5))
            cancelledAtTheWrite(write)
            assertEquals(listOf(1L, 2L, 3L), seqs())
            assertEquals(setOf(channel), messages.behind.value)
            messages.removeChannels(listOf(channel))
        }
    }

    @Test
    fun nothingIsRememberedOfAChannelWhoseRemovalWasCancelled() = runTest {
        for (remove in listOf<suspend () -> Unit>({ messages.removeChannels(listOf(channel)) }, { messages.onSignOut() })) {
            api.server.clear()
            api.seed(3)
            messages.refreshLatest(channel)
            api.listFailure = { IOException("timeout") }
            runCatching { messages.catchUpAll() }
            api.listFailure = null
            assertEquals(setOf(channel), messages.behind.value)
            cancelledAtTheWrite(remove)
            assertTrue(seqs().isEmpty())
            assertTrue(messages.behind.value.isEmpty())
        }
    }

    @Test
    fun otherErrorsAreRetriedAndFeedsThatFailTogetherDoNotAskTogether() = withSync {
        val others = (1..20).map { idOf("other:$it") }
        for (id in others) {
            api.server += serverMessage(1).copy(channelId = id, id = idOf("first of $id"), clientMsgId = idOf("client of $id"))
            messages.refreshLatest("$id")
        }
        val asked = mutableListOf<Long>()
        for (code in listOf(408, 429, 500, 503)) {
            api.listFailure = { httpError(code) }
            runCatching { messages.catchUpAll() }
            runCurrent()
            asked.clear()
            api.beforeList = { _, _, _ -> asked += testScheduler.currentTime }
            advanceTimeBy(RealtimeSync.FIRST_SETTLE_PAUSE_MS + 1)
            assertTrue("$code is retried: ${asked.size}", asked.size >= others.size)
            assertTrue("spread out: $asked", asked.distinct().size > others.size / 2)
            api.listFailure = null
            advanceTimeBy(60_000)
            assertTrue(messages.behind.value.isEmpty())
        }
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
        val viewModel = FeedViewModel(messages, workspaces, FakeRealtime(connection, messages::noteConnection), conversations, tokens, Clock { 1_765_000_000_000L })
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
     * refused changes, reads that fail, callers that leave at any point, also between two writes. Compared with the server's own rows.
     */
    private fun raceAtRandom(random: Random) = withSync {
        fun newest() = api.server.maxOfOrNull { it.seq.toLong() } ?: 0
        val changes = mutableListOf<Job>()
        val seeded = if (random.nextInt(3) == 0) 0 else 30
        api.seed(seeded)
        repeat(seeded) { if (random.nextInt(3) == 0) api.server[it] = serverMessage(it + 1L, author = ME) }
        var down = false
        var access = true
        api.beforeList = { _, _, _ ->
            delay(random.nextLong(300))
            if (!access) {
                delay(random.nextLong(300))
                throw httpError(403)
            }
        }
        api.afterList = { delay(random.nextLong(300)) }
        // Room takes its time, and a cancellation shows at any call.
        dao.afterUpsert = { delay(random.nextLong(30)) }
        dao.afterSeqs = { delay(random.nextLong(3)) }
        api.listFailureFor = { _, _, _ -> IOException("timeout").takeIf { down && random.nextBoolean() } }
        api.changeFailure = {
            delay(random.nextLong(300))
            listOf(null, IOException("offline"), httpError(403), httpError(500))[random.nextInt(4)]
        }
        fun serverChange(deletes: Boolean) {
            val index = if (api.server.isEmpty()) return else random.nextInt(api.server.size)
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
        var read = false
        suspend fun refresh() {
            if (runCatching { messages.refreshLatest(channel) }.isSuccess) read = true
        }
        changes += launch { refresh() }
        // The send queue: started only by its scheduler, stopped and started again as WorkManager does.
        val work = Channel<Unit>(Channel.UNLIMITED)
        scheduler.onSchedule = { work.trySend(Unit) }
        var pass: Job? = null
        backgroundScope.launch {
            for (unit in work) {
                var done = false
                while (!done) {
                    launch { done = messages.drain(channel) == DrainResult.Done }.also { job -> pass = job }.join()
                    delay(50)
                }
            }
        }
        var refusing = true
        api.createFailure = { listOf(httpError(400), IllegalStateException("malformed")).random(random).takeIf { refusing && random.nextInt(4) == 0 } }
        repeat(60) {
            down = random.nextInt(3) == 0
            when (random.nextInt(15)) {
                0, 1 -> serverMessage(newest() + 1).let { message ->
                    api.server += message
                    if (random.nextInt(3) > 0) backgroundScope.launch { live(message) }
                }
                2 -> serverChange(deletes = false)
                3 -> serverChange(deletes = true)
                4 -> changes += launch { refresh() }
                10, 11 -> {
                    api.lostResponse = random.nextInt(4) == 0
                    val sending = launch { messages.send(channel, "own $it") }
                    // The screen goes at any point of it, also between the write and the request for a worker.
                    if (random.nextBoolean()) backgroundScope.launch { delay(random.nextLong(40)); sending.cancel() }
                    advanceTimeBy(random.nextLong(100))
                    val own = api.server.lastOrNull { message -> message.authorId == ME }
                    if (own != null && random.nextBoolean()) backgroundScope.launch { live(own) }
                }
                13 -> stored().filter { it.status == MessageStatus.FAILED }.randomOrNull(random)?.let { failed ->
                    val retrying = launch { messages.retry(failed.authorId, failed.clientMsgId) }
                    if (random.nextBoolean()) backgroundScope.launch { delay(random.nextLong(40)); retrying.cancel() }
                }
                14 -> pass?.cancel()
                12 -> access = !access
                5 -> changes += launch { runCatching { messages.loadOlder(channel) } }
                9 -> changes += launch { runCatching { messages.catchUpAll() } }
                6, 7 -> stored().filter { it.authorId == ME.toString() && !it.deleted }.randomOrNull(random)?.let { mine ->
                    changes += launch {
                        if (random.nextBoolean()) messages.edit(mine.authorId, mine.clientMsgId, "mine $it") else messages.delete(mine.authorId, mine.clientMsgId)
                    }
                }
                else -> changes.randomOrNull(random)?.cancel()
            }
            advanceTimeBy(random.nextLong(200))
            // One look at Room: it changes between two.
            val rows = stored()
            val confirmed = rows.filter { row -> row.seq != null }
            // Only the user's own may stand apart from the run: it is sent, and the hole beside it is known.
            // Older pages join whatever is lowest, so the run can go on below it.
            for ((below, above) in confirmed.zipWithNext()) {
                val joined = above.seq == below.seq!! + 1 || ME.toString() in setOf(below.authorId, above.authorId)
                assertTrue("a hole between ${below.seq} and ${above.seq}", joined)
            }
        }
        down = false
        access = true
        refusing = false
        // The longest pause of the question about a closed channel, for which its messages wait.
        advanceTimeBy(605_000)
        for (failed in stored().filter { it.status == MessageStatus.FAILED }) messages.retry(failed.authorId, failed.clientMsgId)
        advanceTimeBy(5_000)
        assertTrue("nothing waits without a worker", stored().all { it.status == MessageStatus.SENT })
        for ((body, requests) in api.createRequests.groupBy { it.body }) assertEquals("$body once", 1, requests.map { it.clientMsgId }.distinct().size)
        if (!read) messages.refreshLatest(channel)
        assertTrue("a channel that was read takes live messages", dao.history(channel) != null)
        val ending = random.nextInt(3)
        if (ending == 2) {
            // One more is lost, and the refusal of its read arrives after the channel is listed again.
            api.server += serverMessage(newest() + 1)
            access = false
            launch { runCatching { messages.catchUpAll() } }
            advanceTimeBy(random.nextLong(600))
            access = true
        } else if (ending == 1) {
            // One message whose event arrives shows everything lost before it.
            api.server += serverMessage(newest() + 1)
            live(api.server.last())
        } else {
            // One more is lost, and the catch-up of the reconnect fails beside a read from before it.
            repeat(random.nextInt(3)) { launch { runCatching { messages.refreshLatest(channel) } } }
            advanceTimeBy(random.nextLong(500))
            api.server += serverMessage(newest() + 1)
            val failure = api.listFailureFor
            api.listFailureFor = { after, _, _ -> IOException("timeout").takeIf { after != null } }
            runCatching { messages.catchUpAll() }
            // Until those reads have ended, so that none of them is followed by a repair at once.
            advanceTimeBy(700)
            api.listFailureFor = failure
        }
        changes.forEach { it.join() }
        advanceTimeBy(200_000)
        assertEquals("the end arrives by itself", newest(), seqs().last())
        assertEquals("in one run", newest(), MessageRepository.syncedSeq(seqs().filterNotNull()))
        if (seqs().first()!! > 1) assertTrue("older ones are known of", messages.observeHasMoreBefore(channel).first())
        val server = api.server.associateBy { it.seq.toLong() }
        for (row in stored()) {
            // Nobody reacts here: known as none, or not known after a send that was repeated.
            assertTrue("message ${row.seq}", row.reactionsJson in setOf(null, "[]"))
            assertEquals("message ${row.seq}", messages.entityFromWire(server.getValue(row.seq!!)), row.copy(reactionsJson = null))
        }
    }

    @Test
    fun whateverRacesTheFeedEndsAsTheServerHasIt() {
        for (seed in 1..SEEDS) {
            try {
                FeedRacesTest().raceAtRandom(Random(seed))
            } catch (failure: Throwable) {
                throw AssertionError("seed $seed: ${failure.message}", failure)
            }
        }
    }
}
