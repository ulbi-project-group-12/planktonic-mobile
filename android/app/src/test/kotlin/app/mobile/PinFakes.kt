package app.mobile

import app.mobile.api.apis.PinsApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.PinsList200Response
import app.mobile.api.models.PinsList200ResponsePinsInner
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.PinNotice
import app.mobile.chats.PinRepository
import app.mobile.chats.PinsState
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
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.OffsetDateTime
import java.util.UUID

private val PINNED_AT: OffsetDateTime = OffsetDateTime.parse("2026-12-26T10:00:00Z")

/** The server's pins over the messages of [messages]: a deleted message has none. */
class FakePinsApi(private val messages: FakeMessagesApi) : PinsApi {
    /** By message, when it was pinned. */
    private val pinned = LinkedHashMap<UUID, OffsetDateTime>()
    private var minutes = 0L

    /** A request whose answer the server has given, and the app gets once [answer] says so. */
    class Held(val name: String, val failure: Throwable?, val channelId: UUID) {
        val gate = CompletableDeferred<Unit>()
    }

    /** Every request: `list`, `pin 2`, `unpin 2`. */
    val asked = mutableListOf<Held>()
    var holds = false

    /** Ends the next lists, one each, and every list. */
    val failures = ArrayDeque<Throwable>()
    var failure: (() -> Throwable)? = null

    /** What the next writes end with; true: the server has done it all the same. */
    val writes = ArrayDeque<Pair<Throwable, Boolean>>()

    fun lists() = asked.count { it.name == "list" }

    fun writeNames() = asked.map { it.name }.filter { it != "list" }

    fun wire(id: UUID) = PinsList200ResponsePinsInner(CHANNEL, messages.server.first { it.id == id }, id, pinned.getValue(id), ADA)

    fun list(): List<PinsList200ResponsePinsInner> = pinned.keys.filter { id -> messages.server.any { it.id == id && it.deletedAt == null } }
        .map(::wire).sortedWith(compareByDescending<PinsList200ResponsePinsInner> { it.pinnedAt }.thenByDescending { "${it.messageId}" })

    /** Somebody pins the message, or takes the pin away. */
    fun set(seq: Long, on: Boolean) {
        val id = idOf("message:$seq")
        if (!on) pinned -= id else if (id !in pinned) pinned[id] = PINNED_AT.plusMinutes(++minutes)
    }

    private suspend fun <T> answer(name: String, failure: Throwable?, channelId: UUID, answer: T): T {
        val held = Held(name, failure, channelId).also { asked += it }
        if (holds) held.gate.await()
        failure?.let { throw it }
        return answer
    }

    private val limit = RequestLimit()

    override suspend fun pinsList(channelId: UUID): PinsList200Response {
        limit.count("pins")
        return answer("list", failures.removeFirstOrNull() ?: failure?.invoke(), channelId, PinsList200Response(if (channelId == CHANNEL) list() else emptyList()))
    }

    private suspend fun write(name: String, channelId: UUID, messageId: UUID, on: Boolean): PinsList200ResponsePinsInner? {
        val row = messages.server.firstOrNull { it.id == messageId && it.deletedAt == null }
        val fate = writes.removeFirstOrNull()
        if (row != null && fate?.second != false) set(row.seq.toLong(), on)
        val failure = fate?.first ?: if (row == null) noMessage() else null
        return answer("$name ${row?.seq}", failure, channelId, if (row != null && on && messageId in pinned) wire(messageId) else null)
    }

    override suspend fun pinsPin(channelId: UUID, messageId: UUID): PinsList200ResponsePinsInner = write("pin", channelId, messageId, on = true)!!

    override suspend fun pinsUnpin(channelId: UUID, messageId: UUID) {
        write("unpin", channelId, messageId, on = false)
    }
}

fun pinForbidden() = httpError(403, """{"code":"pin.forbidden"}""")

/** One phone with [CHANNEL] open, through the real realtime handler. Time passes only where a test says so. */
@OptIn(ExperimentalCoroutinesApi::class)
class PinWorld(val test: TestScope, val scope: CoroutineScope, count: Int = 4) {
    val channel = "$CHANNEL"
    val tokens = signedInStore()
    val api = FakeMessagesApi(pageSize = 10).apply { seed(count) }
    val server = FakePinsApi(api)
    val dao = FakeMessageDao()
    val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team"), workspace("other")) } }
    val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
    val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 0L }, tokens.signIns)
    val conversationDao = FakeConversationDao()
    val channelsApi = FakeChannelsApi()
    val conversations = ConversationRepository(conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns, closed = messages.closedChannels)
    val pins = PinRepository(messages, conversations, SessionApi(server), tokens.signIns, scope)
    val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, pins = pins)
    val notices = mutableListOf<PinNotice.Kind>()

    val state: PinsState? get() = pins.state.value

    /** The numbers of the pinned messages as shown, null without a list. */
    fun shown(): List<Long>? = state?.pins?.map { it.message.seq!! }

    fun bodies() = state?.pins?.map { it.message.body }

    fun onServer() = server.list().map { it.message.seq.toLong() }

    fun list(archived: Boolean = false) {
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

    fun open(id: String = channel) {
        pins.open(id)
        now()
    }

    /** The answer of the request number [index] arrives. */
    fun answer(index: Int) {
        server.asked[index].gate.complete(Unit)
        now()
    }

    suspend fun hear(name: String, data: JsonObject) {
        sync.onEvent(name, data)
        now()
    }

    fun added(seq: Long, change: (PinsList200ResponsePinsInner) -> PinsList200ResponsePinsInner = { it }) = buildJsonObject {
        put("pin", Serializer.kotlinxSerializationJson.encodeToJsonElement(PinsList200ResponsePinsInner.serializer(), change(server.wire(idOf("message:$seq")))))
    }

    fun removed(seq: Long, channelId: String = channel) = buildJsonObject {
        put("channelId", channelId)
        put("messageId", "${idOf("message:$seq")}")
    }

    fun message(row: MessagesList200ResponseMessagesInner) = buildJsonObject {
        put("message", Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), row))
    }

    /** Somebody pins it: the server has it, and with [heard] its event comes. */
    suspend fun somebodyPins(seq: Long, heard: Boolean = true) {
        server.set(seq, on = true)
        if (heard) hear("pin:added", added(seq))
    }

    suspend fun somebodyUnpins(seq: Long, heard: Boolean = true) {
        server.set(seq, on = false)
        if (heard) hear("pin:removed", removed(seq))
    }

    private fun change(seq: Long, change: (MessagesList200ResponseMessagesInner) -> MessagesList200ResponseMessagesInner): MessagesList200ResponseMessagesInner {
        val index = api.server.indexOfFirst { it.seq == "$seq" }
        return change(api.server[index]).let { it.copy(version = it.version + 1) }.also { api.server[index] = it }
    }

    suspend fun somebodyEdits(seq: Long, body: String, heard: Boolean = true) {
        val row = change(seq) { it.copy(body = body, editedAt = PINNED_AT) }
        if (heard) hear("message:updated", message(row))
    }

    suspend fun somebodyDeletes(seq: Long, heard: Boolean = true) {
        val row = change(seq) { it.copy(body = "", deletedAt = PINNED_AT) }
        if (heard) hear("message:deleted", message(row))
    }

    fun pin(seq: Long) {
        pins.pin(channel, "${idOf("message:$seq")}")
        now()
    }

    fun unpin(seq: Long) {
        pins.unpin(channel, "${idOf("message:$seq")}")
        now()
    }

    suspend fun signOut() {
        tokens.signIns.change {
            pins.onSignOut()
            messages.onSignOut()
            tokens.save(null)
        }
        now()
    }
}

/** [before] happens before the channel is opened, on a live connection. */
@OptIn(ExperimentalCoroutinesApi::class)
fun pinWorld(before: PinWorld.() -> Unit = {}, test: suspend PinWorld.() -> Unit) = runTest {
    val job = SupervisorJob()
    try {
        val world = PinWorld(this, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
        world.list()
        world.workspaces.refresh()
        world.messages.refreshLatest(world.channel)
        world.scope.launch { world.pins.notices.collect { world.notices += it.kind } }
        world.connect()
        world.before()
        world.open()
        world.test()
    } finally {
        job.cancel()
    }
}
