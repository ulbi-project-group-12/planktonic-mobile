package app.mobile

import app.mobile.api.apis.MessagesApi
import app.mobile.api.models.FilesSignRequest
import app.mobile.api.models.FilesSign200ResponseFilesInnerOneOf
import app.mobile.api.models.FilesSign200ResponseFilesInner
import app.mobile.api.models.FilesSign200Response
import app.mobile.api.models.FilesCreateUploadUrlRequest
import app.mobile.api.models.FilesCreateUploadUrl201Response
import app.mobile.api.models.FilesCreateUploadUrl201ResponseFile
import app.mobile.api.models.FilesCreateUploadUrl201ResponseUploadHeaders
import app.mobile.api.models.FileDownloadDisposition
import app.mobile.api.apis.FilesApi
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesForwardRequest
import app.mobile.api.models.MessagesList200Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.MessagesList200ResponseMessagesInnerAttachmentsInner
import app.mobile.api.models.MessagesUpdateRequest
import app.mobile.chats.SendScheduler
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.Realtime
import app.mobile.data.local.ChannelHistoryEntity
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.LostTextEntity
import app.mobile.data.local.DraftOwner
import app.mobile.data.local.KeptMessageEntity
import app.mobile.data.local.MemberEntity
import app.mobile.data.local.MessageDao
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.ReplyFailure
import app.mobile.data.local.SentDraft
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import java.time.OffsetDateTime
import java.util.UUID

val CHANNEL: UUID = idOf("channel:general")
val ME: UUID = idOf("user:Me")
private val EPOCH: OffsetDateTime = OffsetDateTime.parse("2026-12-01T10:00:00Z")

fun serverMessage(
    seq: Long,
    author: UUID = idOf("user:Ada"),
    body: String = "m$seq",
    clientMsgId: UUID = idOf("client:$seq"),
    attachments: List<MessagesList200ResponseMessagesInnerAttachmentsInner>? = null,
) =
    MessagesList200ResponseMessagesInner(
        authorId = author,
        body = body,
        channelId = CHANNEL,
        clientMsgId = clientMsgId,
        createdAt = EPOCH.plusMinutes(seq),
        deletedAt = null,
        deletedByModerator = false,
        editedAt = null,
        id = idOf("message:$seq"),
        seq = seq.toString(),
        version = 1,
        attachments = attachments,
    )

/** Requests without a pause between them never end in virtual time: a test then fails here. */
class RequestLimit(private val most: Int = 20_000) {
    private var asked = 0

    fun count(name: String) {
        if (++asked > most) throw AssertionError("requests for $name without end")
    }
}

/**
 * The server's message list for one channel, with its paging (oldest first, newest page without a
 * cursor) and its idempotent create on (author, clientMsgId). [createFailure] runs before the
 * create; [lostResponse] stores the message, then fails as if the answer never arrived.
 */
class FakeMessagesApi(private val pageSize: Int = 3) : MessagesApi {
    val server = mutableListOf<MessagesList200ResponseMessagesInner>()
    var listFailure: (() -> Throwable)? = null
    var listFailureFor: ((afterSeq: String?, beforeSeq: String?, aroundSeq: String?) -> Throwable?)? = null
    var beforeList: (suspend (afterSeq: String?, beforeSeq: String?, aroundSeq: String?) -> Unit)? = null

    /** Holds an answer the server has already given, so it is older than what happens meanwhile. */
    var afterList: (suspend () -> Unit)? = null
    var omitHasMoreAfter = false
    var createFailure: (suspend (MessagesCreateRequest) -> Throwable?)? = null
    var lostResponse = false

    /** Holds the answer of a create the server has stored. */
    var beforeAnswer: (suspend () -> Unit)? = null
    val createRequests = mutableListOf<MessagesCreateRequest>()
    /** (afterSeq, beforeSeq, aroundSeq) of every list request. */
    val listArgs = mutableListOf<Triple<String?, String?, String?>>()

    /** The channels of those that only ask whether the channel can be read (`LostChannels`). */
    val accessQuestions = mutableListOf<String>()

    /** What such a question ends with instead of the messages. */
    var accessAnswer: suspend (channelId: String) -> Throwable? = { null }

    fun seed(count: Int) {
        server += (1L..count).map { serverMessage(it) }
    }

    override suspend fun messagesList(
        channelId: UUID,
        afterSeq: String?,
        beforeSeq: String?,
        aroundSeq: String?,
        aroundMessageId: UUID?,
        limit: String?,
    ): MessagesList200Response {
        if (aroundMessageId != null) {
            aroundIds += aroundMessageId
            aroundAnswer(channelId, aroundMessageId)?.let { afterAround(); throw it }
            val found = server.firstOrNull { it.id == aroundMessageId && it.channelId == channelId }
            afterAround()
            return MessagesList200Response(hasMore = false, messages = listOf(found ?: throw httpError(404, """{"code":"message.not_found"}""")), hasMoreAfter = false)
        }
        listArgs += Triple(afterSeq, beforeSeq, aroundSeq)
        if (limit == "1") {
            accessQuestions += channelId.toString()
            accessAnswer(channelId.toString())?.let { throw it }
        }
        beforeList?.invoke(afterSeq, beforeSeq, aroundSeq)
        listFailureFor?.invoke(afterSeq, beforeSeq, aroundSeq)?.let { throw it }
        listFailure?.let { throw it() }
        val size = limit?.toIntOrNull() ?: pageSize
        val all = server.filter { it.channelId == channelId }.sortedBy { it.seq.toLong() }
        if (aroundSeq != null) {
            val target = aroundSeq.toLong()
            val older = all.filter { it.seq.toLong() < target }
            val newer = all.filter { it.seq.toLong() >= target }
            val olderCount = size / 2
            val afterCount = size - olderCount
            return MessagesList200Response(
                hasMore = older.size > olderCount,
                messages = older.takeLast(olderCount) + newer.take(afterCount),
                hasMoreAfter = if (omitHasMoreAfter) null else newer.size > afterCount,
            ).also { afterList?.invoke() }
        }
        val (page, hasMore) = when {
            beforeSeq != null -> all.filter { it.seq.toLong() < beforeSeq.toLong() }.let { it.takeLast(size) to (it.size > size) }
            afterSeq != null -> all.filter { it.seq.toLong() > afterSeq.toLong() }.let { it.take(size) to (it.size > size) }
            else -> all.takeLast(size) to (all.size > size)
        }
        return MessagesList200Response(hasMore = hasMore, messages = page).also { afterList?.invoke() }
    }

    override suspend fun messagesCreate(channelId: UUID, messagesCreateRequest: MessagesCreateRequest): MessagesList200ResponseMessagesInner {
        createRequests += messagesCreateRequest
        createFailure?.invoke(messagesCreateRequest)?.let { throw it }
        val stored = server.firstOrNull { it.authorId == ME && it.clientMsgId == messagesCreateRequest.clientMsgId }
            ?: serverMessage(
                seq = (server.maxOfOrNull { it.seq.toLong() } ?: 0) + 1,
                author = ME,
                body = messagesCreateRequest.body.orEmpty(),
                clientMsgId = messagesCreateRequest.clientMsgId,
            ).also { server += it }
        beforeAnswer?.invoke()
        if (lostResponse) {
            lostResponse = false
            throw java.io.IOException("connection reset after the server stored it")
        }
        // As the server answers: only the history has them.
        return stored.copy(reactions = null, thread = null, tasks = null)
    }

    /** Whether the server lets the user delete other people's messages. */
    var moderator = false

    /** Runs before an edit or a delete; a returned error is thrown instead. */
    var changeFailure: (suspend () -> Throwable?)? = null
    val updates = mutableListOf<MessagesUpdateRequest>()
    val deletes = mutableListOf<UUID>()

    /** Holds an edit or a deletion on its way to the server. */
    var beforeChange: suspend () -> Unit = {}

    private suspend fun change(messageId: UUID, apply: (MessagesList200ResponseMessagesInner) -> MessagesList200ResponseMessagesInner): MessagesList200ResponseMessagesInner {
        beforeChange()
        changeFailure?.invoke()?.let { throw it }
        val index = server.indexOfFirst { it.id == messageId }
        if (index < 0) throw httpError(404)
        if (server[index].authorId != ME && !moderator) throw httpError(403)
        return apply(server[index]).also { server[index] = it }
    }

    override suspend fun messagesForward(
        channelId: UUID,
        messageId: UUID,
        messagesForwardRequest: MessagesForwardRequest,
    ): MessagesList200ResponseMessagesInner = forward(channelId, messageId, messagesForwardRequest)

    /** What the server does with a forward, see [ForwardServer]. */
    var forward: suspend (channelId: UUID, messageId: UUID, MessagesForwardRequest) -> MessagesList200ResponseMessagesInner = { _, _, _ -> unused() }

    /** The reads of one message by its id: a returned error is thrown instead, as the server judged the request when it came. */
    var aroundAnswer: suspend (channelId: UUID, messageId: UUID) -> Throwable? = { _, _ -> null }
    val aroundIds = mutableListOf<UUID>()

    /** Holds the answer to such a read. */
    var afterAround: suspend () -> Unit = {}

    override suspend fun messagesDelete(channelId: UUID, messageId: UUID): MessagesList200ResponseMessagesInner {
        deletes += messageId
        return change(messageId) { it.copy(body = "", deletedAt = EPOCH.plusDays(1), version = it.version + 1, deletedByModerator = it.authorId != ME) }
    }

    override suspend fun messagesUpdate(
        channelId: UUID,
        messageId: UUID,
        messagesUpdateRequest: MessagesUpdateRequest,
    ): MessagesList200ResponseMessagesInner {
        updates += messagesUpdateRequest
        return change(messageId) {
            if (it.version != messagesUpdateRequest.version) throw httpError(409)
            it.copy(body = messagesUpdateRequest.body, editedAt = EPOCH.plusDays(1), version = it.version + 1)
        }
    }
}

/** [onState] hears of each state before it shows, as the handler of the real client does. */
@OptIn(ExperimentalForInheritanceCoroutinesApi::class)
class FakeRealtime(initial: ConnectionState = ConnectionState.CONNECTED, private val onState: (ConnectionState) -> Unit = {}) : Realtime {
    private val shown = MutableStateFlow(initial)
    override val state: MutableStateFlow<ConnectionState> = object : MutableStateFlow<ConnectionState> by shown {
        override var value: ConnectionState
            get() = shown.value
            set(next) {
                onState(next)
                shown.value = next
            }
    }

    /** What was written to the connection, and whether it takes anything now. */
    val emitted = mutableListOf<String>()
    var takes = true

    override fun emit(name: String, payload: JsonObject): Boolean {
        if (takes) emitted += "$name $payload"
        return takes
    }

    init {
        onState(initial)
    }
}

class FakeSendScheduler : SendScheduler {
    val scheduled = mutableListOf<String>()
    var cancelled = 0

    /** Test hook for a worker of its own. */
    var onSchedule: () -> Unit = {}
    val resumed = mutableListOf<String>()

    override fun schedule(channelId: String) {
        scheduled += channelId
        onSchedule()
    }

    override fun resume(channelId: String) {
        resumed += channelId
    }

    val scheduledReplies = mutableListOf<String>()
    val resumedReplies = mutableListOf<String>()

    override fun scheduleReplies(channelId: String) {
        scheduledReplies += channelId
    }

    override fun resumeReplies(channelId: String) {
        resumedReplies += channelId
    }

    override fun cancelAll() {
        cancelled++
    }
}

/** The DAO in memory, with the same order as its query: by seq, then unsent ones by time. */
/** [conversations] has the list rows of the same database. */
open class FakeMessageDao(private val conversations: FakeConversationDao? = null) : MessageDao() {
    /** Test hook before a channel's seqs are read. */
    var beforeSeqs: suspend (String) -> Unit = {}

    /** Test hook after they were read, before the reader gets them. */
    var afterSeqs: suspend (String) -> Unit = {}

    /** Test hook after a message was looked up, before the reader gets it. */
    var afterFind: suspend () -> Unit = {}
    val messages = MutableStateFlow<List<MessageEntity>>(emptyList())
    val history = MutableStateFlow<Map<String, ChannelHistoryEntity>>(emptyMap())
    val members = MutableStateFlow<List<MemberEntity>>(emptyList())

    private fun ordered(channelId: String) = messages.value.filter { it.channelId == channelId }
        .sortedWith(compareBy<MessageEntity> { it.seq == null }.thenBy { it.seq ?: 0 }.thenBy { it.createdAt })

    override fun observe(channelId: String): Flow<List<MessageEntity>> = messages.map {
        onObserve()
        observeFailure?.let { failure -> throw failure }
        ordered(channelId)
    }

    /** Test hook before the rows of a channel are handed over. */
    var onObserve: () -> Unit = {}

    /** A query that fails for whoever starts to observe, or at the next change. */
    var observeFailure: Exception? = null

    override suspend fun minSeq(channelId: String): Long? = ordered(channelId).mapNotNull { it.seq }.minOrNull()

    override suspend fun maxSeq(channelId: String): Long? = ordered(channelId).mapNotNull { it.seq }.maxOrNull()

    override suspend fun pending(channelId: String, userId: String, signInId: String): List<MessageEntity> =
        messages.value.filter { it.channelId == channelId && it.status == MessageStatus.PENDING && it.authorId == userId && (it.signInId ?: signInId) == signInId }
            .sortedBy { it.createdAt }

    override suspend fun sent(channelId: String): List<MessageEntity> =
        ordered(channelId).filter { it.status == MessageStatus.SENT }

    override suspend fun pendingChannels(authorId: String): List<String> =
        messages.value.filter { it.authorId == authorId && it.status == MessageStatus.PENDING }.map { it.channelId }.distinct()

    override suspend fun find(authorId: String, clientMsgId: String): MessageEntity? =
        messages.value.firstOrNull { it.authorId == authorId && it.clientMsgId == clientMsgId }.also { afterFind() }

    /** A write that fails: nothing of it is stored. */
    var upsertFailure: Exception? = null

    /** Test hook after rows were written. */
    var afterUpsert: suspend () -> Unit = {}

    override suspend fun replaceSentUpTo(top: Long, messages: List<MessageEntity>, history: ChannelHistoryEntity) =
        asAWhole { super.replaceSentUpTo(top, messages, history) }

    override suspend fun upsertWithHistory(messages: List<MessageEntity>, history: ChannelHistoryEntity) =
        asAWhole { super.upsertWithHistory(messages, history) }

    /** A transaction commits as a whole even when its caller is cancelled meanwhile, and nothing of it stays when a write fails. */
    private suspend fun asAWhole(write: suspend () -> Unit) = withContext(NonCancellable) {
        val before = messages.value
        val draftsBefore = drafts.value
        val keptBefore = kept.value
        val lostBefore = lostRows.value
        try {
            write()
        } catch (error: Throwable) {
            messages.value = before
            drafts.value = draftsBefore
            kept.value = keptBefore
            lostRows.value = lostBefore
            throw error
        }
    }

    /** Test hook after a channel or everything was deleted. */
    var afterClear: suspend () -> Unit = {}

    /** Thrown instead of deleting a channel. */
    var deleteChannelFailure: Exception? = null

    /** Only the deletion of this channel fails with [deleteChannelFailure]; null: of any. */
    var deleteChannelFailureOf: String? = null

    override suspend fun deleteChannel(channelId: String, signIn: String?, author: String?, now: Long, only: Set<String>?, lost: List<LostTextEntity>) {
        deleteChannelFailure?.takeIf { (deleteChannelFailureOf ?: channelId) == channelId }?.let { throw it }
        super.deleteChannel(channelId, signIn, author, now, only, lost)
        afterClear()
    }

    override suspend fun clearConversationRow(channelId: String) {
        conversations?.deleteIds(listOf(channelId))
    }

    /** All or nothing, as in Room. */
    override suspend fun deleteChannelAndRow(channelId: String, signIn: String?, author: String?, now: Long, only: Set<String>?, lost: List<LostTextEntity>) {
        val before = messages.value
        val historyBefore = history.value
        val lostBefore = lostRows.value
        val keptBefore = kept.value
        val draftsBefore = drafts.value
        try {
            super.deleteChannelAndRow(channelId, signIn, author, now, only, lost)
        } catch (error: Throwable) {
            messages.value = before
            history.value = historyBefore
            kept.value = keptBefore
            drafts.value = draftsBefore
            lostRows.value = lostBefore
            throw error
        }
    }

    override suspend fun clear() {
        super.clear()
        afterClear()
    }

    /** Test hook after a channel's history was read, before the reader gets it. */
    var afterHistory: suspend () -> Unit = {}

    override suspend fun upsert(messages: List<MessageEntity>) {
        upsertFailure?.let { throw it }
        val byKey = this.messages.value.associateBy { it.authorId to it.clientMsgId }.toMutableMap()
        messages.forEach { byKey[it.authorId to it.clientMsgId] = it }
        this.messages.value = byKey.values.toList()
        afterUpsert()
    }

    override suspend fun delete(authorId: String, clientMsgId: String) {
        messages.value = messages.value.filterNot { it.authorId == authorId && it.clientMsgId == clientMsgId }
    }

    override suspend fun setStatus(authorId: String, clientMsgId: String, status: MessageStatus) {
        messages.value = messages.value.map { if (it.authorId == authorId && it.clientMsgId == clientMsgId) it.copy(status = status) else it }
        afterUpsert()
    }

    /** Thrown instead of writing chips: nothing of them is stored. */
    var reactionsFailure: Exception? = null
    val reactionWrites = mutableListOf<String>()

    override suspend fun setReactions(channelId: String, messageId: String, json: String?) {
        reactionsFailure?.let { throw it }
        reactionWrites += messageId
        messages.value = messages.value.map { if (it.channelId == channelId && it.id == messageId) it.copy(reactionsJson = json) else it }
    }

    /** Thrown instead of writing a message's tasks: nothing of it is stored. */
    var tasksFailure: Exception? = null

    override suspend fun setTasks(channelId: String, messageId: String, json: String?) {
        tasksFailure?.let { throw it }
        messages.update { rows -> rows.map { if (it.channelId == channelId && it.id == messageId) it.copy(tasksJson = json) else it } }
    }

    /** How often all rows with tasks were looked through. */
    var taskScans = 0

    override suspend fun withTasks(): List<MessageEntity> = messages.value.filter { it.tasksJson != null }.also { taskScans++ }

    override suspend fun findByIds(ids: List<String>): List<MessageEntity> = messages.value.filter { it.id in ids }

    /** Test hook when the workspace of a channel is looked up. */
    var beforeWorkspaceOf: suspend () -> Unit = {}

    override suspend fun workspaceIdOf(slug: String): String? = null

    override suspend fun channelsOf(slug: String): List<String> = conversations?.rows?.value.orEmpty().filter { it.workspaceSlug == slug }.map { it.id }

    override suspend fun workspaceOf(channelId: String): String? = beforeWorkspaceOf().let { conversations?.rows?.value?.firstOrNull { it.id == channelId }?.workspaceSlug }

    override fun observeById(id: String): Flow<MessageEntity?> = messages.map { rows -> rows.firstOrNull { it.id == id } }

    override suspend fun idsWithExtras(channelId: String): List<String> =
        messages.value.filter { it.channelId == channelId && (it.reactionsJson != null || it.threadReplyCount > 0) }.mapNotNull { it.id }

    override suspend fun clearExtras(messageIds: List<String>) {
        reactionsFailure?.let { throw it }
        messages.value = messages.value.map { if (it.id in messageIds) it.copy(reactionsJson = null, threadJson = null, threadReplyCount = 0) else it }
    }

    /** Thrown instead of writing a thread's summary: nothing of it is stored. */
    var threadFailure: Exception? = null

    override suspend fun mergeThread(messageId: String, json: String?, count: Int) {
        threadFailure?.let { throw it }
        messages.value = messages.value.map { if (it.id == messageId && it.threadReplyCount <= count) it.copy(threadJson = json, threadReplyCount = count) else it }
    }

    override suspend fun clearThread(messageId: String) {
        threadFailure?.let { throw it }
        messages.value = messages.value.map { if (it.id == messageId) it.copy(threadJson = null, threadReplyCount = 0) else it }
    }

    override suspend fun failPending(channelId: String) {
        messages.value = messages.value.map {
            if (it.channelId == channelId && it.status == MessageStatus.PENDING) it.copy(status = MessageStatus.FAILED) else it
        }
    }

    override fun observeHistory(channelId: String): Flow<ChannelHistoryEntity?> = history.map { it[channelId] }

    override suspend fun history(channelId: String): ChannelHistoryEntity? = history.value[channelId].also { afterHistory() }

    override suspend fun loadedChannels(): List<String> = history.value.keys.toList()

    /** Thrown when the channels on the device are asked for. */
    var storedChannelsFailure: Exception? = null

    override suspend fun storedUnlisted(): List<String> = storedChannels().let { it - listedOf(it).toSet() }

    var listedFailure: Exception? = null

    override suspend fun listedOf(channelIds: Collection<String>): List<String> {
        if (channelIds.isNotEmpty()) listedFailure?.let { throw it }
        return conversations?.rows?.value.orEmpty().map { it.id }.distinct().filter { it in channelIds }
    }

    override suspend fun storedChannels(): List<String> {
        storedChannelsFailure?.let { throw it }
        return (messages.value.map { it.channelId } + history.value.keys).distinct()
    }

    override suspend fun channelsWithUnsentOfOthers(signIn: String): List<String> =
        unsent().filter { it.signInId != null && it.signInId != signIn }.map { it.channelId }.distinct()

    override suspend fun seqs(channelId: String): List<Long> {
        beforeSeqs(channelId)
        return ordered(channelId).mapNotNull { it.seq }.also { afterSeqs(channelId) }
    }

    override suspend fun findById(id: String): MessageEntity? = messages.value.firstOrNull { it.id == id }.also { afterFind() }

    override suspend fun clearSentUpTo(channelId: String, top: Long) {
        messages.value = messages.value.filterNot {
            it.channelId == channelId && it.status == MessageStatus.SENT && (it.seq ?: Long.MAX_VALUE) <= top
        }
    }

    override suspend fun clearChannelMessages(channelId: String) {
        messages.value = messages.value.filterNot { it.channelId == channelId }
    }

    override suspend fun clearChannelHistory(channelId: String) {
        history.value = history.value - channelId
    }

    override suspend fun upsertHistory(history: ChannelHistoryEntity) {
        this.history.value = this.history.value + (history.channelId to history)
    }

    override fun observeMembers(slug: String): Flow<List<MemberEntity>> = members.map { list ->
        membersFailure?.let { failure -> throw failure }
        list.filter { it.workspaceSlug == slug }
    }

    /** As [observeFailure], for the members. */
    var membersFailure: Exception? = null

    /** Test hook: runs while the names are being read. */
    var onMembersOf: suspend () -> Unit = {}

    override suspend fun membersOf(userIds: List<String>): List<MemberEntity> {
        onMembersOf()
        return members.value.filter { it.userId in userIds }
    }

    override suspend fun clearMembers(slug: String) {
        members.value = members.value.filterNot { it.workspaceSlug == slug }
    }

    override suspend fun upsertMembers(members: List<MemberEntity>) {
        this.members.value = this.members.value.filterNot { old -> members.any { it.workspaceSlug == old.workspaceSlug && it.userId == old.userId } } + members
    }

    override suspend fun clearMessages() {
        messages.value = emptyList()
    }

    override suspend fun clearHistory() {
        history.value = emptyMap()
    }

    override suspend fun clearAllMembers() {
        members.value = emptyList()
    }

    val kept = MutableStateFlow<List<MessageEntity>>(emptyList())

    private fun MessageEntity.isKey(authorId: String, clientMsgId: String) = this.authorId == authorId && this.clientMsgId == clientMsgId

    override suspend fun unsent() = messages.value.filter { it.status != MessageStatus.SENT }

    override suspend fun allKept() = kept.value.map(::KeptMessageEntity)

    override suspend fun claimKept(authorId: String, signIn: String) {
        kept.value = kept.value.map { if (it.authorId == authorId) it.copy(signInId = signIn) else it }
    }

    override suspend fun claimUnsent(signIn: String) {
        messages.value = messages.value.map { if (it.status != MessageStatus.SENT && it.signInId == null) it.copy(signInId = signIn) else it }
    }

    override suspend fun deleteUnsentOfOthers(signIn: String) {
        messages.value = messages.value.filterNot { it.status != MessageStatus.SENT && it.signInId != null && it.signInId != signIn }
    }

    override suspend fun deleteUnsent(authorId: String, clientMsgId: String) {
        messages.value = messages.value.filterNot { it.isKey(authorId, clientMsgId) && it.status != MessageStatus.SENT }
    }

    override suspend fun unsettled(channelId: String) =
        messages.value.filter { it.channelId == channelId && it.status != MessageStatus.SENT && it.keptAt != null }

    override suspend fun noteSettled(authorId: String, clientMsgId: String, seq: Long?, keptAt: Long?) {
        messages.value = messages.value.map {
            val same = it.isKey(authorId, clientMsgId) && it.status != MessageStatus.SENT && it.keptAt != null
            if (same) it.copy(writtenAfterSeq = seq, keptAt = keptAt) else it
        }
    }

    override suspend fun noteFirstSend(authorId: String, clientMsgId: String, seq: Long?) {
        messages.value = messages.value.map {
            if (it.isKey(authorId, clientMsgId) && it.writtenAfterSeq == MessageEntity.NEVER_SENT) it.copy(writtenAfterSeq = seq) else it
        }
    }

    override suspend fun upsertKept(messages: List<KeptMessageEntity>) {
        val new = messages.map { it.message }
        kept.value = kept.value.filterNot { old -> new.any { it.isKey(old.authorId, old.clientMsgId) } } + new
    }

    override suspend fun kept(authorId: String) = kept.value.filter { it.authorId == authorId }.map(::KeptMessageEntity)

    override suspend fun deleteKept(authorId: String, clientMsgId: String): Int {
        val before = kept.value
        kept.value = before.filterNot { it.isKey(authorId, clientMsgId) }
        return before.size - kept.value.size
    }

    override suspend fun deleteKeptOf(authorId: String) {
        kept.value = kept.value.filterNot { it.authorId == authorId }
    }

    override suspend fun deleteKeptUntil(time: Long) {
        kept.value = kept.value.filterNot { (it.keptAt ?: Long.MAX_VALUE) <= time }
    }

    override suspend fun insertMissing(messages: List<MessageEntity>) {
        this.messages.value += messages.filter { new -> this.messages.value.none { it.isKey(new.authorId, new.clientMsgId) } }
    }

    val drafts = MutableStateFlow<List<DraftEntity>>(emptyList())

    /** Thrown instead of reading or writing a draft. */
    var draftFailure: Exception? = null

    /** How often a draft was written or deleted. */
    var draftWrites = 0

    /** Test hook before each write, also one that fails. */
    var onDraftWrite: () -> Unit = {}

    private fun writeDrafts(change: (List<DraftEntity>) -> List<DraftEntity>) {
        onDraftWrite()
        draftFailure?.let { throw it }
        drafts.value = change(drafts.value)
    }

    override suspend fun drafts(authorId: String): List<DraftEntity> {
        draftFailure?.let { throw it }
        return drafts.value.filter { it.authorId == authorId }
    }

    override suspend fun draftIds(channelId: String, signIn: String, author: String?) =
        drafts.value.filter { it.channelId == channelId && (it.signInId == signIn || it.authorId == author) }.map { it.id }

    override suspend fun draftsIn(channelId: String, signIn: String, author: String?) =
        drafts.value.filter { it.channelId == channelId && (it.signInId == signIn || it.authorId == author) }

    val lostRows = MutableStateFlow<List<LostTextEntity>>(emptyList())

    /** Thrown instead of writing a lost text on its own. */
    var lostFailure: Exception? = null

    override suspend fun putLost(texts: List<LostTextEntity>) =
        lostRows.update { all -> all.filterNot { old -> texts.any { it.authorId == old.authorId && it.key == old.key } } + texts }

    override suspend fun lost(authorId: String) = lostRows.value.filter { it.authorId == authorId }.sortedBy { it.lostAt }

    override suspend fun deleteLost(authorId: String, key: String) = lostRows.update { all -> all.filterNot { it.authorId == authorId && it.key == key } }

    override suspend fun lostOwners() = lostRows.value.map { DraftOwner(it.authorId, it.signInId) }.distinct()

    override suspend fun deleteLostOf(authorId: String, signInId: String) = lostRows.update { all -> all.filterNot { it.authorId == authorId && it.signInId == signInId } }

    override suspend fun deleteLostUntil(time: Long) = lostRows.update { all -> all.filterNot { it.lostAt <= time } }

    override suspend fun claimLost(authorId: String, signIn: String) = lostRows.update { all -> all.map { if (it.authorId == authorId) it.copy(signInId = signIn) else it } }

    override suspend fun storeLost(texts: List<LostTextEntity>, gone: List<Pair<String, String>>) = asAWhole {
        lostFailure?.let { throw it }
        super.storeLost(texts, gone)
    }

    override suspend fun draftChannels(author: String) = drafts(author).map { it.channelId }.distinct()

    override suspend fun waitingReplyChannels(author: String) = drafts(author).filter { it.isWaiting }.map { it.channelId }.distinct()

    override suspend fun draftOwners() = drafts.value.map { DraftOwner(it.authorId, it.signInId) }.distinct()

    override suspend fun putDraft(draft: DraftEntity) = writeDrafts { all ->
        all.filterNot { it.authorId == draft.authorId && it.channelId == draft.channelId && it.slot == draft.slot && it.id == draft.id } + draft
    }

    override suspend fun upsertDraft(draft: DraftEntity) = asAWhole { super.upsertDraft(draft) }

    override suspend fun deleteDrafts(ids: List<String>) = if (ids.isEmpty()) Unit else writeDrafts { all -> all.filterNot { it.id in ids } }

    override suspend fun deleteDraft(authorId: String, channelId: String, slot: String) = writeDrafts { all ->
        draftWrites += 1
        all.filterNot { it.authorId == authorId && it.channelId == channelId && it.slot == slot && it.sentAt == null }
    }

    override suspend fun deleteDraftsOf(authorId: String, signInId: String) =
        writeDrafts { all -> all.filterNot { it.authorId == authorId && it.signInId == signInId } }

    override suspend fun keepDrafts(now: Long, except: String?) {
        drafts.update { all -> all.map { if (it.keptAt == null && it.signInId != except) it.copy(keptAt = now) else it } }
    }

    override suspend fun claimDrafts(authorId: String, signIn: String) {
        drafts.update { all ->
            all.map {
                val isStopped = it.sentAt != null && it.failure == null && (it.keptAt != null || it.signInId != signIn)
                if (it.authorId == authorId) it.copy(signInId = signIn, keptAt = null, failure = if (isStopped) ReplyFailure.STOPPED else it.failure) else it
            }
        }
    }

    override suspend fun deleteDraftsKeptUntil(time: Long) {
        drafts.update { all -> all.filterNot { (it.keptAt ?: Long.MAX_VALUE) <= time } }
    }

    override suspend fun upsertSent(message: MessageEntity, draft: SentDraft?) = asAWhole { super.upsertSent(message, draft) }

    override suspend fun upsertKeptSent(message: KeptMessageEntity, draft: SentDraft?) = asAWhole { super.upsertKeptSent(message, draft) }
}


/**
 * The file signing half of the api: batches are counted, answers and failures are steered.
 * `now` is the server's clock, `time` the test's virtual time for observing retry delays.
 */
class FakeFilesApi(
    private val now: () -> Long,
    private val time: () -> Long = { 0L },
) : FilesApi {
    val signRequests = mutableListOf<List<UUID>>()
    val signTimes = mutableListOf<Long>()
    var signAnswer: suspend (List<UUID>) -> List<FilesSign200ResponseFilesInner> = { ids -> ids.map { signed(it) } }
    var failures = 0
    var failForever = false
    var failure: Exception = java.io.IOException("offline")

    fun signed(id: UUID) = FilesSign200ResponseFilesInner.FilesSign200ResponseFilesInnerOneOfValue(
        FilesSign200ResponseFilesInnerOneOf(
            id = id,
            previewUrl = java.net.URI("https://objects.example/$id/preview"),
            status = FilesSign200ResponseFilesInnerOneOf.Status.SIGNED,
            thumbUrl = java.net.URI("https://objects.example/$id/thumb"),
            url = java.net.URI("https://objects.example/$id/original"),
        ),
    )

    override suspend fun filesSign(filesSignRequest: FilesSignRequest): FilesSign200Response {
        signRequests += filesSignRequest.ids
        signTimes += time()
        if (failForever || failures > 0) {
            if (failures > 0) failures -= 1
            throw failure
        }
        return FilesSign200Response(
            expiresAt = OffsetDateTime.ofInstant(java.time.Instant.ofEpochMilli(now() + 600_000L), java.time.ZoneOffset.UTC),
            files = signAnswer(filesSignRequest.ids),
        )
    }

    /** The upload half (UL-615): every request is kept, the answers are steered. */
    val uploadRequests = mutableListOf<FilesCreateUploadUrlRequest>()
    val completed = mutableListOf<UUID>()
    var createAnswer: suspend (FilesCreateUploadUrlRequest) -> FilesCreateUploadUrl201Response = { issued(it) }
    var completeAnswer: suspend (UUID) -> FilesCreateUploadUrl201ResponseFile = { uploadedFile(it) }

    fun uploadedFile(id: UUID, status: String = "READY"): FilesCreateUploadUrl201ResponseFile {
        val request = uploadRequests[id.leastSignificantBits.toInt() - 1]
        return FilesCreateUploadUrl201ResponseFile(
            channelId = request.channelId,
            createdAt = EPOCH,
            id = id,
            mime = request.mime,
            name = request.name,
            propertySize = request.propertySize,
            status = status,
            taskId = null,
            uploaderId = ME,
        )
    }

    /** The n-th request gets the n-th file and link. */
    fun issued(request: FilesCreateUploadUrlRequest): FilesCreateUploadUrl201Response {
        val n = uploadRequests.indexOfLast { it === request } + 1L
        return FilesCreateUploadUrl201Response(
            expiresAt = EPOCH,
            file = uploadedFile(fileId(n), "PENDING"),
            uploadHeaders = FilesCreateUploadUrl201ResponseUploadHeaders(contentType = request.mime),
            uploadUrl = java.net.URI("https://objects.example/put/$n"),
        )
    }

    fun fileId(n: Long) = UUID(0x4000, n)

    override suspend fun filesComplete(fileId: UUID): FilesCreateUploadUrl201ResponseFile {
        completed += fileId
        return completeAnswer(fileId)
    }

    override suspend fun filesCreateUploadUrl(filesCreateUploadUrlRequest: FilesCreateUploadUrlRequest): FilesCreateUploadUrl201Response {
        uploadRequests += filesCreateUploadUrlRequest
        return createAnswer(filesCreateUploadUrlRequest)
    }

    override suspend fun filesDownload(fileId: UUID, `as`: FileDownloadDisposition?) = unused()
}
