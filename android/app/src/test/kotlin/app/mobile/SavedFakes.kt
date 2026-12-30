package app.mobile

import app.mobile.api.apis.SavedMessagesApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.SavedMessageList200Response
import app.mobile.api.models.SavedMessageList200ResponseItemsInner
import app.mobile.api.models.SavedMessageList200ResponseItemsInnerChannel
import app.mobile.api.models.SavedMessageListInChannel200Response
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.SavedListState
import app.mobile.chats.SavedNotice
import app.mobile.chats.SavedRepository
import app.mobile.data.Clock
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.OffsetDateTime
import java.util.UUID

/** A direct message with Bob beside [CHANNEL]. */
val DM: UUID = idOf("channel:bob")

private val SAVED_AT: OffsetDateTime = OffsetDateTime.parse("2026-12-26T10:00:00Z")

/** The reader's saves on the server: messages 1 to 99 are of [CHANNEL], those from 101 of [DM]. */
class FakeSavedApi(val messages: MutableList<MessagesList200ResponseMessagesInner>) : SavedMessagesApi {
    private var saved = LinkedHashMap<UUID, OffsetDateTime>()
    private var minutes = 0L

    /** The channels that the reader may read. */
    val readable = mutableSetOf(CHANNEL, DM)
    var pageSize = 50

    /** The list numbers its messages in a way that this app does not know. */
    var isOddlyNumbered = false

    /** A request whose answer the server has given, and the app gets once [gate] opens. */
    class Held(val name: String, val failure: Throwable?) {
        val gate = CompletableDeferred<Unit>()
    }

    /** Every request: `ids general`, `list`, `list older`, `save 2`, `remove 2`. */
    val asked = mutableListOf<Held>()
    var holds = false

    /** The server does a write only when its answer goes out. */
    var isSlow = false

    /** Ends the next reads, one each. */
    val failures = ArrayDeque<Throwable>()

    /** What the next writes end with; true: the server has done it all the same. */
    val writes = ArrayDeque<Pair<Throwable, Boolean>>()

    fun names() = asked.map { it.name }

    fun count(name: String) = asked.count { it.name == name }

    fun row(seq: Long) = messages.first { it.seq == "$seq" }

    /** Somebody without saves uses the phone from now on. What is out is still of the account before. */
    fun nextAccount() {
        saved = LinkedHashMap()
    }

    fun set(seq: Long, on: Boolean) = set(saved, seq, on)

    private fun set(saved: MutableMap<UUID, OffsetDateTime>, seq: Long, on: Boolean) {
        val id = row(seq).id
        if (!on) saved -= id else if (id !in saved) saved[id] = SAVED_AT.plusMinutes(++minutes)
    }

    /** The numbers of all saves that the reader can see, the newest first. */
    fun all(channel: UUID? = null): List<Long> = saved.entries.sortedByDescending { it.value }
        .map { (id, _) -> messages.first { it.id == id } }
        .filter { it.channelId in readable && (channel == null || it.channelId == channel) }.map { it.seq.toLong() }

    private suspend fun <T> answer(name: String, failure: Throwable?, answer: T, late: () -> Unit = {}): T {
        val held = Held(name, failure).also { asked += it }
        if (holds) held.gate.await()
        late()
        failure?.let { throw it }
        return answer
    }

    override suspend fun savedMessageList(slug: String, cursor: String?, limit: String?): SavedMessageList200Response {
        val before = cursor?.let(OffsetDateTime::parse)
        val rows = all().filter { before == null || saved.getValue(row(it).id) < before }
        val page = rows.take(pageSize)
        val items = page.map { seq ->
            val message = row(seq)
            val isDirect = message.channelId == DM
            SavedMessageList200ResponseItemsInner(
                SavedMessageList200ResponseItemsInnerChannel(message.channelId, if (isDirect) null else "general", if (isDirect) null else "CORE", if (isDirect) "DM" else "PUBLIC"),
                if (isOddlyNumbered) message.copy(seq = "?") else message,
                saved.getValue(message.id),
            )
        }
        val next = page.lastOrNull()?.takeIf { rows.size > page.size }?.let { "${saved.getValue(row(it).id)}" }
        return answer(if (cursor == null) "list" else "list older", failures.removeFirstOrNull(), SavedMessageList200Response(items, next))
    }

    private val limit = RequestLimit()

    override suspend fun savedMessageListInChannel(channelId: UUID): SavedMessageListInChannel200Response {
        limit.count("saved")
        val failure = failures.removeFirstOrNull() ?: if (channelId in readable) null else noChannel()
        return answer("ids ${if (channelId == CHANNEL) "general" else "bob"}", failure, SavedMessageListInChannel200Response(all(channelId).map { row(it).id }))
    }

    private suspend fun write(name: String, channelId: UUID, messageId: UUID, on: Boolean) {
        val message = messages.first { it.id == messageId }
        val fate = writes.removeFirstOrNull()
        val refusal = when {
            !on -> null
            channelId !in readable -> noChannel()
            message.deletedAt != null -> noMessage()
            else -> null
        }
        val account = saved
        val apply = { if (refusal == null && fate?.second != false) set(account, message.seq.toLong(), on) }
        val isLate = isSlow
        if (!isLate) apply()
        answer("$name ${message.seq}", fate?.first ?: refusal, Unit) { if (isLate) apply() }
    }

    override suspend fun savedMessageSave(channelId: UUID, messageId: UUID) = write("save", channelId, messageId, on = true)

    override suspend fun savedMessageRemove(channelId: UUID, messageId: UUID) = write("remove", channelId, messageId, on = false)
}

/** One phone through the real realtime handler. Time passes only where a test says so. */
@OptIn(ExperimentalCoroutinesApi::class)
class SavedWorld(val test: TestScope, val scope: CoroutineScope, count: Int = 4) {
    val channel = "$CHANNEL"
    val tokens = signedInStore()
    val api = FakeMessagesApi(pageSize = 10).apply {
        seed(count)
        server += (101L..104L).map { serverMessage(it).copy(channelId = DM) }
    }
    val server = FakeSavedApi(api.server)
    val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team"), workspace("other")) } }
    val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
    val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    val messageDao = FakeMessageDao()
    val departed = app.mobile.chats.DepartedChats()
    val messages = MessageRepository(messageDao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 0L }, tokens.signIns, departed)
    val conversationDao = FakeConversationDao()
    val channelsApi = FakeChannelsApi()
    val access = ChannelAccess()
    val conversations = ConversationRepository(conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns, access = access, closed = messages.closedChannels)
    val saved = SavedRepository(messages, conversations, SessionApi(server), tokens.signIns, scope)
    val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, saved = saved)
    val notices = mutableListOf<SavedNotice.Kind>()

    val list: SavedListState? get() = saved.list.value

    /** The numbers in the "Saved" list, null without one. */
    fun rows(): List<Long>? = list?.entries?.map { it.message.seq!! }

    fun bodies(): List<String>? = list?.entries?.map { if (it.message.deleted) "–" else it.message.body }

    /** What the feed shows of a message. */
    fun mark(seq: Long): Boolean? = saved.marks.value["${server.row(seq).channelId}"]?.get("${server.row(seq).id}")

    fun marks(channel: UUID = CHANNEL): List<Boolean?> = api.server.filter { it.channelId == channel }.map { mark(it.seq.toLong()) }

    fun listChannel(archived: Boolean = false) {
        conversationDao.rows.value = listOf(ConversationEntity("team", channel, ConversationKind.CHANNEL, "general", false, true, null, null, 0, null, null, null, archived))
    }

    fun now() = test.runCurrent()

    fun later(millis: Long) {
        test.advanceTimeBy(millis)
        now()
    }

    suspend fun connect() {
        sync.onState(ConnectionState.CONNECTING)
        sync.onState(ConnectionState.SYNCING)
        try {
            sync.onConnected()
        } catch (_: Exception) {
        }
        sync.onState(ConnectionState.CONNECTED)
        now()
    }

    fun disconnect() {
        sync.onState(ConnectionState.RECONNECTING)
        now()
    }

    fun open(id: UUID = CHANNEL) {
        saved.open("$id")
        now()
    }

    fun openList() {
        saved.openList("team")
        now()
    }

    /** From now on every answer waits; returns the number of the next request. */
    fun hold(): Int {
        server.holds = true
        return server.asked.size
    }

    fun answer(index: Int) {
        server.asked[index].gate.complete(Unit)
        now()
    }

    fun answerAll() {
        server.holds = false
        var index = 0
        while (index < server.asked.size) answer(index++)
    }

    fun set(seq: Long, on: Boolean, fromList: Boolean = false) {
        val row = server.row(seq)
        saved.set("${row.channelId}", "${row.id}", on, fromList)
        now()
    }

    private suspend fun hear(name: String, row: MessagesList200ResponseMessagesInner) {
        sync.onEvent(
            name,
            buildJsonObject {
                put("channelId", "${row.channelId}")
                put("message", Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), row))
            },
        )
        now()
    }

    private fun change(seq: Long, change: (MessagesList200ResponseMessagesInner) -> MessagesList200ResponseMessagesInner): MessagesList200ResponseMessagesInner {
        val index = api.server.indexOfFirst { it.seq == "$seq" }
        return change(api.server[index]).let { it.copy(version = it.version + 1) }.also { api.server[index] = it }
    }

    suspend fun somebodyEdits(seq: Long, body: String) = hear("message:updated", change(seq) { it.copy(body = body, editedAt = SAVED_AT) })

    suspend fun somebodyWrites(seq: Long) {
        api.server += serverMessage(seq)
        hear("message:new", api.server.last())
    }

    suspend fun somebodyDeletes(seq: Long) = hear("message:deleted", change(seq) { it.copy(body = "", deletedAt = SAVED_AT) })

    suspend fun hearAgain(row: MessagesList200ResponseMessagesInner) = hear("message:updated", row)

    /** The reader is taken out of the channel. */
    suspend fun remove(id: UUID = CHANNEL) {
        server.readable -= id
        sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive("$id")) }) })
        now()
    }

    suspend fun signOut() {
        tokens.signIns.change {
            saved.onSignOut()
            messages.onSignOut()
            tokens.save(null)
        }
        now()
    }

    suspend fun signIn(name: String) {
        tokens.signIns.change { tokens.save(Tokens(name, name)) }
        now()
    }
}

/** On a live connection, without a screen. */
@OptIn(ExperimentalCoroutinesApi::class)
fun savedWorld(count: Int = 4, test: suspend SavedWorld.() -> Unit) = runTest {
    val job = SupervisorJob()
    try {
        val world = SavedWorld(this, CoroutineScope(job + StandardTestDispatcher(testScheduler)), count)
        world.listChannel()
        world.workspaces.refresh()
        world.scope.launch { world.saved.notices.collect { world.notices += it.kind } }
        world.now()
        world.connect()
        world.test()
    } finally {
        job.cancel()
    }
}
