package app.mobile.chats

import app.mobile.api.apis.MessagesApi
import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesList200Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.MessagesList200ResponseMessagesInnerForwarded
import app.mobile.api.models.MessagesList200ResponseMessagesInnerTasksInner
import app.mobile.api.models.MessagesList200ResponseMessagesInnerThread
import app.mobile.api.models.MessagesUpdateRequest
import app.mobile.auth.GitHubSignIn
import app.mobile.auth.LastSignIn
import app.mobile.auth.NotSentException
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.auth.contextOfOwnWork
import app.mobile.auth.leaving
import app.mobile.data.Clock
import app.mobile.data.local.ChannelHistoryEntity
import app.mobile.data.local.CurrentUserDao
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.KeptMessageEntity
import app.mobile.data.local.LostTextEntity
import app.mobile.data.local.MemberEntity
import app.mobile.data.local.MessageAttachment
import app.mobile.data.local.MessageDao
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.Reaction
import app.mobile.data.local.SentDraft
import app.mobile.data.local.attachments
import app.mobile.data.local.encodeAttachments
import app.mobile.data.local.encodeReactions
import app.mobile.data.local.encodeWire
import app.mobile.data.local.thread
import app.mobile.data.local.toLocal
import app.mobile.data.local.withExtrasOf
import app.mobile.data.local.withNewestThread
import app.mobile.files.MESSAGE_ATTACHMENTS_MAX
import app.mobile.files.UploadApiException
import app.mobile.realtime.ConnectionState
import app.mobile.tasks.TaskPlaques
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.hearingWorkspace
import app.mobile.tasks.isBareRefusal
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import retrofit2.HttpException
import java.io.IOException
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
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

    /** 409: someone else changed it first; the newer copy is stored, if it could be read. */
    data object Conflict : ChangeResult

    data object Forbidden : ChangeResult

    /** 404: the message or its channel is gone. */
    data object Gone : ChangeResult

    /** The sign-in that asked is over: there is nobody to tell. */
    data object SignInEnded : ChangeResult

    /** 401 that ended no session: the token could not be refreshed now. */
    data object Unauthorized : ChangeResult

    /** 400, 413, 422: the server will not take this text. */
    data object Refused : ChangeResult

    /** 429, with the wait the server named. */
    data class RateLimited(val retryAfterMs: Long?) : ChangeResult

    data object Offline : ChangeResult

    data object Unavailable : ChangeResult
}

/** What the server says of a channel when a read of it is asked for, see `LostChannels`. */
sealed interface ChannelAnswer {
    data object Readable : ChannelAnswer

    /** The user is not in it: a member never gets this from a read, of an archived channel either. */
    data object Lost : ChannelAnswer

    /** The channel refuses the user (a 403 with a code of it). A loss too, but one that repeats no removal: see `RealtimeSync.noteFor`. */
    data object Refused : ChannelAnswer

    /** No connection, a server that is down, a refusal that does not name the channel, as a proxy's 404. */
    data object Unclear : ChannelAnswer

    /** Too many requests of this user, whatever the channel. */
    data class Limited(val retryAfterMs: Long?) : ChannelAnswer
}

/** Whether a wire message is new or a change to one already shown. */
enum class LiveMessageKind { NEW, UPDATED, DELETED }

/** A message as it arrived on the realtime connection. */
data class LiveMessage(val kind: LiveMessageKind, val message: MessagesList200ResponseMessagesInner)

/** How the file worker settled an attachment, as one `file:ready` event announced it. */
data class FileSettlement(val status: String, val width: Int? = null, val height: Int? = null)

/** One raw page read for an in-memory history window. */
data class WindowPage(
    val messages: List<MessageEntity>,
    val hasMoreBefore: Boolean,
    val hasMoreAfter: Boolean,
    /** The [VerifiedRows.now] it was asked for at. */
    val askedAt: Long? = null,
)

/** How an edit or a delete ended, with the server's copy: the caller puts it where the message is shown. */
sealed interface WindowChangeResult {
    /** The server's copy, or null when nothing had to change. */
    data class Done(val message: MessageEntity?) : WindowChangeResult

    data object Invalid : WindowChangeResult

    /** Changed elsewhere first: the server's copy now, or null when it could not be read. */
    data class Conflict(val current: MessageEntity?) : WindowChangeResult

    data object Forbidden : WindowChangeResult

    data object Gone : WindowChangeResult

    /** The sign-in that asked is over: there is nobody to tell. */
    data object SignInEnded : WindowChangeResult

    data object Unauthorized : WindowChangeResult

    data object Refused : WindowChangeResult

    data class RateLimited(val retryAfterMs: Long?) : WindowChangeResult

    data object Offline : WindowChangeResult

    data object Unavailable : WindowChangeResult

    fun withoutCopy(): ChangeResult = when (this) {
        is Done -> ChangeResult.Done
        is Conflict -> ChangeResult.Conflict
        Invalid -> ChangeResult.Invalid
        Forbidden -> ChangeResult.Forbidden
        Gone -> ChangeResult.Gone
        SignInEnded -> ChangeResult.SignInEnded
        Unauthorized -> ChangeResult.Unauthorized
        Refused -> ChangeResult.Refused
        is RateLimited -> ChangeResult.RateLimited(retryAfterMs)
        Offline -> ChangeResult.Offline
        Unavailable -> ChangeResult.Unavailable
    }
}

/**
 * A change by the user without an answer yet: a new text, or a deletion when [body] is null, of somebody
 * else's message if [byModerator] (UL-613).
 */
internal class PendingChange(val version: Int, val body: String?, val editedAt: Long, val byModerator: Boolean = false) {
    /** How it ended; null when it was given up before the server's answer. */
    val result = CompletableDeferred<WindowChangeResult?>()
}

/**
 * The user's own edits and deletions as the feed shows them. Room and the history windows hold only
 * copies the server confirmed; a change is laid over them while it is out, so a refused or cancelled
 * one leaves nothing to take back, whatever arrived meanwhile.
 */
class OwnChanges private constructor(private val byMessage: Map<Pair<String, String>, Entry>) {
    constructor() : this(emptyMap())

    /** [answer] is the server's copy after an earlier change, until every stored copy has caught up. */
    private class Entry(val channelId: String, val answer: MessageEntity?, val pending: List<PendingChange>)

    /** The last copy the server confirmed, of [row] and the answers to the user's changes. */
    fun confirmed(row: MessageEntity): MessageEntity =
        byMessage[keyOf(row)]?.answer?.takeUnless { MessageRepository.isStaleCopy(row, it) }?.withExtrasOf(row) ?: row

    /** What to show for [row], in the place [row] has: a window gives no seq to a message beyond its end. */
    fun over(row: MessageEntity): MessageEntity {
        if (keyOf(row) !in byMessage) return row
        val confirmed = confirmed(row).copy(seq = row.seq)
        val change = showing(row) ?: return confirmed
        if (change.body == null) return confirmed.copy(body = "", deleted = true, deletedByModerator = change.byModerator)
        return confirmed.copy(body = change.body, editedAt = change.editedAt)
    }

    /** The change without an answer that [row] shows, or null when it shows a confirmed copy. */
    internal fun showing(row: MessageEntity): PendingChange? {
        val pending = byMessage[keyOf(row)]?.pending ?: return null
        val confirmed = confirmed(row)
        if (confirmed.deleted) return null
        // The server takes an edit only of the version it was made on: past it, the newer copy shows.
        return pending.firstOrNull { it.body == null } ?: pending.lastOrNull { it.version >= confirmed.version }
    }

    /** An edit or a deletion of [row] has no answer yet, whether it shows or not. */
    internal fun isPending(row: MessageEntity): Boolean = byMessage[keyOf(row)]?.pending?.isNotEmpty() == true

    private fun with(row: MessageEntity, entry: Entry?): OwnChanges =
        OwnChanges(if (entry == null) byMessage - keyOf(row) else byMessage + (keyOf(row) to entry))

    internal fun started(row: MessageEntity, change: PendingChange): OwnChanges {
        val known = byMessage[keyOf(row)]
        return with(row, Entry(row.channelId, known?.answer, known?.pending.orEmpty() + change))
    }

    /** [change] is over, with the server's copy when there is one. */
    internal fun ended(row: MessageEntity, change: PendingChange, answer: MessageEntity?): OwnChanges {
        // Gone with the channel or the account.
        val known = byMessage[keyOf(row)] ?: return this
        val newest = if (answer != null && known.answer?.let { MessageRepository.isStaleCopy(it, answer) } != true) answer else known.answer
        val left = known.pending - change
        return with(row, Entry(known.channelId, newest, left).takeUnless { newest == null && left.isEmpty() })
    }

    /** Without the answers that [rows], as they are stored, have by now. */
    internal fun storedIn(rows: List<MessageEntity>): OwnChanges {
        val stored = rows.filter { row ->
            byMessage[keyOf(row)]?.let { it.pending.isEmpty() && it.answer != null && !MessageRepository.isStaleCopy(it.answer, row) } == true
        }
        return if (stored.isEmpty()) this else OwnChanges(byMessage - stored.map(::keyOf).toSet())
    }

    internal fun without(channelIds: List<String>): OwnChanges =
        OwnChanges(byMessage.filterValues { entry -> channelIds.none { it.equals(entry.channelId, ignoreCase = true) } })

    private fun keyOf(row: MessageEntity) = row.authorId to row.clientMsgId
}

/** See [MessageRepository.press]. */
class SendPress internal constructor(internal val signIn: LastSignIn?, internal val removals: Int, internal val left: Boolean)

sealed interface SendResult {
    data object Queued : SendResult

    /** Neither text nor files, or more of either than a message holds. */
    data object Invalid : SendResult

    /** The user lost the channel after pressing Send: nothing is stored. */
    data object ChannelRemoved : SendResult

    /** No signed-in user is stored, so there is no author to send as. */
    data object SignedOut : SendResult
}

/** MESSAGE_BODY_MAX_LENGTH in packages/contracts/src/message.ts. */
const val MESSAGE_BODY_MAX_LENGTH = 4000

/**
 * Of a file in an unsent message, on this device only: the server does not take the message with these
 * files, and never will. The message can only be deleted.
 */
const val ATTACHMENT_INVALID = "INVALID"

/** Not sent, and trying again cannot help, see [ATTACHMENT_INVALID]. */
fun MessageEntity.hasInvalidFiles(): Boolean = status == MessageStatus.FAILED && attachments().any { it.status == ATTACHMENT_INVALID }

/**
 * A channel's feed offline-first (UL-517): Room holds the messages and the screen observes them.
 *
 * - [refreshLatest] reads the newest page. It overlaps what is stored, or, when it does not reach
 *   it, replaces it, so the feed never has a gap. Older pages come with [loadOlder], upward.
 * - A live message goes into Room only next to the run. One further on says that something before it
 *   is missing: the channel is [behind] until a read has brought both.
 * - [send] writes the message to Room as PENDING with a fresh UUIDv7 clientMsgId and hands the
 *   channel to the send queue ([SendScheduler]). Only the server's answer marks it SENT: the
 *   server's copy, keyed by (author, clientMsgId) like the server's idempotency, replaces the local
 *   one in place. A failed message is sent again with the same clientMsgId ([retry]), so the server
 *   returns the stored message instead of creating a duplicate.
 */
@Singleton
class MessageRepository @Inject constructor(
    private val dao: MessageDao,
    private val messagesApi: SessionApi<MessagesApi>,
    private val workspaceApi: SessionApi<WorkspaceApi>,
    private val currentUserDao: CurrentUserDao,
    private val scheduler: SendScheduler,
    private val clock: Clock,
    private val signIns: SignIns,
    private val departed: DepartedChats = DepartedChats(),
    private val pendingRemovals: PendingRemovals = PendingRemovals(),
    /** The same as [reactions] for the tasks made from the rows (UL-643). */
    val plaques: TaskPlaques = TaskPlaques(),
    /** Of which channels nothing shows (UL-1055): [reactions] decides it. */
    val closedChannels: ClosedChannels = ClosedChannels(),
    val lostTexts: LostTexts = LostTexts(),
    val drafts: DraftLedger = DraftLedger(),
    val sendLimit: SendLimit = SendLimit(),
    private val tasks: TaskRepository? = null,
) : SignOutHook {
    init {
        plaques.onDoubt = ::doubt
        closedChannels.onRefused = { channelId, ask, signIn, onlyIfHere -> noteRefused(channelId, ask, signIn, onlyIfHere) }
        closedChannels.onRefusedInWrite = { channelId, refusal -> refuseInWrite(channelId, refusal.ask, refusal) }
        closedChannels.onWorkspaces = { slugs, askedAt -> reactions.workspacesListed(slugs, askedAt) }
        closedChannels.onWorkspaceIds = { ids -> reactions.noteWorkspaceIds(ids) }
        closedChannels.onWorkspaceListed = { slug, channelIds, askedAt -> reactions.listed(slug, channelIds.map { it.lowercase() }, askedAt) }
        tasks?.onWorkspaceRefused = ::refuseWorkspaceInWrite
    }

    private val liveMessagesFlow = MutableSharedFlow<LiveMessage>(extraBufferCapacity = 64)

    /** What is known of reactions beside the rows; it lies over every row a screen gets. */
    val reactions = ReactionLedger(closing = closedChannels)

    /** The same for the threads under the rows. */
    val threads = ThreadSummaries(isHidden = reactions::isHidden)

    /** [row] with the last word on what no `version` tells: its chips, its thread and its tasks. */
    private fun lastWordOn(row: MessageEntity): MessageEntity = plaques.over(threads.over(reactions.over(row)))

    /** Written in this process and never asked to be sent: the server cannot have them yet, also after a sign-out. */
    private val neverSent = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /**
     * Settlements whose message rows have not arrived yet (`file:ready` is at most once), bounded like
     * the other waiting realtime state. Keys are lowercase file ids; no link or file byte is kept here.
     */
    private val settledFilesLock = Any()
    private val settledFiles = LinkedHashMap<String, FileSettlement>()
    private val fileSettlementsState = MutableStateFlow<Map<String, FileSettlement>>(emptyMap())

    /** Settlements remembered by file id, live like the web's settled-file query records. */
    val fileSettlements: StateFlow<Map<String, FileSettlement>> = fileSettlementsState.asStateFlow()

    /**
     * Every write to Room's messages that depends on what is stored reads and writes under this lock;
     * requests stay outside it. What follows an answer takes it inside [SignedIn.write], never the other
     * way round. An answer that was out meanwhile checks [removals] and the run again.
     * A write and what is noted about it here ([behind] and the maps below) are one NonCancellable
     * block: a caller that leaves between them would take the note along.
     */
    private val runMutex = Mutex()

    /** By channel in lower case, held for a whole pass of [drain] with its requests. The first of the locks: nobody who holds another one asks for it. */
    private val passes = ConcurrentHashMap<String, Mutex>()
    private val channelRemovals = MutableStateFlow<Map<String, Int>>(emptyMap())

    /** By channel, see [writings]. */
    private val written = ConcurrentHashMap<String, Int>()

    /** Ended sessions, whoever ended them. */
    @Volatile
    private var signOuts = 0

    /** Under [runMutex]: the last sign-in whose messages were put aside. Its session may still be stored for a moment. */
    private var ended: String? = null

    /** Grows when the channel's messages must leave the device; a window read before that never joins. */
    fun removals(channelId: String): Int = signOuts + channelRemovalsOf(channelId)

    private fun channelRemovalsOf(channelId: String): Int = channelRemovals.value[channelId.lowercase()] ?: 0

    /** The `channel:removed` of a channel as they are counted, the count of now first. A removal is counted before it deletes. */
    fun observeRemovals(channelId: String): Flow<Int> = channelRemovals.map { it[channelId.lowercase()] ?: 0 }.distinctUntilChanged()

    /** The same of all channels, by id in lower case: for what holds rows of many (UL-606). */
    val removalCounts: StateFlow<Map<String, Int>> = channelRemovals.asStateFlow()

    /** The conversations the user has just left, until the shell has closed them. */
    val left: StateFlow<Set<String>> get() = departed.ids

    /** Grows with everything the user does in the channel's composer: they are in it, maybe again. */
    fun writings(channelId: String): Int = written[channelId.lowercase()] ?: 0

    fun noteWriting(channelId: String) {
        written.merge(channelId.lowercase(), 1, Int::plus)
        lostTexts.noteWriting(channelId)
    }

    /** Save was pressed on an edit of the message; null: a new edit of it begins. */
    fun noteSave(authorId: String, clientMsgId: String, save: LostText.Save?) {
        val key = LostTexts.editKey(authorId, clientMsgId)
        if (save == null) lostTexts.forgetPress(key) else lostTexts.press(key, save)
    }

    /** The server said a clear no to the message, or to a reply that is gone, and has it from no earlier try. */
    fun noteNotSent(clientMsgId: String) {
        neverSent += clientMsgId
        lostTexts.refuse(clientMsgId)
    }

    /** The moment Send is pressed: whose message it is, and which removals of its channel came before it. Counts as writing at once. */
    fun press(channelId: String): SendPress {
        noteWriting(channelId)
        return SendPress(signIns.last, channelRemovalsOf(channelId), left = channelId in departed)
    }

    /** What was read since the connection came up. Noted only once the rows are where they are kept. */
    private val verified = VerifiedRows()

    /** From the one owner of the connection, before a screen hears of the same state. */
    fun noteConnection(state: ConnectionState) {
        verified.noteConnected(state == ConnectionState.CONNECTED)
        synchronized(connections) {
            // Events are applied from the start of the catch-up on.
            val up = state == ConnectionState.SYNCING || state == ConnectionState.CONNECTED
            if (up == (connection != null)) return
            connection = if (up) ++connectionCount else null
            caughtUpState.value = emptyMap()
        }
    }

    /** Guards [connection], [connectionCount], [endReads] and what is added to [caughtUpState]. */
    private val connections = Any()
    private var connectionCount = 0

    /** The number of the connection that delivers events now, null without one. */
    private var connection: Int? = null

    private fun currentConnection(): Int? = synchronized(connections) { connection }

    private var endReads = 0L
    private val caughtUpState = MutableStateFlow<Map<String, Long>>(emptyMap())

    /**
     * Channels whose run was read up to the live end on the connection that is up, where its events keep
     * it. The number grows with every such read of any channel, so that a later one can be told.
     */
    val caughtUp: StateFlow<Map<String, Long>> = caughtUpState.asStateFlow()

    /**
     * The newest page, asked for on [askedOn], is stored. False when a connection came up since: what was
     * sent between the answer and that connection is neither in the page nor among its events.
     */
    private fun noteCaughtUp(channelId: String, askedOn: Int?): Boolean = synchronized(connections) {
        // Without a connection nothing more is known, and the next one catches up.
        val now = connection ?: return true
        if (askedOn != now) return false
        caughtUpState.update { it + (channelId to ++endReads) }
        true
    }

    /** The oldest of [seqs] that may have changed unheard; null without a connection, which could not tell. */
    fun unverifiedAt(channelId: String, seqs: Collection<Long>): Long? = verified.firstUnverified(channelId, seqs)

    /** An event of this channel was lost on the device, and nothing repeats it: its stored copies are doubtful again. */
    fun doubt(channelId: String) {
        verified.doubt(channelId)
        doubtsFlow.tryEmit(channelId)
    }

    private val doubtsFlow = MutableSharedFlow<String>(extraBufferCapacity = 1_024, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    /** Channels whose rows have just become doubtful on a connection that stays up: no drop tells their feed. */
    val doubts: SharedFlow<String> = doubtsFlow

    /**
     * [page] has reached the window on screen and Room's copies of its rows ([storeReread]), unless the
     * channel was removed since [removals] was read. [asked] counts too: the answer around it says all
     * there is to say about it, even that nothing is there.
     */
    fun noteRead(channelId: String, page: WindowPage, removals: Int, asked: Long? = null) {
        val seqs = page.messages.mapNotNull { it.seq } + listOfNotNull(asked)
        if (seqs.isEmpty()) return
        // [forget] and [onSignOut] count the removal first and clear the ledger then.
        synchronized(verified) {
            if (removals == removals(channelId)) verified.note(channelId, SeqRange(seqs.min(), seqs.max()), page.askedAt)
        }
    }

    /** Under [runMutex]: the furthest live seq of each channel, whether or not Room could take it. */
    private val newestLive = mutableMapOf<String, Long>()

    /** Under [runMutex]: live copies that came while a page was out, which may hold older ones or none. */
    private val liveDuringReads = mutableMapOf<String, MessageEntity>()
    private var readsOut = 0

    private val behindState = MutableStateFlow<Set<String>>(emptySet())

    /** Under [runMutex]: the failed catch-ups of each channel. A read from before the last one settles nothing. */
    private val failedCatchUps = mutableMapOf<String, Int>()

    private val failingState = MutableStateFlow<Set<String>>(emptySet())

    /** Channels whose last read of what they lack failed, also those in [refused]: their feed is known to be behind. */
    val failing: StateFlow<Set<String>> = failingState.asStateFlow()

    private val refusedState = MutableStateFlow<Set<String>>(emptySet())

    /** Channels the server refuses to read (403, 404), see [retryRefused] and [askRefusedAgain]. */
    val refused: StateFlow<Set<String>> = refusedState.asStateFlow()

    /** Under [runMutex]: channels that were opened and could not be loaded; [repair] loads them. */
    private val unopened = mutableSetOf<String>()

    /** Channels whose run may lack messages the server has, or that could not be loaded; [repair] reads them. */
    val behind: StateFlow<Set<String>> = behindState.asStateFlow()

    private val ownChangesState = MutableStateFlow(OwnChanges())

    /** The user's own changes, to lay over confirmed copies. */
    val ownChanges: StateFlow<OwnChanges> = ownChangesState.asStateFlow()

    /** Live wire copies, before Room decides whether they belong to its newest run. */
    val liveMessages: SharedFlow<LiveMessage> = liveMessagesFlow

    /** Publishes a realtime copy for open windows, then applies it to Room's run when it belongs there. */
    suspend fun receiveLive(kind: LiveMessageKind, message: MessagesList200ResponseMessagesInner) {
        // Open feeds convert the copy in their own coroutines, where a malformed one would be a crash.
        if (message.seq.toLongOrNull() == null) return
        signIns.bound {
            liveMessagesFlow.emit(LiveMessage(kind, message))
            applyLive(message)
        }
    }

    /** The stored messages with the user's own changes to them. */
    fun observe(channelId: String): Flow<List<MessageEntity>> =
        combine(observeConfirmed(channelId), ownChanges) { rows, own -> rows.map(own::over) }.map(::readable).distinctUntilChanged()

    /** The stored messages as the server confirmed them, and the unsent ones of the signed-in user. */
    fun observeConfirmed(channelId: String): Flow<List<MessageEntity>> =
        combine(dao.observe(channelId), signIns.user) { rows, _ -> rows }.map(::readable).distinctUntilChanged().transform { rows ->
            emit(rows)
            // Only after the rows themselves, or the text from before the change would show in between.
            ownChangesState.update { it.storedIn(rows) }
        }

    /**
     * The only way of the stored rows to a screen: an unsent one is for its author only. In Room it may be another
     * person's whatever the clean-up did, see [MessageDao.putAsideOthers]. Asked as the rows are handed over, so what
     * was read for the last user does not reach the next one.
     */
    fun readable(rows: List<MessageEntity>): List<MessageEntity> {
        val user = signIns.user.value
        return if (rows.all { it.isFor(user) }) rows else rows.filter { it.isFor(user) }
    }

    private fun MessageEntity.isFor(user: String?) = status == MessageStatus.SENT || authorId == user

    fun observeHasMoreBefore(channelId: String): Flow<Boolean> =
        dao.observeHistory(channelId).map { it?.hasMoreBefore ?: false }.distinctUntilChanged()

    /** Who is signed in, for what a screen may keep over a failure of Room but not over an account change. */
    val signInChanges: Flow<Int?> get() = signIns.changes

    /** Member names by user id, for the authors of a workspace's feeds. */
    fun observeMemberNames(slug: String): Flow<Map<String, String>> =
        dao.observeMembers(slug).map { rows -> rows.associate { it.userId to it.name } }.distinctUntilChanged()

    suspend fun refreshMembers(slug: String) = signIns.bound {
        val members = hearingWorkspace(tasks, slug) { workspaceApi { workspaceListMembers(slug) } }
        write { dao.replaceMembers(slug, members.map { MemberEntity(slug, it.userId.toString(), it.name) }) }
    }

    /**
     * Reads the newest page and returns its place; throws when the request fails. The settlement repair
     * runs afterwards, apart.
     */
    suspend fun refreshLatest(channelId: String): SeqRange? = signIns.bound {
        notingFailure(channelId, opens = true) { readNewest(channelId) }
    }

    private suspend fun SignedIn.readNewest(channelId: String): SeqRange? {
        var read: SeqRange? = null
        reading(channelId, { history(channelId) { messagesList(UUID.fromString(channelId)) } }) { page, asked ->
            read = placeOf(page.rows)
            storeNewest(channelId, page.rows, page.hasMore, asked)
        }
        schedulePendingAttachmentsRepair(channelId)
        return read
    }

    private fun placeOf(rows: List<MessageEntity>): SeqRange? {
        val seqs = rows.mapNotNull { it.seq }
        return SeqRange(seqs.minOrNull() ?: return null, seqs.max())
    }

    /** The same for rows that reached Room from a page read before the last reconnect. */
    suspend fun repairPendingAttachments(channelId: String) = signIns.boundOr(Unit) { schedulePendingAttachmentsRepair(channelId) }

    /** One channel's running settlement repair, and whether another one was asked for meanwhile. */
    private class RepairRun {
        lateinit var job: Job
        var again = false
    }

    /** Guards [repairRuns] and what is in them. */
    private val repairLock = Any()
    private val repairRuns = mutableMapOf<String, RepairRun>()

    /**
     * Starts the settlement repair of one channel as its own coroutine, so opening or catching up a
     * channel neither waits for it nor stays unfinished until it is done. The coroutine keeps the
     * caller's dispatcher and sign-in binding but not its job — only sign-out cancels it, through the
     * map above — and one channel never has two of them at once. Asked for while one is running, which
     * may be about to fail, it makes one more pass after it, however often it was asked; a pass never
     * asks for the next one itself.
     */
    private suspend fun SignedIn.schedulePendingAttachmentsRepair(channelId: String) {
        val key = channelId.lowercase()
        val scope = CoroutineScope(contextOfOwnWork())
        val run = synchronized(repairLock) {
            repairRuns[key]?.let { running ->
                running.again = true
                return
            }
            RepairRun().also { run ->
                run.job = scope.launch(start = CoroutineStart.LAZY) {
                    do {
                        try {
                            settleKept(channelId)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // As below.
                        }
                        try {
                            repairStoredPendingAttachments(channelId)
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Best-effort: the next open or catch-up runs another pass.
                        }
                    } while (goesAgain(key, run))
                }
                repairRuns[key] = run
            }
        }
        run.job.invokeOnCompletion { synchronized(repairLock) { repairRuns.remove(key, run) } }
        run.job.start()
    }

    /** Takes the request made during the pass; without one [run] ends here, so a later request starts anew. */
    private fun goesAgain(key: String, run: RepairRun): Boolean = synchronized(repairLock) {
        run.again.also { again -> if (again) run.again = false else repairRuns.remove(key, run) }
    }

    /**
     * Re-reads the pages holding rows with a still-PENDING attachment, without writing them:
     * `file:ready` is delivered at most once, so a row stored or shown before a missed event would
     * otherwise keep "preparing" for good. At most [PENDING_REPAIR_PAGES] pages, and a failed page
     * ends the pass rather than asking again: the next open or catch-up retries, never a loop.
     */
    suspend fun readPendingAttachmentRows(channelId: String, rows: List<MessageEntity>): List<MessageEntity> = signIns.bound {
        val targets = pendingAttachmentTargets(rows)
        if (targets.isEmpty()) return@bound emptyList()
        val id = UUID.fromString(channelId)
        val repaired = LinkedHashMap<String, MessageEntity>()
        for (target in targets) {
            val page = try {
                history(channelId) { messagesList(id, aroundSeq = target.toString(), limit = PENDING_REPAIR_PAGE_LIMIT.toString()) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                break
            }
            page.rows.forEach { row -> repaired[row.id ?: "${row.authorId}:${row.clientMsgId}"] = row }
        }
        repaired.values.toList()
    }

    /** Best-effort after a successful read: the missed settlements of the stored rows reach Room. */
    private suspend fun SignedIn.repairStoredPendingAttachments(channelId: String) {
        val removals = removals(channelId)
        val rows = readPendingAttachmentRows(channelId, dao.sent(channelId))
        if (rows.isEmpty()) return
        write {
            runMutex.withLock {
                // A newer page may have replaced the run meanwhile: a row it dropped would come back
                // beside the new run, with a gap between them that nothing fills.
                if (removals == removals(channelId)) store(rows.filter { storedCopy(it)?.seq != null }, isRead = true)
            }
        }
    }

    /**
     * Messages of a session the server ended may have reached the server, with the answer lost: then they
     * are not unsent. The newest page shows that only for a recent one, so the pages after the place each was
     * written at are read, up to the time that session ended. One that is found shows as sent, in its place, also
     * when a later page cannot be read. Nothing is sent.
     */
    private suspend fun SignedIn.settleKept(channelId: String) {
        val older = mutableListOf<MessageEntity>()
        val failure = try {
            findKept(channelId, older)
            null
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            failure
        }
        showInHistory(channelId, older)
        failure?.let { throw it }
    }

    /** Those that are found go to [older] when the feed does not reach up to them. */
    private suspend fun SignedIn.findKept(channelId: String, older: MutableList<MessageEntity>) {
        val removals = removals(channelId)
        val open = dao.unsettled(channelId).filter { (it.writtenAfterSeq ?: MessageEntity.NEVER_SENT) != MessageEntity.NEVER_SENT }.toMutableList()
        val endedAt = open.mapNotNull { it.keptAt }.maxOrNull() ?: return
        var from = open.mapNotNull { it.writtenAfterSeq }.minOrNull() ?: return
        for (look in 1..SETTLE_PAGES) {
            val page = history(channelId) {
                messagesList(UUID.fromString(channelId), afterSeq = from.toString(), limit = SETTLE_PAGE_LIMIT.toString())
            }
            val rows = page.rows
            val last = rows.lastOrNull()
            from = maxOf(from, last?.seq ?: from)
            // The server's clock may differ from the phone's.
            val over = last == null || !page.hasMore || last.createdAt > endedAt + CLOCK_MARGIN_MS
            val keys = open.mapTo(mutableSetOf()) { it.authorId to it.clientMsgId }
            val found = rows.filter { it.authorId to it.clientMsgId in keys }
            write {
                runMutex.withLock {
                    if (removals != removals(channelId)) return@write
                    open.removeAll { message -> found.any { it.isCopyOf(message) } }
                    for (message in open) {
                        val searched = maxOf(from, message.writtenAfterSeq ?: from)
                        dao.noteSettled(message.authorId, message.clientMsgId, searched, if (over) null else message.keptAt)
                    }
                    for (row in found) {
                        val first = dao.minSeq(channelId)
                        when {
                            // Deleted or sent meanwhile.
                            !isUnsent(row) -> Unit
                            first == null || (row.seq ?: 0) > first -> storeSingle(row, isRead = true)
                            else -> older += row
                        }
                    }
                }
            }
            if (over || open.isEmpty()) return
        }
    }

    private fun MessageEntity.isCopyOf(other: MessageEntity) = authorId == other.authorId && clientMsgId == other.clientMsgId

    private suspend fun isUnsent(row: MessageEntity) = dao.find(row.authorId, row.clientMsgId)?.let { it.status != MessageStatus.SENT } == true

    /**
     * [found] are older than all that the feed has: older pages are loaded until it has them, or there would be a
     * gap. Seqs of a channel follow each other, so what is more than [SETTLE_PAGES] pages away is known without a
     * request: that only stops being unsent, and shows as sent once the feed is scrolled up to it. One that is near
     * and still not reached stays as it is for the next look: a request failed, or its page did not fit any more.
     */
    private suspend fun SignedIn.showInHistory(channelId: String, found: List<MessageEntity>) {
        if (found.isEmpty()) return
        val first = dao.minSeq(channelId) ?: return
        val (near, far) = found.partition { (it.seq ?: 0) >= first - SETTLE_PAGES * SETTLE_PAGE_LIMIT }
        write { runMutex.withLock { far.forEach { dao.deleteUnsent(it.authorId, it.clientMsgId) } } }
        for (page in 1..SETTLE_PAGES) {
            if (near.none { isUnsent(it) }) break
            loadOlder(channelId, SETTLE_PAGE_LIMIT)
        }
    }

    /** An answered request for a channel's history. Only such rows have reactions, the thread and tasks. */
    private class History(val rows: List<MessageEntity>, val hasMore: Boolean, val hasMoreAfter: Boolean?)

    /** The only way to read a channel's messages: [reactions] and [plaques] hear when it was asked for, and what came of it. */
    private suspend fun SignedIn.history(channelId: String, isSingle: Boolean = false, request: suspend MessagesApi.() -> MessagesList200Response): History {
        val askedAt = reactions.asking(channelId.lowercase())
        val tasksAskedAt = plaques.asking(isPage = true)
        try {
            val page = try {
                messagesApi(request)
            } catch (error: HttpException) {
                if (error.isChannelRefusal()) noteRefused(channelId, ChannelAsk.Page, signIn)
                throw error
            }
            // Here no reactions means that there are none.
            val rows = page.messages.map(::entityFromWire).map { row -> if (row.deleted) row else row.copy(reactionsJson = row.reactionsJson ?: NO_REACTIONS) }
            reactions.take(channelId.lowercase(), rows, askedAt)
            threads.read(rows.mapNotNull { it.id }, askedAt)
            placeTasks(channelId)
            plaques.takePage(channelId, rows, tasksAskedAt, isSingle)
            // A page asked for later may have been answered before.
            return History(rows.map(::lastWordOn), page.hasMore, page.hasMoreAfter)
        } finally {
            reactions.answered(askedAt)
            plaques.answered(tasksAskedAt)
        }
    }

    /** Task keys are unique per workspace only, and a page does not say whose it is. */
    private suspend fun placeTasks(channelId: String) {
        if (plaques.knowsPlace(channelId)) return
        try {
            dao.workspaceOf(channelId)?.let { plaques.place(it, listOf(channelId)) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The next page asks again.
        }
    }

    /**
     * The server refused [ask] because of the channel, see [ReactionLedger.refuse]: the one way in for everybody who asks. It counts for
     * [signIn], the one of the caller's work by default, and for no other, or the next user would find the channel closed. A caller that
     * is cancelled now has heard it all the same. `LostChannels` reads the channel then, and nobody else has to.
     *
     * [onlyIfHere]: see [ClosedChannels.refuse]. The look for the channel and what is noted then are one write, as the storing of a list
     * is: the list comes before both, and the channel is found, or after both, and [ClosedChannels.noteListed] tells the refusal.
     */
    suspend fun noteRefused(channelId: String, ask: ChannelAsk, signIn: Int? = null, onlyIfHere: Boolean = false): Unit = withContext(NonCancellable) {
        signIns.boundOr(Unit, signIn) {
            write {
                val heardAt = plaques.asking()
                // It closes nothing here, and is news for lists that name channels of which nothing else is here.
                if (onlyIfHere && !isHere(channelId) && reactions.noteUnlisted(channelId.lowercase(), ask, heardAt)) plaques.noteUnlisted(channelId, heardAt)
                else refuseInWrite(channelId, ask)
            }
            // While Room fails they are hidden all the same, and this or the next write tries again.
            saveReactions()
        }
    }

    /** The server has no such message for the reader: what names it elsewhere hides it. Nothing once the sign-in [signIn] is over. */
    suspend fun noteMissing(messageId: String, signIn: Int? = null): Unit = withContext(NonCancellable) {
        signIns.boundOr(Unit, signIn) { write { plaques.noteMissing(messageId) } }
    }

    /** [heard]: when that was, if not now. */
    private fun refuseInWrite(channelId: String, ask: ChannelAsk, heard: ClosedChannels.Unlisted? = null) {
        val isNews = reactions.refuse(channelId.lowercase(), ask, heard?.at)
        plaques.refuse(listOf(channelId), heard?.tasksAt)
        if (isNews) doubt(channelId)
    }

    private val unlistedState = MutableStateFlow(closedChannels.workspaces.value.keys - closedChannels.goneWorkspaces.value)

    /** Refused workspaces of which Room has not said which channels they have: [closeUnlisted] asks again. After a start that is each of them. */
    val unlisted: StateFlow<Set<String>> = unlistedState.asStateFlow()

    /**
     * The whole workspace was refused (UL-1100). Nothing is deleted: what is not sent waits in the closed channels. So does a channel here of
     * which nobody knows the workspace: it may be of this one, and closes as one that was refused by itself, so `LostChannels` asks about it.
     */
    private suspend fun refuseWorkspaceInWrite(slug: String) {
        val listed = channelsOf(slug)
        val serverId = orNull { dao.workspaceIdOf(slug) }
        reactions.refuseWorkspace(slug, plaques.channelsOf(slug) + listed.orEmpty(), serverId).forEach(::doubt)
        val isWhole = closeStrangers(slug)
        // Those that were read are known without Room, and the list shows nothing of the workspace. No other one is sent to, see [isHeld].
        unlistedState.update { if (listed == null || !isWhole) it + slug else it - slug }
    }

    /** By Room, in lower case; null when it fails. */
    private suspend fun channelsOf(slug: String): List<String>? = orNull { dao.channelsOf(slug).map { it.lowercase() } }

    private suspend fun <T> orNull(read: suspend () -> T): T? = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /** Closes the channels here that no list has and that were never opened in a workspace. Once for each closing of [slug], whatever their own pages say. False when Room fails. */
    private suspend fun closeStrangers(slug: String): Boolean {
        val stored = orNull { dao.storedUnlisted().map { it.lowercase() } }
        val read = reactions.read()
        val unlisted = if (read.isEmpty()) emptySet() else orNull { dao.listedOf(read) }?.let { read - it.map(String::lowercase).toSet() }
        closeStrangers(stored.orEmpty() + unlisted.orEmpty(), slug)
        return stored != null && unlisted != null
    }

    private fun closeStrangers(channelIds: Collection<String>, slug: String? = null) =
        reactions.unasked(channelIds.filterTo(mutableSetOf()) { !plaques.knowsPlace(it) }, slug).forEach { refuseInWrite(it, ChannelAsk.Press) }

    /** The reader opens the channel in the workspace [slug]: until a list has it nothing else tells of which it is (UL-1100). */
    suspend fun noteOpened(channelId: String, slug: String) = signIns.boundOr(Unit) {
        write {
            if (!plaques.knowsPlace(channelId)) plaques.place(orNull { dao.workspaceOf(channelId) } ?: slug, listOf(channelId))
            plaques.placeOf(channelId)?.takeIf(closedChannels::isRefusedWorkspace)?.let { closeWith(it, listOf(channelId.lowercase())) }
        }
    }

    /** Closes the channels of the workspaces in [unlisted], as far as Room can name them by now. */
    suspend fun closeUnlisted() = signIns.bound {
        write {
            for (slug in unlistedState.value) {
                // Open again: nothing is to be closed.
                val isOver = !closedChannels.isRefusedWorkspace(slug)
                if (!isOver) closeWith(slug, channelsOf(slug) ?: continue)
                if (isOver || closeStrangers(slug)) unlistedState.update { it - slug }
            }
        }
    }

    /**
     * Some workspace is refused, and nobody knows of which one the channel is: its own "not found" may be only that of the workspace.
     * Also when Room cannot say.
     */
    suspend fun mayBeOfRefused(channelId: String): Boolean =
        closedChannels.workspaces.value.isNotEmpty() && !plaques.knowsPlace(channelId) && orNull { dao.workspaceOf(channelId) } == null

    /**
     * The channel, which may have nothing here, is of a refused workspace or may be: nobody can place it, or Room cannot say. Not one that a page
     * has let in since. Changes nothing, unlike [isHeld]. [workspaceId]: the server's id of its workspace, if that is known. It counts also when only
     * the id is left of a refused workspace: without it nobody is suspected then, since the channel may be of a workspace that was joined just now.
     */
    suspend fun isOfRefused(channelId: String, workspaceId: String? = null): Boolean {
        val id = channelId.lowercase()
        if (closedChannels.workspaces.value.isEmpty() && closedChannels.refusedSlugOf(workspaceId) == null) return false
        val slug = orNull { dao.workspaceOf(id) } ?: plaques.placeOf(id)
        // Looked at after Room has answered: the workspace may be open by now.
        if (slug == null) closedChannels.refusedSlugOf(workspaceId)?.let { return reactions.unasked(listOf(id), it).isNotEmpty() }
        return (if (slug == null) closedChannels.workspaces.value.isNotEmpty() else closedChannels.isRefusedWorkspace(slug)) && reactions.unasked(listOf(id), slug).isNotEmpty()
    }

    /** Those of a refused workspace that were not closed with it, but for what a page has let in since. */
    private fun closeWith(slug: String, channelIds: List<String>) {
        val before = closedChannels.ids.value
        reactions.listed(slug, channelIds, askedAt = 0)
        channelIds.filter { it !in before && it in closedChannels }.forEach(::doubt)
    }

    /** Nothing leaves for the channel: it is closed, or should be with its workspace, or with any if nobody knows its own. Throws when Room cannot say. */
    suspend fun isHeld(channelId: String): Boolean {
        val id = channelId.lowercase()
        if (id in closedChannels || closedChannels.workspaces.value.isEmpty()) return id in closedChannels
        val slug = dao.workspaceOf(channelId) ?: plaques.placeOf(id)
        if (slug == null) closeStrangers(listOf(id)) else if (closedChannels.isRefusedWorkspace(slug)) closeWith(slug, listOf(id))
        return id in closedChannels
    }

    /** The same of a write, whose refusal may also be about the right to write: only "no such channel" counts. */
    private suspend fun noteLost(channelId: String, error: HttpException) {
        if (error.saysNoChannel()) noteRefused(channelId, ChannelAsk.Press)
    }

    /** Something of the channel is on the device, or it is closed. When Room fails nobody knows, and that is yes: closed for one read is better than open. */
    private suspend fun isHere(channelId: String): Boolean = channelId in closedChannels || try {
        dao.workspaceOf(channelId) != null || hasStored(channelId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        true
    }

    /** `reaction:changed` (UL-602). Whose reaction it is, is known from the session: no event waits for the profile. */
    suspend fun applyReaction(change: ReactionChange) = signIns.bound {
        reactions.apply(change, signIns.user.value)
        saveReactions()
    }

    /** The rows in Room get what [reactions] and [plaques] have. When Room fails they get it the next time: the screens have it already. */
    suspend fun saveReactions() = signIns.boundOr(Unit) {
        if (reactions.unsaved().isNotEmpty() || reactions.uncleared().isNotEmpty() || plaques.unsaved() != null) write { runMutex.withLock { storeReactions() } }
        reactions.forgetSurplus()
    }

    /** Under [runMutex]. Looked up here, so that a newer row or a later change wins. */
    private suspend fun storeReactions() {
        storeTasks()
        try {
            for ((channelId, at) in reactions.uncleared()) {
                reactions.hidden(channelId, dao.idsWithExtras(channelId)).chunked(CLEAR_CHUNK).forEach { dao.clearExtras(it) }
                reactions.cleared(channelId, at)
            }
            for ((id, at) in reactions.unsaved()) {
                val row = dao.findById(id)
                if (row != null) reactions.over(row).takeIf { it != row }?.let { dao.setReactions(row.channelId, id, it.reactionsJson) }
                reactions.saved(id, at)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // What the server said stands.
        }
    }

    /**
     * Under [runMutex]. Whatever was told, one look compares all rows that may have a task, and those that differ are
     * written. A row that loses a task nobody has read again in this process is read again.
     */
    private suspend fun storeTasks() {
        val change = plaques.unsaved() ?: return
        try {
            val stored = dao.withTasks()
            val ids = stored.mapNotNullTo(mutableSetOf()) { it.id?.lowercase() }
            val rows = stored + (plaques.told() - ids).chunked(CLEAR_CHUNK).flatMap { dao.findByIds(it) }
            val differing = rows.map { it to plaques.over(it) }.filter { (row, over) -> row != over }
            for ((row, over) in differing) dao.setTasks(row.channelId, row.id ?: continue, over.tasksJson)
            plaques.saved(change)
            differing.map { (row) -> row }.filter(plaques::isWithheld).map { it.channelId }.distinct().forEach(::doubt)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // As below.
        }
    }

    /** The stored copy of a message as it changes; null while Room has none. */
    fun observeMessage(id: String): Flow<MessageEntity?> = dao.observeById(id).distinctUntilChanged()

    /**
     * The thread under the message [rootId], from `thread:reply:new` or from a read of the thread asked for at [askedAt]
     * (UL-600), which also ends a refusal when there are no replies: [thread] is null then. A reply is no message of the channel: nothing else changes for it. When Room fails the screens have
     * it all the same, and the row gets it with its next write.
     */
    suspend fun noteThread(channelId: String, rootId: String, thread: MessagesList200ResponseMessagesInnerThread?, askedAt: Long? = null) = signIns.boundOr(Unit) {
        write {
            if (askedAt != null) threads.read(listOf(rootId), askedAt)
            if (thread != null) runMutex.withLock { takeThread(channelId, rootId, thread) }
        }
    }

    /** Under [runMutex]. */
    private suspend fun takeThread(channelId: String, rootId: String, thread: MessagesList200ResponseMessagesInnerThread) {
        threads.note(threadOf(channelId, rootId, thread))
        storing {
            val row = dao.findById(rootId)?.let(threads::over) ?: return@storing
            if (row.threadReplyCount == 0) return@storing
            dao.mergeThread(rootId, row.threadJson, row.threadReplyCount)
            threads.stored(rootId)
        }
    }

    /**
     * The summary that the user's own [reply] proves, until the server's comes (UL-989). As with any other, the one with
     * more replies counts.
     */
    suspend fun noteOwnReply(channelId: String, rootId: String, reply: ThreadReply) = signIns.boundOr(Unit) {
        write {
            runMutex.withLock {
                val stored = try {
                    dao.findById(rootId)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    null
                }
                val known = threads.over(stored ?: threadOf(channelId, rootId, json = null, count = 0)).thread()
                val others = known?.repliers.orEmpty().filterNot { it.equals(reply.authorId, ignoreCase = true) }
                val repliers = if (reply.deleted) known?.repliers.orEmpty() else (listOf(reply.authorId) + others).take(REPLIERS_KEPT)
                takeThread(
                    channelId, rootId,
                    MessagesList200ResponseMessagesInnerThread(
                        lastReplyAt = OffsetDateTime.ofInstant(Instant.ofEpochMilli(reply.createdAt), ZoneOffset.UTC),
                        recentReplierIds = repliers.map(UUID::fromString), replyCount = reply.threadSeq,
                    ),
                )
            }
        }
    }

    private val moderationRefusalsFlow = MutableSharedFlow<String>(extraBufferCapacity = 16)

    /** Channels where the server refused the user a moderator's deletion, of a message or of a reply. */
    val moderationRefusals: SharedFlow<String> = moderationRefusalsFlow

    fun noteModerationRefused(channelId: String) {
        moderationRefusalsFlow.tryEmit(channelId)
    }

    /** The server has no message [rootId] in the channel. Its rows on screen are read again, which tells what is there. */
    suspend fun refuseThread(channelId: String, rootId: String) = signIns.boundOr(Unit) {
        write {
            if (threads.refuse(channelId, rootId, reactions.nextMoment())) doubt(channelId)
            runMutex.withLock { storing { dao.clearThread(rootId) } }
        }
    }

    /** What the server said stands, also while Room fails. */
    private suspend fun storing(write: suspend () -> Unit) {
        try {
            withContext(NonCancellable) { write() }
        } catch (_: Exception) {
        }
    }

    /** Only its id, its channel and its thread say something. */
    private fun threadOf(channelId: String, rootId: String, thread: MessagesList200ResponseMessagesInnerThread) =
        threadOf(channelId, rootId, encodeWire(MessagesList200ResponseMessagesInnerThread.serializer(), thread), thread.replyCount)

    private fun threadOf(channelId: String, rootId: String, json: String?, count: Int) = MessageEntity(
        authorId = "", clientMsgId = "", channelId = channelId, id = rootId, seq = null, body = "", createdAt = 0, editedAt = null,
        deleted = false, deletedByModerator = false, version = 0, status = MessageStatus.SENT,
        threadJson = json, threadReplyCount = count,
    )

    private val answersFlow = MutableSharedFlow<MessageEntity>(extraBufferCapacity = 64)

    /** The server's copies after the user's own edits and deletions, for an open thread of the message and the pins. */
    val answers: SharedFlow<MessageEntity> = answersFlow

    /** One message as it is now, also in an open window. When no page has it, its [ReactionDoubt] is over as well. */
    suspend fun readAgain(channelId: String, doubt: ReactionDoubt) = signIns.bound {
        val removals = removals(channelId)
        val page = history(channelId, isSingle = true) { messagesList(UUID.fromString(channelId), afterSeq = (doubt.seq - 1).toString(), limit = "1") }
        val row = page.rows.firstOrNull { it.id == doubt.messageId } ?: return@bound reactions.forgetDoubt(doubt.messageId)
        rereadsFlow.emit(row)
        try {
            storeReread(channelId, listOf(row), removals)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The answer stands; Room gets the row with the next read.
            doubt(channelId)
        }
        saveReactions()
    }

    private val rereadsFlow = MutableSharedFlow<MessageEntity>(extraBufferCapacity = 64)

    /** Messages of [readAgain] and [readById], for the windows that Room knows nothing of. */
    val rereads: SharedFlow<MessageEntity> = rereadsFlow

    /** From before a request: the channel's [failedCatchUps] and the [connection]. */
    private class Asked(val failures: Int, val connection: Int?)

    /**
     * [request] runs outside the lock and [store] under it, unless the channel was removed meanwhile.
     * Live copies are kept from before the one until after the other.
     * [store] returns the place of the rows Room took: those are checked now.
     */
    private suspend fun <T> SignedIn.reading(channelId: String, request: suspend () -> T, store: suspend (T, Asked) -> SeqRange?) {
        val askedAt = verified.now
        val removals = removals(channelId)
        val asked = runMutex.withLock {
            readsOut += 1
            Asked(failedCatchUps[channelId] ?: 0, currentConnection())
        }
        try {
            val answer = request()
            write {
                runMutex.withLock {
                    if (removals == removals(channelId)) store(answer, asked)?.let { verified.note(channelId, it, askedAt) }
                    storeReactions()
                }
            }
        } finally {
            withContext(NonCancellable) {
                runMutex.withLock {
                    readsOut -= 1
                    if (readsOut == 0) liveDuringReads.clear()
                }
            }
        }
    }

    /** Under [runMutex]: [rows] of a page with the live changes that came while it was out. */
    private fun withLiveChanges(rows: List<MessageEntity>): List<MessageEntity> = rows.map { row ->
        liveDuringReads[row.id]?.takeUnless { isStaleCopy(row, it) }?.withExtrasOf(row) ?: row
    }

    /** Under [runMutex]: a page at the live end, and the live messages right after it that came meanwhile. */
    private suspend fun withLiveEnd(channelId: String, rows: List<MessageEntity>): List<MessageEntity> {
        val live = liveDuringReads.values.filter { it.channelId.equals(channelId, ignoreCase = true) }.associateBy { it.seq }
        var end = rows.mapNotNull { it.seq }.maxOrNull() ?: 0
        val after = generateSequence { live[end + 1]?.also { end += 1 } }.toList()
        // The page does not have them: what a read has brought to the stored ones stays.
        val kept = after.map { row -> storedCopy(row)?.takeIf { it.status == MessageStatus.SENT }?.let(row::withExtrasOf) ?: row }
        // Only an edit of it came.
        if (kept.any { !it.deleted && it.reactionsJson == null }) doubt(channelId)
        return withLiveChanges(rows) + kept
    }

    /**
     * Under [runMutex]: a page that reached the live end. The run is read here, after the request,
     * because a window may have joined it or a later page replaced it meanwhile. Returns the page's
     * place, or null when Room did not take it.
     */
    private suspend fun storeNewest(channelId: String, page: List<MessageEntity>, hasMoreBefore: Boolean, asked: Asked): SeqRange? {
        val rows = withLiveEnd(channelId, page)
        val stored = dao.seqs(channelId)
        val runFirst = stored.minOrNull()
        val runEnd = syncedSeq(stored)
        val first = rows.mapNotNull { it.seq }.minOrNull()
        val top = rows.mapNotNull { it.seq }.maxOrNull()
        val loaded = dao.history(channelId) != null
        var taken = placeOf(page)
        when {
            first == null || top == null -> {
                // An own message may have been confirmed since, with others before it.
                if (stored.isEmpty() || !loaded) {
                    dao.upsertHistory(ChannelHistoryEntity(channelId, hasMoreBefore || (runFirst ?: 1) > 1))
                }
            }
            runFirst == null || runEnd == null || first > runEnd + 1 || (!loaded && top + 1 < runFirst) -> {
                // First load, also below an own message sent meanwhile, or a page that does not reach
                // the run: start from it. Live messages newer than the page stay, and so do newer
                // copies of its own messages.
                val newest = rows.map { row -> newerStored(row)?.withExtrasOf(row) ?: withStoredThread(withStoredSettlements(row)) }.map(::lastWordOn)
                dao.replaceSentUpTo(top, newest, ChannelHistoryEntity(channelId, hasMoreBefore))
            }
            // An answer older than the run that replaced what it was asked for.
            top + 1 < runFirst -> taken = null
            else -> {
                val movesStart = first < runFirst || !loaded
                store(rows, if (movesStart) ChannelHistoryEntity(channelId, hasMoreBefore) else null, isRead = true)
            }
        }
        // Only such a page can tell that nothing is missing any more.
        if (!noteBehind(channelId) && asked.failures == (failedCatchUps[channelId] ?: 0)) {
            val complete = noteCaughtUp(channelId, asked.connection)
            behindState.update { if (complete) it - channelId else it + channelId }
            refusedState.update { it - channelId }
            failingState.update { it - channelId }
        }
        unopened -= channelId
        return taken
    }

    /** Under [runMutex]: whether the loaded channel is known to have messages past the end of its run. */
    private suspend fun noteBehind(channelId: String): Boolean {
        if (dao.history(channelId) == null) return false
        val seqs = dao.seqs(channelId)
        val newest = maxOf(seqs.maxOrNull() ?: 0, newestLive[channelId.lowercase()] ?: 0)
        if (newest <= (syncedSeq(seqs) ?: 0)) return false
        behindState.update { it + channelId }
        return true
    }

    /** Reads the page before the oldest stored message and returns its place; throws when the request fails. */
    suspend fun loadOlder(channelId: String, limit: Int? = null): SeqRange? = signIns.bound {
        var read: SeqRange? = null
        val oldest = dao.minSeq(channelId) ?: return@bound refreshLatest(channelId)
        reading(channelId, { history(channelId) { messagesList(UUID.fromString(channelId), beforeSeq = oldest.toString(), limit = limit?.toString()) } }) { page, _ ->
            // The run was replaced or extended meanwhile: the page is not the one before it.
            if (dao.minSeq(channelId) == oldest) {
                store(withLiveChanges(page.rows), ChannelHistoryEntity(channelId, page.hasMore), isRead = true)
                read = placeOf(page.rows)
            }
            read
        }
        read
    }

    /** The first seq and the end of Room's gapless run, when the channel is loaded at all. */
    suspend fun seqRange(channelId: String): SeqRange? {
        val seqs = dao.seqs(channelId)
        val first = seqs.minOrNull() ?: return null
        val end = syncedSeq(seqs) ?: return null
        return SeqRange(first, end)
    }

    /** The server's newest confirmed seq, without touching Room (the unread bar's end lookup). */
    suspend fun readNewestSeq(channelId: String): Long? =
        readPage(channelId, isSingle = true) { messagesList(UUID.fromString(channelId), limit = "1") }.rows.mapNotNull { it.seq }.maxOrNull()

    /** A page that only its caller keeps. */
    private suspend fun readPage(channelId: String, isSingle: Boolean = false, request: suspend MessagesApi.() -> MessagesList200Response): History =
        signIns.bound { history(channelId, isSingle, request).also { saveReactions() } }

    /** The window's first page around [seq], without touching Room. */
    suspend fun readWindowAround(channelId: String, seq: Long, limit: Int): WindowPage {
        val askedAt = verified.now
        val page = readPage(channelId) { messagesList(UUID.fromString(channelId), aroundSeq = seq.toString(), limit = limit.toString()) }
        return WindowPage(
            messages = page.rows,
            hasMoreBefore = page.hasMore,
            hasMoreAfter = page.hasMoreAfter ?: true,
            askedAt = askedAt,
        )
    }

    /** The next window page upward, without touching Room. */
    suspend fun readWindowBefore(channelId: String, beforeSeq: Long, limit: Int): WindowPage {
        val askedAt = verified.now
        val page = readPage(channelId) { messagesList(UUID.fromString(channelId), beforeSeq = beforeSeq.toString(), limit = limit.toString()) }
        return WindowPage(
            messages = page.rows,
            hasMoreBefore = page.hasMore,
            hasMoreAfter = false,
            askedAt = askedAt,
        )
    }

    /** The next window page downward, without touching Room. */
    suspend fun readWindowAfter(channelId: String, afterSeq: Long, limit: Int): WindowPage {
        val askedAt = verified.now
        val page = readPage(channelId) { messagesList(UUID.fromString(channelId), afterSeq = afterSeq.toString(), limit = limit.toString()) }
        return WindowPage(
            messages = page.rows,
            hasMoreBefore = false,
            hasMoreAfter = page.hasMore,
            askedAt = askedAt,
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
        withContext(NonCancellable) {
            store(rows, ChannelHistoryEntity(channelId, joinedHasMoreBefore), isRead = true)
            noteBehind(channelId)
        }
        true
    }

    /** Converts a wire copy, whatever brought it: every tombstone is told to [reactions] and [plaques] here. */
    fun entityFromWire(message: MessagesList200ResponseMessagesInner): MessageEntity {
        val row = withRememberedSettlements(message.toEntity())
        lostTexts.hear(row.authorId, row.clientMsgId, row.body, row.version)
        if (row.deleted && row.id != null) {
            reactions.noteDeleted(row.channelId, row.id)
            plaques.noteDeleted(row.id)
        }
        return row
    }

    /**
     * A `file:ready` event settles one still-PENDING attachment in place. The settlement is also
     * remembered by file id first: the event can arrive before `message:new` brings its row.
     */
    suspend fun applyFileReady(channelId: String, messageId: String, fileId: String, status: String, width: Int? = null, height: Int? = null) {
        val settlement = FileSettlement(status, width, height)
        signIns.bound {
            write {
                runMutex.withLock {
                    fileSettlementsState.value = synchronized(settledFilesLock) {
                        if (settledFiles.size >= SETTLED_FILES_LIMIT && fileId !in settledFiles) {
                            settledFiles.remove(settledFiles.keys.first())
                        }
                        settledFiles[fileId] = settlement
                        settledFiles.toMap()
                    }
                    val row = dao.findById(messageId) ?: return@withLock
                    if (!row.channelId.equals(channelId, ignoreCase = true)) return@withLock
                    val updated = row.withSettlement(fileId, settlement) ?: return@withLock
                    dao.upsert(listOf(updated))
                }
            }
        }
    }

    private fun MessageEntity.withSettlement(fileId: String, settlement: FileSettlement): MessageEntity? {
        var changed = false
        val updated = attachments().map { attachment ->
            if (attachment.fileId.equals(fileId, ignoreCase = true) && attachment.status == ATTACHMENT_PENDING) {
                changed = true
                attachment.copy(status = settlement.status, width = settlement.width, height = settlement.height)
            } else {
                attachment
            }
        }
        return if (changed) copy(attachmentsJson = encodeAttachments(updated)) else null
    }

    /**
     * [row] with every remembered still-PENDING settlement laid over it, whichever arrived first.
     * The overlay is pure presentation of immutable metadata; signed links are never part of it.
     */
    fun withFileSettlements(row: MessageEntity, settlements: Map<String, FileSettlement> = fileSettlementsState.value): MessageEntity {
        if (settlements.isEmpty()) return row
        var changed = false
        val updated = row.attachments().map { attachment ->
            val settlement = settlements[attachment.fileId.lowercase()]
            if (settlement != null && attachment.status == ATTACHMENT_PENDING) {
                changed = true
                attachment.copy(status = settlement.status, width = settlement.width, height = settlement.height)
            } else {
                attachment
            }
        }
        return if (changed) row.copy(attachmentsJson = encodeAttachments(updated)) else row
    }

    private fun withRememberedSettlements(row: MessageEntity): MessageEntity = withFileSettlements(row)

    /**
     * [attachments] are uploaded files, in the order to show; with one the text may be empty. [pressed] is
     * [press] when Send was pressed: a channel removed since then gets no new message, and a session that
     * ended since then loses none. With a [clientMsgId] of the caller's the same message is stored once,
     * however often it is asked for. [draft] goes from the disk in the transaction that stores the message.
     */
    suspend fun send(
        channelId: String,
        body: String,
        attachments: List<MessageAttachment> = emptyList(),
        pressed: SendPress = press(channelId),
        clientMsgId: String? = null,
        draft: SentDraft? = null,
    ): SendResult {
        if ((body.isBlank() && attachments.isEmpty()) || body.length > MESSAGE_BODY_MAX_LENGTH) return SendResult.Invalid
        if (attachments.size > MESSAGE_ATTACHMENTS_MAX) return SendResult.Invalid
        // Whose message it is, was settled by the press: by now it may be the next user's session.
        val signIn = pressed.signIn ?: return SendResult.SignedOut
        val author = signIn.userId ?: return SendResult.SignedOut
        val now = clock.now()
        val message = MessageEntity(
            authorId = author,
            clientMsgId = clientMsgId ?: Uuid7.generate(now).toString(),
            channelId = channelId,
            id = null,
            seq = null,
            body = if (body.isBlank()) "" else body,
            createdAt = now,
            editedAt = null,
            deleted = false,
            deletedByModerator = false,
            version = 1,
            status = MessageStatus.PENDING,
            attachmentsJson = encodeAttachments(attachments),
            signInId = signIn.id,
            writtenAfterSeq = MessageEntity.NEVER_SENT,
        )
        return runMutex.withLock {
            if (signIns.isSignedOut(author, signIn.id)) return SendResult.SignedOut
            // Not [removals]: the end of a session is no removal, its message waits below.
            if (pressed.left || pressed.removals != channelRemovalsOf(channelId)) return SendResult.ChannelRemoved
            val current = signIns.currentId
            if (signIn.id == ended || signIn.id != current) {
                // Stored as usual, it would go out as the next user. The session ended without a sign-out after
                // Send was pressed: the message waits for its author with the others, or is with them already.
                val unsent = message.copy(status = MessageStatus.FAILED)
                val back = current != null && current != ended && signIns.user.value == author
                withContext(NonCancellable) {
                    if (back) dao.upsertSent(unsent.copy(signInId = current), draft) else dao.upsertKeptSent(KeptMessageEntity(unsent.copy(keptAt = now)), draft)
                    draft?.let(drafts::noteSent)
                }
                return SendResult.Queued
            }
            if (clientMsgId != null && isStored(author, clientMsgId)) return SendResult.Queued
            // A message without a worker would wait for ever, see [resumeSending] for a process that ends here.
            withContext(NonCancellable) {
                neverSent += message.clientMsgId
                lostTexts.press(message.clientMsgId)
                dao.upsertSent(message.copy(writtenAfterSeq = newestSeq(channelId) ?: MessageEntity.NEVER_SENT), draft)
                draft?.let(drafts::noteSent)
                reactions.noteStored(channelId)
                try {
                    scheduler.schedule(channelId)
                } catch (_: Exception) {
                    // Stored is queued: given back to the composer as well, it could go out twice. [resumeSending] sends it.
                }
            }
            SendResult.Queued
        }
    }

    // Drafts (UL-612). Their writes are under [runMutex], as the sends, the removals and the sign-outs that delete them.

    /** [drafts] into Room. Nothing of whoever is signing out is written. Throws when Room fails: the rest is still to do. */
    suspend fun storeDrafts() = runMutex.withLock {
        withContext(NonCancellable) {
            storeFormerDrafts()
            // Before the fields that a removal has emptied: the disk may have nothing else of them.
            storeLost()
            drafts.due().forEach { store(it) }
        }
    }

    private suspend fun storeFormerDrafts() = drafts.former.value.forEach { store(it) }

    private suspend fun store(write: DraftWrite) {
        if (!signIns.isSignedOut(write.authorId, write.signInId)) {
            when {
                write.row != null -> {
                    if (write.ofField) dao.upsertDraft(write.row) else dao.putDraft(write.row)
                    // As for a message: with its worker, or a process that ends now would leave it until the next start.
                    if (write.row.isWaiting) scheduler.scheduleReplies(write.row.channelId)
                }
                write.replyId != null -> dao.deleteDrafts(listOf(write.replyId))
                else -> dao.deleteDraft(write.authorId, write.key.channelId, write.key.slot)
            }
        }
        drafts.noteWritten(write)
    }

    /** What the disk lacks of [lostTexts]. */
    private suspend fun storeLost() {
        val due = lostTexts.due()
        if (due.isEmpty()) return
        val (texts, gone) = due.partition { it.row != null }
        dao.storeLost(texts.mapNotNull { it.row }.filterNot { signIns.isSignedOut(it.authorId, it.signInId) }, gone.map { it.authorId to it.key })
        lostTexts.noteStored(due)
    }

    /** Reads those of the user into [drafts], and the [lostTexts], once for a sign-in. Nothing while the user is not known. */
    suspend fun readDrafts() = runMutex.withLock {
        val by = signIns.last?.takeIf { it.signIn == signIns.current } ?: return@withLock
        val author = by.userId ?: return@withLock
        withContext(NonCancellable) {
            val now = clock.now()
            if (!drafts.isRead(by)) {
                storeFormerDrafts()
                drafts.noteRead(by, dao.restoreDrafts(author, by.id, signIns.signedOut, now - KEPT_FOR_MS), now)
            }
            if (!lostTexts.isRead(by.signIn)) {
                storeLost()
                lostTexts.noteRead(by.signIn, dao.restoreLost(author, by.id, signIns.signedOut, now - KEPT_FOR_MS))
            }
        }
    }

    suspend fun isStored(authorId: String, clientMsgId: String): Boolean = dao.find(authorId, clientMsgId) != null

    /** Messages and replies whose process ended before their worker was asked for: at each start and connect. */
    suspend fun resumeSending() {
        val author = currentUserDao.observe().first()?.id ?: return
        runMutex.withLock {
            dao.pendingChannels(author).forEach(scheduler::resume)
            dao.waitingReplyChannels(author).forEach(scheduler::resumeReplies)
        }
    }

    /** Sends a failed message again, with the clientMsgId it was first sent with; not one with [hasInvalidFiles]. */
    suspend fun retry(authorId: String, clientMsgId: String) {
        runMutex.withLock {
            val failed = dao.find(authorId, clientMsgId)?.takeIf { it.status == MessageStatus.FAILED && !it.hasInvalidFiles() } ?: return
            withContext(NonCancellable) {
                dao.setStatus(authorId, clientMsgId, MessageStatus.PENDING)
                lostTexts.press(clientMsgId)
                scheduler.schedule(failed.channelId)
            }
        }
    }

    /** The signed-in user's id: their own messages are the ones they may edit and delete. */
    fun observeCurrentUserId(): Flow<String?> = currentUserDao.observe().map { it?.id }.distinctUntilChanged()

    /** The same for a screen: while Room fails the last answer stays, but never over an account change, and Room is asked again. */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun observeReader(): Flow<String?> = signIns.changes.flatMapLatest {
        observeCurrentUserId().retryWhen { failure, _ ->
            if (failure !is CancellationException) delay(READER_PAUSE_MS)
            failure !is CancellationException
        }.onStart { emit(null) }
    }

    /**
     * Edits one of the user's sent messages, optimistically (UL-519): the new text shows at once and
     * goes if the server refuses. The server checks the author; the version guards against an edit
     * made elsewhere in between (409). [opened] is the copy the user started from: its version is the
     * one edited, also when the message has left Room meanwhile.
     */
    suspend fun edit(authorId: String, clientMsgId: String, body: String, opened: MessageEntity? = null): ChangeResult {
        if (body.isBlank() || body.length > MESSAGE_BODY_MAX_LENGTH) return ChangeResult.Invalid
        return signIns.boundOr(ChangeResult.SignInEnded) {
            val stored = dao.find(authorId, clientMsgId) ?: opened ?: return@boundOr ChangeResult.Gone
            stored(editWindow(stored, body, opened?.version))
        }
    }

    /** The last copy of [known] that the server confirmed: from Room, or an answer Room does not have. */
    suspend fun confirmedCopy(known: MessageEntity): MessageEntity {
        val stored = storedCopy(known)
        return ownChanges.value.confirmed(if (stored == null || isStaleCopy(known, stored)) known else stored)
    }

    /** Of the messages stored here; 0 in a loaded channel without any, null in one that was never loaded. */
    private suspend fun newestSeq(channelId: String): Long? = dao.maxSeq(channelId) ?: if (dao.history(channelId) != null) 0 else null

    /**
     * Deletes one of the user's sent messages, optimistically; a refusal brings it back. With [localOnly]
     * only a message that never went out is discarded: one that has since is left alone (UL-834).
     */
    suspend fun delete(authorId: String, clientMsgId: String, localOnly: Boolean = false): ChangeResult {
        // Never reached the server (a failed send): it only has to leave the device. In no sign-in, since the
        // session may end right after the tap, and the message would be back with the next one (UL-876).
        if (deleteUnsent(authorId, clientMsgId) || localOnly) return ChangeResult.Done
        return signIns.boundOr(ChangeResult.SignInEnded) {
            val stored = dao.find(authorId, clientMsgId) ?: return@boundOr ChangeResult.Done
            deleteStored(stored, byModerator = false)
        }
    }

    /**
     * Deletes somebody else's message as a moderator (UL-613). Only the server's copy: what its author has not
     * sent, or may still be waiting here for them under the same key (UL-876), is not the moderator's.
     */
    suspend fun deleteAsModerator(authorId: String, clientMsgId: String): ChangeResult = signIns.boundOr(ChangeResult.SignInEnded) {
        val stored = dao.find(authorId, clientMsgId)?.takeIf { it.status == MessageStatus.SENT } ?: return@boundOr ChangeResult.Gone
        deleteStored(stored, byModerator = true)
    }

    private suspend fun SignedIn.deleteStored(row: MessageEntity, byModerator: Boolean): ChangeResult {
        val result = deleteWindow(row, byModerator)
        return try {
            stored(result)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (_: Exception) {
            // Room failed after the server's answer: [ownChanges] shows that until Room has it.
            result.withoutCopy()
        }
    }

    /** From the feed, and from what waits for its author; false when there is no unsent one. */
    private suspend fun deleteUnsent(authorId: String, clientMsgId: String): Boolean = runMutex.withLock {
        withContext(NonCancellable) {
            val kept = dao.deleteKept(authorId, clientMsgId) > 0
            val unsent = dao.find(authorId, clientMsgId)?.let { it.status != MessageStatus.SENT } == true
            if (unsent) dao.deleteUnsent(authorId, clientMsgId)
            kept || unsent
        }
    }

    /** Room takes the server's copy that came with [result]. */
    private suspend fun SignedIn.stored(result: WindowChangeResult): ChangeResult {
        val answer = when (result) {
            is WindowChangeResult.Done -> result.message
            is WindowChangeResult.Conflict -> result.current
            else -> null
        }
        if (answer != null) write { storeAnswer(answer) }
        return result.withoutCopy()
    }

    /**
     * One pass over the channel's queue, oldest first. A refusal (400/403/404/409) fails that message
     * for good and the pass goes on; a network error, a 401 the refresh did not cure, a 429, a 5xx,
     * an answer that cannot be read or a failure of Room stops the pass for a later retry, so the order
     * of what is left stays; the [last] pass gives that up instead, unless the whole workspace is refused (UL-1100): what waits for that has
     * no worker any more, and goes by [sendAtOpening] or [resumeSending]. A closed channel stops it too (UL-1077): what is written there waits,
     * since a refusal that comes late closes a channel for no longer than one read. An exception here would fail the
     * worker and all that wait behind it. A pass ends with its sign-in: what is left was written by
     * the user who signed out, and goes with the account. One pass of a channel at a time: another one waits for its end, and looks
     * at the queue only then.
     */
    suspend fun drain(channelId: String, last: Boolean = false): DrainResult = pass(channelId, last) { true }

    /**
     * The closed channel is open again: a pass beside those of the worker, whose pause may be long by now (UL-1079). It is none of the
     * worker's attempts and gives nothing up: what it cannot send waits for the worker, which is asked for if there is none any more. Nothing goes out while the server's limit
     * runs, or while a removal or a leave of the channel is not settled.
     */
    suspend fun sendAtOpening(channelId: String) {
        val result = pass(channelId, last = false) { sendLimit.left(clock.elapsedRealtime()) == 0L && pendingRemovals.of(channelId) == null }
        if (result != DrainResult.Retry) return
        try {
            scheduler.resume(channelId)
        } catch (_: Exception) {
            // [resumeSending] asks for it at the next connect.
        }
    }

    /** [maySend] is asked before each message, and once more as its request goes out. */
    private suspend fun pass(channelId: String, last: Boolean, maySend: () -> Boolean): DrainResult = signIns.boundOr(DrainResult.Done) {
        // What the last attempt gives up is under it too, or it would take the messages of a pass that is sending them.
        passes.computeIfAbsent(channelId.lowercase()) { Mutex() }.withLock {
            // The queue is that of the sign-in of now.
            ensureCurrent()
            try {
                val result = sendPending(channelId, maySend)
                if (result == DrainResult.Retry && last) giveUp(channelId) else result
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (last) giveUp(channelId) else DrainResult.Retry
            }
        }
    }

    /** The messages show "not sent", and the user can send them again. Those of a refused workspace go on waiting, without a worker. */
    private suspend fun SignedIn.giveUp(channelId: String): DrainResult {
        if (closedChannels.workspaceOf(channelId) == null) write { dao.failPending(channelId) }
        return DrainResult.Done
    }

    /**
     * The only way out for a message, asked directly before each attempt to send it: it is still here and waits to be
     * sent, and [TokenStore.mayLeave] agrees, last of all, since Room takes a moment. [onHeld]: only its channel or [maySend] holds it back.
     */
    private suspend fun mayLeave(message: MessageEntity, maySend: () -> Boolean, onHeld: () -> Unit): Boolean {
        val row = dao.find(message.authorId, message.clientMsgId)?.takeIf { it.status == MessageStatus.PENDING } ?: return false
        if (isHeld(message.channelId) || !maySend()) return false.also { onHeld() }
        return signIns.mayLeave(row.authorId, row.signInId)
    }

    private suspend fun SignedIn.sendPending(channelId: String, maySend: () -> Boolean): DrainResult {
        val user = signIns.user.value ?: return DrainResult.Done
        for (message in dao.pending(channelId, user, signIns.currentId ?: return DrainResult.Done)) {
            if (isHeld(channelId) || !maySend()) return DrainResult.Retry
            if (message.writtenAfterSeq == MessageEntity.NEVER_SENT) {
                // On disk before the request, or nothing would tell the next process that one went out.
                write { runMutex.withLock { dao.noteFirstSend(message.authorId, message.clientMsgId, newestSeq(channelId)) } }
            }
            var isFirst = false
            // Asked on another thread.
            val wasHeld = AtomicBoolean()
            try {
                val askedAt = verified.now
                val saved = leaving({ mayLeave(message, maySend) { wasHeld.set(true) } }) {
                    isFirst = neverSent.remove(message.clientMsgId)
                    messagesApi {
                        messagesCreate(
                            UUID.fromString(channelId),
                            MessagesCreateRequest(
                                clientMsgId = UUID.fromString(message.clientMsgId),
                                attachmentIds = message.attachments().map { UUID.fromString(it.fileId) },
                                body = message.body,
                            ),
                        )
                    }
                }
                // Not once the session is over, not even to delete it: its author may be back, with the message as
                // unsent and nothing to put in its place. [settleKept] finds it on the server.
                val row = entityFromWire(saved)
                if (isFirst) {
                    row.id?.let { reactions.noteNew(row.channelId, it) }
                    write { storeAnswer(row.copy(reactionsJson = NO_REACTIONS), askedAt = askedAt) }
                } else {
                    // An earlier request may have stored it: somebody may have reacted since, so it is read.
                    write { storeAnswer(row, askedAt = askedAt) }
                }
            } catch (_: NotSentException) {
                // Nothing of it went out: the next attempt is the first one again.
                if (isFirst) neverSent += message.clientMsgId
                // Also when the channel is open again by now: the later ones wait for this one, and the worker comes again for all. The
                // row may have the mark of a first request by then: that only says from where to look for it, see [settleKept].
                if (wasHeld.get()) return DrainResult.Retry
                continue
            } catch (error: HttpException) {
                // A clear no: as if it had not gone out.
                val isBare = isBareRefusal(error.code(), error.peekCode())
                if (isFirst && error.code() in 400..499 && error.code() != 408 && !isBare) noteNotSent(message.clientMsgId)
                // The replies wait for it too; the next pass is later than that anyway.
                if (error.code() == 429) sendLimit.note(UploadApiException.of(error).retryAfterMs, clock.elapsedRealtime())
                if (isBare || error.code() !in PERMANENT_FAILURES) return DrainResult.Retry
                noteLost(channelId, error)
                if (GitHubSignIn.errorCode(error.response()?.errorBody()?.string()) == "message.attachment_invalid") {
                    write { refuseFiles(message) }
                } else {
                    write { dao.setStatus(message.authorId, message.clientMsgId, MessageStatus.FAILED) }
                }
            }
        }
        return DrainResult.Done
    }

    /** The server does not say which file it was: the message fails as a whole, for good. */
    private suspend fun refuseFiles(message: MessageEntity) = runMutex.withLock {
        // Removed with its channel meanwhile, it does not come back.
        val stored = dao.find(message.authorId, message.clientMsgId) ?: return@withLock
        val refused = stored.attachments().map { it.copy(status = ATTACHMENT_INVALID) }
        dao.upsert(listOf(stored.copy(status = MessageStatus.FAILED, attachmentsJson = encodeAttachments(refused))))
    }

    /**
     * Edits a message shown from [before]; the answer is the caller's to store. [version] is the one
     * whose text the user has seen, by default the last confirmed one.
     */
    suspend fun editWindow(before: MessageEntity, body: String, version: Int? = null): WindowChangeResult = signIns.boundOr(WindowChangeResult.SignInEnded) {
        if (body.isBlank() || body.length > MESSAGE_BODY_MAX_LENGTH) return@boundOr WindowChangeResult.Invalid
        val id = before.id ?: return@boundOr WindowChangeResult.Invalid
        while (true) {
            val out = ownChanges.value.showing(before)
            if (out == null) {
                val confirmed = ownChanges.value.confirmed(before)
                if (confirmed.deleted) return@boundOr WindowChangeResult.Gone
                // Over the version the user names, the same text may still have to go out: an earlier
                // save without an answer may have put another one on the server.
                if (confirmed.body == body && (version == null || confirmed.version > version)) return@boundOr WindowChangeResult.Done(null)
                break
            }
            if (out.body != null && out.body != body) break
            // Already asked for, perhaps from another screen of the feed: it ends as that request does.
            val result = out.result.await() ?: continue
            if (out.body != null) return@boundOr result
            if (result is WindowChangeResult.Done) return@boundOr WindowChangeResult.Gone
        }
        val base = version ?: ownChanges.value.confirmed(before).version
        change(before, PendingChange(base, body, clock.now())) {
            messagesApi { messagesUpdate(UUID.fromString(before.channelId), UUID.fromString(id), MessagesUpdateRequest(body = body, version = base)) }
        }
    }

    /** The server's copy of one message now, or null when it cannot be read. */
    suspend fun readMessage(known: MessageEntity): MessageEntity? {
        return try {
            val seq = known.seq ?: storedCopy(known)?.seq ?: return null
            readPage(known.channelId, isSingle = true) { messagesList(UUID.fromString(known.channelId), afterSeq = (seq - 1).toString(), limit = "1") }.rows.firstOrNull { it.id == known.id }?.also(answersFlow::tryEmit)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
    }

    /**
     * The server's copy of the message [messageId] now, wherever it is in the history; null when the page lacks it. The feeds
     * and Room take it. With [isListed] false the channel is none of those here, and its refusal is news only when something of it is all the same.
     */
    suspend fun readById(channelId: String, messageId: String, isListed: Boolean = true): MessageEntity? = signIns.bound {
        val removals = removals(channelId)
        val request: suspend MessagesApi.() -> MessagesList200Response =
            { messagesList(UUID.fromString(channelId), aroundMessageId = UUID.fromString(messageId), limit = "1") }
        val askedAt = reactions.nextMoment()
        val rows = if (isListed) readPage(channelId, isSingle = true, request).rows else try {
            messagesApi(request).messages.map(::entityFromWire).also { closedChannels.forgetUnlisted(channelId.lowercase(), askedAt) }
        } catch (error: HttpException) {
            if (error.isChannelRefusal()) closedChannels.refuse(channelId, ChannelAsk.Page, signIn, onlyIfHere = true)
            throw error
        }
        rows.firstOrNull { it.id.equals(messageId, ignoreCase = true) }?.also { row ->
            storeReread(channelId, listOf(row), removals)
            write {
                answersFlow.tryEmit(row)
                rereadsFlow.tryEmit(row)
            }
        }
    }

    /** Deletes a message shown from [before], somebody else's if [byModerator]; the answer is the caller's to store. */
    suspend fun deleteWindow(before: MessageEntity, byModerator: Boolean = false): WindowChangeResult = signIns.boundOr(WindowChangeResult.SignInEnded) {
        while (true) {
            val out = ownChanges.value.showing(before)
            if (out == null && ownChanges.value.confirmed(before).deleted) return@boundOr WindowChangeResult.Done(null)
            if (out == null || out.body != null) break
            out.result.await()?.let { return@boundOr it }
        }
        val id = before.id ?: return@boundOr WindowChangeResult.Invalid
        change(before, PendingChange(before.version, body = null, editedAt = clock.now(), byModerator = byModerator)) {
            messagesApi { messagesDelete(UUID.fromString(before.channelId), UUID.fromString(id)) }
        }
    }

    /**
     * A change made in a window was accepted: Room takes the answer too, if the message is there by now
     * and nothing was removed since [removals] was read.
     */
    suspend fun storeWindowAnswer(answer: MessageEntity, removals: Int) = storeAnswer(answer, removals)

    /** A page read again: the copies that changed replace those of the rows still in Room, in one write. */
    suspend fun storeReread(channelId: String, rows: List<MessageEntity>, removals: Int) {
        runMutex.withLock {
            if (removals != removals(channelId)) return
            val changed = rows.filter { row -> storedCopy(row)?.let { it.seq != null && it != row } == true }
            if (changed.isNotEmpty()) withContext(NonCancellable) { store(changed, isRead = true) }
        }
    }

    /** The server's copy of one message; one that left Room while the request was out does not come back. */
    private suspend fun storeAnswer(answer: MessageEntity, removals: Int = removals(answer.channelId), askedAt: Long? = null) {
        runMutex.withLock {
            if (removals != removals(answer.channelId) || dao.find(answer.authorId, answer.clientMsgId) == null) return
            storeSingle(answer)
            answer.seq?.let { verified.note(answer.channelId, SeqRange(it, it), askedAt) }
            doubtUnknown(answer)
        }
    }

    /** Under [runMutex]: a copy that is no read may leave the reactions of [row] unknown, and only a read tells them. */
    private suspend fun doubtUnknown(row: MessageEntity) {
        val stored = storedCopy(row)?.takeIf { it.status == MessageStatus.SENT && !it.deleted } ?: return
        if (stored.reactionsJson == null) doubt(row.channelId)
    }

    /** Shows [change] over [before] while [request] is out, then the server's copy if there is one. */
    private suspend fun change(
        before: MessageEntity,
        change: PendingChange,
        request: suspend () -> MessagesList200ResponseMessagesInner,
    ): WindowChangeResult {
        var result: WindowChangeResult? = null
        ownChangesState.update { it.started(before, change) }
        try {
            result = try {
                WindowChangeResult.Done(entityFromWire(request()))
            } catch (error: HttpException) {
                noteLost(before.channelId, error)
                if (error.code() == 404 && error.peekCode() == "message.not_found") before.id?.let { noteMissing(it) }
                when (error.code()) {
                    403 if isBareRefusal(error.code(), error.peekCode()) -> WindowChangeResult.Unavailable
                    404 if isBareRefusal(error.code(), error.peekCode()) -> WindowChangeResult.Unavailable
                    400, 413, 422 -> WindowChangeResult.Refused
                    401 -> WindowChangeResult.Unauthorized
                    403 -> WindowChangeResult.Forbidden
                    404 -> WindowChangeResult.Gone
                    // The newer copy, so the next attempt starts from it.
                    409 -> WindowChangeResult.Conflict(readMessage(before))
                    429 -> WindowChangeResult.RateLimited(UploadApiException.of(error).retryAfterMs)
                    else -> WindowChangeResult.Unavailable
                }
            } catch (_: IOException) {
                WindowChangeResult.Offline
            }
            return result
        } finally {
            val answer = when (result) {
                is WindowChangeResult.Done -> result.message
                is WindowChangeResult.Conflict -> result.current
                else -> null
            }
            // Nothing here suspends, so a cancelled caller cannot leave its change on screen. The copy of a conflict is told by [readMessage].
            (result as? WindowChangeResult.Done)?.message?.let(answersFlow::tryEmit)
            ownChangesState.update { it.ended(before, change, answer) }
            change.result.complete(result)
        }
    }

    /**
     * A live `message:new`, `message:updated` or `message:deleted` (UL-518). Only a feed loaded here
     * takes it (another one reads fresh when opened), and only next to its run or over a stored copy:
     * an older message is read with its page. One further on means that something was lost on the
     * way: the channel is [behind], and its [repair] brings this message too. Nothing is read here, since
     * the next events of the connection wait for this one.
     */
    suspend fun applyLive(message: MessagesList200ResponseMessagesInner): Unit = signIns.bound {
        // A message that comes now has none yet; any other copy keeps what the stored one has.
        val row = entityFromWire(message).let { if (it.version == 1 && !it.deleted) it.copy(reactionsJson = NO_REACTIONS) else it }
        val channelId = row.channelId
        val seq = message.seq.toLong()
        val heardAt = verified.now
        try {
            write {
                runMutex.withLock {
                    val id = message.id.toString()
                    if (readsOut > 0 && liveDuringReads[id]?.let { isStaleCopy(it, row) } != true) {
                        // An edit does not say that the new message before it had no reactions yet.
                        liveDuringReads[id] = liveDuringReads[id]?.let(row::withExtrasOf) ?: row
                    }
                    newestLive.merge(channelId, seq, ::maxOf)
                    val known = storedCopy(row) != null
                    if (!known && seq > (dao.maxSeq(channelId) ?: 0)) reactions.noteNew(channelId, id)
                    // Before the first load only an own message can be here: its changes count already.
                    if (known) storeSingle(row)
                    // As good as a page: without this, every new message on screen would be asked for again.
                    verified.note(channelId, SeqRange(seq, seq), heardAt)
                    if (dao.history(channelId) == null) return@write
                    if (!known && seq == (syncedSeq(dao.seqs(channelId)) ?: 0) + 1) store(listOf(row))
                    noteBehind(channelId)
                    doubtUnknown(row)
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            doubt(channelId)
            throw error
        }
    }

    /**
     * The catch-up after a reconnect or a seq gap (`catchUp` in packages/contracts/src/feed-sync.ts):
     * the page after the end of the feed's gapless run; when more than a page was missed, the newest
     * page instead, and the confirmed messages below it go (a reset forgets the gap). Throws when a
     * request fails, and leaves the channel [behind], or aside when the server refuses it.
     */
    suspend fun catchUp(channelId: String) = signIns.bound {
        notingFailure(channelId, opens = false) { readMissed(channelId) }
    }

    /** [opens]: a channel that is not loaded yet is to be loaded by [repair], should [read] fail. */
    private suspend fun <T> SignedIn.notingFailure(channelId: String, opens: Boolean, read: suspend () -> T): T {
        val removals = removals(channelId)
        try {
            return read()
        } catch (cancelled: CancellationException) {
            // Says nothing about the channel. Nothing is lost either: a repair that is cancelled leaves
            // it in [behind] or was no longer needed, and the next connect catches up for a lost one.
            throw cancelled
        } catch (error: Throwable) {
            write {
                runMutex.withLock {
                    // Removed meanwhile, even if it is here again: this read was about the old rows.
                    if (removals != removals(channelId)) return@withLock
                    if (dao.history(channelId) == null) {
                        if (opens) unopened += channelId
                        if (channelId !in unopened) return@withLock
                    }
                    // Its channel is closed, and [catchUpOpened] has it read again, at once if it is open by now.
                    noteFailedCatchUp(channelId, refusal = (error as? HttpException)?.isChannelRefusal() == true)
                }
            }
            throw error
        }
    }

    /** Under [runMutex]. */
    private fun noteFailedCatchUp(channelId: String, refusal: Boolean) {
        failedCatchUps.merge(channelId, 1, Int::plus)
        failingState.update { it + channelId }
        if (refusal) refusedState.update { it + channelId }
        behindState.update { if (refusal) it - channelId else it + channelId }
    }

    /**
     * [opened] were closed in [signIn] and can be read again: their feeds read at once what came meanwhile, and so do those whose
     * refusal was older than what was read. A failure of before is over.
     */
    suspend fun catchUpOpened(opened: Set<String>, signIn: Int) = signIns.boundOr(Unit, signIn) {
        write {
            runMutex.withLock {
                val open = (opened + refused.value).filterTo(mutableSetOf()) { it !in closedChannels }
                for (state in listOf(refusedState, failingState)) state.update { it - open }
                behindState.update { it + open }
            }
        }
    }

    /** Reads what a channel in [behind] lacks; false when it has to be asked for again, after a pause. */
    suspend fun repair(channelId: String): Boolean {
        try {
            signIns.bound {
                val loaded = runMutex.withLock {
                    // Looked up and taken out under one lock: the channel may be opened again right after.
                    (dao.history(channelId) != null || channelId in unopened).also { loaded -> if (!loaded) behindState.update { it - channelId } }
                }
                if (loaded) catchUp(channelId)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
        return channelId !in behind.value
    }

    private suspend fun SignedIn.readMissed(channelId: String) {
        val synced = syncedSeq(dao.seqs(channelId))
        if (synced == null) {
            readNewest(channelId)
            return
        }
        val id = UUID.fromString(channelId)
        reading(
            channelId,
            {
                val missed = history(channelId) { messagesList(id, afterSeq = synced.toString()) }
                // What follows a stored message always has older ones before it.
                if (missed.hasMore) history(channelId) { messagesList(id) } else History(missed.rows, hasMore = true, missed.hasMoreAfter)
            },
        ) { page, asked -> storeNewest(channelId, page.rows, page.hasMore, asked) }
        schedulePendingAttachmentsRepair(channelId)
    }

    /**
     * Every feed loaded here catches up, and those that could not be loaded; one that fails does not stop the others. Not those that are
     * closed with their workspace (UL-1100): its list tells of all, and those it opens are read then, see [catchUpOpened].
     */
    suspend fun catchUpAll() = signIns.bound {
        var failure: Exception? = null
        for (channelId in dao.loadedChannels() union runMutex.withLock { unopened.toSet() }) {
            if (closedChannels.workspaceOf(channelId) != null) continue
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
            withContext(NonCancellable) { forget(ids) }
        }
    }

    /**
     * The one gate of a leave (UL-938): deletes the channel and closes its chat. [removeRow] takes the lock of the
     * lists, confirms under it that it is still the membership that was left (false when not: nothing is deleted),
     * and calls the deletion of messages, history and list row, which is one transaction (of the unsent messages, those
     * it names or, null, all; it is given the ones there are): when it throws, all of it
     * is still there, and nothing is counted or closed. After it nothing can fail. No message is stored in between:
     * a Send waits, and is refused when the user is out. [closesChat], asked once the rows are gone:
     * false when the user did not ask for it, and the chat stays with its draft, as after `channel:removed`. What
     * the user has just sent is told, but not what a leave took along: [LostTexts] knows which it is.
     */
    suspend fun leaveChannel(
        channelId: String,
        closesChat: () -> Boolean = { true },
        removeRow: suspend (unsent: Set<String>, delete: suspend (only: Set<String>?) -> Unit) -> Boolean,
    ): Boolean =
        runMutex.withLock {
            withContext(NonCancellable) {
                val unsent = dao.unsent().filter { it.channelId == channelId }.mapTo(mutableSetOf()) { it.clientMsgId }
                val typed = drafts.idsIn(channelId, signIns.user.value) + signIns.currentId?.let { dao.draftIds(channelId.lowercase(), it, signIns.user.value) }.orEmpty()
                var keepsRows = false
                val isRemoved = removeRow(unsent + typed) { only ->
                    keepsRows = only != null && !only.containsAll(unsent)
                    deleting(channelId, only) { lost -> dao.deleteChannelAndRow(channelId, signIns.currentId, signIns.user.value, clock.now(), only, lost) }
                }
                if (!isRemoved) return@withContext false
                if (closesChat()) departed.add(channelId)
                countRemoval(channelId)
                forgetState(listOf(channelId))
                if (keepsRows) reactions.noteStored(channelId)
                true
            }
        }

    /**
     * Under [runMutex]: [delete] takes the channel off the device, or of what is not sent only what [only] names, and stores in the same
     * transaction what is told of it (UL-1103). When it throws, nothing is deleted and nothing told.
     */
    private suspend fun deleting(channelId: String, only: Set<String>?, delete: suspend (lost: List<LostTextEntity>) -> Unit) {
        val told = lostTexts.judge(named(unsentIn(channelId, only)), clock.now())
        val rows = told.mapNotNull { it.toEntity() }
        delete(rows)
        drafts.noteRemoved(channelId, signIns.user.value, only)
        lostTexts.noteStored(rows.map { LostWrite(it.authorId, it.key, it) })
        addLost(told)
    }

    /** What the user has in the threads of a channel and only in memory, for [LostTexts]; of it, what `only` names. On any thread. */
    var inThreads: (channelId: String, only: Set<String>?) -> List<LostText> = { _, _ -> emptyList() }

    /** Under [runMutex]: what the user wrote in the channel and the server has not confirmed, in this process or before it; of it, what [only] names. */
    private suspend fun unsentIn(channelId: String, only: Set<String>?): List<LostText> {
        val signIn = signIns.last?.takeIf { it.signIn == signIns.current } ?: return emptyList()
        val messages = dao.unsent()
            .filter { it.channelId == channelId && (it.signInId == null || it.signInId == signIn.id) && (only == null || it.clientMsgId in only) }
            .sortedBy { it.createdAt }
            .map {
                LostText(
                    it.clientMsgId, channelId, rootId = null, signIn.signIn, it.body, hasFiles = it.attachments().isNotEmpty(),
                    mayBeSent = it.clientMsgId !in neverSent && it.writtenAfterSeq != MessageEntity.NEVER_SENT, authorId = it.authorId,
                )
            }
        val texts = textsIn(channelId, only, dao.draftsIn(channelId.lowercase(), signIn.id, signIns.user.value))
        // The threads know more of their replies than the disk does.
        return (messages + texts + inThreads(channelId, only)).associateBy { it.key }.values.toList()
    }

    /** The drafts of the channel and its threads, and the replies of these that are not confirmed; of them, what [only] names. */
    private fun textsIn(channelId: String, only: Set<String>?, stored: List<DraftEntity>): List<LostText> {
        val signIn = signIns.current ?: return emptyList()
        return drafts.textsIn(channelId, signIns.user.value, stored).filter { only == null || it.id in only }.sortedBy { it.sentAt ?: Long.MAX_VALUE }.map {
            LostText(it.id, channelId, it.slot.ifEmpty { null }, signIn, it.text, mayBeSent = it.sentAt != null, isDraft = it.sentAt == null, authorId = it.authorId)
        }
    }

    /** What is typed in the threads of the channel and still there: nothing once the channel is deleted. */
    fun draftsInThreads(channelId: String, only: Set<String>?): List<LostText> =
        textsIn(channelId, only, emptyList()).filter { it.isDraft && it.rootId != null }

    /** These went with their channel, and nothing of them was told with its deletion. They are on the disk soon after. */
    suspend fun tellLost(texts: List<LostText>) {
        // At once: its save may succeed while Room is asked for the names. A message heard of by then is not told, see [LostTexts.add].
        addLost(texts.filter { it.isEdit })
        addLost(named(texts.filterNot { it.isEdit }))
    }

    private fun addLost(texts: List<LostText>) {
        // Of a sign-in that is over nothing is told any more.
        lostTexts.add(ofNow(texts), clock.now())
        // Refused while Room was asked for the names.
        texts.filter { it.key in neverSent }.forEach { lostTexts.refuse(it.key) }
    }

    private fun ofNow(texts: List<LostText>): List<LostText> {
        val by = signIns.last?.takeIf { it.signIn == signIns.current } ?: return emptyList()
        return texts.filter { it.signIn == by.signIn }.map { it.copy(signInId = by.id) }
    }

    /** With the mentions of a message as names again, as they were typed. */
    private suspend fun named(texts: List<LostText>): List<LostText> {
        fun LostText.isBody() = !isEdit && !isDraft
        val ids = texts.filter { it.isBody() }.flatMap { mentionedUserIds(it.text) }.distinct()
        val people = try {
            if (ids.isEmpty()) emptyList() else dao.membersOf(ids).distinctBy { it.userId }.map { MentionCandidate(it.userId, it.name) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The text matters more than the names in it.
            emptyList()
        }
        val labels = withMentionLabels(people)
        return ofNow(texts).map { if (it.isBody()) it.copy(text = decodeMentions(it.text, labels).first) else it }
    }

    private fun countRemoval(channelId: String) = channelRemovals.update { it + (channelId.lowercase() to channelRemovalsOf(channelId) + 1) }

    /** What the server says now of the user's access to the channel, by a read of it. */
    suspend fun askAccess(channelId: String): ChannelAnswer = signIns.bound {
        try {
            history(channelId, isSingle = true) { messagesList(UUID.fromString(channelId), limit = "1") }
            ChannelAnswer.Readable
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: HttpException) {
            // The whole wait: nobody looks at it, and nothing may be asked before.
            val refusal = UploadApiException.of(error, longestWaitMs = Double.MAX_VALUE)
            when {
                refusal.status == 404 && refusal.code == CHANNEL_NOT_FOUND -> ChannelAnswer.Lost
                refusal.status == 403 && refusal.code?.startsWith("channel.") == true -> ChannelAnswer.Refused
                refusal.status == 429 -> ChannelAnswer.Limited(refusal.retryAfterMs)
                else -> ChannelAnswer.Unclear
            }
        } catch (_: Exception) {
            ChannelAnswer.Unclear
        }
    }

    /**
     * The channels with anything of them on the device, the user's drafts and those with [attached] files too. Without those where a message
     * of another sign-in waits to be put aside, since Room failed at that ([onStart]): they can wait for it (UL-876).
     */
    suspend fun storedChannels(attached: Set<String> = emptySet()): Set<String> {
        val signIn = signIns.currentId ?: return emptySet()
        val typed = signIns.user.value?.let { dao.draftChannels(it) }.orEmpty()
        return (dao.storedChannels() + attached + typed).toSet().without(dao.channelsWithUnsentOfOthers(signIn))
    }

    /** Whether any message of the channel is on the device, sent or not. */
    suspend fun hasStored(channelId: String): Boolean = runMutex.withLock { dao.observe(channelId).first().isNotEmpty() }

    /** Under [runMutex]. */
    private suspend fun forget(ids: List<String>) {
        ids.forEach { id ->
            countRemoval(id)
            var isDeleted = false
            try {
                deleting(id, only = null) { lost -> dao.deleteChannel(id, signIns.currentId, signIns.user.value, clock.now(), lost = lost) }
                isDeleted = true
            } finally {
                // Also of rows that stay: whoever is back finds them stale. At once: the deletion of the next one may throw.
                forgetState(listOf(id), isDeleted)
            }
        }
    }

    /** Under [runMutex]: what is known of these channels beside their rows, which are gone if [isDeleted]. */
    private fun forgetState(ids: List<String>, isDeleted: Boolean = true) {
        ids.forEach { id ->
            newestLive -= id.lowercase()
            failedCatchUps -= id.lowercase()
            unopened -= id.lowercase()
        }
        verified.forget(ids)
        reactions.forget(ids, isDeleted)
        threads.forget(ids)
        plaques.refuse(ids)
        liveDuringReads.values.removeAll { row -> ids.any { it.equals(row.channelId, ignoreCase = true) } }
        for (state in listOf(behindState, failingState, refusedState)) state.update { it.without(ids) }
        synchronized(connections) { caughtUpState.update { it - (it.keys - it.keys.without(ids)) } }
        ownChangesState.update { it.without(ids) }
    }

    private fun Set<String>.without(ids: Collection<String>): Set<String> =
        filterNotTo(mutableSetOf()) { known -> ids.any { it.equals(known, ignoreCase = true) } }

    /**
     * Under [runMutex]: server copies into Room, except those older than the stored ones, with [history] if it changes.
     * [isRead]: they are of a history page. Its reactions, threads and tasks count also when the text is older, and any
     * other copy keeps the stored ones.
     */
    private suspend fun store(rows: List<MessageEntity>, history: ChannelHistoryEntity? = null, isRead: Boolean = false) {
        val fresh = rows.map(::withRememberedSettlements).mapNotNull { row ->
            val stored = storedCopy(row)?.takeIf { it.status == MessageStatus.SENT }
            when {
                stored == null -> row
                isStaleCopy(stored, row) -> if (isRead) stored.withExtrasOf(row).takeIf { it != stored } else null
                isRead -> row.withNewestThread(stored)
                else -> row.withExtrasOf(stored)
            }
        }.map { lastWordOn(withStoredSettlements(it)) }
        if (history != null) dao.upsertWithHistory(fresh, history) else if (fresh.isNotEmpty()) dao.upsert(fresh)
    }

    /**
     * Under [runMutex]: the server's copy of a message that is here already. An own one is stored as
     * sent at once, also when others between it and the run are missing. It may also be the first with
     * a seq while others came before it unseen: that is stored with it or not at all.
     */
    private suspend fun storeSingle(row: MessageEntity, isRead: Boolean = false) = withContext(NonCancellable) {
        if (storedCopy(row)?.seq != null) {
            // Its place is known, so nothing has to be read before the new copy is safe.
            store(listOf(row), isRead = isRead)
        } else {
            val first = (dao.seqs(row.channelId) + listOfNotNull(row.seq)).minOrNull() ?: 1
            val history = dao.history(row.channelId)?.takeIf { first > 1 && !it.hasMoreBefore }
            store(listOf(row), history?.copy(hasMoreBefore = true), isRead)
        }
        noteBehind(row.channelId)
    }

    /**
     * The stored copy of [row] when it is the later one (`isStaleCopy` in feed-sync.ts): a higher
     * version, or a delete [row] would undo.
     */
    private suspend fun newerStored(row: MessageEntity): MessageEntity? {
        return storedCopy(row)?.takeIf { it.status == MessageStatus.SENT && isStaleCopy(it, row) }
    }

    /**
     * Under [runMutex]: [row] with the files the stored copy has settled. The server settles a file once
     * and for good without a new message version, so a page still saying PENDING was read before that.
     */
    private suspend fun withStoredSettlements(row: MessageEntity): MessageEntity {
        if (row.attachments().none { it.status == ATTACHMENT_PENDING }) return row
        // An unsent copy has what `complete` said, or [ATTACHMENT_INVALID]: neither is the worker's word.
        val settled = storedCopy(row)?.takeIf { it.status == MessageStatus.SENT }?.attachments().orEmpty().filter { it.status != ATTACHMENT_PENDING }
        return withFileSettlements(row, settled.associate { it.fileId.lowercase() to FileSettlement(it.status, it.width, it.height) })
    }

    /** Under [runMutex]: a page asked for before the last reply has fewer of them. */
    private suspend fun withStoredThread(row: MessageEntity): MessageEntity =
        storedCopy(row)?.takeIf { it.status == MessageStatus.SENT }?.let(row::withNewestThread) ?: row

    private suspend fun storedCopy(row: MessageEntity): MessageEntity? =
        row.id?.let { dao.findById(it) } ?: dao.find(row.authorId, row.clientMsgId)

    /**
     * What the person signed out of is erased, by the note of it ([SignIns.signedOut]) and not by who ended the
     * session: the two may come in any order, and Room may have failed before. Other unsent messages wait, unseen
     * and unsent, until their author signs in again, for [KEPT_FOR_MS] at most (UL-876).
     */
    override suspend fun onSignOut() = endSession {
        val now = clock.now()
        val last = signIns.last
        ended = last?.id
        drafts.end(now)
        dao.keepUnsent(now, signIns.signedOut, last?.id)
        // Nothing of the account is left to remove. When Room fails they stay, and no other sign-in acts on them.
        pendingRemovals.clear()
        deleteKeptBefore(now)
        // Typed in the last second. They are marked as kept already, and one that a sign-out covers is not written.
        storeFormerDrafts()
        storeLost()
    }

    override suspend fun onSignOutAsked() = runMutex.withLock {
        withContext(NonCancellable) { dao.eraseSignedOut(signIns.signedOut) }
    }

    /** Without waiting for a profile, which may not come for long. */
    override suspend fun onStart() = runMutex.withLock {
        withContext(NonCancellable) {
            val now = clock.now()
            dao.eraseSignedOut(signIns.signedOut)
            signIns.currentId?.let { dao.putAsideOthers(it, now) }
            deleteKeptBefore(now)
            signIns.forgetEarlierSignOuts()
        }
    }

    /** What waited for this user is in the feeds again, as not sent. The server's copy of one, if it is here, stays. */
    override suspend fun onSignedIn(userId: String) {
        val signIn = signIns.currentId ?: return
        val restored = runMutex.withLock {
            withContext(NonCancellable) {
                val now = clock.now()
                // Again: this may come before [onStart], or Room failed there.
                dao.putAsideOthers(signIn, now)
                deleteKeptBefore(now)
                dao.restoreKept(userId, signIn, signIns.signedOut)
            }
        }
        signIns.boundOr(Unit) {
            // A feed that was opened first has had its look already.
            restored.map { it.channelId }.distinct().filter { dao.history(it) != null }.forEach { schedulePendingAttachmentsRepair(it) }
        }
    }

    private suspend fun deleteKeptBefore(now: Long) {
        dao.deleteKeptUntil(now - KEPT_FOR_MS)
        dao.deleteDraftsKeptUntil(now - KEPT_FOR_MS)
        dao.deleteLostUntil(now - KEPT_FOR_MS)
        lostTexts.expire(now - KEPT_FOR_MS)
    }

    private suspend fun endSession(stored: suspend () -> Unit) {
        scheduler.cancelAll()
        synchronized(repairLock) { repairRuns.values.toList().also { repairRuns.clear() } }.forEach { it.job.cancel() }
        runMutex.withLock {
            withContext(NonCancellable) {
                signOuts += 1
                verified.clear()
                reactions.clear(keepsClosed = true)
                threads.clear()
                plaques.clear()
                lostTexts.end()
                try {
                    stored()
                    // Not when Room failed: the rows of the closed channels are still there.
                    reactions.clear()
                } finally {
                    newestLive.clear()
                    failedCatchUps.clear()
                    unopened.clear()
                    sendLimit.clear()
                    liveDuringReads.clear()
                    for (state in listOf(behindState, failingState, refusedState)) state.value = emptySet()
                    synchronized(connections) { caughtUpState.value = emptyMap() }
                    ownChangesState.value = OwnChanges()
                    synchronized(settledFilesLock) { settledFiles.clear() }
                    fileSettlementsState.value = emptyMap()
                }
            }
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

        /** Who answered last, as many as the server names. */
        private const val REPLIERS_KEPT = 3
        private const val READER_PAUSE_MS = 5_000L

        /** SQLite takes no more than 999 values in one statement on older phones. */
        private const val CLEAR_CHUNK = 500

        /** Known, and none. */
        private val NO_REACTIONS = encodeReactions(emptyList())

        private val PERMANENT_FAILURES = setOf(400, 403, 404, 409, 413, 422)

        /** How long unsent messages wait for their author after the server ended the session. */
        internal const val KEPT_FOR_MS = 30 * 24 * 60 * 60_000L

        /** Pages one look for kept messages reads at most; the next one goes on from there. */
        internal const val SETTLE_PAGES = 5
        private const val SETTLE_PAGE_LIMIT = 100
        private const val CLOCK_MARGIN_MS = 24 * 60 * 60_000L

        private const val ATTACHMENT_PENDING = "PENDING"
        private const val SETTLED_FILES_LIMIT = 500

        /** The page size of a settlement re-read, centred on its target. */
        private const val PENDING_REPAIR_PAGE_LIMIT = 100

        /** Rows below its target that one page still covers: the target plus 49 reach the page's size/2. */
        private const val PENDING_REPAIR_PAGE_REACH = PENDING_REPAIR_PAGE_LIMIT / 2 - 1

        /** How many pages one pass re-reads at most, however many rows are still waiting. */
        internal const val PENDING_REPAIR_PAGES = 4

        /**
         * The around-seq targets covering the rows with a still-PENDING attachment in as few pages as
         * possible, newest first, at most [PENDING_REPAIR_PAGES]. The newest rows go first so files
         * stuck for good cannot starve recent ones of the bounded pages, and because one page reaches
         * its target plus half its size minus one more rows, a close row needs no page of its own.
         */
        internal fun pendingAttachmentTargets(rows: List<MessageEntity>): List<Long> {
            val seqs = rows.filter { row -> row.seq != null && row.attachments().any { it.status == ATTACHMENT_PENDING } }
                .mapNotNull { it.seq }.distinct().sortedDescending()
            val targets = mutableListOf<Long>()
            var lastTarget: Long? = null
            for (seq in seqs) {
                val last = lastTarget
                if (last != null && seq >= last - PENDING_REPAIR_PAGE_REACH) continue
                if (targets.size >= PENDING_REPAIR_PAGES) break
                targets += seq
                lastTarget = seq
            }
            return targets
        }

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
            attachmentsJson = encodeAttachments(attachments.orEmpty().map { it.toLocal() }),
            reactionsJson = reactions?.filter { it.count > 0 }?.map { Reaction(it.emoji, it.count, it.mine) }?.let(::encodeReactions),
            threadJson = encodeWire(MessagesList200ResponseMessagesInnerThread.serializer(), thread),
            threadReplyCount = thread?.replyCount ?: 0,
            forwardedJson = encodeWire(MessagesList200ResponseMessagesInnerForwarded.serializer(), forwarded),
            tasksJson = encodeWire(ListSerializer(MessagesList200ResponseMessagesInnerTasksInner.serializer()), tasks?.takeIf { it.isNotEmpty() }),
        )
    }
}
