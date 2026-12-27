package app.mobile

import app.mobile.api.apis.ThreadsApi
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesList200ResponseMessagesInnerThread
import app.mobile.api.models.MessagesUpdateRequest
import app.mobile.api.models.ThreadsList200Response
import app.mobile.api.models.ThreadsList200ResponseRepliesInner
import app.mobile.auth.SessionApi
import app.mobile.chats.OpenThread
import app.mobile.chats.ThreadChange
import app.mobile.chats.ThreadRepository
import app.mobile.chats.ThreadState
import app.mobile.data.local.MessageEntity
import app.mobile.realtime.ConnectionState
import kotlinx.coroutines.CompletableDeferred
import java.time.OffsetDateTime
import java.util.UUID

private val T0: OffsetDateTime = OffsetDateTime.parse("2026-12-01T10:00:00Z")

fun serverReply(n: Int, author: UUID = ADA, body: String = "reply $n", version: Int = 1, deleted: Boolean = false, root: Long = 1) =
    ThreadsList200ResponseRepliesInner(
        authorId = author, body = if (deleted) "" else body, channelId = CHANNEL, clientMsgId = idOf("reply-key:$root:$n"),
        createdAt = T0.plusMinutes(n.toLong()), deletedAt = T0.plusDays(1).takeIf { deleted }, deletedByModerator = false,
        editedAt = T0.plusHours(1).takeIf { version > 1 && !deleted }, id = idOf("reply:$root:$n"), parentId = idOf("message:$root"), threadSeq = n, version = version,
    )

fun summaryOf(count: Int, vararg repliers: UUID = arrayOf(ADA)) =
    MessagesList200ResponseMessagesInnerThread(lastReplyAt = T0.plusMinutes(count.toLong()), recentReplierIds = repliers.toList(), replyCount = count)

/** The threads of the messages in [messages]; a page has what the request asks for. */
class FakeThreadsApi(private val messages: FakeMessagesApi) : ThreadsApi {
    /** By the seq of the root, in order. */
    val replies = mutableMapOf<Long, MutableList<ThreadsList200ResponseRepliesInner>>()

    /** `after 0, limit 50` of each request. */
    val asked = mutableListOf<Pair<Int, Int>>()

    /** Thrown for the next requests, one each. */
    val failures = ArrayDeque<Throwable>()

    /** Thrown for every request. */
    var failure: (() -> Throwable)? = null

    /** Holds each answer that the server has given: it is older than what happens meanwhile. */
    var held: CompletableDeferred<Unit>? = null

    /** The count of the thread that the root on a page says, where it is not that of its replies. */
    var rootCount: Int? = null

    /** Says that more follows, also when nothing does. */
    var alwaysMore = false

    fun put(reply: ThreadsList200ResponseRepliesInner, root: Long = 1) {
        val list = replies.getOrPut(root) { mutableListOf() }
        list.removeAll { it.id == reply.id }
        list += reply
        list.sortBy { it.threadSeq }
        val index = messages.server.indexOfFirst { it.seq == "$root" }
        messages.server[index] = messages.server[index].copy(thread = summaryOf(list.last().threadSeq, reply.authorId))
    }

    override suspend fun threadsList(channelId: UUID, messageId: UUID, afterThreadSeq: String?, limit: String?): ThreadsList200Response {
        val after = afterThreadSeq?.toInt() ?: 0
        val size = limit?.toInt() ?: 50
        asked += after to size
        val gate = held
        val error = failures.removeFirstOrNull() ?: failure?.invoke()
        val root = messages.server.firstOrNull { it.id == messageId }
        val all = replies[root?.seq?.toLong() ?: 0].orEmpty().filter { it.threadSeq > after }
        val answer = root?.let { row ->
            ThreadsList200Response(alwaysMore || all.size > size, all.take(size), row.copy(thread = rootCount?.let { summaryOf(it) } ?: row.thread))
        }
        gate?.await()
        error?.let { throw it }
        return answer ?: throw noMessage()
    }

    override suspend fun threadsCreate(channelId: UUID, messageId: UUID, messagesCreateRequest: MessagesCreateRequest) = unused()

    override suspend fun threadsDelete(channelId: UUID, messageId: UUID, replyId: UUID) = unused()

    override suspend fun threadsUpdate(channelId: UUID, messageId: UUID, replyId: UUID, messagesUpdateRequest: MessagesUpdateRequest) = unused()
}

/** The feed of [ReactionWorld], and the thread of its first message with [count] replies. */
class ThreadWorld(val base: ReactionWorld, count: Int) {
    val api = FakeThreadsApi(base.api)
    val threads = ThreadRepository(base.messages, base.conversations, SessionApi(api), base.tokens.signIns, base.scope)
    val rootId = "${idOf("message:1")}"

    init {
        (1..count).forEach { api.put(serverReply(it)) }
        threads.noteConnection(ConnectionState.CONNECTED)
    }

    fun open(settles: Boolean = true): OpenThread = threads.open(base.channel, rootId)!!.also { if (settles) settle() else now() }

    /** What has to happen at once; no pause ends. */
    fun now() = base.testAdvance(0)

    fun settle() = base.testAdvance(120_000)

    fun hold(): CompletableDeferred<Unit> = CompletableDeferred<Unit>().also { api.held = it }

    fun release(gate: CompletableDeferred<Unit>) {
        api.held = null
        gate.complete(Unit)
        now()
    }

    /** Somebody answers: the server has it, and with [heard] the event of it comes. */
    suspend fun replied(n: Int, heard: Boolean = true, author: UUID = ADA) {
        api.put(serverReply(n, author))
        if (heard) hear(serverReply(n, author), count = n)
    }

    suspend fun hear(reply: ThreadsList200ResponseRepliesInner, count: Int? = null) {
        threads.apply(ThreadChange(reply, count?.let { summaryOf(it) }))
        now()
    }

    fun connection(state: ConnectionState) {
        base.realtime.state.value = state
        threads.noteConnection(state)
        now()
    }

    fun reconnect() {
        connection(ConnectionState.RECONNECTING)
        connection(ConnectionState.CONNECTED)
    }

    fun row(seq: Long = 1): MessageEntity = base.dao.messages.value.first { it.seq == seq }

    /** The counter that the feed shows, null without a line. */
    fun counter(seq: Long = 1): Int? = base.item(seq).thread?.replyCount
}

fun threadWorld(count: Int = 3, messages: Int = 3, test: suspend ThreadWorld.() -> Unit) = reactionWorld(messages) {
    val world = ThreadWorld(this, count)
    this.messages.refreshLatest(channel)
    settle()
    world.test()
}

fun noMessage() = httpError(404, """{"code":"message.not_found"}""")

fun noChannel() = httpError(404, """{"code":"channel.not_found"}""")

fun ThreadState.bodies() = replies.map { if (it.deleted) "–" else it.body }

fun replyBodies(range: IntRange) = range.map { "reply $it" }
