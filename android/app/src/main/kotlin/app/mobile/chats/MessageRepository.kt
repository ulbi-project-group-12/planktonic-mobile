package app.mobile.chats

import app.mobile.api.apis.MessagesApi
import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.MessagesUpdateRequest
import app.mobile.auth.SignOutHook
import app.mobile.data.Clock
import app.mobile.data.local.ChannelHistoryEntity
import app.mobile.data.local.CurrentUserDao
import app.mobile.data.local.MemberEntity
import app.mobile.data.local.MessageDao
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import java.io.IOException
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** What one pass over a channel's send queue ended with. */
enum class DrainResult {
    /** Nothing is left pending: every message was sent or refused for good. */
    Done,

    /** The network or the server failed: try again later, same clientMsgIds. */
    Retry,
}

/** How an edit or a delete of the user's own message ended (UL-519). */
sealed interface ChangeResult {
    data object Done : ChangeResult

    /** Blank or too long: nothing was sent. */
    data object Invalid : ChangeResult

    /** 409: someone else changed it first; the newer copy is read in its place. */
    data object Conflict : ChangeResult

    data object Forbidden : ChangeResult

    /** 404: the message or its channel is gone. */
    data object Gone : ChangeResult

    data object Offline : ChangeResult

    data object Unavailable : ChangeResult
}


/** Whether a wire message is new or a change to one already shown. */
enum class LiveMessageKind { NEW, UPDATED, DELETED }

/** A message as it arrived on the realtime connection. */
data class LiveMessage(val kind: LiveMessageKind, val message: MessagesList200ResponseMessagesInner)

/** One raw page read for an in-memory history window. */
data class WindowPage(
    val messages: List<MessageEntity>,
    val hasMoreBefore: Boolean,
    val hasMoreAfter: Boolean,
)

/** How an edit or a delete of a message shown only in a window ended. */
sealed interface WindowChangeResult {
    /** The server's copy, or null when nothing had to change. */
    data class Done(val message: MessageEntity?) : WindowChangeResult

    data object Invalid : WindowChangeResult

    /** Changed elsewhere first: the server's copy now, or null when it could not be read. */
    data class Conflict(val current: MessageEntity?) : WindowChangeResult

    data object Forbidden : WindowChangeResult

    data object Gone : WindowChangeResult

    data object Offline : WindowChangeResult

    data object Unavailable : WindowChangeResult
}

sealed interface SendResult {
    data object Queued : SendResult

    /** Empty, or longer than [MESSAGE_BODY_MAX_LENGTH]. */
    data object Invalid : SendResult

    /** No signed-in user is stored, so there is no author to send as. */
    data object SignedOut : SendResult
}

/** MESSAGE_BODY_MAX_LENGTH in packages/contracts/src/message.ts. */
const val MESSAGE_BODY_MAX_LENGTH = 4000

/**
 * A channel's feed offline-first (UL-517): Room holds the messages and the screen observes them.
 *
 * - [refreshLatest] reads the newest page. It overlaps what is stored, or, when it does not reach
 *   it, replaces it, so the feed never has a gap. Older pages come with [loadOlder], upward.
 * - [send] writes the message to Room as PENDING with a fresh UUIDv7 clientMsgId and hands the
 *   channel to the send queue ([SendScheduler]). Only the server's answer marks it SENT: the
 *   server's copy, keyed by (author, clientMsgId) like the server's idempotency, replaces the local
 *   one in place. A failed message is sent again with the same clientMsgId ([retry]), so the server
 *   returns the stored message instead of creating a duplicate.
 */
@Singleton
class MessageRepository @Inject constructor(
    private val dao: MessageDao,
    private val messagesApi: MessagesApi,
    private val workspaceApi: WorkspaceApi,
    private val currentUserDao: CurrentUserDao,
    private val scheduler: SendScheduler,
    private val clock: Clock,
) : SignOutHook {
    private val liveMessagesFlow = MutableSharedFlow<LiveMessage>(extraBufferCapacity = 64)

    /**
     * Every write to Room's messages that depends on what is stored reads and writes under this lock;
     * requests stay outside it. An answer that was out meanwhile checks [removals] and the run again.
     */
    private val runMutex = Mutex()
    private val channelRemovals = ConcurrentHashMap<String, Int>()

    @Volatile
    private var signOuts = 0

    /** Grows when the channel's messages must leave the device; a window read before that never joins. */
    fun removals(channelId: String): Int = signOuts + (channelRemovals[channelId.lowercase()] ?: 0)

    /** Live wire copies, before Room decides whether they belong to its newest run. */
    val liveMessages: SharedFlow<LiveMessage> = liveMessagesFlow

    /** Publishes a realtime copy for open windows, then applies it to Room's run when it belongs there. */
    suspend fun receiveLive(kind: LiveMessageKind, message: MessagesList200ResponseMessagesInner) {
        // Open feeds convert the copy in their own coroutines, where a malformed one would be a crash.
        if (message.seq.toLongOrNull() == null) return
        liveMessagesFlow.emit(LiveMessage(kind, message))
        applyLive(message)
    }

    fun observe(channelId: String): Flow<List<MessageEntity>> = dao.observe(channelId).distinctUntilChanged()

    fun observeHasMoreBefore(channelId: String): Flow<Boolean> =
        dao.observeHistory(channelId).map { it?.hasMoreBefore ?: false }.distinctUntilChanged()

    /** Member names by user id, for the authors of a workspace's feeds. */
    fun observeMemberNames(slug: String): Flow<Map<String, String>> =
        dao.observeMembers(slug).map { rows -> rows.associate { it.userId to it.name } }.distinctUntilChanged()

    suspend fun refreshMembers(slug: String) {
        val members = workspaceApi.workspaceListMembers(slug)
        dao.replaceMembers(slug, members.map { MemberEntity(slug, it.userId.toString(), it.name) })
    }

    /** Reads the newest page; throws when the request fails. */
    suspend fun refreshLatest(channelId: String) {
        val removals = removals(channelId)
        val page = messagesApi.messagesList(UUID.fromString(channelId))
        val rows = page.messages.map { it.toEntity() }
        val gap = runMutex.withLock {
            removals == removals(channelId) && storeNewest(channelId, rows, page.hasMore)
        }
        if (gap) catchUp(channelId)
    }

    /**
     * Under [runMutex]: a page that reached the live end. The run is read here, after the request,
     * because a window may have joined it or a later page replaced it meanwhile. True when a live
     * message that came after the page stood beyond a gap: it is dropped, to be read again in its place.
     */
    private suspend fun storeNewest(channelId: String, rows: List<MessageEntity>, hasMoreBefore: Boolean): Boolean {
        val stored = dao.seqs(channelId)
        val runFirst = stored.minOrNull()
        val runEnd = syncedSeq(stored)
        val first = rows.mapNotNull { it.seq }.minOrNull()
        val top = rows.mapNotNull { it.seq }.maxOrNull()
        when {
            first == null || top == null -> {
                if (stored.isEmpty()) dao.upsertHistory(ChannelHistoryEntity(channelId, hasMoreBefore))
            }
            runFirst == null || runEnd == null || first > runEnd + 1 -> {
                // First load, or a page that does not reach the run: start from it. Live messages newer
                // than the page stay, and so do newer copies of its own messages.
                val newest = rows.map { newerStored(it) ?: it }
                dao.replaceSentUpTo(top, newest, ChannelHistoryEntity(channelId, hasMoreBefore))
            }
            // An answer older than the run that replaced what it was asked for.
            top + 1 < runFirst -> Unit
            else -> {
                val movesStart = first < runFirst || dao.history(channelId) == null
                store(rows, if (movesStart) ChannelHistoryEntity(channelId, hasMoreBefore) else null)
            }
        }
        val seqs = dao.seqs(channelId)
        val end = syncedSeq(seqs)
        val gap = end != null && seqs.last() > end
        if (gap) dao.clearSentAfter(channelId, end)
        return gap
    }

    /** Reads the page before the oldest stored message; throws when the request fails. */
    suspend fun loadOlder(channelId: String) {
        val removals = removals(channelId)
        val oldest = dao.minSeq(channelId) ?: return refreshLatest(channelId)
        val page = messagesApi.messagesList(UUID.fromString(channelId), beforeSeq = oldest.toString())
        runMutex.withLock {
            // The run was replaced, extended or removed meanwhile: the page is not the one before it.
            if (removals != removals(channelId) || dao.minSeq(channelId) != oldest) return
            store(page.messages.map { it.toEntity() }, ChannelHistoryEntity(channelId, page.hasMore))
        }
    }

    /** The first seq and the end of Room's gapless run, when the channel is loaded at all. */
    suspend fun seqRange(channelId: String): SeqRange? {
        val seqs = dao.seqs(channelId)
        val first = seqs.minOrNull() ?: return null
        val end = syncedSeq(seqs) ?: return null
        return SeqRange(first, end)
    }

    /** The window's first page around [seq], without touching Room. */
    suspend fun readWindowAround(channelId: String, seq: Long, limit: Int): WindowPage {
        val page = messagesApi.messagesList(UUID.fromString(channelId), aroundSeq = seq.toString(), limit = limit.toString())
        return WindowPage(
            messages = page.messages.map { it.toEntity() },
            hasMoreBefore = page.hasMore,
            hasMoreAfter = page.hasMoreAfter ?: true,
        )
    }

    /** The next window page upward, without touching Room. */
    suspend fun readWindowBefore(channelId: String, beforeSeq: Long, limit: Int): WindowPage {
        val page = messagesApi.messagesList(UUID.fromString(channelId), beforeSeq = beforeSeq.toString(), limit = limit.toString())
        return WindowPage(
            messages = page.messages.map { it.toEntity() },
            hasMoreBefore = page.hasMore,
            hasMoreAfter = false,
        )
    }

    /** The next window page downward, without touching Room. */
    suspend fun readWindowAfter(channelId: String, afterSeq: Long, limit: Int): WindowPage {
        val page = messagesApi.messagesList(UUID.fromString(channelId), afterSeq = afterSeq.toString(), limit = limit.toString())
        return WindowPage(
            messages = page.messages.map { it.toEntity() },
            hasMoreBefore = false,
            hasMoreAfter = page.hasMore,
        )
    }

    /**
     * Joins a contiguous window to Room's run. False means there is still a hole: nothing is stored,
     * because Room must never hold two pieces of a channel with unknown messages between them. Nor is
     * anything stored when the channel was removed since [removals] was read.
     */
    suspend fun joinWindow(
        channelId: String,
        rows: List<MessageEntity>,
        hasMoreBefore: Boolean,
        removals: Int = removals(channelId),
    ): Boolean = runMutex.withLock {
        if (removals != removals(channelId)) return false
        val seqs = rows.mapNotNull { it.seq }.distinct().sorted()
        if (seqs.size != rows.size || seqs.isEmpty()) return false
        seqs.zipWithNext().forEach { (seq, next) -> if (next != seq + 1) return false }
        val run = seqRange(channelId)
        if (run != null && (seqs.first() > run.last + 1 || seqs.last() + 1 < run.first)) return false
        // Only a window reaching past the run's first row moves the older end.
        val joinedHasMoreBefore = if (run != null && seqs.first() > run.first) {
            dao.history(channelId)?.hasMoreBefore ?: hasMoreBefore
        } else {
            hasMoreBefore
        }
        store(rows, ChannelHistoryEntity(channelId, joinedHasMoreBefore))
        true
    }

    /** Converts a wire copy for a window or a live event. */
    fun entityFromWire(message: MessagesList200ResponseMessagesInner): MessageEntity = message.toEntity()

    suspend fun send(channelId: String, body: String): SendResult {
        if (body.isBlank() || body.length > MESSAGE_BODY_MAX_LENGTH) return SendResult.Invalid
        val author = currentUserDao.observe().first()?.id ?: return SendResult.SignedOut
        val now = clock.now()
        dao.upsert(
            listOf(
                MessageEntity(
                    authorId = author,
                    clientMsgId = Uuid7.generate(now).toString(),
                    channelId = channelId,
                    id = null,
                    seq = null,
                    body = body,
                    createdAt = now,
                    editedAt = null,
                    deleted = false,
                    deletedByModerator = false,
                    version = 1,
                    status = MessageStatus.PENDING,
                ),
            ),
        )
        scheduler.schedule(channelId)
        return SendResult.Queued
    }

    /** Sends a failed message again, with the clientMsgId it was first sent with. */
    suspend fun retry(authorId: String, clientMsgId: String) {
        val message = runMutex.withLock {
            val failed = dao.find(authorId, clientMsgId)?.takeIf { it.status == MessageStatus.FAILED } ?: return
            dao.setStatus(authorId, clientMsgId, MessageStatus.PENDING)
            failed
        }
        scheduler.schedule(message.channelId)
    }

    /** The signed-in user's id: their own messages are the ones they may edit and delete. */
    fun observeCurrentUserId(): Flow<String?> = currentUserDao.observe().map { it?.id }.distinctUntilChanged()

    /**
     * Edits one of the user's sent messages, optimistically (UL-519): the new text shows at once and
     * goes back if the server refuses. The server checks the author; [version] guards against an
     * edit made elsewhere in between (409).
     */
    suspend fun edit(authorId: String, clientMsgId: String, body: String): ChangeResult {
        if (body.isBlank() || body.length > MESSAGE_BODY_MAX_LENGTH) return ChangeResult.Invalid
        val before = runMutex.withLock {
            val stored = dao.find(authorId, clientMsgId) ?: return ChangeResult.Gone
            if (stored.id == null) return ChangeResult.Invalid
            if (stored.deleted) return ChangeResult.Gone
            if (stored.body == body) return ChangeResult.Done
            showChange(stored, stored.copy(body = body, editedAt = clock.now()))
            stored
        }
        return change(before) {
            messagesApi.messagesUpdate(UUID.fromString(before.channelId), UUID.fromString(before.id), MessagesUpdateRequest(body = body, version = before.version))
        }
    }

    /** Deletes one of the user's sent messages, optimistically; a refusal brings it back. */
    suspend fun delete(authorId: String, clientMsgId: String): ChangeResult {
        val before = runMutex.withLock {
            val stored = dao.find(authorId, clientMsgId) ?: return ChangeResult.Done
            if (stored.deleted) return ChangeResult.Done
            if (stored.id == null) {
                // Never reached the server (a failed send): it only has to leave the device.
                dao.delete(authorId, clientMsgId)
                return ChangeResult.Done
            }
            showChange(stored, stored.copy(body = "", deleted = true))
            stored
        }
        return change(before) { messagesApi.messagesDelete(UUID.fromString(before.channelId), UUID.fromString(before.id)) }
    }

    /** Under [runMutex]: the optimistic copy; a caller cancelled here sends nothing, so it goes back at once. */
    private suspend fun showChange(before: MessageEntity, after: MessageEntity) {
        try {
            dao.upsert(listOf(after))
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { dao.upsert(listOf(before)) }
            throw cancelled
        }
    }

    private suspend fun change(before: MessageEntity, request: suspend () -> MessagesList200ResponseMessagesInner): ChangeResult {
        val failure = try {
            storeAnswer(request().toEntity())
            return ChangeResult.Done
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) { rollBack(before) }
            throw cancelled
        } catch (error: HttpException) {
            when (error.code()) {
                403 -> ChangeResult.Forbidden
                404 -> ChangeResult.Gone
                409 -> ChangeResult.Conflict
                else -> ChangeResult.Unavailable
            }
        } catch (_: IOException) {
            ChangeResult.Offline
        }
        rollBack(before)
        if (failure == ChangeResult.Conflict) {
            // The newer copy, so the next attempt starts from it.
            try {
                refreshLatest(before.channelId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
        return failure
    }

    /** The copy from before the optimistic change, unless a newer one arrived or the message left Room meanwhile. */
    private suspend fun rollBack(before: MessageEntity) = runMutex.withLock {
        val now = dao.find(before.authorId, before.clientMsgId)
        if (now != null && now.version <= before.version) dao.upsert(listOf(before))
    }

    /**
     * One pass over the channel's queue, oldest first. A refusal (400/403/404/409) fails that message
     * for good and the pass goes on; a network error, a 401 the refresh did not cure, a 429 or a 5xx
     * stops the pass for a later retry, so the order of what is left stays.
     */
    suspend fun drain(channelId: String): DrainResult {
        for (message in dao.pending(channelId)) {
            try {
                val saved = messagesApi.messagesCreate(
                    UUID.fromString(channelId),
                    MessagesCreateRequest(clientMsgId = UUID.fromString(message.clientMsgId), body = message.body),
                )
                storeAnswer(saved.toEntity())
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: HttpException) {
                if (error.code() in PERMANENT_FAILURES) {
                    dao.setStatus(message.authorId, message.clientMsgId, MessageStatus.FAILED)
                } else {
                    return DrainResult.Retry
                }
            } catch (_: IOException) {
                return DrainResult.Retry
            }
        }
        return DrainResult.Done
    }


    /** Edits a message that lives only in a window; the optimistic copy is the caller's. */
    suspend fun editWindow(before: MessageEntity, body: String): WindowChangeResult {
        if (body.isBlank() || body.length > MESSAGE_BODY_MAX_LENGTH) return WindowChangeResult.Invalid
        val id = before.id ?: return WindowChangeResult.Invalid
        if (before.deleted) return WindowChangeResult.Gone
        if (before.body == body) return WindowChangeResult.Done(null)
        val result = windowChange {
            messagesApi.messagesUpdate(
                UUID.fromString(before.channelId),
                UUID.fromString(id),
                MessagesUpdateRequest(body = body, version = before.version),
            )
        }
        // The newer copy, so the next attempt starts from it.
        return if (result is WindowChangeResult.Conflict) WindowChangeResult.Conflict(readMessage(before)) else result
    }

    /** The server's copy of one message now, or null when it cannot be read. */
    private suspend fun readMessage(known: MessageEntity): MessageEntity? {
        val seq = known.seq ?: return null
        return try {
            readWindowAfter(known.channelId, seq - 1, 1).messages.firstOrNull { it.id == known.id }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    /** Deletes a message that lives only in a window; the optimistic copy is the caller's. */
    suspend fun deleteWindow(before: MessageEntity): WindowChangeResult {
        if (before.deleted) return WindowChangeResult.Done(null)
        val id = before.id ?: return WindowChangeResult.Invalid
        return windowChange {
            messagesApi.messagesDelete(UUID.fromString(before.channelId), UUID.fromString(id))
        }
    }

    /** A change made in a window was accepted: Room takes the answer too, if the message is there by now. */
    suspend fun storeWindowAnswer(answer: MessageEntity) = storeAnswer(answer)

    /** The server's copy of one message; one that left Room while the request was out does not come back. */
    private suspend fun storeAnswer(answer: MessageEntity) {
        runMutex.withLock {
            if (dao.find(answer.authorId, answer.clientMsgId) != null) store(listOf(answer))
        }
    }

    private suspend fun windowChange(request: suspend () -> MessagesList200ResponseMessagesInner): WindowChangeResult {
        return try {
            WindowChangeResult.Done(request().toEntity())
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            when (error.code()) {
                403 -> WindowChangeResult.Forbidden
                404 -> WindowChangeResult.Gone
                409 -> WindowChangeResult.Conflict(null)
                else -> WindowChangeResult.Unavailable
            }
        } catch (_: IOException) {
            WindowChangeResult.Offline
        }
    }

    /**
     * A live `message:new`, `message:updated` or `message:deleted` (UL-518). Only a feed loaded here
     * takes it (another one reads fresh when opened). A message above a hole in the feed means
     * something was lost on the way: the feed catches up from below the hole.
     */
    suspend fun applyLive(message: MessagesList200ResponseMessagesInner) {
        val channelId = message.channelId.toString()
        val synced = runMutex.withLock {
            if (dao.history(channelId) == null) return
            syncedSeq(dao.seqs(channelId)).also { store(listOf(message.toEntity())) }
        }
        if (synced != null && message.seq.toLong() > synced + 1) catchUp(channelId)
    }

    /**
     * The catch-up after a reconnect or a seq gap (`catchUp` in packages/contracts/src/feed-sync.ts):
     * the page after the end of the feed's gapless run; when more than a page was missed, the newest
     * page instead, and the confirmed messages below it go (a reset forgets the gap). Throws when a
     * request fails.
     */
    suspend fun catchUp(channelId: String) {
        val removals = removals(channelId)
        val synced = syncedSeq(dao.seqs(channelId)) ?: return refreshLatest(channelId)
        val id = UUID.fromString(channelId)
        val missed = messagesApi.messagesList(id, afterSeq = synced.toString())
        val latest = if (missed.hasMore) messagesApi.messagesList(id) else null
        val rows = (latest ?: missed).messages.map { it.toEntity() }
        runMutex.withLock {
            // What follows a stored message always has older ones before it.
            if (removals == removals(channelId)) storeNewest(channelId, rows, hasMoreBefore = latest?.hasMore ?: true)
        }
    }

    /** Every feed loaded here catches up; one that fails does not stop the others. */
    suspend fun catchUpAll() {
        var failure: Exception? = null
        for (channelId in dao.loadedChannels()) {
            try {
                catchUp(channelId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure = failure ?: error
            }
        }
        failure?.let { throw it }
    }

    /** `channel:removed`: the user can no longer read these channels; their messages go. */
    suspend fun removeChannels(ids: List<String>) {
        runMutex.withLock {
            ids.forEach { id ->
                channelRemovals.merge(id.lowercase(), 1, Int::plus)
                dao.deleteChannel(id)
            }
        }
    }

    /** Under [runMutex]: server copies into Room, except those older than the stored ones, with [history] if it changes. */
    private suspend fun store(rows: List<MessageEntity>, history: ChannelHistoryEntity? = null) {
        val fresh = rows.filter { newerStored(it) == null }
        if (history != null) dao.upsertWithHistory(fresh, history) else if (fresh.isNotEmpty()) dao.upsert(fresh)
    }

    /**
     * The stored copy of [row] when it is the later one (`isStaleCopy` in feed-sync.ts): a higher
     * version, or a delete [row] would undo.
     */
    private suspend fun newerStored(row: MessageEntity): MessageEntity? {
        val known = row.id?.let { dao.findById(it) } ?: dao.find(row.authorId, row.clientMsgId)
        return known?.takeIf { it.status == MessageStatus.SENT && isStaleCopy(it, row) }
    }

    suspend fun failPending(channelId: String) {
        dao.failPending(channelId)
    }

    /** Unsent messages go with the account: they were written as the user who signed out. */
    override suspend fun onSignOut() {
        scheduler.cancelAll()
        runMutex.withLock {
            signOuts += 1
            dao.clear()
        }
    }

    companion object {
        /** `syncedSeq` in feed-sync.ts: the end of the gapless run from the lowest stored seq. */
        fun syncedSeq(seqs: List<Long>): Long? {
            val sorted = seqs.distinct().sorted()
            var end = sorted.firstOrNull() ?: return null
            for (seq in sorted.drop(1)) {
                if (seq != end + 1) break
                end = seq
            }
            return end
        }

        /** `isStaleCopy` in feed-sync.ts. */
        fun isStaleCopy(known: MessageEntity, incoming: MessageEntity): Boolean =
            (known.deleted && !incoming.deleted) || incoming.version < known.version

        private val PERMANENT_FAILURES = setOf(400, 403, 404, 409, 413, 422)

        private fun MessagesList200ResponseMessagesInner.toEntity() = MessageEntity(
            authorId = authorId.toString(),
            clientMsgId = clientMsgId.toString(),
            channelId = channelId.toString(),
            id = id.toString(),
            seq = seq.toLong(),
            body = body,
            createdAt = createdAt.toInstant().toEpochMilli(),
            editedAt = editedAt?.toInstant()?.toEpochMilli(),
            deleted = deletedAt != null,
            deletedByModerator = deletedByModerator,
            version = version,
            status = MessageStatus.SENT,
        )
    }
}
