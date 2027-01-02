package app.mobile.chats

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.ReadStateApi
import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.models.ChannelMarkReadRequest
import app.mobile.api.models.ChannelOpenDirectMessageRequest
import app.mobile.api.models.ProjectList200ResponseInner
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.auth.contextOfOwnWork
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.ConversationDao
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserDao
import app.mobile.realtime.ListTrust
import app.mobile.realtime.UnconfirmedLists
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.hearingWorkspace
import app.mobile.tasks.refusesWorkspace
import app.mobile.tasks.isBareRefusal
import app.mobile.tasks.isRefusal
import app.mobile.tasks.namesNoWorkspace
import app.mobile.tasks.projectLossOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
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
    val archived: Boolean = false,
)

/** A conversation that is in a stored list; [unread] is null while its counts are not known. */
data class Listed(
    val unread: ChannelUnread?,
    val archived: Boolean = false,
    /** A direct message whose other person is not in the workspace any more. */
    val peerLeft: Boolean = false,
) {
    /** The server refuses them elsewhere (`message.react_forbidden`). */
    val takesReactions: Boolean get() = !archived && !peerLeft
}

/** Someone a direct message can be opened with. */
data class Member(val userId: String, val name: String)

sealed interface OpenResult {
    data class Opened(val channelId: String) : OpenResult

    /** The person left the workspace, or the server refused (`channel.dm_self`, ...). */
    data object Forbidden : OpenResult

    /** The sign-in that asked is over: there is nobody to tell. */
    data object SignInEnded : OpenResult

    data object Offline : OpenResult

    data object Unavailable : OpenResult

    /** The server refused the group (UL-625): somebody picked may be gone. */
    data object GroupRefused : OpenResult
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
    private val channelsApi: SessionApi<ChannelsApi>,
    private val workspaceApi: SessionApi<WorkspaceApi>,
    private val currentUserDao: CurrentUserDao,
    private val readStateApi: SessionApi<ReadStateApi>,
    private val signIns: SignIns,
    private val access: ChannelAccess = ChannelAccess(),
    private val removals: PendingRemovals = PendingRemovals(),
    private val projects: ProjectRepository? = null,
    private val tasks: TaskRepository? = null,
    private val presence: PresenceRepository? = null,
    private val closed: ClosedChannels = ClosedChannels(),
) : SignOutHook {
    /** One position-aware ledger per channel; Room holds only its public state. */
    private val ledgers = mutableMapOf<String, UnreadLedger>()
    private val unreadLock = Mutex()
    private var eventClock = 0L

    /** List requests in the order they started, and the newest one whose answer each workspace has. */
    @Volatile
    private var listRequests = 0L
    private val answeredRequests = mutableMapOf<String, Long>()

    /**
     * The event times of what this device changed in the lists itself: a list asked for before then
     * has no say about it (UL-625).
     */
    private val removedAt = mutableMapOf<String, Long>()
    private val createdAt = mutableMapOf<String, Long>()

    /** When a list lacked a channel that was listed here, until it is listed again. */
    private val droppedAt = ConcurrentHashMap<String, Long>()

    private val readProjectsState = MutableStateFlow<Map<String, Set<String>>>(emptyMap())

    /** How often a list named a channel that was not listed here. */
    private val listings = ConcurrentHashMap<String, Int>()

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

    private val peersState = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Who the other person of each direct message is, by channel id: only those still in the workspace, by the lists read since the start. */
    val peers: StateFlow<Map<String, String>> = peersState.asStateFlow()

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

    private val unconfirmed = UnconfirmedLists()

    /** The connects so far, and whether one is up or being made up for. */
    data class Connects(val count: Int = 0, val isLive: Boolean = true)

    private val connectsState = MutableStateFlow(Connects())
    val connects: StateFlow<Connects> = connectsState.asStateFlow()

    /** A connect, before its reads, with the workspace [shown] on screen, or null until [opened] tells it. What was asked for before says nothing (UL-1122). */
    fun connected(scope: CoroutineScope, shown: String?) {
        val asked = listRequests
        unconfirmed.connected(scope, shown, asked)
        projects?.connected(scope, shown, asked)
        connectsState.update { Connects(it.count + 1) }
    }

    fun opened(slug: String) {
        unconfirmed.opened(slug)
        projects?.opened(slug)
    }

    fun disconnected() {
        unconfirmed.disconnected()
        projects?.disconnected()
        connectsState.update { it.copy(isLive = false) }
    }

    /** [rows] is all that is stored: whoever lists them asks [trust] first, and an open conversation is named all the same. */
    data class StoredList(val rows: List<Conversation>, val trust: ListTrust)

    /** Room is asked anew when they may show again: by then it has the new ones. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeList(slug: String): Flow<StoredList> = unconfirmed.of(slug).flatMapLatest { trust -> observe(slug).map { StoredList(it, trust) } }

    /** The projects whose channels the stored list of [slug] has, in this process: of any other nobody knows them yet. */
    fun observeReadProjects(slug: String): Flow<Set<String>> = readProjectsState.map { it[slug].orEmpty() }.distinctUntilChanged()

    /** The read state of one conversation, null while its list row has not reached the device. */
    fun observeUnread(channelId: String): Flow<ChannelUnread?> =
        dao.observeChannel(channelId).map { it?.unread }.distinctUntilChanged()

    /** Null while no stored list has the conversation, whatever is known of its counts. An archived one is listed here. */
    fun observeListed(channelId: String): Flow<Listed?> =
        dao.observeChannel(channelId).map { row -> row?.let { Listed(it.unread, it.archived, peerLeft = it.kind == ConversationKind.DIRECT && !it.active) } }.distinctUntilChanged()

    /** The project of a listed channel; null for a direct message or a group. */
    suspend fun projectOf(channelId: String): String? = dao.channelRows(channelId).firstOrNull()?.projectKey

    /** Grows when a list has a channel that was not listed here before: the user is in it, maybe again. */
    fun listings(channelId: String): Int = listings[channelId.lowercase()] ?: 0

    /** See [ChannelAccess.isRemoved]. */
    fun isRemoved(channelId: String): Boolean = access.isRemoved(channelId)

    /** Removed, or dropped by a list, and not listed again since. One that Room could not store was never listed, and is not lost. */
    fun isLost(channelId: String): Boolean = isRemoved(channelId) || droppedAt.containsKey(channelId)

    /** See [ChannelAccess]. */
    fun accesses(channelId: String): Int = access.count(channelId)

    /** The server named the channel as one the user is in: an older "not found" that is still on its way says nothing any more. */
    fun noteSeen(channelId: String) = access.note(channelId)

    /** Whether the stored list of [slug] has the channel. A removal takes the row away. */
    suspend fun isListed(slug: String, channelId: String): Boolean = dao.workspaceRows(slug).any { it.id == channelId }

    /** See [ChannelAccess.observeLosses]. */
    fun observeLosses(channelId: String): Flow<Int> = access.observeLosses(channelId)

    /** See [ChannelAccess.pushes]. */
    fun pushes(channelId: String): Int = access.pushes(channelId)

    /** The stored unread count of one conversation, for the notification that represents it. */
    suspend fun unreadCount(channelId: String): Int? = dao.unreadCount(channelId)

    /** The channels whose read state is on the device, of every stored workspace. */
    suspend fun countedChannels(): Set<String> = dao.countedChannels().toSet()

    /** The channels in the stored lists of every workspace, archived ones too. */
    suspend fun listedChannels(): Set<String> = dao.listedChannels().toSet()

    /** The newest list that was stored of each workspace: the number of its request, and what the server named in it, in lower case (UL-608). */
    class ListAnswer(val request: Long, val channels: Set<String>)

    private val listAnswersState = MutableStateFlow<Map<String, ListAnswer>>(emptyMap())
    val listAnswers: StateFlow<Map<String, ListAnswer>> = listAnswersState.asStateFlow()

    /** Whether a list that was read since the start names the channel: the stored ones may be old (UL-1046). */
    fun isNamed(channelId: String): Boolean = listAnswers.value.values.any { channelId.lowercase() in it.channels }

    /** The same, and with no such list yet its workspace's is read. Throws what the server or the network did. */
    suspend fun confirmNamed(channelId: String): Boolean {
        if (isNamed(channelId)) return true
        refresh(dao.channelRows(channelId).firstOrNull()?.workspaceSlug ?: return false)
        return isNamed(channelId)
    }

    /** The number of the last list request: only a list with a greater one was asked for after now. It waits for nothing: a read of Room may hold the lock. */
    fun listsAsked(): Long = listRequests

    /** Whether a list of [slug] has been read and stored since the start or the sign-in: until then the stored one is old. */
    suspend fun hasListAnswer(slug: String): Boolean = unreadLock.withLock { slug in answeredRequests }

    /**
     * Replaces the workspace's stored list with the server's; throws when a request fails or the
     * sign-in changed meanwhile: then the list is another account's, and it is dropped.
     */
    suspend fun refresh(slug: String) = signIns.bound {
        // No children of this load: the first failure ends it at once, and what the other list then says is still heard.
        val beside = CoroutineScope(contextOfOwnWork() + SupervisorJob())
        try {
            readList(slug, presence?.listAsked() ?: 0, beside)
        } catch (cancelled: CancellationException) {
            beside.cancel()
            throw cancelled
        }
    }

    /** One list of those of [asked]. A refusal is of the whole workspace, and told at once: another list may have failed already. */
    private suspend fun <T> SignedIn.hearing(slug: String, asked: Long, read: suspend () -> T): T = try {
        hearingWorkspace(tasks, slug, ask = read)
    } catch (error: HttpException) {
        if (error.refusesWorkspace()) write { presence?.listRefused(slug, asked) }
        throw error
    }

    /** The same of one project's channels. They are asked for after the projects, so a refusal can be the newer word. */
    private suspend fun <T> SignedIn.hearingProject(slug: String, projectKey: String, asked: Long, read: suspend () -> T): T {
        val askedAt = tasks?.asking() ?: 0
        return try {
            read()
        } catch (error: HttpException) {
            if (error.refusesWorkspace()) {
                write {
                    presence?.listRefused(slug, asked)
                    if (error.namesNoWorkspace()) tasks?.closeWorkspace(slug, askedAt) else projectLossOf(error)?.let { tasks?.projectRefused(slug, projectKey, it, askedAt) }
                }
            }
            throw error
        }
    }

    private suspend fun SignedIn.readList(slug: String, asked: Long, beside: CoroutineScope) {
        val refusalsAsked = closed.nextMoment()
        val (request, requestedAt) = unreadLock.withLock { ++listRequests to eventClock }
        try {
            readList(slug, asked, beside, refusalsAsked, request, requestedAt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            // Of a sign-in that is over it says nothing: the numbers go on, and its doubt is gone.
            unconfirmed.failed(slug, request)
            throw error
        }
    }

    private suspend fun SignedIn.readList(slug: String, asked: Long, beside: CoroutineScope, refusalsAsked: Long, request: Long, requestedAt: Long) {
        // Whoever is in one of these lists is in the channel, whatever becomes of the other lists.
        val noted = removals.notes
        val load = currentCoroutineContext().job
        fun returned(channelIds: List<UUID>) {
            // One that outlives its failed load may be older than what the server was asked since (`LostChannels`).
            if (!load.isActive) return
            // At once: another list may fail, or a later answer be stored first, and the user is in these all the same.
            channelIds.forEach { access.note(it.toString()) }
            removals.returned(noted, channelIds.map { it.toString() })
        }
        // Also at once, and by when the list was asked for.
        suspend fun left(people: List<UUID>) {
            if (people.isNotEmpty()) write { presence?.peopleLeft(slug, asked, people.map { it.toString() }) }
        }
        // The other person of each direct message, null for one who left the workspace.
        val people = mutableMapOf<String, String?>()
        val projectKeys = mutableSetOf<String>()
        val rows = coroutineScope {
            // Their failure waits: the project list is told whatever becomes of the chats.
            val directs = beside.async {
                outcome {
                    hearing(slug, asked) { channelsApi { channelListDirectMessages(slug) } }.also { list ->
                        returned(list.map { it.channelId })
                        left(list.map { it.peer }.filterNot { it.active }.map { it.userId })
                    }
                }
            }
            val groups = beside.async {
                outcome {
                    hearing(slug, asked) { channelsApi { channelListGroupConversations(slug) } }.also { list ->
                        returned(list.map { it.channelId })
                        left(list.flatMap { it.participants }.filterNot { it.active }.map { it.userId })
                    }
                }
            }
            val projectRows = readProjects(slug, request, asked)
            projectRows.mapTo(projectKeys) { it.key }
            for (read in listOf(directs, groups)) if (read.isCompleted) read.await().getOrThrow()
            val channels = projectRows
                .map { project -> async { project to hearingProject(slug, project.key, asked) { channelsApi { channelList(slug, project.key) } }.also { list -> returned(list.map { it.id }) } } }
                .awaitAll()
                .flatMap { (project, list) ->
                    list.filter { it.type in CHANNEL_TYPES }.map { channel ->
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
                            archived = channel.archivedAt != null,
                        )
                    }
                }
            val dms = directs.await().getOrThrow().map { dm ->
                val peerId = dm.peer.userId.toString()
                people[dm.channelId.toString()] = peerId.takeIf { dm.peer.active }
                Conversation(
                    dm.channelId.toString(), ConversationKind.DIRECT, dm.peer.name, active = dm.peer.active,
                    lastReadSeq = readSeq(dm.lastReadSeq), unreadCount = dm.unreadCount, mentionCount = dm.mentionCount,
                )
            }
            val groupRows = groups.await().getOrThrow().map { group ->
                Conversation(
                    group.channelId.toString(), ConversationKind.GROUP, group.participants.joinToString(", ") { it.name },
                    lastReadSeq = readSeq(group.lastReadSeq), unreadCount = group.unreadCount, mentionCount = group.mentionCount,
                )
            }
            (channels + dms + groupRows).mapIndexed { index, it -> it.toEntity(slug, index) }
        }
        write {
            presence?.listAnswered(slug, asked)
            unreadLock.withLock {
                // A later request was answered first: this list and its counts are the older ones.
                if (request < (answeredRequests[slug] ?: 0)) return@withLock
                // Whoever hears a refusal looks for the channel in a write too: before this one it is told here, after it the channel is found.
                closed.noteListed(rows.map { it.id }, refusalsAsked)
                // The whole workspace was refused since (UL-1100): what this brings closes before it shows, or opens once it is stored.
                val opens = closed.opensWorkspace(slug, refusalsAsked)
                if (!opens) closed.onWorkspaceListed(slug, rows.map { it.id }, refusalsAsked)
                // The list and what is known of it change together or, when Room fails, not at all.
                store(slug, rows, request, requestedAt)
                if (opens) closed.onWorkspaceListed(slug, rows.map { it.id }, refusalsAsked)
                readProjectsState.update { it + (slug to projectKeys) }
                peersState.update { known -> known - people.keys + people.mapNotNull { (id, peer) -> peer?.let { id to it } } }
                storedListsFlow.emit(dao.workspaceRows(slug).mapTo(mutableSetOf()) { it.id })
            }
        }
    }

    /** The workspace's projects, stored at once for the Tasks tab (UL-635): the chats read after them may still fail. */
    private suspend fun SignedIn.readProjects(slug: String, request: Long, asked: Long): List<ProjectList200ResponseInner> {
        val tasksAskedAt = tasks?.asking()
        val rows = outcome { hearing(slug, asked) { workspaceApi { projectList(slug) } } }
        if (projects != null) {
            write {
                rows.onFailure { projects.noteFailure(signIn, slug, request) }.onSuccess { list ->
                    if (projects.replace(signIn, slug, request, list)) {
                        // Whoever is in a project can create a channel there.
                        val joined = list.filter { it.canCreateChannel }.mapTo(mutableSetOf()) { it.key }
                        tasks?.keepProjects(slug, list.mapTo(mutableSetOf()) { it.key }, tasksAskedAt, joined)
                    }
                }
            }
        }
        return rows.getOrThrow()
    }

    private suspend fun <T> outcome(read: suspend () -> T): Result<T> = try {
        Result.success(read())
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    /** Under [unreadLock]: merges a list answer with the live state and replaces the stored list. */
    private suspend fun store(slug: String, rows: List<ConversationEntity>, request: Long, requestedAt: Long) {
        val changes = mutableMapOf<String, UnreadChange>()
        val merged = mutableMapOf<String, UnreadLedger>()
        val listed = rows.filterNot { (removedAt[it.id] ?: -1) > requestedAt }
        val list = listed.map { loaded ->
            val answer = loaded.unread ?: return@map loaded
            val ledger = ledgerFor(loaded.id).copy()
            changes[loaded.id] = ledger.loaded(answer.toPosition(), requestedAt)
            merged[loaded.id] = ledger
            val state = ledger.state
            loaded.copy(lastReadSeq = state?.lastReadSeq, unreadCount = state?.unreadCount, mentionCount = state?.mentionCount)
        }
        val stored = dao.workspaceRows(slug)
        val ids = listed.mapTo(mutableSetOf()) { it.id }
        // Made here after the list was asked for.
        val kept = stored.filter { it.id !in ids && (createdAt[it.id] ?: -1) > requestedAt }
        val gone = stored.map { it.id } - ids - kept.map { it.id }.toSet()
        // Their ledgers are seeded while Room still has the rows.
        gone.forEach { ledgerFor(it) }
        // The server has said it: what the cards show of them does not wait for Room, which may fail.
        if (gone.isNotEmpty()) tasks?.channelsLost(gone, slug)
        dao.replaceWorkspace(slug, list + kept)
        if (gone.isNotEmpty()) {
            val at = ++eventClock
            gone.forEach { droppedAt[it] = at }
        }
        // Without those removed since the list was asked for, see above.
        ids.forEach {
            access.noteRead(it)
            droppedAt -= it
        }
        access.noteMissing(removedAt.filterValues { it <= requestedAt }.keys - ids)
        tasks?.channelsListed(slug, ids)
        (ids - stored.mapTo(mutableSetOf()) { it.id }).forEach { listings.merge(it.lowercase(), 1, Int::plus) }

        answeredRequests[slug] = request
        unconfirmed.answered(slug, request)
        listAnswersState.update { it + (slug to ListAnswer(request, ids.mapTo(mutableSetOf(), String::lowercase))) }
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
     * Marks the channel read for the sign-in that saw [seq], which may be over by now: false then.
     */
    suspend fun markRead(channelId: String, seq: Long, signIn: Int): Boolean = signIns.boundOr(false, signIn) {
        val answer = with(closed) {
            telling(channelId, ChannelAsk.Mark) { readStateApi { channelMarkRead(UUID.fromString(channelId), ChannelMarkReadRequest(seq = seq.toString())) } }
        }
        write {
            val pointer = answer.lastReadSeq.toLongOrNull() ?: return@write false
            unreadLock.withLock {
                applyReadLocked(channelId, pointer, answer.unreadCount, answer.mentionCount)
            }
            true
        }
    }

    /**
     * Whether the user may delete other people's messages in a channel shown in [slug] (UL-613), as the server
     * decides it: who may manage a channel, or an owner or admin of the workspace in a direct message or a
     * group, which have no admins of their own. Null when it cannot be read, or the channel is of another workspace.
     */
    suspend fun moderates(slug: String, channelId: String): Boolean? = signIns.boundOr(null) {
        try {
            val rows = dao.channelRows(channelId)
            val row = rows.firstOrNull { it.workspaceSlug == slug }
            when {
                row == null && rows.isNotEmpty() -> null
                row != null && row.kind != ConversationKind.CHANNEL -> isWorkspaceAdmin(slug)
                else -> {
                    // Not known then, and asked for when the channel opens.
                    if (!closed.mayAsk(channelId, ChannelAsk.RIGHTS)) return@boundOr null
                    val channel = with(closed) { telling(channelId, ChannelAsk.RIGHTS) { channelsApi { channelGetById(slug, UUID.fromString(channelId)) } } }
                    // Opened before the list said what it is.
                    if (channel.type in CONVERSATION_TYPES) isWorkspaceAdmin(slug) else channel.canManageChannel
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            if (error.code() == 404 && error.isRefusal()) false else null
        } catch (_: Exception) {
            null
        }
    }

    /**
     * Whom a channel shown in [slug] offers after `@` (UL-596), its current people only: the members of a project
     * channel, the other person of a direct message, the participants of a group. `@here` has a meaning where more
     * than one person reads. Null when the server refuses; throws when it cannot be read.
     */
    suspend fun mentionable(slug: String, channelId: String): MentionPeople? = signIns.boundOr(null) {
        if (!closed.mayAsk(channelId, ChannelAsk.NAMES)) return@boundOr null
        val begun = closed.begin(channelId, ChannelAsk.NAMES)
        val rows = dao.channelRows(channelId)
        val row = rows.firstOrNull { it.workspaceSlug == slug } ?: rows.firstOrNull()
        val place = row?.workspaceSlug ?: slug
        val id = UUID.fromString(channelId)
        try {
            // Opened before the list said what it is: the channel itself tells.
            val details = if (row?.kind == ConversationKind.CHANNEL) null else with(closed) { telling(channelId, ChannelAsk.NAMES, isWhole = false) { hearingWorkspace(tasks, place, HttpException::namesNoWorkspace) { channelsApi { channelGetById(place, id) } } } }
            if (details != null && details.type in CONVERSATION_TYPES) {
                closed.noteAnswered(channelId, ChannelAsk.NAMES, begun)
                val people = listOfNotNull(details.directMessagePeer) + details.groupParticipants.orEmpty()
                MentionPeople(
                    people.filter { it.active }.map { MentionCandidate(it.userId.toString(), it.name) },
                    offersHere = details.type != DIRECT_MESSAGE,
                )
            } else {
                val members = with(closed) { telling(channelId, ChannelAsk.NAMES) { hearingWorkspace(tasks, place, HttpException::namesNoWorkspace) { channelsApi { channelListMembers(place, id) } } } }.members
                MentionPeople(members.map { MentionCandidate(it.userId.toString(), it.name) }, offersHere = true)
            }
        } catch (error: HttpException) {
            if (isBareRefusal(error.code(), error.peekCode()) || error.code() != 403 && error.code() != 404) throw error else null
        }
    }

    /** A role this app does not know is none of these. */
    private suspend fun SignedIn.isWorkspaceAdmin(slug: String): Boolean =
        hearingWorkspace(tasks, slug) { workspaceApi { workspaceGetBySlug(slug) } }.role in WORKSPACE_ADMINS

    /** The workspace's people the user can write to: everyone but the user, by name. */
    suspend fun members(slug: String): List<Member> = signIns.bound {
        val self = currentUserDao.observe().first()?.id
        hearingWorkspace(tasks, slug) { workspaceApi { workspaceListMembers(slug) } }
            .filterNot { it.userId.toString().equals(self, ignoreCase = true) }
            .map { Member(it.userId.toString(), it.name) }
            .sortedBy { it.name.lowercase() }
    }

    /** Opens (or finds) the direct message with [userId]; the caller reads the list after. */
    suspend fun openDirectMessage(slug: String, userId: String): OpenResult = signIns.boundOr(OpenResult.SignInEnded) {
        val askedAt = closed.nextMoment()
        val channelId = try {
            // The other person may be the one who is not there.
            hearingWorkspace(tasks, slug, HttpException::namesNoWorkspace) {
                channelsApi { channelOpenDirectMessage(slug, ChannelOpenDirectMessageRequest(UUID.fromString(userId))) }.channelId.toString()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            return@boundOr if ((error.code() == 403 || error.code() == 404) && !isBareRefusal(error.code(), error.peekCode())) OpenResult.Forbidden else OpenResult.Unavailable
        } catch (_: IOException) {
            return@boundOr OpenResult.Offline
        }
        // At once: the list that would show it may fail, and an older "not found" be on its way. Not of before a refusal of the workspace.
        if (!closed.isOutdated(slug, askedAt)) access.note(channelId)
        OpenResult.Opened(channelId)
    }

    /** When a request went out: a removal noticed after it is newer than its answer, and so is a refusal heard after [refusals]. */
    class Asked internal constructor(internal val at: Long, internal val refusals: Long)

    /** For [addCreated], before the request is sent. */
    suspend fun asking(): Asked = unreadLock.withLock { Asked(eventClock, closed.nextMoment()) }

    /** A `channel:removed` was heard after the request was [asked], and nothing asked for after it has had the channel. */
    suspend fun isRemovedSince(channelId: String, asked: Asked): Boolean = unreadLock.withLock { isOutSince(channelId, asked) }

    /**
     * Whether the answer to what was [asked] may list or open the conversation (UL-1110). One that is older than the last refusal of its workspace may
     * not, also when that is open again, unless the list that opened it names the conversation; and none while the workspace is refused.
     */
    fun mayBring(slug: String, channelId: String, asked: Asked): Boolean =
        !closed.isRefusedWorkspace(slug) && (!closed.isOutdated(slug, asked.refusals) || listAnswers.value[slug]?.channels?.contains(channelId.lowercase()) == true)

    /** Under [unreadLock]. */
    private fun isOutSince(channelId: String, asked: Asked): Boolean = (removedAt[channelId] ?: -1) > asked.at && access.isRemoved(channelId)

    /**
     * A conversation the server has just made or found (UL-625): it is listed by what is known of it
     * until a list answer brings its row. A row that is there already stays. False, and nothing is changed, when the
     * channel was removed after the request was [asked]: only a read can bring it back (UL-619). The same when [mayBring] says no.
     *
     * A list that dropped it meanwhile says the same of a channel that was new. One that may have been there before ([isFound])
     * can be missing from a list that is older than this answer: it is listed again, and a list asked for from now on decides.
     *
     * One that was refused after the request was [asked] is listed and closed: its messages are asked for, and that decides.
     */
    suspend fun addCreated(
        slug: String,
        channelId: String,
        kind: ConversationKind,
        name: String,
        projectKey: String? = null,
        projectName: String? = null,
        isPrivate: Boolean = false,
        asked: Asked? = null,
        isFound: Boolean = false,
    ): Boolean = signIns.bound {
        write {
            unreadLock.withLock {
                // Refusals are heard in a write too, so none comes between this and the row.
                if (asked != null && !mayBring(slug, channelId, asked)) return@withLock false
                val rows = dao.workspaceRows(slug)
                if (rows.none { it.id == channelId }) {
                    if (asked != null && (isOutSince(channelId, asked) || (!isFound && (droppedAt[channelId] ?: -1) > asked.at))) return@withLock false
                    // As in a list: refused since the request went out, it closes before it shows.
                    if (asked != null) closed.noteListed(listOf(channelId), asked.refusals)
                    createdAt[channelId] = ++eventClock
                    val position = (rows.maxOfOrNull { it.position } ?: -1) + 1
                    val made = Conversation(channelId, kind, name, isPrivate = isPrivate, projectKey = projectKey, projectName = projectName)
                    dao.insert(listOf(made.toEntity(slug, position)))
                    droppedAt -= channelId
                    access.noteRead(channelId)
                }
                true
            }
        }
    }

    /**
     * See [ProjectRepository.revoke]: the refusal is numbered among the lists, so one asked before it does not take it back. The
     * tasks are told by [NewChannels], as of when its request went out.
     */
    suspend fun refusedCreate(slug: String, projectKey: String, gone: Boolean) = signIns.bound {
        val request = unreadLock.withLock { ++listRequests }
        write {
            projects?.revoke(signIn, slug, request, projectKey, gone)
        }
    }

    /**
     * `channel:removed`: the user lost these channels; they leave every workspace's list. [deleteRows]
     * deletes their rows; after it nothing here can fail. A leave is confirmed under this lock, the last one
     * that its deletion takes (UL-938): false, and nothing is changed, when [confirm] says no.
     */
    suspend fun removeChannels(
        ids: List<String>,
        confirm: () -> Boolean = { true },
        deleteRows: suspend () -> Unit = { dao.deleteIds(ids) },
    ): Boolean {
        if (ids.isEmpty()) return true
        return unreadLock.withLock {
            if (!confirm()) return false
            tasks?.channelsLost(ids)
            withContext(NonCancellable) {
                // First the rows: a deletion that fails leaves the channels listed and counted.
                deleteRows()
                val at = ++eventClock
                ids.forEach {
                    removedAt[it] = at
                    access.noteRemoved(it)
                    createdAt -= it
                    // Its row is gone: not read for a ledger.
                    ledgers.getOrPut(it) { UnreadLedger.empty() }
                    unlist(it)
                }
            }
            true
        }
    }

    /** See [ChannelAccess.observeLost]. */
    fun observeLost(channelId: String): Flow<Boolean> = access.observeLost(channelId)

    override suspend fun onSignOut() {
        unreadLock.withLock {
            ledgers.clear()
            eventClock = 0
            answeredRequests.clear()
            listAnswersState.value = emptyMap()
            removedAt.clear()
            access.forgetRemovals()
            createdAt.clear()
            droppedAt.clear()
            readProjectsState.value = emptyMap()
            unsettled.clear()
            newestForeign.clear()
            provenSeqs.clear()
            peersState.value = emptyMap()
            // Before anything that waits here: it would start from the last account's rows again.
            dao.clear()
        }
        unconfirmed.clear()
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
        const val DIRECT_MESSAGE = "DM"
        val CONVERSATION_TYPES = setOf(DIRECT_MESSAGE, "GROUP")
        val WORKSPACE_ADMINS = setOf("OWNER", "ADMIN")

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
            archived = row.archived,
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
            archived = archived,
        )
    }
}
