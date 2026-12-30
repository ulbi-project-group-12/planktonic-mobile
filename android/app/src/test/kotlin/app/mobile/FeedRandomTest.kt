package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.ChannelMarkRead200Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.IOException
import java.time.OffsetDateTime
import kotlin.random.Random

/**
 * Random orders of messages, edits, deletions, lost connections, failed reads and what a reader does (UL-893).
 * Whatever the order, the feed ends as the server has it, shows no gap on the way and marks nothing unseen as read.
 * A failure names its seed, which repeats it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class FeedRandomTest {
    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    @Test
    fun aFeedEndsAsTheServerHasIt() = holds(sends = false)

    @Test
    fun aFeedWithOwnMessagesEndsAsTheServerHasIt() = holds(sends = true)

    private fun holds(sends: Boolean) {
        val failed = (1..SEEDS).associateWith { problemsOf(it, sends) }.filterValues { it.isNotEmpty() }
        assertEquals(emptyMap<Int, Set<String>>(), failed)
    }

    private fun problemsOf(seed: Int, sends: Boolean): Set<String> {
        val problems = mutableSetOf<String>()
        runTest {
            Dispatchers.setMain(StandardTestDispatcher(testScheduler))
            val world = World(this, Random(seed), sends, problems)
            try {
                world.start()
                repeat(STEPS) { world.step(it) }
                world.settle()
            } finally {
                world.close()
            }
        }
        return problems
    }

    private class World(
        private val test: TestScope,
        private val random: Random,
        private val sends: Boolean,
        private val problems: MutableSet<String>,
    ) {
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
        private val scheduler = FakeSendScheduler()
        private val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, scheduler, Clock { 1L }, tokens.signIns)
        private val channelsApi = FakeChannelsApi()
        private val readApi = FakeReadStateApi()
        private val conversations = ConversationRepository(FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(readApi), tokens.signIns, closed = messages.closedChannels)
        private val channel = CHANNEL.toString()
        private val job = SupervisorJob()
        private val scope = CoroutineScope(job + StandardTestDispatcher(test.testScheduler))
        private val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, random = random)
        private val realtime = FakeRealtime(ConnectionState.CONNECTED, sync::onState)
        private val viewModel = FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1L })

        /** Reads are slow and fail at times. */
        private var unreliable = true
        private var readTo = 0L
        private val seen = mutableSetOf<Long>()

        /** What the server sends on this connection. Null once the server's side of it is gone. */
        private var events: Channel<Pair<String, MessagesList200ResponseMessagesInner>>? = null
        private var connection: Job? = null

        private fun end() = api.server.maxOf { it.seq.toLong() }

        private fun unread() = api.server.count { it.seq.toLong() > readTo && it.authorId != ME && it.deletedAt == null }

        suspend fun start() {
            workspaces.refresh()
            api.seed(random.nextInt(20, 180))
            readTo = if (random.nextBoolean()) end() else random.nextLong(0, end() + 1)
            channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "$readTo", unreadCount = unread())) }
            readApi.answer = { id, seq ->
                val to = seq.toLong()
                api.server
                    .filter { it.seq.toLong() in (readTo + 1)..to && it.authorId != ME && it.deletedAt == null }
                    .firstOrNull { it.seq.toLong() !in seen }
                    ?.let { problems += "marked read unseen: ${it.seq} by $to" }
                readTo = maxOf(readTo, to)
                ChannelMarkRead200Response(channelId = id, lastReadSeq = "$readTo", mentionCount = 0, unreadCount = unread())
            }
            conversations.refresh("team")
            api.beforeList = { _, before, _ ->
                delay(if (unreliable) random.nextLong(0, 900) else 5)
                if (unreliable && before == null && random.nextInt(100) < 25) throw IOException("timeout")
            }
            api.afterList = { if (unreliable) delay(random.nextLong(0, 900)) }
            scheduler.onSchedule = {
                scope.launch {
                    delay(random.nextLong(0, 1_500))
                    messages.drain(channel)
                }
            }
            connect(first = true)
            test.backgroundScope.launch {
                // An own message may show ahead of others that are not here yet.
                viewModel.items.collect { items -> if (!sends) checkGaps("at ${test.currentTime}", items.orEmpty().mapNotNull { it.seq }) }
            }
            viewModel.open(channel)
            viewModel.noteShown()
            viewModel.setReadingActive(true)
            test.advanceTimeBy(random.nextLong(0, 2_000))
        }

        fun close() {
            viewModel.viewModelScope.cancel()
            job.cancel()
        }

        /** As the client does: the catch-up runs beside the events, and the connection counts as up after it. */
        private fun connect(first: Boolean = false) {
            val queue = Channel<Pair<String, MessagesList200ResponseMessagesInner>>(Channel.UNLIMITED)
            events = queue
            connection = scope.launch {
                if (!first) {
                    realtime.state.value = ConnectionState.SYNCING
                    launch {
                        runCatching { sync.onConnected() }
                        if (connection?.isActive == true && realtime.state.value == ConnectionState.SYNCING) realtime.state.value = ConnectionState.CONNECTED
                    }
                }
                for ((name, message) in queue) runCatching { sync.onEvent(name, payload(message)) }
            }
        }

        private fun disconnect() {
            // The server's side is gone a little before the client sees it.
            events = null
            if (random.nextBoolean()) {
                repeat(random.nextInt(0, 70)) { api.server += serverMessage(end() + 1) }
                test.advanceTimeBy(random.nextLong(0, 1_500))
            }
            connection?.cancel()
            realtime.state.value = ConnectionState.RECONNECTING
            if (random.nextInt(4) > 0) test.runCurrent()
        }

        private fun payload(message: MessagesList200ResponseMessagesInner) = buildJsonObject {
            put("message", Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), message))
        }

        private fun arrive() {
            val message = serverMessage(end() + 1)
            api.server += message
            events?.trySend("message:new" to message)
        }

        private fun change(name: String, change: (MessagesList200ResponseMessagesInner) -> MessagesList200ResponseMessagesInner) {
            val index = random.nextInt(maxOf(0, api.server.size - 120), api.server.size)
            val old = api.server[index]
            if (old.deletedAt != null) return
            api.server[index] = change(old.copy(version = old.version + 1))
            events?.trySend(name to api.server[index])
        }

        private fun look() {
            val seqs = viewModel.items.value.orEmpty().mapNotNull { it.seq }
            if (seqs.isEmpty()) return
            val from = if (random.nextInt(3) == 0) maxOf(0, seqs.size - 10) else random.nextInt(seqs.size)
            val visible = seqs.subList(from, minOf(seqs.size, from + 10)).toSet()
            if (!viewModel.navigationLoading.value) seen += visible
            viewModel.noteVisibleSeqs(visible)
        }

        /** Removed from the channel and added again, or only opened again. */
        private suspend fun reopen() {
            if (random.nextBoolean()) sync.onEvent("channel:removed", buildJsonObject { put("channelIds", JsonArray(listOf(JsonPrimitive(channel)))) })
            if (random.nextBoolean()) test.runCurrent()
            viewModel.open(channel)
        }

        suspend fun step(number: Int) {
            when (random.nextInt(17)) {
                0, 1, 2 -> repeat(if (random.nextInt(3) == 0) random.nextInt(1, 90) else 1) { arrive() }
                3, 4 -> change("message:updated") { it.copy(body = it.body + "e", editedAt = LATER) }
                5 -> change("message:deleted") { it.copy(body = "", deletedAt = LATER) }
                6, 7 -> if (realtime.state.value == ConnectionState.RECONNECTING) connect() else disconnect()
                8 -> if (realtime.state.value == ConnectionState.RECONNECTING) connect()
                9, 10 -> look()
                11 -> viewModel.jumpTo(random.nextLong(1, end() + 1))
                12 -> if (random.nextBoolean()) viewModel.jumpToLatest() else viewModel.refresh()
                13 -> viewModel.loadNewer()
                14 -> viewModel.loadOlder()
                15 -> if (sends) viewModel.send("own $number")
                16 -> if (random.nextInt(4) == 0) reopen()
            }
            when (random.nextInt(4)) {
                0 -> Unit
                1 -> test.runCurrent()
                else -> test.advanceTimeBy(random.nextLong(0, 3_000))
            }
        }

        /** The network is good again: everything must come right, first without the reader. */
        suspend fun settle() {
            unreliable = false
            if (realtime.state.value == ConnectionState.RECONNECTING) connect()
            test.advanceTimeBy(700_000)
            if (sends) {
                messages.drain(channel)
                test.advanceTimeBy(100_000)
            }
            checkFeed("settled")
            if (messages.behind.value.isNotEmpty()) problems += "still behind"
            val room = dao.messages.value.mapNotNull { it.seq }.sorted()
            // Room is empty for a channel that was removed and not read since.
            if (dao.history.value.isNotEmpty()) {
                checkGaps("room", room)
                if (room.lastOrNull() != end()) problems += "room ends at ${room.lastOrNull()} of ${end()}"
            }

            viewModel.refresh()
            test.advanceTimeBy(2_000)
            if (viewModel.syncFailed.value) problems += "error after a good read"
            var pages = 0
            while (viewModel.hasMoreAfter.value && pages++ < 200) {
                viewModel.loadNewer()
                test.advanceTimeBy(1_000)
            }
            test.advanceTimeBy(5_000)
            checkFeed("bottom")
            val last = viewModel.items.value.orEmpty().mapNotNull { it.seq }.takeLast(8).toSet()
            seen += last
            viewModel.noteVisibleSeqs(last)
            test.advanceTimeBy(5_000)
            if (viewModel.newBelowCount.value != 0) problems += "${viewModel.newBelowCount.value} new below at the end"
        }

        private fun checkFeed(where: String) {
            val items = viewModel.items.value.orEmpty().filter { it.seq != null }
            checkGaps(where, items.mapNotNull { it.seq })
            val server = api.server.associateBy { it.seq.toLong() }
            val stale = items.filter { it.body != server[it.seq]?.body || it.deleted != (server[it.seq]?.deletedAt != null) }
            if (stale.isNotEmpty()) problems += "$where: old copies of ${stale.map { it.seq }}"
            if (items.lastOrNull()?.seq != end() && !viewModel.hasMoreAfter.value) problems += "$where: ends at ${items.lastOrNull()?.seq} of ${end()}"
        }

        private fun checkGaps(where: String, seqs: List<Long>) {
            seqs.zipWithNext().firstOrNull { (a, b) -> b != a + 1 }?.let { problems += "$where: gap $it" }
        }
    }

    private companion object {
        const val SEEDS = 40
        const val STEPS = 60
        val LATER: OffsetDateTime = OffsetDateTime.parse("2026-12-03T10:00:00Z")
    }
}
