package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.ChannelHistoryEntity
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.ConnectionState
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.time.OffsetDateTime
import java.util.UUID

/** Stored rows that were edited or deleted unheard are read again once the reader comes to them (UL-833). */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedStaleRowsTest {
    private val tokens = signedInStore()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val api = FakeMessagesApi(pageSize = 50)
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val dao = FakeMessageDao()
    private val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1L }, tokens.signIns)
    private val conversations = ConversationRepository(
        FakeConversationDao(), SessionApi(FakeChannelsApi()), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
    )
    private val channel = CHANNEL.toString()
    private val realtime = FakeRealtime(onState = messages::noteConnection)

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** [count] messages that an earlier process has stored; what changes on the server now was not heard here. */
    private suspend fun storedEarlier(count: Int) {
        api.seed(count)
        dao.upsertWithHistory(api.server.map(messages::entityFromWire), ChannelHistoryEntity(channel, false))
    }

    /** The feed, opened at the newest message; what the opening asked for is not in [asked]. */
    private suspend fun TestScope.opened(): FeedViewModel {
        workspaces.refresh()
        val viewModel = FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1L })
        viewModel.open(channel)
        viewModel.noteShown()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        return viewModel
    }

    /** Every request as `after/before/around`; the newest page is `null/null/null`. */
    private val asked get() = api.listArgs.map { (after, before, around) -> "$after/$before/$around" }

    private fun around(seq: Long) = "null/null/$seq"

    private fun change(seq: Long, deleted: Boolean = false) {
        val index = api.server.indexOfFirst { it.seq == "$seq" }
        val row = api.server[index]
        val at = OffsetDateTime.parse("2026-12-10T10:00:00Z")
        api.server[index] = if (deleted) {
            row.copy(body = "", version = row.version + 1, deletedAt = at)
        } else {
            row.copy(body = "${row.body} edited", version = row.version + 1, editedAt = at)
        }
    }

    private fun FeedViewModel.item(seq: Long) = items.value.orEmpty().first { it.seq == seq }

    private fun FeedViewModel.scrollTo(seqs: LongRange) = noteVisibleSeqs(seqs.toSet())

    private fun reconnect() {
        realtime.state.value = ConnectionState.RECONNECTING
        realtime.state.value = ConnectionState.CONNECTED
    }

    private fun checked(seq: Long) = messages.unverifiedAt(channel, listOf(seq)) == null

    @Test
    fun storedRowsAreReadAgainWhenTheReaderComesToThemAndOnlyOnce() = runTest {
        storedEarlier(300)
        change(120)
        change(130, deleted = true)
        // Not in the answer, which does not make it a deleted one.
        api.server.removeAll { it.seq == "125" }
        val viewModel = opened()
        viewModel.scrollTo(290L..300L)
        advanceUntilIdle()
        assertEquals("the newest page is the check of its rows", listOf("null/null/null"), asked)
        assertEquals("m120", viewModel.item(120).body)
        val seqs = viewModel.items.value.orEmpty().map { it.seq }
        val place = listOf(viewModel.jumpToken.value, viewModel.ownSendToken.value)
        api.listArgs.clear()

        viewModel.scrollTo(118L..131L)
        advanceUntilIdle()

        assertEquals(listOf(around(118)), asked)
        assertEquals("m120 edited", viewModel.item(120).body)
        assertTrue(viewModel.item(130).deleted)
        assertEquals("", viewModel.item(130).body)
        assertEquals("m125", viewModel.item(125).body)
        assertFalse(viewModel.item(125).deleted)
        assertEquals(seqs, viewModel.items.value.orEmpty().map { it.seq })
        assertEquals("the list is not moved", place, listOf(viewModel.jumpToken.value, viewModel.ownSendToken.value))
        assertFalse(viewModel.refreshing.value || viewModel.syncFailed.value)

        viewModel.scrollTo(290L..300L)
        advanceUntilIdle()
        viewModel.scrollTo(110L..140L)
        advanceUntilIdle()
        assertEquals("once", 1, asked.size)
    }

    /** Nothing is asked for a row twice, not even when the server has nothing at its place. */
    @Test
    fun aRowTheServerDoesNotHaveIsNoLoop() = runTest {
        storedEarlier(300)
        api.server.removeAll { it.seq.toLong() < 100 }
        val viewModel = opened()
        api.listArgs.clear()

        viewModel.scrollTo(20L..30L)
        testScheduler.advanceTimeBy(30_000)
        val requests = asked
        val body = viewModel.item(20).body
        // Before the assertions: a loop would keep the test from ending.
        viewModel.viewModelScope.cancel()

        assertEquals(listOf(around(20)), requests)
        assertEquals("m20", body)
    }

    @Test
    fun theOldestRowUnderTheUnreadBarCountsAsOnScreen() = runTest {
        storedEarlier(300)
        val viewModel = opened()
        api.listArgs.clear()

        viewModel.noteVisibleSeqs(emptySet(), first = 100)
        advanceUntilIdle()

        assertEquals(listOf(around(100)), asked)
    }

    @Test
    fun aFlingAsksForItsLastPlaceOnly() = runTest {
        storedEarlier(1_000)
        val viewModel = opened()
        api.listArgs.clear()

        for (top in 900L downTo 180L step 80) {
            viewModel.scrollTo(top..top + 10)
            testScheduler.advanceTimeBy(29)
        }
        testScheduler.advanceTimeBy(100)
        assertTrue("$asked", asked.isEmpty())
        advanceUntilIdle()

        assertEquals(listOf(around(180)), asked)
    }

    @Test
    fun oneRequestAtATimeAndTheNewestPlaceNext() = runTest {
        storedEarlier(1_000)
        val viewModel = opened()
        api.listArgs.clear()
        val release = CompletableDeferred<Unit>()
        api.beforeList = { _, _, _ -> release.await() }

        viewModel.scrollTo(700L..710L)
        advanceUntilIdle()
        viewModel.scrollTo(500L..510L)
        advanceUntilIdle()
        viewModel.scrollTo(300L..310L)
        advanceUntilIdle()
        assertEquals(listOf(around(700)), asked)
        release.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf(around(700), around(300)), asked)
    }

    @Test
    fun aLiveEditThatCameWhileThePageWasOutStays() = runTest {
        storedEarlier(300)
        change(120)
        val viewModel = opened()
        val release = CompletableDeferred<Unit>()
        api.afterList = { release.await() }
        viewModel.scrollTo(115L..125L)
        advanceUntilIdle()
        change(120)
        messages.receiveLive(LiveMessageKind.UPDATED, api.server.first { it.seq == "120" })
        change(122, deleted = true)
        messages.receiveLive(LiveMessageKind.DELETED, api.server.first { it.seq == "122" })

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals("m120 edited edited", viewModel.item(120).body)
        assertTrue(viewModel.item(122).deleted)
    }

    /** Events and answers to an own send are the server's copies already. */
    @Test
    fun newMessagesOnScreenAreNotAskedFor() = runTest {
        storedEarlier(100)
        val viewModel = opened()
        api.listArgs.clear()
        val live = serverMessage(101)
        api.server += live

        messages.receiveLive(LiveMessageKind.NEW, live)
        messages.send(channel, "mine")
        messages.drain(channel)
        viewModel.scrollTo(95L..102L)
        advanceUntilIdle()

        assertEquals(102L, viewModel.items.value.orEmpty().last().seq)
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun anAnswerForAnotherVisitChangesNothing() = runTest {
        val ends = listOf<suspend (FeedViewModel) -> Unit>(
            { messages.removeChannels(listOf(channel)) },
            { messages.onSignOut() },
            { it.open(UUID.randomUUID().toString()) },
        )
        for ((index, end) in ends.withIndex()) {
            api.server.clear()
            api.afterList = null
            storedEarlier(300)
            // Closed since a removal.
            messages.refreshLatest(channel)
            reconnect()
            val viewModel = opened()
            change(130, deleted = true)
            api.listArgs.clear()
            val release = CompletableDeferred<Unit>()
            api.afterList = { release.await() }
            viewModel.scrollTo(125L..135L)
            testScheduler.advanceTimeBy(1_000)
            assertEquals("end $index", listOf(around(125)), asked)

            end(viewModel)
            val stored = dao.messages.value
            release.complete(Unit)
            testScheduler.advanceTimeBy(1_000)

            assertEquals("end $index", stored, dao.messages.value)
            assertFalse("end $index", checked(130))
            viewModel.viewModelScope.cancel()
        }
    }

    @Test
    fun aFailureShowsNothingAndIsRepeatedWhileTheRowsAreOnScreen() = runTest {
        storedEarlier(300)
        change(130, deleted = true)
        val viewModel = opened()
        api.listArgs.clear()
        val times = mutableListOf<Long>()
        val start = testScheduler.currentTime
        api.listFailureFor = { _, _, _ ->
            times += testScheduler.currentTime - start
            if (times.size <= 3) IOException("offline") else null
        }

        viewModel.scrollTo(125L..135L)
        testScheduler.advanceTimeBy(5_000)
        assertFalse(viewModel.syncFailed.value || viewModel.refreshing.value)
        assertEquals("m130", viewModel.item(130).body)
        assertEquals(300, viewModel.items.value?.size)
        advanceUntilIdle()

        assertEquals(listOf(300L, 2_300L, 6_300L, 14_300L), times)
        assertTrue(viewModel.item(130).deleted)
    }

    @Test
    fun aFailureIsNotRepeatedForRowsThatHaveLeftTheScreen() = runTest {
        storedEarlier(300)
        val viewModel = opened()
        api.listArgs.clear()
        api.listFailure = { IOException("offline") }
        viewModel.scrollTo(125L..135L)
        testScheduler.advanceTimeBy(1_000)

        viewModel.scrollTo(290L..300L)
        testScheduler.advanceTimeBy(300_000)

        // Before the assertion: a request that goes on would keep the test from ending.
        viewModel.viewModelScope.cancel()
        assertEquals(listOf(around(125)), asked)
    }

    /** The long pause belongs to the place that failed; scrolling on is still no way to ask without one. */
    @Test
    fun anotherPlaceDoesNotWaitForTheLongPauseOfTheLastOne() = runTest {
        storedEarlier(1_000)
        val viewModel = opened()
        api.listArgs.clear()
        val times = mutableListOf<Long>()
        api.listFailureFor = { _, _, _ -> IOException("offline").also { times += testScheduler.currentTime } }
        viewModel.scrollTo(125L..135L)
        testScheduler.advanceTimeBy(70_000)
        val moved = testScheduler.currentTime
        val before = times.size

        // The next pause of the first place would end at 122.3 s.
        viewModel.scrollTo(325L..335L)
        testScheduler.advanceTimeBy(2_400)
        val soon = asked.last()
        for (step in 1..50) {
            viewModel.scrollTo(400L + step..410L + step)
            testScheduler.advanceTimeBy(400)
        }
        val gaps = times.filter { it >= moved }.zipWithNext { a, b -> b - a }
        viewModel.viewModelScope.cancel()

        assertEquals(6, before)
        assertEquals(around(325), soon)
        assertTrue("$gaps", gaps.size > 3 && gaps.all { it >= 2_300 })
    }

    @Test
    fun nothingIsAskedWhileNoScreenShowsTheFeed() = runTest {
        storedEarlier(300)
        val viewModel = opened()
        api.listArgs.clear()

        viewModel.noteHidden()
        viewModel.scrollTo(125L..135L)
        testScheduler.advanceTimeBy(60_000)
        assertEquals(emptyList<String>(), asked)

        viewModel.noteShown()
        advanceUntilIdle()
        assertEquals(listOf(around(125)), asked)
    }

    @Test
    fun aFailureEndsWithTheScreenAndTheNextOneAsksOnlyForItsRows() = runTest {
        storedEarlier(300)
        change(130, deleted = true)
        val viewModel = opened()
        api.listArgs.clear()
        api.listFailure = { IOException("offline") }
        viewModel.scrollTo(125L..135L)
        testScheduler.advanceTimeBy(1_000)

        viewModel.noteHidden()
        testScheduler.advanceTimeBy(300_000)
        assertEquals(1, asked.size)
        api.listFailure = null
        viewModel.noteShown()
        advanceUntilIdle()

        assertTrue(viewModel.item(130).deleted)
        assertEquals("not the whole run", listOf(around(125), around(125)), asked)
    }

    @Test
    fun withoutAConnectionNothingIsAskedAndTheReconnectReadsTheRowsOnce() = runTest {
        storedEarlier(300)
        change(130, deleted = true)
        val viewModel = opened()
        realtime.state.value = ConnectionState.RECONNECTING
        api.listArgs.clear()
        viewModel.scrollTo(125L..135L)
        testScheduler.advanceTimeBy(60_000)
        assertEquals(emptyList<String>(), asked)
        assertEquals("m130", viewModel.item(130).body)

        realtime.state.value = ConnectionState.CONNECTED
        advanceUntilIdle()

        assertTrue(viewModel.item(130).deleted)
        // The run in pages from the reader's place, and nothing beside it.
        assertEquals(listOf(around(125), "174/null/null", "null/75/null", "274/null/null"), asked)
    }

    @Test
    fun aPageThatWasOutAcrossADropDoesNotCountAsChecked() = runTest {
        storedEarlier(300)
        val viewModel = opened()
        api.listArgs.clear()
        val release = CompletableDeferred<Unit>()
        val answers = ArrayDeque(listOf(release))
        api.afterList = { answers.removeFirstOrNull()?.await() }
        viewModel.scrollTo(125L..135L)
        advanceUntilIdle()
        assertTrue("the page is out", answers.isEmpty())
        change(130, deleted = true)

        realtime.state.value = ConnectionState.RECONNECTING
        release.complete(Unit)
        advanceUntilIdle()
        assertFalse(viewModel.item(130).deleted)
        realtime.state.value = ConnectionState.CONNECTED
        advanceUntilIdle()

        assertTrue(viewModel.item(130).deleted)
        assertEquals("before the drop, and once after it", 2, asked.count { it == around(125) })
    }

    /** The feed at the newest end of a run longer than a reconnect reads again. */
    @Test
    fun rowsBeyondTheReconnectsReachAreReadWhenTheReaderComesToThem() = runTest {
        storedEarlier(1_500)
        val viewModel = opened()
        viewModel.scrollTo(1_490L..1_500L)
        advanceUntilIdle()
        api.listArgs.clear()
        change(100)
        change(110, deleted = true)

        reconnect()
        advanceUntilIdle()
        val reconnected = asked
        assertTrue("$reconnected", reconnected.size in 2..10)
        assertEquals("m100", viewModel.item(100).body)
        viewModel.scrollTo(100L..110L)
        advanceUntilIdle()

        assertEquals("m100 edited", viewModel.item(100).body)
        assertTrue(viewModel.item(110).deleted)
        assertEquals(reconnected + around(100), asked)
        assertEquals("no page twice", asked.distinct(), asked)
    }

    /** The reader does not wait where the reconnect's own re-read begins: that one goes first. */
    @Test
    fun theReconnectsRereadIsNotDoubledWhileItRuns() = runTest {
        storedEarlier(300)
        val viewModel = opened()
        viewModel.scrollTo(290L..300L)
        advanceUntilIdle()
        api.listArgs.clear()
        val release = CompletableDeferred<Unit>()
        api.beforeList = { _, _, _ -> release.await() }
        reconnect()
        viewModel.scrollTo(30L..40L)
        testScheduler.advanceTimeBy(5_000)
        assertEquals(1, asked.size)

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals("$asked", 0, asked.count { it == around(30) })
        assertTrue(checked(30))
    }

    @Test
    fun aDetachedWindowBeyondTheReconnectsReachIsCorrectedToo() = runTest {
        api.seed(3_000)
        val viewModel = opened()
        viewModel.jumpTo(1_500)
        advanceUntilIdle()
        repeat(14) {
            viewModel.loadOlder()
            advanceUntilIdle()
        }
        val first = viewModel.items.value.orEmpty().first().seq!!
        assertTrue(viewModel.windowActive.value)
        viewModel.scrollTo(1_500L..1_510L)
        advanceUntilIdle()
        api.listArgs.clear()
        // Its own pages were read on this connection: they are checked already.
        viewModel.scrollTo(first..first + 10)
        advanceUntilIdle()
        assertEquals(emptyList<String>(), asked)

        viewModel.scrollTo(1_500L..1_510L)
        change(first + 5, deleted = true)
        reconnect()
        advanceUntilIdle()
        assertFalse("beyond its reach", viewModel.item(first + 5).deleted)
        val reached = asked
        viewModel.scrollTo(first..first + 10)
        advanceUntilIdle()

        assertEquals(reached + around(first), asked)
        assertTrue(viewModel.windowActive.value)
        assertTrue(viewModel.item(first + 5).deleted)
    }

    /** A window's page says nothing about Room's copies of the same rows until Room has it as well. */
    @Test
    fun aWindowOverRoomsRowsCorrectsBoth() = runTest {
        storedEarlier(300)
        // Room's run begins at 200; the window will overlap it without reaching the live end.
        dao.messages.value = dao.messages.value.filter { it.seq!! in 200L..260L }
        api.listFailureFor = { after, before, around -> if (after == null && before == null && around == null) IOException("offline") else null }
        val viewModel = opened()
        change(210, deleted = true)
        api.listArgs.clear()

        viewModel.jumpTo(180)
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)

        assertTrue(viewModel.item(210).deleted)
        assertTrue(messages.observeConfirmed(channel).first().first { it.seq == 210L }.deleted)
        assertTrue(checked(210))
    }

    /** A lost event drops no connection and moves nothing on screen: the feed must hear of it otherwise. */
    @Test
    fun aLostEventIsMadeUpForWhereTheReaderStands() = runTest {
        storedEarlier(300)
        val viewModel = opened()
        viewModel.scrollTo(290L..300L)
        advanceUntilIdle()
        api.listArgs.clear()
        change(295, deleted = true)

        messages.doubt(UUID.randomUUID().toString())
        advanceUntilIdle()
        assertEquals("another channel", emptyList<String>(), asked)
        messages.doubt(channel)
        testScheduler.advanceTimeBy(1_000)

        assertTrue(viewModel.item(295).deleted)
        assertEquals(listOf(around(290)), asked)
    }

    @Test
    fun anAnswerFromBeforeALostEventDoesNotCount() = runTest {
        storedEarlier(300)
        val viewModel = opened()
        api.listArgs.clear()
        val release = CompletableDeferred<Unit>()
        val answers = ArrayDeque(listOf(release))
        api.afterList = { answers.removeFirstOrNull()?.await() }
        viewModel.scrollTo(125L..135L)
        testScheduler.advanceTimeBy(1_000)
        assertTrue("the page is out", answers.isEmpty())
        change(130, deleted = true)
        messages.doubt(channel)

        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.item(130).deleted)
        assertEquals(listOf(around(125), around(125)), asked)
    }

    @Test
    fun aStreamOfLostEventsIsNoRequestLoop() = runTest {
        storedEarlier(300)
        val viewModel = opened()
        viewModel.scrollTo(290L..300L)
        advanceUntilIdle()
        api.listArgs.clear()

        repeat(300) {
            messages.doubt(channel)
            testScheduler.advanceTimeBy(200)
        }
        val stream = asked.size
        advanceUntilIdle()

        // At once, then after 2, 4, 8, 16 and 32 seconds.
        assertTrue("$stream", stream in 3..6)
        assertTrue(checked(290))
        api.listArgs.clear()
        messages.doubt(channel)
        testScheduler.advanceTimeBy(1_000)
        assertEquals("quiet again, so at once", listOf(around(290)), asked)
    }

    @Test
    fun aRereadThatKeepsFailingElsewhereDoesNotHoldBackTheRowsOnScreen() = runTest {
        storedEarlier(300)
        val viewModel = opened()
        viewModel.scrollTo(290L..300L)
        advanceUntilIdle()
        api.listArgs.clear()
        change(105, deleted = true)
        change(20, deleted = true)
        var failing = true
        api.listFailureFor = { _, _, around -> if (failing && around == "290") IOException("offline") else null }
        reconnect()
        testScheduler.advanceTimeBy(1_000)
        val own = asked

        viewModel.scrollTo(100L..110L)
        testScheduler.advanceTimeBy(500)
        val soon = asked
        val deleted = viewModel.item(105).deleted
        failing = false
        advanceUntilIdle()

        assertEquals("the rows it asks for itself are not asked for twice", listOf(around(290)), own)
        assertEquals(listOf(around(290), around(100)), soon)
        assertTrue(deleted)
        assertTrue(viewModel.item(20).deleted)
        // 50..149 are here already.
        assertEquals(soon + listOf(around(290), "null/240/null", "null/50/null"), asked)
    }
}
