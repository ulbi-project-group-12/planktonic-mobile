package app.mobile.realtime

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.auth.SignOutHook
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.di.ApplicationScope
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import javax.inject.Inject
import javax.inject.Singleton

/**
 * What the app does with the realtime connection (UL-518): events of packages/contracts/src/realtime.ts
 * go into Room, where the screens see them; each connect first catches up through REST.
 */
@Singleton
class RealtimeSync @Inject constructor(
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val workspaces: WorkspaceRepository,
    @ApplicationScope private val scope: CoroutineScope,
) : RealtimeHandler, SignOutHook {
    /** One live position waiting for the profile or for the channel's first list row. */
    private data class PendingMessage(val channelId: String, val seq: Long, val authorId: String, val mention: Boolean = false)

    /**
     * Events that wait for the profile (is it the user's own?). Every position is kept in arrival
     * order: counts are no seq distances, and events that arrived before the first list answer must
     * still floor that answer. Once authorship is known the ledger accepts positions even before
     * the channel's row exists.
     */
    private val pendingMessages = linkedSetOf<PendingMessage>()

    private data class WaitingRead(val seq: Long, val unreadCount: Int?, val mentionCount: Int?)

    /** `read:updated` events that wait for the channel's list row, the furthest of each channel. */
    private val pendingReads = mutableMapOf<String, WaitingRead>()
    private val pendingLock = Mutex()

    /** Asks for the current list once more; requests made while one is being read become one. */
    private val listReloads = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    private var currentUserId: String? = null

    init {
        // Beside the connection, not in it: a slow list must hold up neither the next event nor the
        // answer to a ping, and a burst of edits is one reload.
        scope.launch {
            for (request in listReloads) refreshCurrentList()
        }
        scope.launch {
            conversations.countSettlementRequests.collect { listReloads.trySend(Unit) }
        }
        // Room is the invalidation signal: a row added by any list refresh lets waiting events in.
        scope.launch {
            workspaces.current.collectLatest { workspace ->
                if (workspace != null) conversations.observe(workspace.slug).collect { flushPendingMessages() }
            }
        }
        scope.launch {
            messages.observeCurrentUserId().collect { userId ->
                currentUserId = userId
                pendingLock.withLock {
                    // No profile is not a sign-out (a refresh replaces the row): onSignOut clears.
                    if (userId != null) flushPendingLocked(userId)
                }
            }
        }
    }

    override suspend fun onConnected() {
        // Channel lists may have changed while away (joined, left, renamed): read the current one.
        currentSlug()?.let { slug ->
            try {
                conversations.refresh(slug)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
            }
        }
        messages.catchUpAll()
        flushPendingMessages()
    }

    override suspend fun onEvent(name: String, payload: JsonElement?) {
        val data = payload as? JsonObject ?: return
        when (name) {
            MESSAGE_NEW -> data["message"]?.let { element ->
                val message = decodeMessage(element)
                val seq = message.seq.toLongOrNull() ?: return@let
                applyMessageCounter(message.channelId.toString(), seq, message.authorId.toString())
                messages.receiveLive(LiveMessageKind.NEW, message)
            }
            MESSAGE_UPDATED, MESSAGE_DELETED -> {
                data["message"]?.let {
                    val kind = if (name == MESSAGE_UPDATED) LiveMessageKind.UPDATED else LiveMessageKind.DELETED
                    messages.receiveLive(kind, decodeMessage(it))
                }
                // An edit can remove a mention and a deletion always does: the list has the count.
                listReloads.trySend(Unit)
            }
            READ_UPDATED -> {
                val channelId = text(data, "channelId") ?: return
                val seq = text(data, "lastReadSeq")?.toLongOrNull() ?: return
                applyReadCounter(channelId, WaitingRead(seq, number(data, "unreadCount"), number(data, "mentionCount")))
            }
            MENTION_NEW -> {
                val channelId = text(data, "channelId") ?: return
                val seq = text(data, "seq")?.toLongOrNull() ?: return
                applyMentionCounter(channelId, seq, text(data, "authorId").orEmpty())
            }
            CHANNEL_REMOVED -> {
                val ids = (data["channelIds"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: return
                messages.removeChannels(ids)
                conversations.removeChannels(ids)
                pendingLock.withLock {
                    pendingMessages.removeAll { waiting -> ids.any { it.equals(waiting.channelId, ignoreCase = true) } }
                    pendingReads.keys.removeAll { waiting -> ids.any { it.equals(waiting, ignoreCase = true) } }
                }
                // A list read before the removal may still be on its way and bring the channel back.
                listReloads.trySend(Unit)
            }
            DIRECT_MESSAGES_CHANGED, CHANNEL_CHANGED, CHANNEL_UPDATED -> {
                val slug = (data["workspaceSlug"] as? JsonPrimitive)?.contentOrNull ?: return
                // Only the shown workspace's list is kept fresh; another one is read when opened.
                if (slug == currentSlug()) listReloads.trySend(Unit)
            }
        }
    }

    private suspend fun currentSlug(): String? = workspaces.current.first()?.slug

    private suspend fun refreshCurrentList() {
        val slug = currentSlug() ?: return
        try {
            conversations.refresh(slug)
            flushPendingMessages()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    /**
     * Counts a live message once the profile says whether it is the user's own. Until then the event
     * waits rather than guessing; a list row still loading keeps it waiting too.
     */
    private suspend fun applyMessageCounter(channelId: String, seq: Long, authorId: String) {
        pendingLock.withLock {
            val userId = userId()
            val own = authorId.equals(userId, ignoreCase = true)
            if (userId != null) {
                conversations.applyMessage(channelId, seq, own)
                return
            }
            pendingMessages += PendingMessage(channelId, seq, authorId)
        }
    }

    /** A mention implies its foreign message; both facts are replayed together once the row exists. */
    private suspend fun applyMentionCounter(channelId: String, seq: Long, authorId: String) {
        pendingLock.withLock {
            if (userId() != null) {
                conversations.applyMention(channelId, seq)
                return
            }
            pendingMessages += PendingMessage(channelId, seq, authorId, mention = true)
        }
    }

    /** A read on another device; one whose list row is still loading waits for it. */
    private suspend fun applyReadCounter(channelId: String, read: WaitingRead) {
        pendingLock.withLock {
            if (conversations.observeUnread(channelId).first() != null) {
                conversations.applyRead(channelId, read.seq, read.unreadCount, read.mentionCount)
                return
            }
            val furthest = pendingReads[channelId]
            if (furthest == null && pendingReads.size >= PENDING_LIMIT) return
            if (furthest == null || read.seq > furthest.seq) pendingReads[channelId] = read
        }
    }

    /** The collector may not have delivered the already cached profile yet: Room is asked too. */
    private suspend fun userId(): String? =
        currentUserId ?: messages.observeCurrentUserId().first()?.also { currentUserId = it }

    private suspend fun flushPendingMessages() {
        pendingLock.withLock {
            if (pendingMessages.isNotEmpty() || pendingReads.isNotEmpty()) userId()?.let { flushPendingLocked(it) }
        }
    }

    private suspend fun flushPendingLocked(userId: String) {
        if (pendingMessages.isEmpty() && pendingReads.isEmpty()) return
        val counted = conversations.countedChannels()
        val ready = pendingMessages.toList()
        for (waiting in ready) {
            if (waiting.mention) {
                conversations.applyMention(waiting.channelId, waiting.seq)
            } else {
                conversations.applyMessage(waiting.channelId, waiting.seq, own = userId.equals(waiting.authorId, ignoreCase = true))
            }
        }
        pendingMessages.removeAll(ready.toSet())
        val reads = pendingReads.filterKeys { it in counted }
        for ((channelId, read) in reads) conversations.applyRead(channelId, read.seq, read.unreadCount, read.mentionCount)
        pendingReads.keys.removeAll(reads.keys)
    }

    override suspend fun onSignOut() {
        currentUserId = null
        pendingLock.withLock {
            pendingMessages.clear()
            pendingReads.clear()
        }
    }

    companion object {
        const val MESSAGE_NEW = "message:new"
        const val MESSAGE_UPDATED = "message:updated"
        const val MESSAGE_DELETED = "message:deleted"
        const val CHANNEL_REMOVED = "channel:removed"
        const val DIRECT_MESSAGES_CHANGED = "direct-messages:changed"
        const val CHANNEL_CHANGED = "channel:changed"
        const val CHANNEL_UPDATED = "channel:updated"
        const val READ_UPDATED = "read:updated"
        const val MENTION_NEW = "mention:new"
        private const val PENDING_LIMIT = 500
        private fun text(data: JsonObject, key: String): String? = (data[key] as? JsonPrimitive)?.contentOrNull

        private fun number(data: JsonObject, key: String): Int? = text(data, key)?.toIntOrNull()

        /** `MessageResponse`, read with the generated client's JSON setup (UUID, dates). */
        fun decodeMessage(element: JsonElement): MessagesList200ResponseMessagesInner =
            Serializer.kotlinxSerializationJson.decodeFromJsonElement(MessagesList200ResponseMessagesInner.serializer(), element)
    }
}
