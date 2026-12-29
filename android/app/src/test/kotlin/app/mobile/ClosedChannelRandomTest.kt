package app.mobile

import android.app.Application
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.api.apis.MessagesApi
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesList200Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.MessageRepository
import app.mobile.chats.PendingRemovals
import app.mobile.data.Clock
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.UUID
import kotlin.random.Random

/**
 * Losing channels and coming back (UL-1055) in random order over the real Room, against a model that knows only which request was asked when
 * and how it ended: late answers, 429, no network, removals, leaving the process and accounts.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ClosedChannelRandomTest {
    @After fun reset() = Dispatchers.resetMain()

    private class World(val test: TestScope, val random: Random, count: Int) {
        val ids = (1..count).map { idOf("channel $it") }
        val dispatcher: CoroutineDispatcher = StandardTestDispatcher(test.testScheduler)
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .allowMainThreadQueries().setQueryCoroutineContext(dispatcher).build()
        val tokens = signedInStore()
        val preferences = FakePreferences()

        // The server.
        val readable = ids.toMutableSet()
        val fake = FakeMessagesApi(pageSize = 20).apply { ids.forEach { id -> server += (1L..3L).map { serverMessage(it).copy(id = idOf("$id $it"), channelId = id, body = "$id $it") } } }
        var trouble: (() -> Throwable)? = null
        var isSlow = true
        var lists = 0
        var questions = 0

        /** The model: when the newest refusal and the newest good read of each channel that were answered had been asked for. */
        var clock = 0
        val refusedAt = mutableMapOf<UUID, Int>()
        val readAt = mutableMapOf<UUID, Int>()

        /** When the newest word that a channel is gone was asked for, or came by itself: only that may take what was written before it. */
        val lostAt = mutableMapOf<UUID, Int>()

        private suspend fun <T> answer(channelId: UUID, isRead: Boolean = true, isQuestion: Boolean = false, block: suspend () -> T): T {
            val at = ++clock
            val signIn = tokens.signIns.current
            val app = process
            val failure = trouble?.invoke() ?: if (channelId in readable) null else noChannel()
            val isRefusal = trouble == null && failure != null
            val result = if (failure == null) block() else null
            if (isSlow) delay(random.nextLong(0, 4_000))
            // Of another sign-in, or of a process that has ended.
            if (signIn == tokens.signIns.current && app === process) {
                if (isRefusal && at >= (readAt[channelId] ?: 0)) refusedAt.merge(channelId, at, ::maxOf)
                if (isRefusal && isQuestion) lostAt.merge(channelId, at, ::maxOf)
                if (failure == null && isRead && at > (refusedAt[channelId] ?: 0)) readAt.merge(channelId, at, ::maxOf)
            }
            if (failure != null) throw failure
            @Suppress("UNCHECKED_CAST")
            return result as T
        }

        val api = object : MessagesApi by fake {
            override suspend fun messagesList(channelId: UUID, afterSeq: String?, beforeSeq: String?, aroundSeq: String?, aroundMessageId: UUID?, limit: String?): MessagesList200Response {
                if (limit == "1") questions++
                return answer(channelId, isQuestion = limit == "1") { fake.messagesList(channelId, afterSeq, beforeSeq, aroundSeq, aroundMessageId, limit) }
            }

            override suspend fun messagesCreate(channelId: UUID, messagesCreateRequest: MessagesCreateRequest): MessagesList200ResponseMessagesInner =
                answer(channelId, isRead = false) { fake.messagesCreate(channelId, messagesCreateRequest) }
        }
        val channelsApi = FakeChannelsApi().apply {
            channels = {
                lists++
                val now = ids.filter { it in readable }.map { channel("c${ids.indexOf(it)}").copy(id = it) }
                trouble?.let { throw it() }
                if (isSlow) delay(random.nextLong(0, 4_000))
                now
            }
        }
        val workspaceApi = FakeWorkspaceApi().apply {
            list = { listOf(workspace("team")) }
            projects = { listOf(project("CORE")) }
        }

        lateinit var process: App

        inner class App {
            val scope = CoroutineScope(SupervisorJob() + dispatcher)
            val removals = PendingRemovals(preferences.file("channels"))
            val access = ChannelAccess()
            val closed = ClosedChannels(preferences.file("closed"))
            val messages = MessageRepository(
                db.messageDao(), SessionApi(api), SessionApi(workspaceApi), db.currentUserDao(), FakeSendScheduler(), Clock { test.testScheduler.currentTime },
                tokens.signIns, DepartedChats(), removals, closedChannels = closed,
            )
            val conversations = ConversationRepository(
                db.conversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), db.currentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns, access, removals,
            )
            val workspaces = WorkspaceRepository(
                db.workspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns, access,
            )
            val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, random = Random(1), removals = removals)
            val realtime = FakeRealtime(onState = messages::noteConnection)
            val feed = FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1L })

            suspend fun start() {
                workspaces.refresh()
                tokens.signIns.change {
                    messages.onStart()
                    sync.onStart()
                }
                scope.launch { feed.items.collect {} }
                feed.noteShown()
            }

            suspend fun end() {
                scope.coroutineContext[kotlinx.coroutines.Job]!!.cancelAndJoin()
                feed.viewModelScope.cancel()
            }
        }

        suspend fun user() = db.currentUserDao().replace(CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC"))

        suspend fun start() {
            user()
            process = App()
            process.start()
        }

        suspend fun restart() {
            process.end()
            // A refusal that a read has overtaken is over for good.
            refusedAt.keys.removeAll { !isLost(it) }
            preferences.restart()
            // What was answered but not heard is gone, and what was removed has left nothing.
            readAt.clear()
            start()
            for (id in ids) if ("$id" !in process.closed && rows(id).none { it.id != null }) refusedAt -= id
        }

        fun later(millis: Long) {
            test.advanceTimeBy(millis)
            test.runCurrent()
        }

        fun connect() {
            process.scope.launch {
                process.sync.onState(ConnectionState.SYNCING)
                runCatching { process.sync.onConnected() }
                process.sync.onState(ConnectionState.CONNECTED)
                process.realtime.state.value = ConnectionState.CONNECTED
            }
        }

        fun disconnect() {
            process.sync.onState(ConnectionState.RECONNECTING)
            process.realtime.state.value = ConnectionState.RECONNECTING
        }

        suspend fun hearRemoval(id: UUID) {
            // Any page that was asked for before proves nothing.
            refusedAt[id] = ++clock
            lostAt[id] = clock
            process.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive("$id")) }) })
        }

        fun isLost(id: UUID) = (refusedAt[id] ?: 0) > (readAt[id] ?: 0)

        suspend fun rows(id: UUID) = db.messageDao().observe("$id").first()

        fun close() = db.close()
    }

    private fun run(seed: Int) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val world = World(this, Random(seed), count = 3)
        val random = world.random
        val log = mutableListOf<String>()
        val sent = mutableMapOf<String, UUID>()
        val sentAt = mutableMapOf<String, Int>()
        try {
            world.start()
            world.process.conversations.refresh("team")
            world.connect()
            world.process.feed.open("${world.ids[0]}")
            world.later(10_000)
            var open = world.ids[0]
            repeat(40) { step ->
                val id = world.ids.random(random)
                when (random.nextInt(14)) {
                    0, 1 -> { log += "out ${world.ids.indexOf(id)}"; world.readable -= id }
                    2, 3 -> { log += "in ${world.ids.indexOf(id)}"; world.readable += id }
                    4 -> { log += "read"; world.process.scope.launch { runCatching { world.process.messages.refreshLatest("$id") } } }
                    5 -> if (id !in world.readable) { log += "removed ${world.ids.indexOf(id)}"; world.hearRemoval(id) }
                    6 -> { log += "no network"; world.disconnect(); world.trouble = { IOException("offline") } }
                    7 -> { log += "limited"; world.trouble = { httpError(429, """{"retryAfterSeconds":${random.nextInt(1, 60)}}""") } }
                    8, 9 -> { log += "well"; world.trouble = null; world.connect() }
                    10 -> {
                        open = id
                        log += "open ${world.ids.indexOf(id)}"
                        world.process.feed.open("$id")
                    }
                    11 -> { log += "press"; world.process.closed.retry("$id") }
                    12 -> {
                        val text = "text $step"
                        log += "$text to ${world.ids.indexOf(id)}"
                        sent[text] = id
                        sentAt[text] = ++world.clock
                        world.process.messages.send("$id", text)
                    }
                    else -> if (random.nextInt(3) == 0) {
                        log += "restart"
                        world.restart()
                        world.connect()
                        world.process.feed.open("$open")
                    } else {
                        log += "list"
                        world.process.scope.launch { runCatching { world.process.conversations.refresh("team") } }
                    }
                }
                world.later(random.nextLong(0, 6_000))
                val where = "seed $seed step $step\n${log.joinToString("\n")}"
                for (each in world.ids) assertEquals("$where\n${world.ids.indexOf(each)}", world.isLost(each), "$each" in world.process.closed)
                val shown = world.process.feed.items.value
                if (world.isLost(open)) assertNull(where, shown) else assertTrue(where, shown.orEmpty().all { it.body.startsWith("$open") || sent[it.body] == open })
            }
            // Everything is well again: all come back by themselves, and nothing written is lost but what a certain loss took.
            world.trouble = null
            world.readable += world.ids
            world.connect()
            world.later(1_300_000)
            val where = "seed $seed at the end\n${log.joinToString("\n")}"
            assertEquals(where, emptySet<String>(), world.process.closed.ids.value)
            for (each in world.ids) {
                world.process.feed.open("$each")
                world.later(10_000)
                val shown = world.process.feed.items.value.orEmpty().map { it.body }
                assertTrue("$where\n$shown", shown.containsAll((1..3).map { "$each $it" }))
                val texts = world.rows(each).map { it.body } + world.fake.server.map { it.body }
                val missing = sent.filterValues { it == each }.keys - texts.toSet()
                assertEquals("$where\nof ${world.ids.indexOf(each)}", emptyList<String>(), missing.filter { sentAt.getValue(it) > (world.lostAt[each] ?: 0) })
            }
            // Another account finds nothing closed.
            world.readable -= world.ids.toSet()
            runCatching { world.process.messages.refreshLatest("${world.ids[0]}") }
            world.later(10_000)
            world.tokens.signIns.change {
                world.process.sync.onSignOut()
                world.process.conversations.onSignOut()
                world.process.messages.onSignOut()
                world.tokens.save(null)
            }
            world.tokens.signIns.change { world.tokens.save(Tokens("next", "next")) }
            assertEquals(where, emptySet<String>(), world.process.closed.ids.value)
            assertFalse(where, world.process.feed.items.value.orEmpty().isNotEmpty())
        } finally {
            world.process.end()
            world.close()
        }
    }

    @Test
    fun whatIsLostNeverShowsAndWhatIsBackDoes() = (1..60).forEach(::run)

    /** Many at once: the lists are read once for all of them at a connect and at each step of the loop, never by each. */
    @Test
    fun manyLostChannelsAskFewTimes() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val world = World(this, Random(1), count = 60).apply { isSlow = false }
        try {
            world.start()
            world.process.conversations.refresh("team")
            world.connect()
            world.later(5_000)
            world.ids.forEach { world.process.messages.refreshLatest("$it") }
            // A list still names them, as that of a workspace which is not open does.
            val named = world.channelsApi.channels
            world.channelsApi.channels = {
                world.lists++
                world.ids.map { channel("c${world.ids.indexOf(it)}").copy(id = it) }
            }
            world.readable.clear()
            world.lists = 0
            world.questions = 0
            world.ids.forEach { runCatching { world.process.messages.refreshLatest("$it") } }
            world.later(1_000)
            assertEquals(60, world.process.closed.ids.value.size)
            assertTrue("${world.lists} lists", world.lists <= 1)
            world.lists = 0
            world.disconnect()
            world.connect()
            world.later(1_000)
            assertTrue("${world.lists} lists at a connect", world.lists <= 2)
            world.lists = 0
            world.questions = 0
            world.later(3_600_000)
            assertTrue("${world.questions} questions", world.questions <= 60 * 12)
            assertTrue("${world.lists} lists in an hour", world.lists <= 12)
            world.channelsApi.channels = named
        } finally {
            world.process.end()
            world.close()
        }
    }
}
