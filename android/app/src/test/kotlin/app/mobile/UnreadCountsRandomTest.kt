package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.ChannelMarkRead200Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.WorkspaceDao
import app.mobile.data.local.WorkspaceEntity
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import java.io.IOException
import kotlin.random.Random

/**
 * Random traffic between a small model of the server and the real repository and sync (UL-789):
 * events, list answers and mark answers overtake each other, list reads and Room writes fail, the
 * reader visits another workspace, and a lost connection loses events.
 * At no moment is a message the device was told about missing from the count; once it is quiet the
 * count is the server's without anybody asking; and that takes few list requests.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class UnreadCountsRandomTest {
    private class Position(val own: Boolean, var mention: Boolean = false, var edited: Boolean = false, var deleted: Boolean = false)

    private inner class World(private val test: TestScope, private val random: Random) {
        private val tokens = signedInStore()
        private val job = SupervisorJob()
        private val scope = CoroutineScope(job + StandardTestDispatcher(test.testScheduler))
        private val workspaceApi = FakeWorkspaceApi().apply {
            list = { listOf(workspace("team"), workspace("other")) }
            projects = { slug -> listOf(project(if (slug == "team") "CORE" else "WEB")) }
        }
        private val workspaceDao = object : WorkspaceDao() {
            val stored = FakeWorkspaceDao()

            /** Takes its time now and then: the connection may be lost while a reload asks which workspace is open. */
            override fun observeAll() = stored.observeAll().onEach { if (random.nextInt(3) == 0) delay(random.nextLong(2_000)) }

            override suspend fun ids() = stored.ids()

            override suspend fun clear() = stored.clear()

            override suspend fun upsert(workspaces: List<WorkspaceEntity>) = stored.upsert(workspaces)

            override suspend fun slugOf(id: String) = stored.slugOf(id)

            override suspend fun idOf(slug: String) = stored.idOf(slug)

            override suspend fun nextPosition() = stored.nextPosition()
        }
        private val workspaces = WorkspaceRepository(workspaceDao, MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
        private val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC") }
        private val clock = Clock { test.testScheduler.currentTime }
        private val messages = MessageRepository(FakeMessageDao(), SessionApi(FakeMessagesApi()), SessionApi(workspaceApi), users, FakeSendScheduler(), clock, tokens.signIns)
        private val dao = FakeConversationDao()
        private val channelsApi = FakeChannelsApi()
        private val readStateApi = FakeReadStateApi()
        private val conversations = ConversationRepository(dao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(readStateApi), tokens.signIns, closed = messages.closedChannels)
        private val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope)

        // The server.
        private val log = mutableListOf<Position>()
        private var pointer = 0L

        // The socket: its events, and in their order the drops and the new connections.
        private val socket = Channel<Pair<String, JsonObject>>(Channel.UNLIMITED)
        private var connected = true

        /** What the app was told of the connection; only a screen reads a list without one. */
        private var live = true

        /** Whether the lists have the channel: it may come later than its first events. */
        private var listed = random.nextInt(4) != 0

        /** What list reads fail with for now. */
        private var failure: Throwable? = null
        private var diskFull = false
        private val told = mutableSetOf<Long>()
        private val toldMentions = mutableSetOf<Long>()

        var listReads = 0
            private set

        val marks get() = readStateApi.marks.size

        /** List reads with a reason of their own: a screen, a connect or a channel that comes or goes. */
        var asked = 0
            private set

        fun server() = ChannelUnread(pointer, above { !it.own }, above { it.mention && !it.deleted })

        fun local(): ChannelUnread? = dao.rows.value.singleOrNull { it.id == CHANNEL.toString() }?.unread

        private fun above(match: (Position) -> Boolean) = log.withIndex().count { it.index + 1 > pointer && match(it.value) }

        private suspend fun lag() = delay(if (random.nextInt(4) == 0) random.nextLong(3_000) else random.nextLong(80))

        suspend fun start() {
            val write: () -> Unit = { if (diskFull && random.nextInt(3) == 0) throw IllegalStateException("disk full") }
            dao.beforeApplyRead = { write() }
            dao.beforeReplace = { write() }
            channelsApi.channels = channels@{ key ->
                if (key == "WEB") {
                    lag()
                    failure?.let { throw it }
                    return@channels listOf(channel("elsewhere"))
                }
                listReads++
                assertTrue("a list read without a connection", live || currentCoroutineContext()[CoroutineName] == SCREEN)
                lag()
                failure?.let { throw it }
                val answer = server()
                val rows = listed
                lag()
                if (!rows) return@channels emptyList()
                listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "${answer.lastReadSeq}", unreadCount = answer.unreadCount, mentionCount = answer.mentionCount))
            }
            readStateApi.answer = { id, seq ->
                lag()
                read(seq.toLong())
                val answer = server()
                lag()
                ChannelMarkRead200Response(id, "${answer.lastReadSeq}", answer.mentionCount, answer.unreadCount)
            }
            workspaces.refresh()
            readList()
            sync.onState(ConnectionState.CONNECTED)
            scope.launch {
                for (event in socket) {
                    if (event == DROP) {
                        live = false
                        sync.onState(ConnectionState.RECONNECTING)
                        continue
                    }
                    lag()
                    if (event == CONNECT) {
                        asked++
                        live = true
                        sync.onState(ConnectionState.SYNCING)
                        sync.onConnected()
                        sync.onState(ConnectionState.CONNECTED)
                        continue
                    }
                    val seq = event.second["seq"]?.toString()?.trim('"')?.toLong()
                    try {
                        sync.onEvent(event.first, event.second)
                    } catch (_: IllegalStateException) {
                        // The client goes on after an event that failed; the list has to make up for it.
                        continue
                    }
                    if (event.first == "message:new" && seq != null && !log[seq.toInt() - 1].own) told += seq
                    if (event.first == "mention:new" && seq != null) toldMentions += seq
                }
            }
        }

        fun stop() = job.cancel()

        private suspend fun readList(slug: String = "team") {
            if (slug == "team") asked++
            try {
                withContext(SCREEN) { conversations.refresh(slug) }
            } catch (_: IllegalStateException) {
            } catch (_: IOException) {
            } catch (_: HttpException) {
            }
        }

        private fun push(name: String, data: JsonObject) {
            if (connected) socket.trySend(name to data)
        }

        private fun pushMessage(name: String, seq: Long) = push(
            name,
            buildJsonObject {
                val message = serverMessage(seq, author = if (log[seq.toInt() - 1].own) ME else idOf("user:Ada"))
                put("message", Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), message))
                put("seq", "$seq")
            },
        )

        private fun pushMention(seq: Long) = push("mention:new", buildJsonObject { put("channelId", CHANNEL.toString()); put("seq", "$seq"); put("authorId", idOf("user:Ada").toString()) })

        private fun read(seq: Long) {
            if (seq <= pointer) return
            pointer = seq
            val now = server()
            // An older api leaves counts out.
            val silent = random.nextInt(6)
            push(
                "read:updated",
                buildJsonObject {
                    put("channelId", CHANNEL.toString())
                    put("lastReadSeq", "$seq")
                    if (silent != 0) put("unreadCount", now.unreadCount)
                    if (silent > 1) put("mentionCount", now.mentionCount)
                },
            )
        }

        private fun post(own: Boolean, mention: Boolean = false) {
            if (own && above { !it.own } == 0) pointer = log.size + 1L
            log += Position(own, mention)
            val seq = log.size.toLong()
            val mentionFirst = random.nextInt(5) == 0
            if (mention && mentionFirst) pushMention(seq)
            pushMessage("message:new", seq)
            if (mention && !mentionFirst) pushMention(seq)
        }

        fun step() {
            val seq = if (log.isEmpty()) 0 else random.nextLong(log.size.toLong()) + 1
            val position = log.getOrNull(seq.toInt() - 1)
            when (random.nextInt(22)) {
                in 0..4 -> post(own = false)
                5, 6 -> post(own = false, mention = true)
                7 -> post(own = true)
                8 -> if (position?.own == false && !position.mention && !position.deleted) {
                    position.mention = true
                    position.edited = true
                    pushMention(seq)
                    pushMessage("message:updated", seq)
                }
                9 -> if (position != null && !position.deleted) {
                    position.deleted = true
                    pushMessage("message:deleted", seq)
                }
                10 -> if (seq > 0) read(seq)
                11, 12 -> told.maxOrNull()?.let { newest ->
                    val mark = random.nextLong(newest) + 1
                    scope.launch { runCatching { conversations.markRead(CHANNEL.toString(), mark, tokens.current.signIn) } }
                }
                13 -> {
                    scope.launch { readList() }
                }
                14 -> if (connected) {
                    connected = false
                    socket.trySend(DROP)
                }
                15 -> failure = if (random.nextBoolean()) httpError(503) else IOException("timeout")
                16 -> failure = null
                17 -> diskFull = true
                18 -> diskFull = false
                19 -> enter(if (random.nextBoolean()) "team" else "other")
                20 -> list(!listed)
                else -> connect()
            }
        }

        fun recover() {
            failure = null
            diskFull = false
            enter("team")
            list(true)
            connect()
        }

        /** The channel comes into the reader's lists or leaves them. */
        private fun list(now: Boolean) {
            if (listed == now) return
            listed = now
            if (connected) asked++
            push("channel:changed", buildJsonObject { put("workspaceSlug", "team"); put("channelId", CHANNEL.toString()) })
        }

        /** A screen that shows a workspace reads its list. */
        private fun enter(slug: String) {
            scope.launch {
                workspaces.switchTo(slug)
                readList(slug)
            }
        }

        private fun connect() {
            if (connected) return
            connected = true
            socket.trySend(CONNECT)
        }

        /** The local pointer may stand ahead, over the reader's own messages: they change no count. */
        fun assertSettled(label: String) {
            val state = checkNotNull(local())
            assertEquals(label, server(), state.copy(lastReadSeq = pointer))
            assertTrue("$label: $state, server at $pointer", state.lastReadSeq >= pointer)
            assertTrue("$label: $state skipped a message", log.subList(pointer.toInt(), state.lastReadSeq.toInt()).all { it.own })
        }

        fun assertNothingHidden(label: String) {
            val state = local() ?: return
            val unread = told.count { it > state.lastReadSeq }
            val mentions = toldMentions.count { it > state.lastReadSeq && log[it.toInt() - 1].run { !deleted && !edited } }
            assertTrue("$label: $state hides some of $unread unread, $mentions mentions", state.unreadCount >= unread && state.mentionCount >= mentions)
            assertTrue("$label: $state", state.mentionCount <= state.unreadCount)
        }
    }

    @Test
    fun noMessageIsHiddenAndAQuietCountIsTheServers() {
        var marks = 0
        for (seed in 1..400) runTest {
            val random = Random(seed)
            val world = World(this, random)
            world.start()
            try {
                repeat(60) { step ->
                    world.step()
                    advanceTimeBy(if (random.nextInt(3) == 0) random.nextLong(6_000) else random.nextLong(200))
                    world.assertNothingHidden("seed $seed, step $step")
                }
                world.recover()
                advanceTimeBy(10 * 60_000)

                world.assertSettled("seed $seed")
                val extra = world.listReads - world.asked
                assertTrue("seed $seed: $extra extra list reads", extra <= 8)
                marks += world.marks
            } finally {
                world.stop()
            }
        }
        assertTrue("marks were sent: $marks", marks > 400)
    }

    private companion object {
        val SCREEN = CoroutineName("screen")
        val DROP = "drop" to JsonObject(emptyMap())
        val CONNECT = "connect" to JsonObject(emptyMap())
    }
}
