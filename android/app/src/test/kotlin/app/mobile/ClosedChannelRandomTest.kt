package app.mobile

import app.mobile.chats.SendResult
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
import app.mobile.chats.GroupMembership
import app.mobile.chats.LeaveResult
import app.mobile.chats.MessageRepository
import app.mobile.chats.PendingRemovals
import app.mobile.data.Clock
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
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
 * and how it ended: late answers, 429, no network, removals, own leaves, messages whose answer is lost, leaving the process and accounts.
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

        /** The model: when the newest refusal of each channel was heard, and when its newest good read had been asked for. */
        var clock = 0
        val refusedAt = mutableMapOf<UUID, Int>()
        val readAt = mutableMapOf<UUID, Int>()

        /** What the notice has said since the process began or before. */
        val told = mutableSetOf<String>()

        /** The texts that the user agreed to lose. */
        val left = mutableSetOf<String>()

        /** The server's clock when the process began: of what was sent before it, it knows only the row. */
        var born = 0

        /** When the newest word that a channel is gone was asked for, or came by itself: only that may take what was written before it. */
        val lostAt = mutableMapOf<UUID, Int>()

        /** Room fails to delete what is stored of the channel. */
        fun breakDeletion(id: UUID) = db.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER room_fails BEFORE DELETE ON messages WHEN OLD.channelId = '$id' BEGIN SELECT RAISE(ABORT, 'Room'); END",
        )

        fun mendDeletion() = db.openHelper.writableDatabase.execSQL("DROP TRIGGER room_fails")

        /** When a refusal was heard last, and when the user last wrote something that was taken. */
        val refusalHeardAt = mutableMapOf<UUID, Int>()
        val writtenAt = mutableMapOf<UUID, Int>()

        /**
         * A certain loss was the last word on the channel and took all that was in it: the next process has nothing of it to show, and
         * does not know it. After a refusal that came later, or with a text that the loss may not take, it has to stay closed.
         */
        fun isGoneWithoutTrace(id: UUID): Boolean {
            val lost = lostAt[id] ?: return false
            return (goneAt[id] ?: 0) > (refusalHeardAt[id] ?: 0) && lost > (writtenAt[id] ?: 0) && id !in leftBehind
        }

        /** A deletion was repeated, and took nothing of what was written after it had been decided. */
        val leftBehind = mutableSetOf<UUID>()

        /** When the word of a certain loss was heard. */
        val goneAt = mutableMapOf<UUID, Int>()

        /** When that word was heard: it empties the channel, and a page that was asked for before does not open it again. */
        val emptiedAt = mutableMapOf<UUID, Int>()

        private suspend fun <T> answer(channelId: UUID, isRead: Boolean = true, isQuestion: Boolean = false, block: suspend () -> T): T {
            val at = ++clock
            val signIn = tokens.signIns.current
            val app = process
            val removal = app.access.lastRemoval()
            val failure = trouble?.invoke() ?: if (channelId in readable) null else noChannel()
            val isRefusal = trouble == null && failure != null
            val result = if (failure == null) block() else null
            if (isSlow) delay(random.nextLong(0, 4_000))
            // Of another sign-in, or of a process that has ended.
            if (signIn == tokens.signIns.current && app === process) {
                // From when it is heard (UL-1077), whatever was read since it was asked for.
                if (isRefusal) {
                    refusedAt[channelId] = ++clock
                    refusalHeardAt[channelId] = clock
                }
                if (isRefusal && isQuestion) {
                    lostAt.merge(channelId, at, ::maxOf)
                    emptiedAt[channelId] = ++clock
                    goneAt[channelId] = clock
                    // Removed before and not seen since: what is there is newer than that loss, and stays (UL-1083).
                    if (app.conversations.isRemoved("$channelId") && rows(channelId).any { it.id == null }) leftBehind += channelId else leftBehind -= channelId
                }
                // As `NoteChannelAccess` does.
                if (failure == null && isRead) app.access.noteRead("$channelId", removal)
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
                lateAnswer?.let {
                    heardLate += messagesCreateRequest.body
                    delay(5_000)
                    throw it
                } ?: answer(channelId, isRead = false) {
                    val key = messagesCreateRequest.clientMsgId
                    val stored = fake.server.firstOrNull { it.clientMsgId == key } ?: run {
                        val seq = fake.server.filter { it.channelId == channelId }.maxOf { it.seq.toLong() } + 1
                        serverMessage(seq, author = ME, body = messagesCreateRequest.body.orEmpty(), clientMsgId = key)
                            .copy(id = idOf("$channelId $seq"), channelId = channelId).also { fake.server += it }
                    }
                    // The server has it, and nobody hears so.
                    if (random.nextInt(3) == 0) throw IOException("reset")
                    stored.copy(reactions = null, thread = null, tasks = null)
                }
        }

        /** The channel of a leave that is not through. */
        var leaving: UUID? = null

        /** The event of a leave comes before its answer. */
        var isEventFirst = false

        /** What a message that goes out now hears after five seconds; the server has not taken it. */
        var lateAnswer: Throwable? = null
        val heardLate = mutableSetOf<String?>()

        /** What the user does while the request of a leave is out. */
        var duringLeave: (suspend () -> Unit)? = null

        /** The user is added again before the leave is through. */
        var isBackAtOnce = false
        val channelsApi: FakeChannelsApi = FakeChannelsApi().apply {
            leave = { id ->
                trouble?.let { throw it() }
                if (id !in readable) throw noChannel()
                readable -= id
                lostAt[id] = ++clock
                left += rows(id).filter { it.id == null }.map { it.body }
                duringLeave?.invoke()
                if (isEventFirst) hearRemoval(id)
                if (isBackAtOnce) {
                    readable += id
                    process.conversations.refresh("team")
                }
            }
            // The rights in it, and after a leave whether the user is still in: then its refusal is held, see [leave].
            byId = { id ->
                if (leaving == id) {
                    trouble?.let { throw it() }
                    if (id !in readable) throw noChannel()
                    channelDetails(id = id)
                } else {
                    answer(id, isRead = false) { channelDetails(id = id) }
                }
            }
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
            val departed = DepartedChats()
            val closed = ClosedChannels(preferences.file("closed"))
            val messages = MessageRepository(
                db.messageDao(), SessionApi(api), SessionApi(workspaceApi), db.currentUserDao(), FakeSendScheduler(), Clock { test.testScheduler.currentTime },
                tokens.signIns, departed, removals, closedChannels = closed,
            )
            val conversations = ConversationRepository(
                db.conversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), db.currentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns, access, removals, closed = closed,
            )
            val workspaces = WorkspaceRepository(
                db.workspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns, access,
            )
            val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, random = Random(1), removals = removals)
            val membership = GroupMembership(SessionApi(channelsApi), SessionApi(channelsApi), sync, messages, tokens.signIns, dispatcher)
            val realtime = FakeRealtime(onState = messages::noteConnection)
            val feed = FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1L })

            suspend fun start() {
                workspaces.refresh()
                tokens.signIns.change {
                    messages.onStart()
                    sync.onStart()
                }
                scope.launch { feed.items.collect {} }
                scope.launch { messages.lostTexts.all.collect { all -> told += all.map { it.text } } }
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
            born = clock
            process = App()
            process.start()
        }

        suspend fun restart() {
            process.end()
            // A refusal that a read has overtaken is over for good.
            refusedAt.keys.removeAll { !isLost(it) || isGoneWithoutTrace(it) }
            preferences.restart()
            // What was answered but not heard is gone.
            readAt.clear()
            start()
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
            goneAt[id] = clock
            leftBehind -= id
            process.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive("$id")) }) })
        }

        fun drain(id: UUID) {
            val app = process
            app.scope.launch { runCatching { app.messages.drain("$id") } }
        }

        /** Returns when all of it is over. */
        suspend fun leave(id: UUID, isEventFirst: Boolean, isBackAtOnce: Boolean = false): LeaveResult {
            this.isEventFirst = isEventFirst
            this.isBackAtOnce = isBackAtOnce
            leaving = id
            val result = process.scope.async { process.membership.leave("team", "$id") }
            while (!result.isCompleted) later(100)
            leaving = null
            // It took nothing: a later loss is another matter.
            if (isBackAtOnce) left -= rows(id).map { it.body }.toSet()
            if (id !in readable && !isEventFirst) hearRemoval(id)
            process.departed.closed(process.departed.ids.value)
            return result.await()
        }

        /** Its page has come, but was asked for before the channel was emptied: the next one opens it. */
        fun mayStillBeClosed(id: UUID) = (emptiedAt[id] ?: 0) > (readAt[id] ?: 0)

        fun isLost(id: UUID) = (refusedAt[id] ?: 0) > (readAt[id] ?: 0)

        suspend fun rows(id: UUID) = db.messageDao().observe("$id").first()

        fun close() = db.close()
    }

    private var leaves = 0
    private var gone = 0
    private var repeats = 0
    private var returns = 0
    private var edits = 0
    private var refusals = 0

    private fun run(seed: Int) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val world = World(this, Random(seed), count = 3)
        val random = world.random
        val log = mutableListOf<String>()
        val sent = mutableMapOf<String, UUID>()
        val sentAt = mutableMapOf<String, Int>()
        suspend fun send(id: UUID, text: String) {
            log += "$text to ${world.ids.indexOf(id)}"
            sent[text] = id
            sentAt[text] = ++world.clock
            if (world.process.messages.send("$id", text) == SendResult.Queued) world.writtenAt[id] = sentAt.getValue(text)
            world.drain(id)
        }
        try {
            world.start()
            world.process.conversations.refresh("team")
            world.connect()
            world.process.feed.open("${world.ids[0]}")
            world.later(10_000)
            var open = world.ids[0]
            repeat(40) { step ->
                val id = world.ids.random(random)
                when (random.nextInt(23)) {
                    0, 1 -> { log += "out ${world.ids.indexOf(id)}"; world.readable -= id }
                    2, 3 -> { log += "in ${world.ids.indexOf(id)}"; world.readable += id }
                    4 -> { log += "read"; world.process.scope.launch { runCatching { world.process.messages.refreshLatest("$id") } } }
                    5 -> if (id !in world.readable) { log += "removed ${world.ids.indexOf(id)}"; world.hearRemoval(id) }
                    6 -> { log += "no network"; world.disconnect(); world.trouble = { IOException("offline") } }
                    7 -> { log += "limited"; world.trouble = { httpError(429, """{"retryAfterSeconds":${random.nextInt(1, 60)}}""") } }
                    8, 9 -> { log += "well"; world.trouble = null; world.connect(); world.ids.forEach(world::drain) }
                    10 -> {
                        open = id
                        log += "open ${world.ids.indexOf(id)}"
                        world.process.feed.open("$id")
                    }
                    11 -> { log += "press"; world.process.closed.retry("$id") }
                    12, 13 -> send(id, "text $step")
                    // Written while the question about the loss is out, and invited again before its answer.
                    17 -> if (world.trouble == null) {
                        // The deletion is repeated later, and takes no more than it was to take at first.
                        log += "out ${world.ids.indexOf(id)}, Room fails"
                        world.readable -= id
                        world.breakDeletion(id)
                        send(id, "text $step")
                        world.later(random.nextLong(9_000, 12_000))
                        // Not when the channel was removed before that text, and not seen since: the note does not name it.
                        val name = world.rows(id).firstOrNull { it.body == "text $step" }?.clientMsgId
                        val isNoted = name != null && world.process.removals.of("$id")?.only?.contains(name) == true
                        send(id, "later text $step")
                        world.mendDeletion()
                        suspend fun has(text: String) = world.rows(id).any { it.body == text }
                        var seconds = 0
                        while (isNoted && has("text $step") && seconds++ < 1_200) world.later(1_000)
                        if (isNoted) {
                            repeats++
                            val where = "seed $seed step $step\n${log.joinToString("\n")}"
                            assertFalse("$where\nnot repeated", has("text $step"))
                            assertTrue("$where\nit took what was written later", has("later text $step"))
                            assertTrue("$where\nwithout a word", "text $step" in world.told)
                            assertFalse("$where\ntold, but it is still here", "later text $step" in world.told)
                            world.leftBehind += id
                            if (random.nextBoolean()) {
                                log += "restart"
                                world.restart()
                                world.connect()
                                world.process.feed.open("$open")
                            }
                        }
                    }
                    // The channel goes while the message is out, and the server's clear no comes after that.
                    21, 22 -> if (world.trouble == null && id in world.readable) {
                        val isClear = random.nextInt(3) > 0
                        log += "out ${world.ids.indexOf(id)} during a message, then ${if (isClear) "400" else "no answer"}"
                        world.lateAnswer = if (isClear) httpError(400) else IOException("reset")
                        send(id, "text $step")
                        world.later(100)
                        world.readable -= id
                        world.hearRemoval(id)
                        world.later(random.nextLong(0, 8_000))
                        world.lateAnswer = null
                        world.later(6_000)
                        val told = world.process.messages.lostTexts.all.value.filter { it.text == "text $step" }
                        assertEquals("seed $seed step $step\n${log.joinToString("\n")}", listOf(!isClear && "text $step" in world.heardLate), told.map { it.mayBeSent })
                        if (isClear && "text $step" in world.heardLate) refusals++
                    }
                    // Left and back at once with a text that waits, then a loss.
                    18 -> if (world.trouble == null && id in world.readable && id != open) {
                        world.trouble = { IOException("offline") }
                        send(id, "text $step")
                        world.later(5_000)
                        world.trouble = null
                        val result = world.leave(id, isEventFirst = false, isBackAtOnce = true)
                        log += "leave ${world.ids.indexOf(id)}, back at once, $result; out"
                        if (result == LeaveResult.FAILED) returns++
                        world.readable -= id
                        world.process.scope.launch { runCatching { world.process.messages.refreshLatest("$id") } }
                        world.later(30_000)
                    }
                    // A save without an answer, a loss, then a leave that the server refuses.
                    19 -> if (world.trouble == null && open in world.readable) {
                        send(open, "own $step")
                        world.later(20_000)
                        val own = world.process.feed.items.value.orEmpty().firstOrNull { it.canEdit }
                        if (own != null && world.process.feed.editing.value == null) {
                            log += "edit in ${world.ids.indexOf(open)}, out, leave"
                            world.fake.changeFailure = { IOException("reset") }
                            world.process.feed.startEdit(own)
                            world.process.feed.saveEdit(ComposerText("edit $step"))
                            world.later(1_000)
                            world.readable -= open
                            world.process.scope.launch { runCatching { world.process.messages.refreshLatest("$open") } }
                            world.later(random.nextLong(0, 30_000))
                            world.leave(open, isEventFirst = false)
                            world.fake.changeFailure = null
                            edits++
                            val told = world.process.messages.lostTexts.all.value.map { it.text }
                            assertTrue("seed $seed step $step\n${log.joinToString("\n")}\nedit not told", "edit $step" in told)
                            world.process.feed.open("$open")
                        }
                    }
                    15, 16 -> if (world.trouble == null) {
                        log += "out and in ${world.ids.indexOf(id)}"
                        world.readable -= id
                        world.process.scope.launch { runCatching { world.process.messages.refreshLatest("$id") } }
                        world.later(random.nextLong(0, 6_000))
                        send(id, "text $step")
                        world.later(random.nextLong(0, 1_000))
                        world.readable += id
                    }
                    14 -> if (id in world.readable && id != open && world.trouble == null) {
                        val isEventFirst = random.nextBoolean()
                        if (random.nextBoolean()) world.duringLeave = { send(id, "text $step") }
                        val result = world.leave(id, isEventFirst)
                        world.duringLeave = null
                        leaves++
                        log += "leave ${world.ids.indexOf(id)}, event first: $isEventFirst, $result"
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
                for (each in world.ids) {
                    val isClosed = "$each" in world.process.closed
                    if (!isClosed || !world.mayStillBeClosed(each)) assertEquals("$where\n${world.ids.indexOf(each)}", world.isLost(each), isClosed)
                }
                val waiting = world.ids.flatMap { world.rows(it) }.map { it.body }.toSet()
                assertEquals("$where\ntold, but it is still here", emptyList<String>(), world.process.messages.lostTexts.all.value.map { it.text }.filter { it in waiting })
                val shown = world.process.feed.items.value
                if (world.isLost(open)) assertNull(where, shown) else assertTrue(where, shown.orEmpty().all { it.body.startsWith("$open") || sent[it.body] == open })
            }
            // Everything is well again: all come back by themselves, and nothing written is lost but what a certain loss took.
            world.trouble = null
            world.readable += world.ids
            world.connect()
            world.later(1_300_000)
            world.ids.forEach(world::drain)
            world.later(60_000)
            // An answer may be lost once more.
            repeat(20) { world.ids.forEach(world::drain); world.later(5_000) }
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
                assertEquals("$where\nwithout a word", emptyList<String>(), missing.filter { sentAt.getValue(it) > world.born && it !in world.told && it !in world.left })
                gone += missing.count { it in world.told }
            }
            assertEquals("$where\ntold after a leave", emptySet<String>(), world.told intersect world.left)
            val servers = world.fake.server.map { it.body }.toSet()
            for (still in world.process.messages.lostTexts.all.value) {
                assertFalse("$where\ntold, but it is there: ${still.text}", still.text in servers)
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
    fun whatIsLostNeverShowsAndWhatIsBackDoes() {
        (1..(System.getenv("CLOSED_SEEDS")?.toInt() ?: 150)).forEach(::run)
        assertTrue("$leaves leaves, $returns returns, $edits edits, $gone told, $repeats repeated, $refusals refused late", listOf(leaves, returns, edits, gone, repeats, refusals).all { it > 30 })
    }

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
