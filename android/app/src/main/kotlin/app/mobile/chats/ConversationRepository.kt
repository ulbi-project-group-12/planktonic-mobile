package app.mobile.chats

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.ReadStateApi
import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.models.ChannelMarkReadRequest
import app.mobile.api.models.ChannelOpenDirectMessageRequest
import app.mobile.auth.AccountLock
import app.mobile.auth.SignOutHook
import app.mobile.auth.TokenStore
import app.mobile.auth.sentAs
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.ConversationDao
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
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

data class Conversation(
    val id: String,
    val kind: ConversationKind,
    val name: String,
    val isPrivate: Boolean = false,
    val active: Boolean = true,
    val projectKey: String? = null,
    val projectName: String? = null,
    val lastReadSeq: Long? = null,
    val unreadCount: Int? = null,
    val mentionCount: Int? = null,
)

/** Someone a direct message can be opened with. */
data class Member(val userId: String, val name: String)

sealed interface OpenResult {
    data class Opened(val channelId: String) : OpenResult

    /** The person left the workspace, or the server refused (`channel.dm_self`, ...). */
    data object Forbidden : OpenResult

    data object Offline : OpenResult

    data object Unavailable : OpenResult
}

/**
 * Channels and direct messages offline-first (UL-516): the list lives in Room per workspace and the
 * screens observe it; [refresh] replaces it with the server's. Counters are reconciled in memory
 * before that write (UL-789): live positions that arrived after a list request survive its answer,
 * and a count that may be too high asks for a settling reload ([countSettlementRequests]).
 */
@Singleton
class ConversationRepository @Inject constructor(
    private val dao: ConversationDao,
    private val channelsApi: ChannelsApi,
    private val workspaceApi: WorkspaceApi,
    private val currentUserDao: CurrentUserDao,
    private val readStateApi: ReadStateApi,
    private val tokens: TokenStore,
    private val accountLock: AccountLock,
) : SignOutHook {
    /** One position-aware ledger per channel; Room holds only its public state. */
    private val ledgers = mutableMapOf<String, UnreadLedger>()
    private val unreadLock = Mutex()
    private var eventClock = 0L

    /** List requests in the order they started, and the newest one whose answer each workspace has. */
    private var listRequests = 0L
    private val answeredRequests = mutableMapOf<String, Long>()

    /** Channels whose count may be wrong, with the event time of the doubt. */
    private val unsettled = mutableMapOf<String, Long>()

    private val newestForeign = ConcurrentHashMap<String, Long>()
    private val provenSeqs = ConcurrentHashMap<String, Long>()

    private val settlements = MutableSharedFlow<Unit>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /**
     * A count may be wrong: the current list is to be read again, soon and once for a burst. The
     * collector waits, so nobody who handles an event or an answer does.
     */
    val countSettlementRequests: Flow<Unit> = settlements.asSharedFlow()

    private val storedListsFlow = MutableSharedFlow<Set<String>>(extraBufferCapacity = 64)

    /** The conversations of every list that was stored, whoever asked for it. */
    val storedLists: SharedFlow<Set<String>> = storedListsFlow.asSharedFlow()

    /** Whether a list answer of [slug] could still correct a doubtful count. */
    suspend fun needsSettling(slug: String): Boolean = unreadLock.withLock { hasUnsettled(slug) }

    private suspend fun hasUnsettled(slug: String): Boolean =
        unsettled.isNotEmpty() && dao.workspaceRows(slug).any { it.id in unsettled }

    /** The newest message from somebody else that came live above the read pointer. */
    fun newestLiveForeign(channelId: String): Long? = newestForeign[channelId]

    /** The newest position known to exist: a live message, or the server's last pointer and count. */
    fun provenThrough(channelId: String): Long = provenSeqs[channelId] ?: 0

    /** The loaded messages contradict the channel's count: the list has to say it again. */
    suspend fun doubtCount(channelId: String) {
        unreadLock.withLock { unsettled[channelId] = ++eventClock }
        settlements.tryEmit(Unit)
    }

    fun observe(slug: String): Flow<List<Conversation>> =
        dao.observe(slug).map { rows -> rows.map(::toConversation) }.distinctUntilChanged()

    /** The read state of one conversation, null while its list row has not reached the device. */
    fun observeUnread(channelId: String): Flow<ChannelUnread?> =
        dao.observeChannel(channelId).map { it?.unread }.distinctUntilChanged()

    /** The stored unread count of one conversation, for the notification that represents it. */
    suspend fun unreadCount(channelId: String): Int? = dao.unreadCount(channelId)

    /** The channels whose read state is on the device, of every stored workspace. */
    suspend fun countedChannels(): Set<String> = dao.countedChannels().toSet()

    /**
     * Replaces the workspace's stored list with the server's; throws when a request fails. An answer
     * that comes after the sign-in changed is dropped: the list is another account's.
     */
    suspend fun refresh(slug: String) {
        val asked = tokens.session.value ?: return
        val (request, requestedAt) = unreadLock.withLock { ++listRequests to eventClock }
        val rows = coroutineScope {
            val directs = async { channelsApi.channelListDirectMessages(slug) }
            val groups = async { channelsApi.channelListGroupConversations(slug) }
            val channels = workspaceApi.projectList(slug)
                .map { project -> async { project to channelsApi.channelList(slug, project.key) } }
                .awaitAll()
                .flatMap { (project, list) ->
                    list.filter { it.archivedAt == null && it.type in CHANNEL_TYPES }.map { channel ->
                        Conversation(
                            id = channel.id.toString(),
                            kind = ConversationKind.CHANNEL,
                            name = channel.name,
                            isPrivate = channel.type == PRIVATE_CHANNEL,
                            projectKey = project.key,
                            projectName = project.name,
                            lastReadSeq = readSeq(channel.lastReadSeq),
                            unreadCount = channel.unreadCount,
                            mentionCount = channel.mentionCount,
                        )
                    }
                }
            val dms = directs.await().map { dm ->
                Conversation(
                    dm.channelId.toString(), ConversationKind.DIRECT, dm.peer.name, active = dm.peer.active,
                    lastReadSeq = readSeq(dm.lastReadSeq), unreadCount = dm.unreadCount, mentionCount = dm.mentionCount,
                )
            }
            val groupRows = groups.await().map { group ->
                Conversation(
                    group.channelId.toString(), ConversationKind.GROUP, group.participants.joinToString(", ") { it.name },
                    lastReadSeq = readSeq(group.lastReadSeq), unreadCount = group.unreadCount, mentionCount = group.mentionCount,
                )
            }
            (channels + dms + groupRows).mapIndexed { index, it -> it.toEntity(slug, index) }
        }
        accountLock.withLock {
            if (tokens.session.value?.signIn != asked.signIn) return@withLock
            unreadLock.withLock {
                // A later request was answered first: this list and its counts are the older ones.
                if (request < (answeredRequests[slug] ?: 0)) return@withLock
                // The list and what is known of it change together or, when Room fails, not at all.
                withContext(NonCancellable) {
                    store(slug, rows, request, requestedAt)
                    storedListsFlow.emit(rows.mapTo(mutableSetOf()) { it.id })
                }
            }
        }
    }

    /** Under [unreadLock]: merges a list answer with the live state and replaces the stored list. */
    private suspend fun store(slug: String, rows: List<ConversationEntity>, request: Long, requestedAt: Long) {
        val changes = mutableMapOf<String, UnreadChange>()
        val merged = mutableMapOf<String, UnreadLedger>()
        val list = rows.map { loaded ->
            val answer = loaded.unread ?: return@map loaded
            val ledger = ledgerFor(loaded.id).copy()
            changes[loaded.id] = ledger.loaded(answer.toPosition(), requestedAt)
            merged[loaded.id] = ledger
            val state = ledger.state
            loaded.copy(lastReadSeq = state?.lastReadSeq, unreadCount = state?.unreadCount, mentionCount = state?.mentionCount)
        }
        val gone = dao.workspaceRows(slug).map { it.id } - rows.map { it.id }.toSet()
        // Their ledgers are seeded while Room still has the rows.
        gone.forEach { ledgerFor(it) }
        dao.replaceWorkspace(slug, list)

        answeredRequests[slug] = request
        ledgers += merged
        for ((id, change) in changes) {
            if (change == UnreadChange.UNCERTAIN) {
                unsettled[id] = eventClock
            } else if (change == UnreadChange.EXACT && (unsettled[id] ?: 0) <= requestedAt) {
                unsettled -= id
            }
            noteNewest(id)
        }
        gone.forEach { unlist(it) }
        if (hasUnsettled(slug)) settlements.tryEmit(Unit)
    }

    /** A live message in a channel whose feed may never have been opened. */
    suspend fun applyMessage(channelId: String, seq: Long, own: Boolean): OwnMessageEffect {
        if (!own) {
            applyForeign(channelId, seq, mentionsReader = false)
            return OwnMessageEffect.ABSENT
        }
        return unreadLock.withLock {
            val effect = change(channelId) { it.ownMessage(seq) }
            // Only the server can say whether it moved the pointer over the unknown positions.
            if (effect == OwnMessageEffect.UNCERTAIN) doubt(channelId, ++eventClock)
            effect
        }
    }

    /** `read:updated` from another device; either count may be absent on an older api. */
    suspend fun applyRead(channelId: String, lastReadSeq: Long, unreadCount: Int? = null, mentionCount: Int? = null) {
        unreadLock.withLock { applyReadLocked(channelId, lastReadSeq, unreadCount, mentionCount) }
    }

    suspend fun applyMention(channelId: String, seq: Long) = applyForeign(channelId, seq, mentionsReader = true)

    /** `message:deleted`: its position stays counted, its mention does not come back with a late event. */
    suspend fun applyDeleted(channelId: String, seq: Long) {
        unreadLock.withLock { change(channelId) { it.messageDeleted(seq) } }
    }

    private suspend fun applyForeign(channelId: String, seq: Long, mentionsReader: Boolean) {
        unreadLock.withLock {
            val at = ++eventClock
            // However long ago the last answer was: it may have counted this message, or messages
            // before this one may have been missed and never counted.
            if (change(channelId) { it.message(seq, mentionsReader, at) } == UnreadChange.UNCERTAIN) doubt(channelId, at)
        }
    }

    /**
     * Under [unreadLock]: what [edit] does to the channel counts only once Room has it, so a failed
     * write can be repeated. Whoever told about the change may not tell again: the list will.
     */
    private suspend fun <T> change(channelId: String, edit: (UnreadLedger) -> T): T {
        val ledger = ledgerFor(channelId).copy()
        val before = ledger.state
        val result = edit(ledger)
        // An unlisted channel has no row to receive a state.
        val state = ledger.state
        if (state != null && state != before) {
            try {
                withContext(NonCancellable) { dao.writeUnread(channelId, state.toPublic()) }
            } catch (failure: Exception) {
                doubt(channelId, ++eventClock)
                throw failure
            }
        }
        ledgers[channelId] = ledger
        noteNewest(channelId)
        return result
    }

    /** Under [unreadLock]. */
    private fun doubt(channelId: String, at: Long) {
        unsettled[channelId] = at
        settlements.tryEmit(Unit)
    }

    /** Under [unreadLock]. */
    private fun noteNewest(channelId: String) {
        val ledger = ledgers[channelId] ?: return
        val newest = ledger.newestForeign
        provenSeqs.merge(channelId, maxOf(ledger.confirmedThrough, newest ?: 0), ::maxOf)
        if (newest == null) newestForeign.remove(channelId) else newestForeign[channelId] = newest
    }

    /** Under [unreadLock]: the channel left the list, so nothing here can settle its count. */
    private suspend fun unlist(channelId: String) {
        ledgerFor(channelId).unlist()
        unsettled -= channelId
    }

    /**
     * Marks the channel read for the sign-in that saw [seq]. The request itself is pinned to that
     * sign-in, so it cannot go out as the next user; its answer is written only while that sign-in
     * is still current, and the check and the write cannot interleave with an account change.
     */
    suspend fun markRead(channelId: String, seq: Long, signIn: Int): Boolean {
        val session = tokens.session.value ?: return false
        if (session.signIn != signIn) return false
        val answer = sentAs(session.signIn) {
            readStateApi.channelMarkRead(UUID.fromString(channelId), ChannelMarkReadRequest(seq = seq.toString()))
        }
        return accountLock.withLock {
            if (tokens.session.value?.signIn != session.signIn) return@withLock false
            val pointer = answer.lastReadSeq.toLongOrNull() ?: return@withLock false
            unreadLock.withLock {
                applyReadLocked(channelId, pointer, answer.unreadCount, answer.mentionCount)
            }
            true
        }
    }

    /** The workspace's people the user can write to: everyone but the user, by name. */
    suspend fun members(slug: String): List<Member> {
        val self = currentUserDao.observe().first()?.id
        return workspaceApi.workspaceListMembers(slug)
            .filter { it.userId.toString() != self }
            .map { Member(it.userId.toString(), it.name) }
            .sortedBy { it.name.lowercase() }
    }

    /** Opens (or finds) the direct message with [userId]; it joins the stored list when online. */
    suspend fun openDirectMessage(slug: String, userId: String): OpenResult {
        val channelId = try {
            channelsApi.channelOpenDirectMessage(slug, ChannelOpenDirectMessageRequest(UUID.fromString(userId))).channelId.toString()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            return if (error.code() == 403 || error.code() == 404) OpenResult.Forbidden else OpenResult.Unavailable
        } catch (_: IOException) {
            return OpenResult.Offline
        }
        try {
            refresh(slug)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The conversation exists on the server; the list catches up on the next refresh.
        }
        return OpenResult.Opened(channelId)
    }

    /** `channel:removed`: the user lost these channels; they leave every workspace's list. */
    suspend fun removeChannels(ids: List<String>) {
        if (ids.isEmpty()) return
        unreadLock.withLock {
            withContext(NonCancellable) {
                // First the rows: a deletion that fails leaves the channels listed and counted.
                dao.deleteIds(ids)
                ids.forEach { unlist(it) }
            }
        }
    }

    override suspend fun onSignOut() {
        unreadLock.withLock {
            ledgers.clear()
            eventClock = 0
            answeredRequests.clear()
            unsettled.clear()
            newestForeign.clear()
            provenSeqs.clear()
            // Before anything that waits here: it would start from the last account's rows again.
            dao.clear()
        }
    }

    /** The ledger of [channelId], seeded from Room when this process meets the channel first. */
    private suspend fun ledgerFor(channelId: String): UnreadLedger =
        ledgers.getOrPut(channelId) {
            dao.channelRows(channelId).firstNotNullOfOrNull { it.unread }?.let {
                UnreadLedger.seeded(it.toPosition())
            } ?: UnreadLedger.empty()
        }

    /** Applies a server read answer inside [unreadLock]. */
    private suspend fun applyReadLocked(channelId: String, lastReadSeq: Long, unreadCount: Int?, mentionCount: Int?) {
        val change = change(channelId) { it.read(lastReadSeq, unreadCount, mentionCount) }
        if (change == UnreadChange.UNCERTAIN) doubt(channelId, ++eventClock)
    }

    private companion object {
        const val PRIVATE_CHANNEL = "PRIVATE"

        /** DMs and groups come from their own lists, never from a project's. */
        val CHANNEL_TYPES = setOf("PUBLIC", PRIVATE_CHANNEL)

        fun readSeq(value: String): Long = value.toLongOrNull() ?: 0

        fun ChannelUnread.toPosition() = ChannelReadPosition(lastReadSeq, unreadCount, mentionCount)

        fun ChannelReadPosition.toPublic() = ChannelUnread(lastReadSeq, unreadCount, mentionCount)

        fun toConversation(row: ConversationEntity) = Conversation(
            id = row.id,
            kind = row.kind,
            name = row.name,
            isPrivate = row.isPrivate,
            active = row.active,
            projectKey = row.projectKey,
            projectName = row.projectName,
            lastReadSeq = row.lastReadSeq,
            unreadCount = row.unreadCount,
            mentionCount = row.mentionCount,
        )

        fun Conversation.toEntity(slug: String, position: Int) = ConversationEntity(
            workspaceSlug = slug,
            id = id,
            kind = kind,
            name = name,
            isPrivate = isPrivate,
            active = active,
            projectKey = projectKey,
            projectName = projectName,
            position = position,
            lastReadSeq = lastReadSeq,
            unreadCount = unreadCount,
            mentionCount = mentionCount,
        )
    }
}
