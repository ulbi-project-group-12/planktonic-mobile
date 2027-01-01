package app.mobile.ui.feed

import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.OfSignIn
import app.mobile.auth.SignIns
import app.mobile.auth.TokenStore
import app.mobile.auth.onlyFor
import app.mobile.chats.ChangeResult
import app.mobile.chats.ChannelReadTracker
import app.mobile.chats.ChannelReadPosition
import app.mobile.chats.ChannelClosure
import app.mobile.chats.LostText
import app.mobile.chats.LostTexts
import app.mobile.chats.ConversationRepository
import app.mobile.chats.HistoryWindow
import app.mobile.chats.LiveMessage
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MentionPeople
import app.mobile.chats.MessageRepository
import app.mobile.chats.PinNotice
import app.mobile.chats.PinRepository
import app.mobile.chats.PinsState
import app.mobile.chats.SavedMarks
import app.mobile.chats.SavedNotice
import app.mobile.chats.SavedRepository
import app.mobile.chats.ReactionNotice
import app.mobile.chats.ReactionRepository
import app.mobile.chats.SendResult
import app.mobile.chats.SeqRange
import app.mobile.chats.SeqAuthorship
import app.mobile.chats.Typist
import app.mobile.chats.TypingRepository
import app.mobile.chats.UnreadAboveCounter
import app.mobile.chats.firstNotOwn
import app.mobile.chats.firstUnreadPosition
import app.mobile.chats.hasInvalidFiles
import app.mobile.chats.isChannelRefusal
import app.mobile.chats.WindowChangeResult
import app.mobile.chats.WindowPage
import app.mobile.chats.peekCode
import app.mobile.tasks.isBareRefusal
import app.mobile.data.Clock
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.ForwardedOriginal
import app.mobile.data.local.MessageAttachment
import app.mobile.data.local.ThreadSummary
import app.mobile.data.local.attachments
import app.mobile.data.local.forwarded
import app.mobile.data.local.thread
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.MessageTask
import app.mobile.data.local.Reaction
import app.mobile.data.local.withExtrasOf
import app.mobile.di.ApplicationScope
import app.mobile.files.AttachmentDownloadState
import app.mobile.files.AttachmentDownloader
import app.mobile.files.AttachmentLinkState
import app.mobile.files.AttachmentUploads
import app.mobile.files.FileLinkRepository
import app.mobile.files.UploadItem
import app.mobile.files.UploadSource
import app.mobile.files.UploadState
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.Realtime
import app.mobile.realtime.RealtimeSync
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import retrofit2.HttpException
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject

/** One message as the feed shows it. [authorName] is null when the author is not a member any more. */
data class FeedItem(
    val authorId: String,
    val clientMsgId: String,
    val authorName: String?,
    val body: String,
    val createdAt: Long,
    val edited: Boolean,
    val deleted: Boolean,
    val deletedByModerator: Boolean,
    val status: MessageStatus,
    /** The channel sequence number; null while the message is only in the outbox. */
    val seq: Long?,
    /** Written by the signed-in user. */
    val own: Boolean = false,
    val attachments: List<MessageAttachment> = emptyList(),
    /** The server will never take this message with its files: it can only be deleted (UL-615). */
    val filesInvalid: Boolean = false,
    /** The server will never take this reply (UL-989): it can only be deleted. */
    val isFinal: Boolean = false,
    /** The server's id, and the version of [body] there. */
    val id: String? = null,
    val version: Int = 1,
    /** Somebody else's, and the reader may delete it (UL-613). */
    val canModerate: Boolean = false,
    /** Its channel is archived (UL-834): nothing of it changes. */
    val archived: Boolean = false,
    /** The chips with the reader's own taps (UL-602). */
    val reactions: List<Reaction> = emptyList(),
    /** False while it is not known which of the message's reactions are the reader's: none show then. */
    val knowsReactions: Boolean = true,
    /** The reader may put and take back reactions here. */
    val canReact: Boolean = false,
    /** Its replies (UL-600); null without any. */
    val thread: FeedThread? = null,
    /** In the channel's list of pinned messages (UL-604), as far as that is known. */
    val pinned: Boolean = false,
    /** Among the reader's saved messages (UL-606); null while that is not known. */
    val saved: Boolean? = null,
    /** The tasks made from it (UL-643). */
    val tasks: List<MessageTask> = emptyList(),
    /** The message that this one forwards (UL-608). */
    val forwarded: ForwardedOriginal? = null,
    /** The lists know its channel, and no change of the reader's own is on its way. */
    val isSettled: Boolean = false,
) {
    /** Stable across the local copy and the server's: (author, clientMsgId). */
    val key: String get() = "$authorId:$clientMsgId"

    /** The menu's edit (UL-519): the user's own message, on the server, not deleted. */
    val canEdit: Boolean get() = !archived && own && status == MessageStatus.SENT && !deleted

    /** Its thread opens. A deleted message keeps the one it has. */
    val hasThread: Boolean get() = thread != null && id != null

    /** The menu's "Reply in thread": there is no line to tap yet. */
    val canStartThread: Boolean get() = !archived && status == MessageStatus.SENT && !deleted && id != null && seq != null && thread == null

    /** The menu's "Pin" and "Unpin": whoever reads an active channel may do both, as on the web. */
    val canPin: Boolean get() = !archived && status == MessageStatus.SENT && !deleted && id != null && seq != null

    /** The menu's "Add to saved" and "Remove from saved": under the same conditions, as on the web. */
    val canSave: Boolean get() = canPin

    /** What the menu offers: to save it (true) or to remove it. Both while it is not known. */
    val saveChoices: List<Boolean> get() = if (!canSave) emptyList() else saved?.let { listOf(!it) } ?: listOf(true, false)

    /** The menu's "Create task" (UL-643). Which projects take one is for its sheet to say. */
    val canMakeTask: Boolean get() = canPin

    /** The menu's "Forward" (UL-608), also in an archived channel, as on the web. Where to is for its sheet to say. */
    val canForward: Boolean get() = isSettled && status == MessageStatus.SENT && !deleted && id != null && seq != null

    /** A tap sends a message again that did not go out. */
    val canRetry: Boolean get() = !archived && status == MessageStatus.FAILED && !filesInvalid && !isFinal

    /** Delete also takes back a message that never went out, in an archived channel too: that stays on the device. */
    val canDelete: Boolean get() = !deleted && (!archived || status == MessageStatus.FAILED) &&
        if (own) status != MessageStatus.PENDING else canModerate && status == MessageStatus.SENT
}

/** The line under a message with replies; the names of the last [repliers], null where one is not known. */
data class FeedThread(val replyCount: Int, val lastReplyAt: Long, val repliers: List<String?>)

/** The read mark's sign-in is over, or its answer says no position. */
private class MarkNotTaken : Exception()

/** Why the last delete did not go through (UL-519) or a reaction, a pin or a save did not, or an edit ended by itself; shown once, then cleared. */
enum class FeedNotice { NOT_STORED, FORBIDDEN, GONE, OFFLINE, UNAVAILABLE, REACTION_FAILED, REACTION_FORBIDDEN, PIN_FAILED, UNPIN_FAILED, PIN_FORBIDDEN, PINS_UNCLEAR, SAVED_FAILED, SAVED_UNCLEAR }

/** The floating unread-above bar; a failure keeps its actions available instead of dropping it. */
data class UnreadAboveUi(
    val count: Int,
    val failed: Boolean = false,
    val marking: Boolean = false,
)

/** [count] picked files did not fit into the message; [token] tells two equal answers apart. */
data class SkippedUploads(val token: Int, val count: Int)

/** How "Mark all read" ended, once per press; [token] tells two equal ones apart. */
data class MarkAllOutcome(
    val token: Int,
    val ok: Boolean,
    /** Nothing is left unread; false when the mark had to stop before messages that still are, null when Room could not say. */
    val all: Boolean? = ok,
)

/** A history window on screen; once joined it still covers Room's rows until they contain it. */
private data class PresentedWindow(
    val window: HistoryWindow,
    /** [MessageRepository.removals] before its first page was read. */
    val removals: Int,
    /** The [FeedViewModel.connectionChanges] when the page with its end was asked for. */
    val endReadAt: Int,
    val joined: Boolean = false,
    /** The same through every change of this window; another jump or visit makes a new one. */
    val identity: Any = Any(),
    /** Its rows were Room's until a replacement left them only here, so Room has no copy to correct them by. */
    val kept: Boolean = false,
    /** Of a [kept] window, the rows that may have changed unheard since they were read: Room gets none of them. */
    val doubtful: Set<Long> = emptySet(),
    /** Only its [doubtful] rows keep it from joining Room's run. */
    val joinWaits: Boolean = false,
) {
    /** Nothing it has was read since. */
    fun doubted(): PresentedWindow = if (kept) copy(doubtful = window.messages.mapNotNullTo(mutableSetOf()) { it.seq }) else this

    /** With [page] in its window, asked for before the last change of the connection if [late]. */
    fun with(page: WindowPage, late: Boolean): PresentedWindow =
        if (kept && late) copy(doubtful = doubtful + page.messages.mapNotNull { it.seq }) else this

    /** The server has just said how the rows of [page] are. */
    fun settledBy(page: WindowPage): PresentedWindow {
        val first = page.messages.firstOrNull()?.seq ?: return this
        val last = page.messages.last().seq ?: return this
        return copy(doubtful = doubtful.filterTo(mutableSetOf()) { it < first || it > last })
    }
}

/** What to say of a deletion that ended with this. */
internal fun ChangeResult.notice(): FeedNotice? = when (this) {
    ChangeResult.Done, ChangeResult.Invalid, ChangeResult.SignInEnded -> null
    ChangeResult.Forbidden -> FeedNotice.FORBIDDEN
    ChangeResult.Gone -> FeedNotice.GONE
    ChangeResult.Offline -> FeedNotice.OFFLINE
    ChangeResult.Conflict, ChangeResult.Unauthorized, ChangeResult.Refused, is ChangeResult.RateLimited,
    ChangeResult.Unavailable,
    -> FeedNotice.UNAVAILABLE
}

/** Where a failed jump was to lead; with [toFirstUnread], [seq] is the earliest place it can be. */
private class FailedJump(val seq: Long, val toFirstUnread: Boolean)

/** Room's gapless run as the feed last took it, with [MessageRepository.removals] then. */
private class TakenRun(val channelId: String, val rows: List<MessageEntity>, val removals: Int)

/** Whether [rows] are one contiguous run containing the window's whole seq range. */
private fun covers(rows: List<MessageEntity>, window: HistoryWindow): Boolean {
    val first = window.firstSeq ?: return false
    val end = window.endSeq ?: return false
    val seqs = rows.mapNotNull { it.seq }.distinct().sorted()
    if (seqs.isEmpty() || seqs.first() > first || seqs.last() < end) return false
    return seqs.last() - seqs.first() + 1 == seqs.size.toLong()
}

/** The rows of [channelId] that Room gave last, null before the first ones, and whether it fails since. */
private class RoomRows(val channelId: String, val rows: List<MessageEntity>?, val isFailing: Boolean)

/** The rows last shown, of the channel [channelId] to whoever was signed in. */
private class LoadedItems(val channelId: String, val signIn: Int?, val items: List<FeedItem>) {
    fun isOf(channelId: String, signIn: Int?) = this.channelId == channelId && this.signIn == signIn
}

/** What the feed shows while a window is detached or while its completed join reaches Room. */
private fun shownRows(
    rows: List<MessageEntity>,
    presented: PresentedWindow,
    unsentInWindow: Set<Pair<String, String>>,
): List<MessageEntity> {
    val inWindow = presented.window.messages.mapTo(mutableSetOf()) { it.authorId to it.clientMsgId }
    val own = rows.filter {
        val key = it.authorId to it.clientMsgId
        key !in inWindow && (it.seq == null || key in unsentInWindow)
    }
    // Delivered beyond the window: without its seq it neither counts as read nor as the window's end.
    return presented.window.messages + own.map { if (it.seq == null) it else it.copy(seq = null) }
}

/**
 * A channel's feed (UL-517), one view model per open channel ([open]). Room holds only the newest
 * gapless run. A detached history window (UL-780) lives in memory: the visit's unread and live tail
 * is counted, paging down joins it only when the union is known to reach the live end, and the
 * newest navigation owns the answer through a generation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class FeedViewModel @Inject constructor(
    private val messages: MessageRepository,
    workspaces: WorkspaceRepository,
    private val realtime: Realtime,
    private val conversations: ConversationRepository,
    private val tokens: TokenStore,
    private val clock: Clock,
    @ApplicationScope private val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob()),
    private val fileLinks: FileLinkRepository? = null,
    private val attachmentDownloader: AttachmentDownloader? = null,
    private val attachmentUploads: AttachmentUploads? = null,
    private val savedState: SavedStateHandle = SavedStateHandle(),
    private val savedTexts: SavedTexts = SavedTexts(),
    private val reactions: ReactionRepository? = null,
    private val pinned: PinRepository? = null,
    private val saved: SavedRepository? = null,
    private val drafts: Drafts = Drafts(messages, SignIns(tokens), clock, applicationScope),
    private val typing: TypingRepository? = null,
) : ViewModel() {
    /** The live connection (UL-518): new messages arrive through it while CONNECTED. */
    val connection: StateFlow<ConnectionState> = realtime.state

    private val noAttachmentLinks = MutableStateFlow<Map<String, AttachmentLinkState>>(emptyMap())
    private val noAttachmentDownloads = MutableStateFlow<Map<String, AttachmentDownloadState>>(emptyMap())

    /** Attachment links and downloads, in memory only and shared with every open feed. */
    val attachmentLinkStates: StateFlow<Map<String, AttachmentLinkState>> = fileLinks?.states ?: noAttachmentLinks
    val attachmentDownloadStates: StateFlow<Map<String, AttachmentDownloadState>> = attachmentDownloader?.states ?: noAttachmentDownloads

    fun requestAttachmentLink(fileId: String) {
        fileLinks?.request(fileId)
    }

    fun refreshAttachmentLink(fileId: String) {
        fileLinks?.request(fileId, force = true)
    }

    fun downloadAttachment(attachment: MessageAttachment) {
        attachmentDownloader?.download(attachment.fileId, attachment.name, attachment.mime)
    }

    /** Same across rotation, new after process death: saved feed tokens must not outlive it. */
    val restorationId: String = UUID.randomUUID().toString()

    private val channel = MutableStateFlow<String?>(null)

    /** The files attached in this channel's composer; they outlive this view model. */
    val uploads: StateFlow<List<UploadItem>> =
        combine(channel, attachmentUploads?.items ?: MutableStateFlow(emptyMap())) { id, all -> id?.let { all[it.lowercase()] }.orEmpty() }
            .stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    private val skippedUploadsState = MutableStateFlow<SkippedUploads?>(null)

    /** Set when picked files were left out, until the list is changed again. */
    val skippedUploads: StateFlow<SkippedUploads?> = skippedUploadsState.asStateFlow()
    private var skippedToken = 0

    private val signIn = tokens.session.map { it?.signIn }.distinctUntilChanged()

    private val slug = workspaces.current.map { it?.slug }.distinctUntilChanged()

    private val names = slug.flatMapLatest { current -> current?.let(messages::observeMemberNames) ?: flowOf(emptyMap()) }

    /** The names of now by user id in lower case; the last ones when Room fails. */
    val memberNames: StateFlow<Map<String, String>> = perSignIn(emptyMap()) {
        names.map { all -> all.mapKeys { it.key.lowercase() } }
            .retryWhen { failure, _ ->
                if (failure !is CancellationException) delay(NAMES_PAUSE_MS)
                failure !is CancellationException
            }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    /** The pinned messages of this channel (UL-604); null before it is on screen. */
    val pins: StateFlow<PinsState?> = combine(pinned?.state ?: flowOf(null), channel) { state, id ->
        state?.takeIf { it.channelId.equals(id, ignoreCase = true) }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val moderation = ModerationRight(viewModelScope, ::readModeration)

    private val roster = MentionRoster(viewModelScope, clock::elapsedRealtime) {
        channel.value?.let { conversations.mentionable(slug.filterNotNull().first(), it) }
    }

    /** Who reads; null until it is known. */
    val readerId: StateFlow<String?> = messages.observeReader().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Who types here now (UL-987), as far as their names are known, and never the reader; nobody while it is not known who reads. */
    val typists: StateFlow<List<Typist>> = combine(channel, typing?.typists ?: flowOf(emptyMap()), memberNames, readerId) { id, all, names, me ->
        if (id == null || me == null) return@combine emptyList()
        all[id.lowercase()].orEmpty().filterNot { it.equals(me, ignoreCase = true) }.mapNotNull { who -> names[who]?.let { Typist(who, it) } }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, emptyList())

    /** See [TypingRepository.toSpeak]. */
    fun typistsToSpeak(old: List<Typist>, now: List<Typist>): List<Typist> = channel.value?.let { typing?.toSpeak(it, old, now) }.orEmpty()

    /** The user's own input made the draft longer. */
    fun noteTyped() {
        // The field may not show yet that an edit is open.
        if (editing.value == null) typing?.tell(channel.value ?: return, realtime)
    }

    /** Whom an `@` offers here (UL-596), never the reader themself; null while it is not known. */
    val mentionable: StateFlow<MentionPeople?> = combine(roster.people, readerId) { found, me ->
        if (found == null || me == null) null else found.copy(people = found.people.filterNot { it.userId.equals(me, ignoreCase = true) })
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** An `@` is being typed. */
    fun askMentionable() {
        if (!archivedState.value) roster.ask()
    }

    private val archivedState = MutableStateFlow(false)

    /** The open channel is archived (UL-834): readable, and takes nothing new. */
    val archived: StateFlow<Boolean> = archivedState.asStateFlow()

    /** The channel whose stored row has been read: until then [archivedState] says nothing of it. */
    private val markedChannel = MutableStateFlow<String?>(null)

    /** The open channel is in the lists and not one where the server refuses reactions. */
    private val takesReactionsState = MutableStateFlow(false)

    /** The open channel is in the lists. */
    private val listedState = MutableStateFlow(false)

    /** Who reads, once known, and what they may do here. */
    private data class Reader(val id: String?, val moderates: Boolean, val archived: Boolean, val reacts: Boolean, val listed: Boolean)

    private val reader = combine(messages.observeCurrentUserId(), moderation.held, archivedState, takesReactionsState, listedState, ::Reader)

    private val windowState = MutableStateFlow<PresentedWindow?>(null)

    /** Messages shown below a window while unsent: they stay there once delivered, until the feed has their place. */
    private val unsentInWindow = mutableSetOf<Pair<String, String>>()

    /** Oldest first; null until the feed answers. A window covers Room until Room contains its join. */
    val items: StateFlow<List<FeedItem>?> = combine(channel, signIn, ::Pair)
        .flatMapLatest { (id, signIn) ->
            val shown = if (id == null) {
                flowOf(null)
            } else {
                // The chips, the threads and the tasks are looked up below, for the rows as they are shown.
                val extras = combine(messages.reactions.changes, messages.threads.changes, messages.plaques.changes) { reactions, threads, tasks -> Triple(reactions, threads, tasks) }
                val pinnedIds = pins.map { state -> state?.takeIf { it.channelId.equals(id, ignoreCase = true) }?.pins.orEmpty().mapTo(mutableSetOf()) { it.messageId } }.distinctUntilChanged()
                val savedMarks = (saved?.marks ?: flowOf(emptyMap())).map { it[id.lowercase()] ?: SavedMarks() }.distinctUntilChanged()
                val marks = combine(pinnedIds, savedMarks, ::Pair)
                // Null while Room cannot be read and has given no rows yet; else its last ones stay.
                val confirmedRows = messages.observeConfirmed(id).onEach { takeRoom(RoomRows(id, it, isFailing = false)) }.map<List<MessageEntity>, List<MessageEntity>?> { it }
                    .observedAgain {
                        val last = roomRows?.rows
                        takeRoom(RoomRows(id, last, isFailing = true))
                        if (last == null) emit(null)
                    }.onStart { roomRows = RoomRows(id, null, isFailing = false) }
                val storedRows = combine(confirmedRows, messages.fileSettlements, marks, extras) { rows, settlements, marked, _ ->
                    Triple(rows?.let(messages::readable)?.map { messages.withFileSettlements(it, settlements) }, settlements, marked)
                }
                combine(storedRows, names, reader, windowState, messages.ownChanges) { stored, authors, reader, shownWindow, own ->
                    val (known, settlements, marked) = stored
                    if (id in messages.closedChannels) {
                        loadedItems = null
                        return@combine null
                    }
                    // The window came from the server: it does not wait for Room.
                    if (known == null && shownWindow == null) return@combine loadedItems?.takeIf { it.isOf(id, signIn) }?.items
                    val rows = known.orEmpty()
                    val window = if (known != null && takeRun(id, rows)) windowState.value else shownWindow
                    // An event the device missed may have reached Room with a page: the window has it too.
                    val presented = window?.run { copy(window = this.window.following(rows)) }
                    if (presented != window && windowState.value === window) windowState.value = presented
                    val covered = presented?.joined == true && covers(rows, presented.window)
                    if (covered && windowState.value == presented) windowState.value = null
                    if (known != null && !covered && presented?.joined == true) dropOutrunJoin(id)
                    val confirmed = if (covered || presented == null) {
                        unsentInWindow.clear()
                        rows
                    } else {
                        rows.filter { it.seq == null }.mapTo(unsentInWindow) { it.authorId to it.clientMsgId }
                        // In its place by now: another window must not show it again at its end.
                        presented.window.messages.forEach { unsentInWindow -= it.authorId to it.clientMsgId }
                        shownRows(rows, presented, unsentInWindow)
                    }
                    val changing = confirmed.filter(own::isPending).mapTo(mutableSetOf()) { it.authorId to it.clientMsgId }
                    val shown = confirmed.map(own::over).map { messages.withFileSettlements(it, settlements) }
                    val tracker = ensureReadTracker()
                    if (tracker != null && reader.id != null) tracker.notePassable(passableIn(shown, reader.id))
                    val reacts = reader.reacts && !messages.reactions.isRefused(id.lowercase())
                    val feedItems = shown.map {
                        it.toItem(authors, reader, messages.reactions.shown(it), reacts, knowsReactions = messages.reactions.over(it).reactionsJson != null, messages.threads.over(it).thread(), isPinned = it.id?.lowercase() in marked.first, isSaved = it.id?.let { id -> marked.second[id.lowercase()] }, tasks = messages.plaques.shown(it), isSettled = reader.listed && (it.authorId to it.clientMsgId) !in changing)
                    }
                    loadedItems = LoadedItems(id, signIn, feedItems)
                    if (id == channel.value) {
                        noteVisitSeq(feedItems.mapNotNull { it.seq }.maxOrNull())
                        settleDivider()
                    }
                    refreshUnreadAbove(feedItems)
                    readMissedEnd()
                    feedItems
                }.observedAgain<List<FeedItem>?> { if (loadedItems?.isOf(id, signIn) != true) emit(null) }
                    // What the last account saw goes at once, whatever Room does.
                    .onStart { if (loadedItems?.signIn != signIn) emit(null) }
            }
            shown.map { OfSignIn(signIn, it) }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
        .onlyFor(signIn) { tokens.session.value?.signIn }

    private val roomHasMoreBefore = channel
        .flatMapLatest { id -> id?.let(messages::observeHasMoreBefore)?.observedAgain() ?: flowOf(false) }

    val hasMoreBefore: StateFlow<Boolean> = combine(roomHasMoreBefore, windowState) { room, presented ->
        presented?.window?.hasMoreBefore ?: room
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Newer messages exist below the shown window. False once its join reaches the live end. */
    val hasMoreAfter: StateFlow<Boolean> = windowState
        .map { presented -> if (presented?.joined == false) presented.window.hasMoreAfter else false }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Whether window rows are covering the feed, including the atomic handover of a join. */
    val windowActive: StateFlow<Boolean> = windowState
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val refreshingState = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = refreshingState.asStateFlow()

    private val loadingOlderState = MutableStateFlow(false)
    val loadingOlder: StateFlow<Boolean> = loadingOlderState.asStateFlow()

    private val loadingNewerState = MutableStateFlow(false)
    val loadingNewer: StateFlow<Boolean> = loadingNewerState.asStateFlow()

    private val newerFailedState = MutableStateFlow(false)

    /** The last page toward the end failed; the window's retry control asks for it again. */
    val newerFailed: StateFlow<Boolean> = newerFailedState.asStateFlow()

    private val syncFailedState = MutableStateFlow(false)

    /**
     * The last read failed, whoever asked: what shows is what was stored. A catch-up that fails says so
     * only on a live connection, since the connection's own banner tells the rest.
     */
    val syncFailed: StateFlow<Boolean> = combine(syncFailedState, messages.failing, channel, connection) { failed, failing, id, state ->
        failed || (state == ConnectionState.CONNECTED && id in failing)
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Whether the channel is open to the reader (UL-1055); while it is not, [items] is null and nothing counts as read. */
    val closure: StateFlow<ChannelClosure> = channel
        .flatMapLatest { id -> id?.let { messages.closedChannels.observe(it, conversations.observeLost(it)) } ?: flowOf(ChannelClosure.OPEN) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, ChannelClosure.OPEN)

    /** "Try again" is asking about it. */
    val asking: StateFlow<Boolean> = combine(channel, messages.closedChannels.asking) { id, all -> id != null && id.lowercase() in all }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Something unsent or attached is in the channel: the words of a closed one say that it is kept. */
    val keepsText: StateFlow<Boolean?> = combine(
        channel.flatMapLatest { id -> id?.let { messages.observeConfirmed(it) }?.map { rows -> rows.any { it.status != MessageStatus.SENT } }?.observedAgain() ?: flowOf(false) }.onStart { emit(false) },
        uploads, signIn,
    ) { unsent, files, signIn -> OfSignIn<Boolean?>(signIn, unsent || files.isNotEmpty()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
        .onlyFor(signIn) { tokens.session.value?.signIn }

    /** What was sent here and went with the channel. */
    val lostTexts: StateFlow<List<LostText>?> = combine(channel, messages.lostTexts.of(signIn)) { id, all -> all.copy(value = all.value?.filter { it.channelId.equals(id, ignoreCase = true) }) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)
        .onlyFor(signIn) { tokens.session.value?.signIn }

    fun closeLost(keys: List<String>) = messages.lostTexts.close(keys)

    private suspend fun tellLost(edit: MessageEdit) {
        if (edit.token == toldEdit) return
        val signIn = tokens.session.value?.signIn ?: return
        toldEdit = edit.token
        messages.tellLost(listOf(edit.lost(signIn, rootId = null)))
    }

    private fun isClosed(): Boolean = channel.value?.let { it in messages.closedChannels } == true

    /** Reads that clear the sync error themselves once they succeed, but only their own. */
    private enum class SyncErrorOf { NEWER_PAGE, JUMP }

    /** Whose the error on screen is; null when only a refresh clears it. */
    private var syncErrorOf: SyncErrorOf? = null

    /** The user's edits and deletions: what becomes of them is for nobody after a sign-out. */
    private val changes = CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))

    private val editor = MessageEditor(
        changes, clock, names = { memberNames.value }, target = ChannelEdits(), onChange = ::saveEditText, notify = { noticeState.value = it },
    )

    /** The edit open in the composer, or null (UL-872). */
    val editing: StateFlow<MessageEdit?> get() = editor.state

    /**
     * The re-reads of the open channel after a reconnect; they end with the connection they were started for,
     * and with the screen.
     */
    private val rereads = CoroutineScope(viewModelScope.coroutineContext + SupervisorJob(viewModelScope.coroutineContext[Job]))

    /** Screens that show the feed: during a change of the layout the next one may come before the last one goes. */
    private var screens = 0

    /** This view model outlives its screen: until the next one, a re-read is only remembered in [rereadOwed]. */
    private var offScreen = false
    private var rereadOwed = false

    /** The channel that [typing] was told is on screen. */
    private var typingIn: String? = null

    /** An own message was stored between two screens: the next one of the same visit goes to the end. */
    private var endOwed = false

    /** The one check of the rows on screen ([checkVisible]), among the [rereads]. */
    private var visibleCheck: Job? = null

    /** Grows with every change of what is on screen. */
    private val visibleMoves = MutableStateFlow(0)

    /** The [rereads] of a reconnect that are not done, each with the rows it fails to get, if it does. */
    private val rereadsLeft = MutableStateFlow<Map<Any, SeqRange?>>(emptyMap())

    /** The open channel's rows became doubtful since the last check; the pause grows while that goes on. */
    private var doubted = false
    private var doubtPause = 0L

    private val noticeState = MutableStateFlow<FeedNotice?>(null)
    val notice: StateFlow<FeedNotice?> = noticeState.asStateFlow()

    private val firstUnreadSeqState = MutableStateFlow<Long?>(null)

    /** The first unread seq frozen when the channel opened; the divider uses it for the session. */
    val firstUnreadSeq: StateFlow<Long?> = firstUnreadSeqState.asStateFlow()

    /** Somebody else's message stands at or after the divider, so the divider stays for the visit. */
    private var dividerProven = false

    /**
     * There was no unread message at the divider, only the reader's own ones up to the end: it waits for
     * the first one from somebody else at or after this position.
     */
    private var dividerWaitsFrom: Long? = null

    private val newBelowCountState = MutableStateFlow(0)

    /** Messages new to this visit below the reader: unread at the start, or arrived meanwhile. */
    val newBelowCount: StateFlow<Int> = newBelowCountState.asStateFlow()

    private val jumpSeqState = MutableStateFlow<Long?>(null)

    /** Where the newest navigation wants the list, or null for the end. */
    val jumpSeq: StateFlow<Long?> = jumpSeqState.asStateFlow()

    private val jumpTokenState = MutableStateFlow(0)

    /** Changes whenever [jumpSeq] is a new navigation instruction, even to the same seq. */
    val jumpToken: StateFlow<Int> = jumpTokenState.asStateFlow()

    /** How often each channel was left, by its id in lower case. */
    private val leaves = mutableMapOf<String, Int>()

    /** The draft of [channelId], also before [open]: whether it holds text is asked from other screens. */
    fun composer(channelId: String): ComposerState = drafts.field(channelId)

    private val ownSendTokenState = MutableStateFlow(0)

    /** An own send in Room's run returns the list to the end without a fresh navigation. */
    val ownSendToken: StateFlow<Int> = ownSendTokenState.asStateFlow()

    private val navigationLoadingState = MutableStateFlow(false)

    /** A window load or jump is under way; rows merely passing do not count as read. */
    val navigationLoading: StateFlow<Boolean> = navigationLoadingState.asStateFlow()

    /** Rows on screen, used only to tell the tracker which pauses start or stop. */
    private val visibleSeqs = mutableSetOf<Long>()
    private var firstVisibleSeq: Long? = null
    private var readingActive = false
    private var feedCovered = false
    private var lastReadSeq: Long? = null
    private var currentUnread: ChannelUnread? = null
    private var currentUserId: String? = null
    private var readTracker: ChannelReadTracker? = null

    /** The newest rows of [items] with their channel: right after a switch [items] is still the previous one's. */
    private var loadedItems: LoadedItems? = null

    private var roomRows: RoomRows? = null

    /** Where a jump went in Room's rows that were not on screen yet. */
    private var awaitedSeq: Long? = null

    /** Room failed and the server was asked instead: once, until an answer comes or the reader does something. */
    private var triedWithoutRoom = false

    /** The "Mark all read" that is out, one at a time, whether or not its bar is on screen. */
    private var markAllPress: Any? = null

    /** Where the last "Mark all read" was to lead, if it failed: said on every bar until the next press or until it is read. */
    private var markAllFailedAt: Long? = null

    /**
     * The newest message this visit has proof of: from a page, a live event or an own send, never
     * from a count. It outlives jumps, so a window far above the end does not forget the end.
     */
    private var visitSeq = 0L
    private var trackerChannelId: String? = null
    private var trackerSignIn: Int? = null

    private val unreadAboveState = MutableStateFlow<UnreadAboveUi?>(null)

    /** Skipped unread rows above the viewport; null when there is nothing to act on. */
    val unreadAbove: StateFlow<UnreadAboveUi?> = unreadAboveState.asStateFlow()

    private val markAllOutcomeState = MutableStateFlow<MarkAllOutcome?>(null)
    val markAllOutcome: StateFlow<MarkAllOutcome?> = markAllOutcomeState.asStateFlow()

    private val firstUnreadTokenState = MutableStateFlow(0)

    /** The [jumpToken] that answers "Go to first unread" and leads to that very message. */
    val firstUnreadToken: StateFlow<Int> = firstUnreadTokenState.asStateFlow()

    /** The visit's live end, the reader's position, and the boundary before the countable tail. */
    private var knownEndSeq = 0L
    private var readerPositionSeq = 0L
    private var countableAfterSeq = 0L

    /** Room's run was read up to the live end in this visit; live events keep it there. */
    private var runIsCurrent = false

    /** The last read of [MessageRepository.caughtUp] when the visit began or missed messages showed: it proves nothing. */
    private var doubtedRead = 0L

    private fun doubtRun() {
        runIsCurrent = false
        doubtedRead = messages.caughtUp.value[channel.value] ?: 0
    }

    /** The end and the read state for which [readMissedEnd] has asked, and whether an answer is out. */
    private var missedEndAsked: Pair<Long, ChannelUnread>? = null
    private var missedEndReading = false

    /**
     * Drops and reconnects together. A page asked for before the last of them may lack changes that were
     * made until then, and messages after it: also one asked for without a connection, whose answer comes
     * after the reconnect.
     */
    private var connectionChanges = 0

    /** The re-read of a detached window that still asks for pages, by the window's identity. */
    private var windowReread: Pair<Any, Job>? = null

    /** Room's run as [items] last had it, to see what a catch-up made of it. */
    private var takenRun: TakenRun? = null

    /** The rows on screen that the reader stopped at; null from a navigation until its rows show. */
    private var readersPlace: SeqRange? = null

    /** A join and the answer to a window change take turns, so neither misses the other's copy. */
    private val joinMutex = Mutex()

    /** The newest navigation owns the feed; a late answer of an older one changes nothing. */
    private var navigationGeneration = 0
    private var loadingOlderGeneration = 0
    private var loadingNewerGeneration = 0
    private var refreshingOperations = 0
    private var refreshingGeneration = 0
    private var missedArrivalSeq: Long? = null

    /** Live edits and deletions that came while a window page was out: the page may hold older copies. */
    private val changesDuringReads = mutableMapOf<String, MessageEntity>()
    private var windowReads = 0

    /** The jump that failed, which [refresh] tries again until [endFailedJump]. */
    private var failedJump: FailedJump? = null

    /** "Try again" was pressed under the closed channel: [failedJump] is repeated once it opens. */
    private var isJumpOwed = false

    /** The feed went to the end instead of the message, and the newest page was read there. */
    private var endReadInstead = false
    private var conversationSeen = false

    /** The open channel, new with every visit: each one hears anew whether the channel is listed. */
    private val visits = MutableStateFlow<Pair<String, Any>?>(null)
    private var activeVisitId: String? = null

    /** The sign-in that opened the channel last. */
    private var visitSignIn: Int? = null

    /** Grows when the sign-in or the workspace changes, or the channel leaves the list. */
    private var placeChanges = 0
    private var watchedSlug: String? = null
    private var watchedSignIn: Int? = null

    /** The token of the edit that was told as lost: once, also when the user has closed that. */
    private var toldEdit = 0

    /** The edit [token] that the list of lost texts has, or had until the user closed or copied it there; [text]: what its field had when it came there. */
    private class ListedEdit(val token: Int, val save: LostText.Save?, val text: String) {
        var isClosed = false
    }

    private var listedEdit: ListedEdit? = null

    init {
        // From before the drafts were in Room: only dropped.
        savedState.remove<String>("drafts")
        viewModelScope.launch {
            // The edit stays here, but nobody gets back to it. A word about one that is not here any more stays, as that about a message.
            combine(closure, editor.state, messages.lostTexts.all) { closure, edit, _ -> closure to edit }.collect { (closure, edit) ->
                if (edit == null || !edit.channelId.equals(channel.value, ignoreCase = true)) return@collect
                val key = LostTexts.editKey(edit.authorId, edit.clientMsgId)
                if (closure == ChannelClosure.OPEN && edit.token == toldEdit) {
                    toldEdit = 0
                    listedEdit = null
                    messages.lostTexts.withdraw(key)
                    return@collect
                }
                if (closure == ChannelClosure.LOST) tellLost(edit)
                // Also before the loss is known here: the list may be from the disk, and the user closes it then.
                val listed = listedEdit?.takeIf { it.token == edit.token }
                // As it is now: an entry that has gone meanwhile would count as closed by the user with the next news (UL-1110).
                val entry = messages.lostTexts.all.value.firstOrNull { it.key == key }
                if (entry != null) {
                    if (listed == null || listed.isClosed || listed.save != entry.save) listedEdit = ListedEdit(edit.token, entry.save, edit.text)
                } else if (listed != null) {
                    // The user has closed or copied it: the saved state must not bring it back (UL-1103). What was typed since stays.
                    if (!listed.isClosed) {
                        listed.isClosed = true
                        listed.save?.let(editor::forgetSave)
                    }
                    if (closure == ChannelClosure.LOST && edit.text == listed.text) editor.close()
                }
            }
        }
        viewModelScope.launch {
            // Deleted with the chat, as the question before leaving says (UL-939).
            messages.left.collect { left ->
                left.forEach { leaves.merge(it.lowercase(), 1, Int::plus) }
                editing.value?.takeIf { edit -> left.any { it.equals(edit.channelId, ignoreCase = true) } }?.let { edit ->
                    // Not after a 204, see [LostTexts].
                    tellLost(edit)
                    editor.close()
                }
            }
        }
        viewModelScope.launch {
            visits.flatMapLatest { visit ->
                visit?.let { (id) ->
                    conversations.observeListed(id).observedAgain().map { id to it }
                } ?: flowOf(null)
            }.collect { read ->
                val listed = read?.second
                takesReactionsState.value = listed?.takesReactions == true
                listedState.value = listed != null
                if (listed != null) {
                    conversationSeen = true
                    // A row that goes keeps the last word: a lost archived channel does not open up again.
                    archivedState.value = listed.archived
                } else if (conversationSeen) {
                    // The channel left the list (`channel:removed`): no stale window or divider.
                    clearNavigationState()
                    roster.forget()
                }
                if (read != null) markedChannel.value = read.first
                updateReadState(listed?.unread)
            }
        }
        viewModelScope.launch {
            // Also a channel that no list has had yet. Whoever was read before is not offered until a new read succeeds.
            channel.filterNotNull().flatMapLatest { id -> merge(conversations.observeLosses(id), messages.observeRemovals(id)) }
                .collect { roster.forget() }
        }
        viewModelScope.launch {
            messages.observeReader().collect { userId ->
                currentUserId = userId
                refreshUnreadAbove()
                if (userId != null) restoreEdit(userId)
            }
        }
        viewModelScope.launch {
            editing.map { it?.message?.copy(body = "", version = 0) }.distinctUntilChanged().flatMapLatest { edited ->
                if (edited == null) return@flatMapLatest flowOf(emptyList())
                fun MessageEntity.isEdited() = authorId == edited.authorId && clientMsgId == edited.clientMsgId
                combine(messages.observeConfirmed(edited.channelId), windowState, messages.ownChanges) { rows, presented, own ->
                    listOfNotNull(rows.firstOrNull { it.isEdited() }, presented?.window?.messages?.firstOrNull { it.isEdited() }).map(own::confirmed)
                }.retryWhen { failure, _ ->
                    // Room failed: the events of the message still tell meanwhile.
                    if (failure !is CancellationException) delay(EDITED_COPY_PAUSE_MS)
                    failure !is CancellationException
                }
            }.distinctUntilChanged().collect { copies -> copies.forEach(editor::noteCopy) }
        }
        // Rows still visible after a reconnect try a failed mark again.
        var previous: ConnectionState? = null
        viewModelScope.launch {
            connection.collect { state ->
                // Messages are missed from here on, until a read reaches the end again.
                if (state != ConnectionState.CONNECTED) {
                    runIsCurrent = false
                    noteConnectionChange()
                    rereads.coroutineContext.cancelChildren()
                }
                if (state == ConnectionState.CONNECTED && previous != ConnectionState.CONNECTED) {
                    retryVisibleReads()
                    fileLinks?.retryFailed()
                    // A connection that was up already when this feed was made has missed nothing.
                    if (previous != null) {
                        noteConnectionChange()
                        channel.value?.let(::rereadChannelLater)
                        checkVisibleLater()
                    }
                    noteCaughtUp()
                }
                previous = state
            }
        }
        viewModelScope.launch {
            messages.caughtUp.collect { noteCaughtUp() }
        }
        viewModelScope.launch {
            combine(channel, messages.failing) { id, failing -> id in failing }.distinctUntilChanged().collect { failing ->
                // The read that failed was made up for by one that nobody here asked for.
                if (!failing && syncErrorOf == null) noteSync(failed = false)
            }
        }
        viewModelScope.launch {
            messages.liveMessages.collect(::onLiveMessage)
        }
        viewModelScope.launch {
            messages.rereads.collect { row ->
                if (!row.channelId.equals(channel.value, ignoreCase = true)) return@collect
                detachedWindow()?.let { windowState.value = it.copy(window = it.window.replaceChanged(row, isRead = true)) }
            }
        }
        viewModelScope.launch {
            reactions?.notices?.filter { it.channelId.equals(channel.value, ignoreCase = true) }?.collect {
                noticeState.value = when (it.kind) {
                    ReactionNotice.Kind.FAILED -> FeedNotice.REACTION_FAILED
                    ReactionNotice.Kind.FORBIDDEN -> FeedNotice.REACTION_FORBIDDEN
                    ReactionNotice.Kind.MESSAGE_GONE -> FeedNotice.GONE
                }
            }
        }
        viewModelScope.launch {
            pinned?.notices?.filter { it.channelId.equals(channel.value, ignoreCase = true) }?.collect {
                noticeState.value = when (it.kind) {
                    PinNotice.Kind.PIN_FAILED -> FeedNotice.PIN_FAILED
                    PinNotice.Kind.UNPIN_FAILED -> FeedNotice.UNPIN_FAILED
                    PinNotice.Kind.FORBIDDEN -> FeedNotice.PIN_FORBIDDEN
                    PinNotice.Kind.MESSAGE_GONE -> FeedNotice.GONE
                    PinNotice.Kind.UNCLEAR -> FeedNotice.PINS_UNCLEAR
                }
            }
        }
        viewModelScope.launch {
            // What was pressed in the "Saved" list is told there.
            saved?.notices?.filter { !it.fromList && it.channelId.equals(channel.value, ignoreCase = true) }?.collect {
                noticeState.value = when (it.kind) {
                    SavedNotice.Kind.SAVE_FAILED, SavedNotice.Kind.REMOVE_FAILED -> FeedNotice.SAVED_FAILED
                    SavedNotice.Kind.MESSAGE_GONE -> FeedNotice.GONE
                    SavedNotice.Kind.UNCLEAR -> FeedNotice.SAVED_UNCLEAR
                }
            }
        }
        viewModelScope.launch {
            var last = Triple<String?, Boolean, Int?>(null, false, null)
            // A late refusal closes the channel for one read only: what was just said of a press is still news then.
            var isLong = false
            var length: Job? = null
            combine(channel, messages.closedChannels.ids) { id, _ -> Triple(id, isClosed(), tokens.session.value?.signIn) }.distinctUntilChanged().collect { now ->
                // The end of a sign-in opens nothing to anybody.
                val opens = last.second && last.first == now.first && last.third == now.third
                last = now
                updateReadingActivity()
                length?.cancel()
                if (now.second) {
                    isLong = false
                    length = launch {
                        delay(NOTICE_AGE_MS)
                        isLong = true
                    }
                    moderation.forget()
                    doubtRun()
                    rereads.coroutineContext.cancelChildren()
                } else if (opens) {
                    // Said under the closed channel, of what is long past.
                    if (isLong) noticeState.value = null
                    // Nothing was heard of it meanwhile, as without a connection.
                    noteConnectionChange()
                    moderation.ask()
                    now.first?.let { id ->
                        rereadChannelLater(id)
                        // The removal took all of it. Room may fail for long: by then this may be nobody's to read.
                        viewModelScope.launch {
                            fun isWanted() = tokens.session.value?.signIn == now.third && channel.value == id && !isClosed()
                            val isEmpty = retrying(::isWanted) { isWanted() && messages.seqRange(id) == null }
                            if (isEmpty && isWanted()) fetchLatest(id)
                        }
                    }
                    checkVisibleLater()
                    noteCaughtUp()
                    if (isJumpOwed) {
                        isJumpOwed = false
                        refresh()
                    } else if (failedJump == null) {
                        // A failure of before is over: the catch-up has its own word.
                        noteSync(failed = false)
                    }
                }
            }
        }
        viewModelScope.launch {
            messages.doubts.filter { it.equals(channel.value, ignoreCase = true) }.collectLatest {
                doubted = true
                checkVisibleLater()
                // Quiet again.
                delay(RealtimeSync.LONGEST_SETTLE_PAUSE_MS)
                doubtPause = 0
            }
        }
        viewModelScope.launch {
            slug.collect { current ->
                if (watchedSlug != null && current != watchedSlug) {
                    // Another workspace of the same user: what was read here still goes out. None is a sign-out.
                    clearNavigationState(sendRead = current != null)
                    // A notification may open the channel before its workspace is the current one.
                    if (!offScreen && channel.value != null) moderation.ask()
                }
                if (current != null) watchedSlug = current
            }
        }
        viewModelScope.launch {
            tokens.session.collect { session ->
                val signIn = session?.signIn
                if (watchedSignIn != null && signIn != watchedSignIn) {
                    // Whose rows are the reader's own has changed.
                    loadedItems = null
                    archivedState.value = false
                    takesReactionsState.value = false
                    listedState.value = false
                    clearNavigationState()
                    changes.coroutineContext.cancelChildren()
                    noticeState.value = null
                    noteSync(failed = false)
                    roster.forget()
                    skippedUploadsState.value = null
                    editor.forget()
                }
                if (signIn != null) watchedSignIn = signIn
            }
        }
        viewModelScope.launch {
            // Here or in a thread of the channel.
            messages.moderationRefusals.filter { it.equals(channel.value, ignoreCase = true) }.collect {
                moderation.forget()
                moderation.ask()
            }
        }
        // Something in the workspace may have changed, the reader's rights too.
        viewModelScope.launch {
            conversations.storedLists.collect { listed ->
                if (!offScreen && listed.any { it.equals(channel.value, ignoreCase = true) }) moderation.ask()
            }
        }
        // Author names follow the workspace; a failure keeps the stored ones, and each list of it that is stored since brings one more try (UL-1110).
        // After a refusal of it (UL-1100) they are read once it is open again, and nobody of before is offered.
        viewModelScope.launch {
            slug.filterNotNull().collectLatest { current ->
                val closed = messages.closedChannels
                var seen = closed.closingsOf(current)
                // The closings too: a return may follow before this has seen the refusal.
                combine(closed.workspaces, closed.closingsTold) { _, _ -> closed.isRefusedWorkspace(current) to closed.closingsOf(current) }.distinctUntilChanged().collectLatest { (isRefused, closings) ->
                    if (closings != seen) roster.forget()
                    seen = closings
                    if (isRefused) return@collectLatest
                    while (true) {
                        val listed = conversations.listAnswers.value[current]?.request ?: 0
                        try {
                            messages.refreshMembers(current)
                            return@collectLatest
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                        }
                        conversations.listAnswers.first { (it[current]?.request ?: 0) > listed }
                    }
                }
            }
        }
    }

    private fun noteVisitSeq(seq: Long?) {
        if (seq != null && seq > visitSeq) visitSeq = seq
    }

    /** The catch-up of the connection, or a repair after it, has read Room's run up to the live end. */
    private fun noteCaughtUp() {
        if (runIsCurrent || connection.value != ConnectionState.CONNECTED) return
        if ((messages.caughtUp.value[channel.value] ?: 0) <= doubtedRead) return
        runIsCurrent = true
        refreshUnreadAbove()
        readMissedEnd()
    }

    /**
     * What a new state of Room's [rows] means for the feed: messages after the old end are known now,
     * also below a window. When more than a page was missed, Room starts anew from the newest one: a
     * reader who stands above the old end keeps the old rows as a window, and the way down closes the
     * gap. True when the window changed.
     */
    private fun takeRun(id: String, rows: List<MessageEntity>): Boolean {
        if (id != channel.value) return false
        val removals = messages.removals(id)
        val end = MessageRepository.syncedSeq(rows.mapNotNull { it.seq }) ?: 0
        val run = rows.filter { row -> row.seq.let { it != null && it <= end } }
        // Something else changed: a run from before a removal does not become one from after it.
        if (takenRun?.takeIf { it.channelId == id }?.rows == run) return false
        val before = takenRun?.takeIf { it.channelId == id && it.removals == removals }?.rows.orEmpty()
        takenRun = TakenRun(id, run, removals)
        val oldEnd = before.lastOrNull()?.seq ?: return false
        if (end <= oldEnd) return false
        val shown = windowState.value
        val apart = (run.first().seq ?: 0) > oldEnd + 1
        if (shown == null && apart) keepReadersPlace(id, before, removals)
        noteKnownEnd(end)
        detachedWindow()?.takeIf { end > (it.window.endSeq ?: 0) }?.let {
            windowState.value = it.copy(window = it.window.noteArrival(end).copy(hasMoreAfter = true))
        }
        return windowState.value !== shown
    }

    /** At the end of [rows], or on the way somewhere else, the feed goes on with the newest page. */
    private fun keepReadersPlace(id: String, rows: List<MessageEntity>, removals: Int) {
        val first = rows.first().seq ?: return
        val last = rows.last().seq ?: return
        val place = readersPlace?.takeIf { !navigationLoadingState.value && it.first >= first && it.last < last } ?: return
        // Whether there is more above is known only of the new run: the channel starts at 1.
        val kept = PresentedWindow(HistoryWindow(place.first, rows, hasMoreBefore = first > 1, hasMoreAfter = true), removals, connectionChanges, kept = true).doubted()
        windowState.value = kept
        // Before the connection is up it reads them again itself.
        if (connection.value == ConnectionState.CONNECTED) rereadWindowLater(id, kept)
    }

    /** [proven]: [seq] is a message's own, not a guess from a count. */
    private fun noteKnownEnd(seq: Long?, proven: Boolean = true) {
        if (proven) noteVisitSeq(seq)
        if (seq != null && seq > knownEndSeq) {
            knownEndSeq = seq
            updateNewBelowCount()
        }
    }

    private fun moveReaderTo(seq: Long) {
        readerPositionSeq = seq
        // The end was reached: scrolling up again does not make the same messages new.
        if (seq >= knownEndSeq) countableAfterSeq = maxOf(countableAfterSeq, knownEndSeq)
        updateNewBelowCount()
    }

    /** How much of the visit's countable tail is still below the reader. */
    private fun updateNewBelowCount() {
        val position = maxOf(readerPositionSeq, countableAfterSeq)
        val count = (knownEndSeq - position).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        if (newBelowCountState.value != count) newBelowCountState.value = count
    }

    /**
     * A new visit id opens again; the id restored across rotation does not. With [messageSeq] the feed goes to that
     * message instead of the first unread one (UL-606).
     */
    fun open(channelId: String, visitId: String = UUID.randomUUID().toString(), messageSeq: Long? = null) {
        if (activeVisitId == visitId && channel.value == channelId) {
            messageSeq?.let(::jumpTo)
            return
        }
        activeVisitId = visitId
        messages.closedChannels.renew(channelId)
        val switching = channel.value != channelId
        if (switching) {
            rereadOwed = false
            doubted = false
            doubtPause = 0
        }
        takenRun = null
        visibleCheck?.cancel()
        readTracker?.dispose(sending = true)
        readTracker = null
        trackerChannelId = null
        trackerSignIn = null
        visibleSeqs.clear()
        firstVisibleSeq = null
        unreadAboveState.value = null
        markAllPress = null
        markAllFailedAt = null
        missedEndAsked = null
        if (switching) {
            lastReadSeq = null
            visitSeq = 0
        }
        firstUnreadSeqState.value = null
        dividerProven = false
        dividerWaitsFrom = null
        jumpSeqState.value = null
        unsentInWindow.clear()
        windowState.value = null
        newBelowCountState.value = 0
        knownEndSeq = 0
        readerPositionSeq = 0
        countableAfterSeq = 0
        newerFailedState.value = false
        noteSync(failed = false)
        conversationSeen = false
        if (switching) {
            archivedState.value = false
            takesReactionsState.value = false
            listedState.value = false
            roster.forget()
        }
        visitSignIn = tokens.session.value?.signIn
        channel.value = channelId
        visits.value = channelId to Any()
        doubtRun()
        moderation.forget()
        // Beside the feed, which does not wait for it.
        moderation.ask()
        val generation = beginNavigation(suppressReads = true)
        viewModelScope.launch { openChannel(channelId, generation, messageSeq) }
    }

    private suspend fun openChannel(id: String, generation: Int, messageSeq: Long?) {
        try {
            // The shell shows only channels of the open workspace.
            orNull { slug.first() }?.let { messages.noteOpened(id, it) }
            val unread = orNull { conversations.observeUnread(id).first() }
            val me = orNull { messages.observeCurrentUserId().first() }
            val initialRows = orNull { messages.observe(id).first() }.orEmpty()
            // The server's count is no distance, so it names no page: the window opens at the earliest
            // place the first unread message can be, never at a later loaded row.
            val target = firstUnreadPosition(readPosition(unread), authorship(initialRows), me)
            if (isCurrent(id, generation)) {
                noteVisitSeq(initialRows.mapNotNull { it.seq }.maxOrNull())
                firstUnreadSeqState.value = target
                if (unread != null) {
                    // A visit to the same channel again: its stored state does not come a second time.
                    updateReadState(unread)
                    countableAfterSeq = unread.lastReadSeq
                    // A lower bound for the visit's tail, never a pointer or a page choice: own
                    // messages can only put the true end further down. Paging corrects it.
                    noteKnownEnd(unread.lastReadSeq + unread.unreadCount, proven = false)
                    moveReaderTo(target ?: unread.lastReadSeq)
                }
            }
            if (messageSeq != null) {
                val stored = storedRange(id)?.contains(messageSeq) == true
                if (stored) loadLatestForNavigation(id, generation)
                if (jumpToInternal(id, messageSeq, generation) && isCurrent(id, generation) && !stored && !runIsCurrent) learnEnd(id)
                return
            }
            if (target == null) {
                if (loadLatestForNavigation(id, generation)) {
                    storedRange(id)?.last?.takeIf { isCurrent(id, generation) }?.let { end ->
                        countableAfterSeq = maxOf(countableAfterSeq, end)
                        noteKnownEnd(end)
                        moveReaderTo(end)
                    }
                }
                showEndWithoutRoom(id, generation)
                return
            }

            // Room's run may end before the server does, and only a read of the newest page can tell:
            // it extends the run, replaces it, or fails with the usual error and the stored rows stay.
            val stored = storedRange(id)?.contains(target) == true
            if (stored) loadLatestForNavigation(id, generation)
            // A row in Room's run is used directly. A window that itself reaches the end joins Room
            // and the feed becomes the live one.
            if (jumpToInternal(id, target, generation, toFirstUnread = true) && isCurrent(id, generation)) {
                // The pages may have proven own messages at the earliest place.
                firstUnreadSeqState.value = jumpSeqState.value
                if (!stored && !runIsCurrent) learnEnd(id)
            }
        } finally {
            finishNavigation(generation)
        }
    }

    /**
     * What [read] finds in Room, null when it fails: opening a channel goes on without it, since the server has the
     * messages too, and an exception here would end the app.
     */
    private suspend fun <T> orNull(read: suspend () -> T): T? = try {
        read()
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    /** Room failed: what is shown stays, unless [meanwhile] says otherwise, and Room is asked again after a pause. */
    private fun <T> Flow<T>.observedAgain(meanwhile: suspend FlowCollector<T>.() -> Unit = {}): Flow<T> = retryWhen { failure, _ ->
        if (failure is CancellationException) return@retryWhen false
        meanwhile()
        delay(EDITED_COPY_PAUSE_MS)
        true
    }

    /** The last value stays while Room fails, but never over an account change: then it begins with [ended]. */
    private fun <T> perSignIn(ended: T, observe: () -> Flow<T>): Flow<T> = signIn.flatMapLatest { observe().onStart { emit(ended) } }

    /** A new state of the open feed's rows in Room. */
    private fun takeRoom(now: RoomRows) {
        val wasFailing = roomRows?.isFailing == true
        roomRows = now
        if (now.channelId != channel.value) return
        if (now.isFailing) {
            showWithoutRoom(now.channelId)
        } else if (wasFailing) {
            // The window waited for it, see [join].
            viewModelScope.launch { joinMutex.withLock { if (now.channelId == channel.value) orNull { joinShown(now.channelId) } } }
        }
    }

    /** The numbers of what stays on screen of the stored rows while Room fails; null while it works. */
    private fun keptSeqs(id: String): List<Long>? = roomRows?.takeIf { it.channelId == id && it.isFailing }?.let { room ->
        room.rows?.mapNotNull { it.seq } ?: shownItems().mapNotNull { it.seq }
    }

    /** Room's numbers are not enough: it may fail to hand over the row [seq] itself, or the next one with [orLater]. */
    private suspend fun canShow(id: String, seq: Long, orLater: Boolean): Boolean {
        val seqs = keptSeqs(id) ?: orNull { messages.observe(id).first() }?.mapNotNull { it.seq }.orEmpty()
        return if (orLater) seqs.any { it >= seq } else seq in seqs
    }

    /** Room fails: what the reader waits for, or anything at all, comes from the server. A failure of both waits for "Try again". */
    private fun showWithoutRoom(id: String) {
        if (activeVisitId == null || navigationLoadingState.value || windowState.value != null || triedWithoutRoom || failedJump != null) return
        val kept = keptSeqs(id) ?: return
        val seq = awaitedSeq
        if (if (seq == null) kept.isNotEmpty() else kept.any { it >= seq }) return
        val generation = beginNavigation(suppressReads = true)
        triedWithoutRoom = true
        viewModelScope.launch {
            if (seq != null) jumpToInternal(id, seq, generation) else showEndWithoutRoom(id, generation)
            finishNavigation(generation)
        }
    }

    /** Shows the server's newest messages when Room fails and those on screen are not the newest. */
    private suspend fun showEndWithoutRoom(id: String, generation: Int) {
        if (!isCurrent(id, generation)) return
        val kept = keptSeqs(id) ?: return
        // Not Room's own end: it may not have taken the newest page.
        val end = orNull { messages.readNewestSeq(id) ?: 0 }
        if (!isCurrent(id, generation)) return
        if (end == null) noteSync(failed = true) else if (end > 0 && end !in kept) jumpToInternal(id, end, generation, toEnd = true)
    }

    private suspend fun storedRange(id: String): SeqRange? = orNull { messages.seqRange(id) }

    /**
     * A window in the middle of the channel says nothing about its end, so the newest message is asked
     * for beside it: Room keeps its run, and a failure costs only this knowledge.
     */
    private suspend fun learnEnd(id: String) {
        val visit = activeVisitId
        val end = try {
            messages.readNewestSeq(id)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (channel.value == id && activeVisitId == visit) noteKnownEnd(end)
    }

    fun refresh() = refresh(isAsked = true)

    /** The app is in front again: what was refused too often gets no new tries by that. */
    fun resume() = refresh(isAsked = false)

    private fun refresh(isAsked: Boolean) {
        val closed = channel.value?.takeIf { isClosed() }
        if (closed != null) {
            // The one question for a closed channel, with its limits. What was asked for waits until it opens.
            isJumpOwed = failedJump != null
            messages.closedChannels.retry(closed, isAsked)
            return
        }
        val retry = failedJump
        if (retry != null) {
            startJump(retry.seq, retried = true, toFirstUnread = retry.toFirstUnread)
            return
        }
        val id = channel.value ?: return
        if (refreshingState.value) return
        val refreshing = beginRefreshing()
        viewModelScope.launch {
            val ok = try {
                fetchLatest(id)
            } finally {
                endRefreshing(refreshing)
            }
            // A navigation that began meanwhile answers for the feed now.
            if (refreshing != refreshingGeneration) return@launch
            noteSync(failed = !ok)
            // The banner's retry also asks again for the window's failed page; only after the refresh ends.
            if (ok && newerFailedState.value) loadNewer()
        }
    }

    /** One entry point for first unread now and pins, saved, search and notifications later. */
    fun jumpTo(seq: Long) = startJump(seq, retried = false)

    private fun startJump(seq: Long, retried: Boolean, toFirstUnread: Boolean = false, announced: Boolean = false) {
        val id = channel.value ?: return
        if (seq <= 0) return
        val generation = beginNavigation(suppressReads = true, retried = retried)
        viewModelScope.launch {
            val isThere = jumpToInternal(id, seq, generation, toFirstUnread)
            if (!isThere || !isCurrent(id, generation)) return@launch
            if (announced) firstUnreadTokenState.value = jumpTokenState.value
            // The newest page failed with the message, and its error would stay.
            if (id in messages.failing.value) fetchLatest(id)
        }
    }

    /** Back to Room's newest run; used by the pill and by an own send from a window. */
    fun jumpToLatest() {
        val id = channel.value ?: return
        val generation = beginNavigation(suppressReads = true)
        viewModelScope.launch { jumpToLatestInternal(id, generation) }
    }

    /**
     * True when the feed shows the message this navigation is about. With [toFirstUnread], [seq] is the
     * earliest place it can be, and the pages read here may prove that own messages stand there. With [toEnd] it is the newest
     * message, which Room cannot hand over.
     */
    private suspend fun jumpToInternal(id: String, seq: Long, generation: Int, toFirstUnread: Boolean = false, toEnd: Boolean = false): Boolean {
        var reading = false
        try {
            val me = if (toFirstUnread) currentUserId ?: orNull { messages.observeCurrentUserId().first() } else null

            /**
             * Reading may have moved on while a page was out. The rows passed over on the way are not shown,
             * so only this tells the tracker that they hold up nothing.
             */
            fun firstUnreadIn(rows: List<MessageEntity>, from: Long): Long {
                if (!toFirstUnread) return from
                if (me != null && isCurrent(id, generation)) ensureReadTracker()?.notePassable(passableIn(rows, me))
                return firstNotOwn(maxOf(from, (currentUnread?.lastReadSeq ?: 0) + 1), authorship(rows), me)
            }

            var target = if (toFirstUnread) firstUnreadIn(orNull { messages.observe(id).first() }.orEmpty(), seq) else seq
            val range = storedRange(id)
            if (range?.contains(target) == true && canShow(id, target, orLater = toFirstUnread)) {
                if (isCurrent(id, generation)) {
                    commitLocalJump(id, generation, target)
                    clearJumpError()
                }
                return isCurrent(id, generation)
            }

            val removals = messages.removals(id)
            var readAt: Int
            windowReads += 1
            reading = true
            var page: WindowPage
            while (true) {
                readAt = connectionChanges
                page = try {
                    messages.readWindowAround(id, target, WINDOW_PAGE_LIMIT)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (toEnd && isCurrent(id, generation)) {
                        noteSync(failed = true)
                    } else if (isCurrent(id, generation)) {
                        // The fallback is the end, with the ordinary sync error left visible.
                        failedJump = FailedJump(target, toFirstUnread)
                        endReadInstead = false
                        noteSync(failed = true, of = SyncErrorOf.JUMP)
                        windowState.value = null
                        jumpSeqState.value = null
                        jumpTokenState.value += 1
                        val refreshing = beginRefreshing()
                        val ok = try {
                            fetchLatest(id)
                        } finally {
                            endRefreshing(refreshing)
                        }
                        if (isCurrent(id, generation)) endReadInstead = ok
                    }
                    return false
                }
                if (!isCurrent(id, generation)) return false
                val proven = firstUnreadIn(page.messages, target)
                // More own messages than a page holds: each turn asks for a page further down.
                val pastPage = proven > (page.messages.lastOrNull()?.seq ?: 0)
                // The same page again would say the same: an older api does not say where the end is.
                val advanced = proven > target
                target = proven
                if (!pastPage || !page.hasMoreAfter || !advanced) break
            }
            if (page.messages.none { (it.seq ?: 0) >= target }) {
                // Nothing is there. Waiting for the row would stop reading for ever.
                if (toFirstUnread) {
                    // Every message up to the end is the reader's own: the count that sent us here is too high.
                    if (!dividerProven && (firstUnreadSeqState.value != null || dividerWaitsFrom != null)) {
                        firstUnreadSeqState.value = null
                        dividerWaitsFrom = target
                    }
                    conversations.doubtCount(id)
                }
                if (toEnd) noteSync(failed = true) else jumpToLatestInternal(id, generation)
                return false
            }

            if (toFirstUnread && !page.hasMoreAfter) {
                // The window itself proves that it reaches the live end. If the newest page has the
                // first unread too, the feed can stay live.
                if (fetchLatest(id) && isCurrent(id, generation)) {
                    val freshRange = storedRange(id)
                    freshRange?.last?.let(::noteKnownEnd)
                    if (freshRange?.contains(target) == true && canShow(id, target, orLater = true) && isCurrent(id, generation)) {
                        commitLocalJump(id, generation, target)
                        if (syncErrorOf == SyncErrorOf.JUMP) noteSync(failed = false)
                        return true
                    }
                }
            }

            val initial = HistoryWindow(
                targetSeq = target,
                messages = emptyList(),
                hasMoreBefore = page.hasMoreBefore,
                hasMoreAfter = page.hasMoreAfter,
            )
            joinMutex.withLock {
                // A newer navigation may have taken over while this one waited for its turn.
                if (!isCurrent(id, generation)) return false
                val loaded = initial.copy(messages = withLiveChanges(page.messages))
                val withArrivals = missedArrivalSeq?.let(loaded::noteArrival) ?: loaded
                val adjusted = if ((withArrivals.highestArrivalSeq ?: 0) > (withArrivals.endSeq ?: 0)) {
                    withArrivals.copy(hasMoreAfter = true)
                } else {
                    withArrivals
                }
                if (!page.hasMoreAfter) noteKnownEnd(adjusted.endSeq)
                noteVisitSeq(adjusted.endSeq)
                windowState.value = PresentedWindow(adjusted, removals, readAt)
                noteSync(failed = false)
                jumpSeqState.value = target.takeUnless { toEnd }
                jumpTokenState.value += 1
                moveReaderTo(target)
                // Room failed: the window stays beside its run, as one that does not touch it.
                orNull { joinShown(id) }
            }
            noteWindowPage(id, page, removals)
            rereadIfReadAcrossADrop(id, readAt, page.place())
            return true
        } finally {
            if (reading) endWindowRead()
            finishNavigation(generation)
        }
    }

    /**
     * A window joins only when the union with Room's run is known to reach the live end. The unread
     * count cannot tell where that is: the server leaves the reader's own messages out of it.
     */
    private fun canJoin(window: HistoryWindow, run: SeqRange?): Boolean {
        val end = window.endSeq ?: return false
        val windowReachesEnd = !window.hasMoreAfter && (window.highestArrivalSeq ?: end) <= end && end >= knownEndSeq
        if (run == null) return windowReachesEnd
        if (!window.touches(run)) return false
        return windowReachesEnd || (runIsCurrent && run.last >= end && run.last >= knownEndSeq)
    }

    /** Called under [joinMutex]. */
    private suspend fun join(id: String, presented: PresentedWindow): Boolean {
        // Room cannot show it: beside Room the window still takes the next pages.
        if (keptSeqs(id) != null) return false
        val window = presented.window
        if (!canJoin(window, messages.seqRange(id))) return false
        if (presented.doubtful.isNotEmpty()) {
            // It joins once they are read again, see [storeReread]: Room could not tell a deleted text from a good one.
            detachedWindow()?.takeIf { it.identity === presented.identity }?.let { windowState.value = it.copy(joinWaits = true) }
            val reading = windowReread?.let { (identity, job) -> identity === presented.identity && job.isActive } == true
            if (!reading && connection.value == ConnectionState.CONNECTED) rereadWindowLater(id, presented)
            return false
        }
        return messages.joinWindow(id, window.messages, window.hasMoreBefore, presented.removals)
    }

    /**
     * Joins the window on screen, under [joinMutex]. Room is read and written meanwhile, so a live
     * message, an edit or an answer may change the window: then the changed one takes another turn,
     * and the join counts only for the window it really stored.
     */
    private suspend fun joinShown(id: String) {
        var shown = windowState.value ?: return
        while (join(id, shown)) {
            val latest = windowState.value ?: return
            if (latest == shown) {
                windowState.value = latest.copy(joined = true)
                if (shown.window.hasMoreAfter) return
                if (latest.endReadAt != connectionChanges || connection.value == ConnectionState.SYNCING) {
                    // Messages may have been missed since its end was read, and the catch-up of the
                    // reconnect passes over a channel Room did not have yet.
                    viewModelScope.launch { fetchLatest(id) }
                } else if (connection.value == ConnectionState.CONNECTED) {
                    // The unchanged contiguous window itself proved the live end; a change during
                    // the join takes another turn instead of trusting the run too early.
                    runIsCurrent = true
                }
                return
            }
            // Room ignores live changes to a channel it has not loaded, and the changed window may not
            // be allowed to join any more: what was stored takes the changes now.
            val stored = shown.window.messages.toSet()
            latest.window.messages.filter { it !in stored }.forEach { messages.storeWindowAnswer(it, shown.removals) }
            shown = latest
        }
    }

    private fun authorship(rows: List<MessageEntity>): List<SeqAuthorship> =
        rows.mapNotNull { row -> row.seq?.let { SeqAuthorship(it, row.authorId) } }

    /** Positions that cannot be unread: those of [me], and deleted ones. */
    private fun passableIn(rows: List<MessageEntity>, me: String): List<Long> =
        rows.mapNotNull { row -> row.seq?.takeIf { row.deleted || row.authorId.equals(me, ignoreCase = true) } }

    /** Whether the loaded rows prove the divider, or bring back the one that waits. */
    private fun settleDivider() {
        val me = currentUserId ?: return
        val from = dividerWaitsFrom ?: firstUnreadSeqState.value ?: return
        if (dividerProven) return
        val read = if (dividerWaitsFrom == null) 0 else maxOf(lastReadSeq ?: 0, readTracker?.readThrough ?: 0)
        val rows = shownItems().mapNotNull { item -> item.seq?.let { SeqAuthorship(it, item.authorId) } }
        if (rows.none { it.seq >= from && it.seq > read && !it.authorId.equals(me, ignoreCase = true) }) return
        dividerProven = true
        if (dividerWaitsFrom == null) return
        dividerWaitsFrom = null
        firstUnreadSeqState.value = firstNotOwn(maxOf(from, read + 1), rows, me)
    }

    private fun commitLocalJump(id: String, generation: Int, seq: Long) {
        if (!isCurrent(id, generation)) return
        windowState.value = null
        jumpSeqState.value = seq
        jumpTokenState.value += 1
        awaitedSeq = seq.takeIf { shownItems().none { (it.seq ?: 0) >= seq } }
        moveReaderTo(seq)
    }

    private suspend fun jumpToLatestInternal(id: String, generation: Int) {
        try {
            val refreshing = beginRefreshing()
            val ok = try {
                fetchLatest(id)
            } finally {
                endRefreshing(refreshing)
            }
            if (!isCurrent(id, generation)) return
            if (ok) {
                noteSync(failed = false)
                windowState.value = null
                jumpSeqState.value = null
                jumpTokenState.value += 1
                storedRange(id)?.last?.takeIf { isCurrent(id, generation) }?.let { end ->
                    noteKnownEnd(end)
                    moveReaderTo(end)
                }
                showEndWithoutRoom(id, generation)
            } else {
                noteSync(failed = true)
                // This jump also ended any page toward the end: the window offers it again.
                if (hasMoreAfter.value) newerFailedState.value = true
            }
        } finally {
            finishNavigation(generation)
        }
    }

    private suspend fun loadLatestForNavigation(id: String, generation: Int): Boolean {
        if (!isCurrent(id, generation)) return false
        val refreshing = beginRefreshing()
        val ok = try {
            fetchLatest(id)
        } finally {
            endRefreshing(refreshing)
        }
        if (isCurrent(id, generation)) {
            noteSync(failed = !ok)
            // The unread count leaves the reader's own messages out, so the end it gave may be short.
            if (ok) storedRange(id)?.last?.let { end -> if (isCurrent(id, generation)) noteKnownEnd(end) }
        }
        return ok && isCurrent(id, generation)
    }

    private suspend fun fetchLatest(id: String): Boolean {
        val readAt = connectionChanges
        return try {
            // Also the first page of a channel, which had no rows yet to read again at the reconnect.
            rereadIfReadAcrossADrop(id, readAt, messages.refreshLatest(id))
            if (channel.value == id) {
                if (readAt == connectionChanges && connection.value == ConnectionState.CONNECTED) runIsCurrent = true
                dropOutrunJoin(id)
                readMissedEnd()
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    /** The newest page replaced the run a window had joined: that window can never be covered again. */
    private suspend fun dropOutrunJoin(id: String) {
        val presented = windowState.value?.takeIf { it.joined } ?: return
        val run = messages.seqRange(id)
        if (windowState.value !== presented) return
        val first = presented.window.firstSeq ?: return
        val end = presented.window.endSeq ?: return
        if (run == null || run.first > first || run.last < end) windowState.value = null
    }

    private fun noteSync(failed: Boolean, of: SyncErrorOf? = null) {
        syncErrorOf = of
        syncFailedState.value = failed
        if (!failed) triedWithoutRoom = false
    }

    /** [rows] of a page with the live changes that came while it was out. */
    private fun withLiveChanges(rows: List<MessageEntity>): List<MessageEntity> = rows.map { row ->
        changesDuringReads[row.id]?.takeUnless { MessageRepository.isStaleCopy(row, it) }?.withExtrasOf(row) ?: row
    }

    private fun endWindowRead() {
        windowReads -= 1
        if (windowReads == 0) changesDuringReads.clear()
    }

    private fun beginRefreshing(): Int {
        refreshingOperations += 1
        refreshingState.value = true
        return refreshingGeneration
    }

    private fun endRefreshing(generation: Int) {
        if (generation != refreshingGeneration) return
        refreshingOperations -= 1
        if (refreshingOperations == 0) refreshingState.value = false
    }

    /** Reads superseded by a newer navigation no longer own the refresh indicator. */
    private fun invalidateRefreshing() {
        refreshingGeneration += 1
        refreshingOperations = 0
        refreshingState.value = false
    }

    /**
     * The one place where a failed jump is forgotten: the reader has come to the message, started another
     * navigation (a jump, "Back to latest"), written a message, or left the channel. Rows that the feed
     * loads by itself do not end it. "Retry" goes with it, unless the end could not be read either.
     */
    private fun endFailedJump() {
        isJumpOwed = false
        failedJump = null
        clearJumpError()
    }

    /** Only the jump's own error goes, and it stays as an ordinary one while the newest page is still to be read. */
    private fun clearJumpError() {
        if (syncErrorOf == SyncErrorOf.JUMP) noteSync(failed = !endReadInstead && !runIsCurrent)
    }

    /**
     * The reader has the message of a failed jump in front of them. Under the viewer, a dialog or the unread
     * bar they have not seen it; and the rows from before a navigation are not on screen any more.
     */
    private fun endReachedJump() {
        val seq = failedJump?.seq ?: return
        if (canRead() && readersPlace != null && seq in visibleSeqs) endFailedJump()
    }

    /** With [retried], the error of the failed jump stays until its next try has an answer. */
    private fun beginNavigation(suppressReads: Boolean, retried: Boolean = false): Int {
        navigationGeneration += 1
        invalidateRefreshing()
        // The pages still out belong to the window being left: they no longer count, nor hold up the next one.
        loadingOlderState.value = false
        loadingNewerState.value = false
        if (retried) failedJump = null else endFailedJump()
        endOwed = false
        missedArrivalSeq = null
        awaitedSeq = null
        triedWithoutRoom = false
        if (suppressReads) {
            readersPlace = null
            navigationLoadingState.value = true
            newerFailedState.value = false
            updateReadingActivity()
        }
        return navigationGeneration
    }

    private fun finishNavigation(generation: Int) {
        if (generation == navigationGeneration) {
            navigationLoadingState.value = false
            updateReadingActivity()
            refreshUnreadAbove()
            missedArrivalSeq = null
            readMissedEnd()
        }
    }

    private fun isCurrent(id: String, generation: Int): Boolean =
        generation == navigationGeneration && channel.value == id

    /** [sendRead]: what was read and not sent goes out, for the channel and the sign-in it was read in. */
    private fun clearNavigationState(sendRead: Boolean = false) {
        activeVisitId = null
        placeChanges += 1
        moderation.forget()
        navigationGeneration += 1
        rereads.coroutineContext.cancelChildren()
        rereadOwed = false
        invalidateRefreshing()
        navigationLoadingState.value = false
        windowState.value = null
        newBelowCountState.value = 0
        knownEndSeq = 0
        readerPositionSeq = 0
        countableAfterSeq = 0
        doubtRun()
        takenRun = null
        readersPlace = null
        firstUnreadSeqState.value = null
        dividerWaitsFrom = null
        jumpSeqState.value = null
        endFailedJump()
        missedArrivalSeq = null
        visibleSeqs.clear()
        firstVisibleSeq = null
        visitSeq = 0
        markAllPress = null
        markAllFailedAt = null
        missedEndAsked = null
        // The next visit, or the next user, starts from the state stored then.
        currentUnread = null
        lastReadSeq = null
        unreadAboveState.value = null
        readTracker?.dispose(sending = sendRead)
        readTracker = null
        trackerChannelId = null
        trackerSignIn = null
    }

    /**
     * The stored messages now on screen; rows that left cancel their one-second wait. [first] is the
     * oldest one even when the unread bar hides too much of it to be read: the bar counts from there.
     */
    fun noteVisibleSeqs(seqs: Collection<Long>, first: Long? = seqs.minOrNull()) {
        val next = if (navigationLoadingState.value) emptySet() else seqs.toSet()
        val nextFirst = first.takeUnless { navigationLoadingState.value }
        if (next != visibleSeqs || nextFirst != firstVisibleSeq) visibleMoves.value += 1
        firstVisibleSeq = nextFirst
        readersPlace = nextFirst?.let { SeqRange(it, maxOf(it, next.maxOrNull() ?: it)) }
        next.maxOrNull()?.let(::moveReaderTo)
        val removed = visibleSeqs - next
        val added = next - visibleSeqs
        visibleSeqs.removeAll(removed)
        visibleSeqs.addAll(added)
        endReachedJump()
        val tracker = ensureReadTracker()
        removed.forEach { seq -> tracker?.update(seq, onScreen = false) }
        added.forEach { seq -> tracker?.update(seq, onScreen = true) }
        refreshUnreadAbove()
        checkVisibleLater()
    }

    /** The app's foreground state. Time in the background never counts toward the second. */
    fun setReadingActive(active: Boolean) {
        if (readingActive == active) return
        readingActive = active
        // Only the return to the app ends the pause after a failed mark, not a closed dialog or a jump.
        if (active) retryVisibleReads()
        updateReadingActivity()
    }

    /** A dialog or sheet over the feed pauses reading just like the background does. */
    fun setFeedCovered(covered: Boolean) {
        if (feedCovered == covered) return
        feedCovered = covered
        updateReadingActivity()
    }

    private fun updateReadingActivity() {
        readTracker?.setActive(canRead())
        endReachedJump()
    }

    /** The rows on screen are really in front of the reader. */
    private fun canRead(): Boolean = readingActive && !feedCovered && !navigationLoadingState.value && !isClosed()

    /** Creates the per-visit contiguous tracker, pinned to the channel and the sign-in. */
    private fun ensureReadTracker(): ChannelReadTracker? {
        val id = channel.value ?: return null
        val signIn = tokens.session.value?.signIn ?: return null
        val current = readTracker
        if (current != null && trackerChannelId == id && trackerSignIn == signIn) return current
        current?.dispose(sending = false)
        val pinnedSend: suspend (Long) -> Unit = { seq ->
            // The mark belongs to this channel and sign-in, whatever is open when it goes out: the
            // last one of a visit may leave after the next channel has opened.
            if (!conversations.markRead(id, seq, signIn)) throw MarkNotTaken()
        }
        val tracker = ChannelReadTracker(
            active = canRead(),
            readThroughSeq = lastReadSeq,
            dwellPauseMs = READ_PAUSE_MS,
            sendPauseMs = SEND_PAUSE_MS,
            scope = viewModelScope,
            send = pinnedSend,
            onReadThrough = { refreshUnreadAbove() },
            exitSend = { seq -> applicationScope.launch { runCatching { pinnedSend(seq) } } },
            canRetry = ::canRetryMark,
        )
        readTracker = tracker
        trackerChannelId = id
        trackerSignIn = signIn
        // What is loaded and on screen already is not told again: a new visit may start on the same rows.
        tracker.notePassable(shownItems().filter { it.own || it.deleted }.mapNotNull { it.seq })
        visibleSeqs.forEach { tracker.update(it, onScreen = true) }
        return tracker
    }

    private fun updateReadState(state: ChannelUnread?) {
        currentUnread = state
        if (state == null) {
            lastReadSeq = null
            refreshUnreadAbove()
            return
        }
        val current = lastReadSeq
        if (current == null || state.lastReadSeq > current) lastReadSeq = state.lastReadSeq
        lastReadSeq?.let { ensureReadTracker()?.setReadThrough(it) }
        refreshUnreadAbove()
        readMissedEnd()
    }

    /**
     * Unread messages past the end of a feed that counts as live: their events were lost on a
     * connection that stayed up. Nothing on screen leads to them, so the newest page is read again:
     * once for what is known now, since a count that is too high must not ask for ever. Asked after
     * everything this depends on: the read state, the rows, the end of a navigation and of a read.
     */
    private fun readMissedEnd() {
        val id = channel.value ?: return
        val state = currentUnread ?: return
        val end = shownItems().mapNotNull { it.seq }.maxOrNull() ?: return
        // A live message is counted before its row is stored: that one is on its way.
        val arriving = (conversations.newestLiveForeign(id) ?: 0) > end
        if (state.unreadCount <= 0 || state.lastReadSeq < end || arriving || !showsLiveEnd() || navigationLoadingState.value) return
        val missed = end to state
        if (missedEndReading || missed == missedEndAsked) return
        missedEndReading = true
        val generation = navigationGeneration
        viewModelScope.launch {
            try {
                // Rows that Room has already are on their way to the screen, and ask again from there.
                val ahead = (messages.seqRange(id)?.last ?: 0) > end
                if (channel.value == id) {
                    // Some that came to the screen meanwhile found this look under way: their turn now.
                    val moved = shownItems().mapNotNull { it.seq }.maxOrNull() != end
                    if (ahead && !moved) return@launch
                    if (!ahead) lookPast(id, missed, generation)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Room could not say: the next of the moments above asks again.
                return@launch
            } finally {
                missedEndReading = false
            }
            readMissedEnd()
        }
    }

    private suspend fun lookPast(id: String, missed: Pair<Long, ChannelUnread>, generation: Int) {
        missedEndAsked = missed
        doubtRun()
        if (!fetchLatest(id) && isCurrent(id, generation)) noteSync(failed = true)
    }

    /** The rows of the open channel, never those of the one before it. */
    private fun shownItems(): List<FeedItem> =
        loadedItems?.takeIf { it.channelId == channel.value }?.items.orEmpty()

    private fun readPosition(state: ChannelUnread?): ChannelReadPosition? =
        state?.let { ChannelReadPosition(it.lastReadSeq, it.unreadCount, it.mentionCount) }

    /** Recomputes the exact-or-never-low unread-above count from loaded rows and the viewport. */
    private fun refreshUnreadAbove(feedItems: List<FeedItem> = shownItems()) {
        val rows = feedItems.mapNotNull { item -> item.seq?.let { SeqAuthorship(it, item.authorId) } }
        val unread = currentUnread
        val counter = UnreadAboveCounter(readPosition(unread), rows, currentUserId, liveReachesEnd = showsLiveEnd())
        val count = counter.count(firstVisibleSeq, readTracker?.readThrough)
        // What the failed press was about has been read since, here or on another device.
        val readThrough = maxOf(unread?.lastReadSeq ?: 0, readTracker?.readThrough ?: 0)
        if (unread?.unreadCount == 0 || markAllFailedAt.let { it != null && readThrough >= it }) markAllFailedAt = null
        unreadAboveState.value = if (count > 0 && unread != null && unread.unreadCount > 0) {
            UnreadAboveUi(count, failed = markAllFailedAt != null, marking = markAllPress != null)
        } else {
            null
        }
    }

    /** The shown rows reach the newest message the server has. */
    private fun showsLiveEnd(): Boolean = runIsCurrent && windowState.value?.joined != false

    /** The bar's first action: the first unread message itself, never a later loaded row. */
    fun jumpToFirstUnread() {
        val unread = readPosition(currentUnread) ?: return
        // What this visit has read counts before the server confirms it.
        val basis = unread.copy(lastReadSeq = maxOf(unread.lastReadSeq, readTracker?.readThrough ?: 0))
        val rows = shownItems().mapNotNull { item -> item.seq?.let { SeqAuthorship(it, item.authorId) } }
        val target = firstUnreadPosition(basis, rows, currentUserId) ?: return
        if (windowState.value != null && rows.any { it.seq == target }) {
            // The window on screen has it: the window stays, since Room's rows may start later.
            val generation = beginNavigation(suppressReads = true)
            jumpSeqState.value = target
            jumpTokenState.value += 1
            firstUnreadTokenState.value = jumpTokenState.value
            moveReaderTo(target)
            finishNavigation(generation)
        } else {
            startJump(target, retried = false, toFirstUnread = true, announced = true)
        }
    }

    /**
     * The bar's second action, for the channel as it was at the press: the mark never passes the
     * newest position proven to exist then, by this visit or by the server's own answer to the list.
     * The count on screen proves nothing, since it may be too high for a moment. Unless the feed is
     * at the live end, the newest message is asked for as well, only for the next press: the answer
     * may have messages that came after this one. "Try again" is a new press.
     */
    fun markAllRead() {
        val id = channel.value ?: return
        val signIn = tokens.session.value?.signIn ?: return
        if (unreadAboveState.value == null || markAllPress != null) return
        val end = maxOf(visitSeq, conversations.provenThrough(id), currentUnread?.lastReadSeq ?: 0)
        val press = Any()
        markAllPress = press
        markAllFailedAt = null
        refreshUnreadAbove()
        if (!runIsCurrent) viewModelScope.launch { learnEnd(id) }
        viewModelScope.launch {
            var ok = false
            var all: Boolean? = false
            try {
                ok = conversations.markRead(id, end, signIn)
                if (ok) all = null
                all = ok && (conversations.unreadCount(id) ?: 0) == 0
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The mark failed, or Room could not say after it what is left: then nobody is told more than that.
            } finally {
                // Whatever went wrong, the next press goes out. Not when another visit or account has begun.
                if (markAllPress === press) {
                    markAllPress = null
                    if (!ok) markAllFailedAt = end
                    refreshUnreadAbove()
                    markAllOutcomeState.value = MarkAllOutcome((markAllOutcomeState.value?.token ?: 0) + 1, ok, all)
                }
            }
        }
    }

    private fun retryVisibleReads() {
        readTracker?.retryFailed()
    }

    /**
     * What changed while the connection was down is not repeated: edits, deletions and settled files.
     * The rows of the open channel are read again: those of a detached window and Room's run, which the
     * reader sees otherwise or comes to from the window. Neither waits for the other, whose pages may fail.
     */
    private fun rereadChannelLater(id: String) {
        rereadOwed = offScreen || isClosed()
        if (rereadOwed) return
        detachedWindow()?.let { rereadWindowLater(id, it) }
        val removals = messages.removals(id)
        reread { key -> retrying { messages.seqRange(id) }?.let { rereadRows(id, it, removals, key) } }
    }

    private fun rereadWindowLater(id: String, shown: PresentedWindow) {
        val first = shown.window.firstSeq ?: return
        val last = shown.window.endSeq ?: return
        if (offScreen || isClosed()) {
            rereadOwed = true
            return
        }
        windowReread = shown.identity to reread { rereadRows(id, SeqRange(first, last), shown.removals, it, shown.identity) }
    }

    private fun doubtfulIn(identity: Any?): Set<Long> = detachedWindow()?.takeIf { it.identity === identity }?.doubtful.orEmpty()

    /** What was read until now may have changed unheard. */
    private fun noteConnectionChange() {
        connectionChanges += 1
        detachedWindow()?.let { windowState.value = it.doubted() }
    }

    private fun reread(block: suspend (key: Any) -> Unit): Job =
        rereads.launch {
            val key = Any()
            rereadsLeft.update { it + (key to null) }
            try {
                block(key)
            } finally {
                rereadsLeft.update { it - key }
            }
        }

    /** A screen shows the feed, after [open]. What it was not read again for meanwhile is read now. */
    fun noteShown() {
        screens += 1
        offScreen = false
        channel.value?.let { pinned?.open(it) }
        if (typingIn != channel.value) {
            leaveTyping()
            typingIn = channel.value?.also { typing?.open(it) }
        }
        channel.value?.let { saved?.open(it) }
        if (endOwed) jumpToLatest()
        if (rereadOwed && connection.value == ConnectionState.CONNECTED) channel.value?.let(::rereadChannelLater)
        checkVisibleLater()
    }

    private fun leaveTyping() {
        typingIn?.let { typing?.close(it) }
        typingIn = null
    }

    /** The reader left the channel, or the screen is made anew: only the next one asks for more. */
    fun noteHidden() {
        screens -= 1
        if (screens > 0) return
        offScreen = true
        channel.value?.let { pinned?.close(it) }
        leaveTyping()
        channel.value?.let { saved?.close(it) }
        drafts.flush()
        // The next screen says itself what it shows: a check of the rows on this one is not owed.
        if (rereadsLeft.value.isNotEmpty()) rereadOwed = true
        rereads.coroutineContext.cancelChildren()
    }

    /**
     * Tries again after a growing pause until [block] gives an answer: the server or Room may fail. A pause
     * ends early, but never before the shortest one, once the answer is not [wanted] any more.
     */
    private suspend fun <T> retrying(wanted: () -> Boolean = { true }, block: suspend () -> T): T {
        var pause = RealtimeSync.FIRST_SETTLE_PAUSE_MS
        while (true) {
            try {
                return block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                var left = pause
                do {
                    val step = minOf(left, RealtimeSync.FIRST_SETTLE_PAUSE_MS)
                    delay(step)
                    left -= step
                } while (left > 0 && wanted())
                pause = minOf(pause * 2, RealtimeSync.LONGEST_SETTLE_PAUSE_MS)
            }
        }
    }

    /**
     * Reads [range] again, a page at a time: first the page at the reader's place, then in turn the next one
     * below and above it, [REREAD_PAGES] at most. In a longer run the rows furthest from the reader stay as
     * they are. A page that fails is asked for again after a growing pause. It goes on as long as the rows
     * are in Room or in the detached window [identity], wherever the reader jumps in the channel. Only rows
     * that are here already change, and one missing from an answer stays: a deletion comes as a deleted copy.
     * Rows that something else has read meanwhile are passed over. A window whose join waits is read to its end.
     */
    private suspend fun rereadRows(id: String, range: SeqRange, removals: Int, key: Any, identity: Any? = null) {
        suspend fun held(): Boolean = isHeld(id, range, removals, identity)
        fun settled(seq: Long) = messages.unverifiedAt(id, listOf(seq)) == null && seq !in doubtfulIn(identity)
        fun mayRead(pages: Int) = pages < REREAD_PAGES || (doubtfulIn(identity).isNotEmpty() && detachedWindow()?.joinWaits == true)

        /** Null once nobody needs the rows any more. While [rows] keep failing, others need not wait for them. */
        suspend fun read(rows: SeqRange, request: suspend () -> WindowPage): WindowPage? = retrying {
            try {
                (if (held()) request().takeIf { storeReread(id, it, removals, held = ::held) } else null)
                    .also { rereadsLeft.update { it + (key to null) } }
            } catch (failure: Exception) {
                if (failure !is CancellationException) rereadsLeft.update { it + (key to rows) }
                throw failure
            }
        }

        val place = if (range.last - range.first < WINDOW_PAGE_LIMIT) {
            // One page has them all.
            (range.first + range.last + 1) / 2
        } else {
            (firstVisibleSeq ?: jumpSeqState.value ?: range.last).coerceIn(range.first, range.last)
        }
        val half = WINDOW_PAGE_LIMIT / 2
        val start = read(SeqRange(place - half, place + half - 1)) { messages.readWindowAround(id, place, WINDOW_PAGE_LIMIT) } ?: return
        var above = start.messages.firstOrNull()?.seq?.takeIf { start.hasMoreBefore } ?: range.first
        var below = start.messages.lastOrNull()?.seq?.takeIf { start.hasMoreAfter } ?: range.last
        var pages = 1
        while (mayRead(pages)) {
            // The rows on screen may have been read meanwhile, see [checkVisible].
            while (below < range.last && settled(below + 1)) below += 1
            while (above > range.first && settled(above - 1)) above -= 1
            if (below >= range.last && above <= range.first) break
            if (below < range.last) {
                val page = read(SeqRange(below + 1, below + WINDOW_PAGE_LIMIT)) { messages.readWindowAfter(id, below, WINDOW_PAGE_LIMIT) } ?: return
                below = page.messages.lastOrNull()?.seq ?: range.last
                pages += 1
            }
            if (mayRead(pages) && above > range.first) {
                val page = read(SeqRange(above - WINDOW_PAGE_LIMIT, above - 1)) { messages.readWindowBefore(id, above, WINDOW_PAGE_LIMIT) } ?: return
                above = page.messages.firstOrNull()?.seq ?: range.first
                pages += 1
            }
        }
        // A join that begins to wait from here on needs another re-read.
        if (windowReread?.first === identity) windowReread = null
        // Beyond the limit a file that has settled would stay "preparing": Room's rows have a repair of
        // their own, those of a window only this one.
        val left = detachedWindow()?.takeIf { it.identity === identity }?.window?.messages.orEmpty()
            .filter { row -> row.seq.let { it != null && it in range && (it < above || it > below) } }
        if (left.isNotEmpty()) {
            retrying { if (held()) storeReread(id, messages.readPendingAttachmentRows(id, left), removals, ::held) }
        }
    }

    /** The rows of [range] are still in Room or in the detached window [identity] of the open channel. */
    private suspend fun isHeld(id: String, range: SeqRange, removals: Int, identity: Any?): Boolean =
        channel.value == id && removals == messages.removals(id) &&
            ((identity != null && detachedWindow()?.identity === identity) ||
                messages.seqRange(id)?.let { it.first <= range.last && it.last >= range.first } == true)

    private fun onScreen(): Set<Long> = visibleSeqs + setOfNotNull(firstVisibleSeq)

    /**
     * Rows on screen that were stored before the connection came up, and that nothing has read since, may
     * have been edited or deleted unheard (UL-833): their page is read again, unless a check is under way,
     * which looks at what is on screen when its page has come.
     */
    private fun checkVisibleLater() {
        val id = channel.value ?: return
        if (offScreen || isClosed() || visibleCheck?.isActive == true || messages.unverifiedAt(id, onScreen()) == null) return
        visibleCheck = rereads.launch { checkVisible(id) }
    }

    /**
     * One page at a time, only where the reader has stopped, and in place like every re-read. A page that
     * fails is asked for again after a growing pause while its row is on screen; nothing is shown for it.
     */
    private suspend fun checkVisible(id: String) {
        while (true) {
            val moves = visibleMoves.value
            delay(VISIBLE_CHECK_PAUSE_MS)
            if (moves != visibleMoves.value) continue
            if (doubted) {
                // One lost event is made up for at once; if Room fails for each, a busy channel is no request loop.
                delay(doubtPause)
                doubtPause = (doubtPause * 2).coerceIn(RealtimeSync.FIRST_SETTLE_PAUSE_MS, RealtimeSync.LONGEST_SETTLE_PAUSE_MS)
                // The page read now is asked for after all that came during the pause.
                doubted = false
                if (moves != visibleMoves.value) continue
            }
            val seq = messages.unverifiedAt(id, onScreen()) ?: return
            // The reconnect's re-read starts at the reader's place, and what it has read is not asked for twice.
            // One that fails is waited for only by the rows it fails to get: it asks for those again itself.
            fun waits(left: Map<Any, SeqRange?>) = left.values.any { it == null || seq in it }
            if (waits(rereadsLeft.value)) {
                combine(rereadsLeft, visibleMoves) { left, now -> now != moves || !waits(left) }.first { it }
                continue
            }
            val removals = messages.removals(id)
            val identity = detachedWindow()?.identity
            suspend fun held(): Boolean = isHeld(id, SeqRange(seq, seq), removals, identity)
            val kept = retrying(wanted = { seq in onScreen() }) {
                when {
                    // Read by someone else, or gone from the screen: on to what is there now.
                    seq !in onScreen() || messages.unverifiedAt(id, listOf(seq)) == null -> true
                    !held() -> false
                    else -> storeReread(id, messages.readWindowAround(id, seq, WINDOW_PAGE_LIMIT), removals, asked = seq, held = ::held)
                }
            }
            // The rows have gone and the screen has not said so yet: it will, and that starts the next check.
            if (!kept && moves == visibleMoves.value) return
        }
    }

    /** The same for a whole page, which counts as checked from then on. */
    private suspend fun storeReread(id: String, page: WindowPage, removals: Int, asked: Long? = null, held: suspend () -> Boolean): Boolean {
        val stored = storeReread(id, page.messages, removals, held) { it.settledBy(page) }
        if (stored) messages.noteRead(id, page, removals, asked)
        return stored
    }

    /**
     * The window on screen has taken [page]. Room may hold older copies of the same rows while the two are
     * apart: they get the page as well, or it would not be true that its rows are checked.
     */
    private suspend fun noteWindowPage(id: String, page: WindowPage, removals: Int) {
        val place = page.place() ?: return
        try {
            val run = if (windowState.value?.joined == true) null else messages.seqRange(id)
            if (run != null && run.first <= place.last && run.last >= place.first) messages.storeReread(id, page.messages, removals)
            messages.noteRead(id, page, removals)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Room failed: the rows are only asked for once more than needed.
        }
    }

    /** Puts [rows] over the older copies in the detached window and in Room; false when nobody needs them. */
    private suspend fun storeReread(id: String, rows: List<MessageEntity>, removals: Int, held: suspend () -> Boolean, settle: (PresentedWindow) -> PresentedWindow = { it }): Boolean =
        joinMutex.withLock {
            if (!held()) return false
            messages.storeReread(id, rows, removals)
            // Read after Room's write, which a live change may have overtaken.
            detachedWindow()?.let { current ->
                val updated = rows.fold(current.window) { window, row -> window.replaceChanged(row, isRead = true) }
                val settled = settle(if (updated != current.window) current.copy(window = updated) else current)
                if (settled != current) windowState.value = settled
                if (settled.joinWaits && settled.doubtful.isEmpty()) joinShown(id)
            }
            true
        }

    /**
     * The page at [place] was asked for at [readAt], before the connection dropped or came back, so
     * the reconnect's re-read may not have seen its rows. Without a connection the next one reads them.
     */
    private fun rereadIfReadAcrossADrop(id: String, readAt: Int, place: SeqRange?) {
        if (readAt == connectionChanges || connection.value != ConnectionState.CONNECTED) return
        if (channel.value != id) {
            // Another channel is open by now: only the files, which nothing else would settle.
            viewModelScope.launch { messages.repairPendingAttachments(id) }
            return
        }
        if (place == null) return
        if (offScreen) {
            rereadOwed = true
            return
        }
        val window = detachedWindow()
        val removals = window?.removals ?: messages.removals(id)
        reread { rereadRows(id, place, removals, it, window?.identity) }
    }

    private fun WindowPage.place(): SeqRange? {
        return SeqRange(messages.firstOrNull()?.seq ?: return null, messages.last().seq ?: return null)
    }

    private fun detachedWindow(): PresentedWindow? = windowState.value?.takeUnless { it.joined }

    /** The page above the oldest shown message; one at a time, and only while there is more. */
    fun loadOlder() {
        val id = channel.value ?: return
        val presented = windowState.value
        if (loadingOlderState.value || refreshingState.value || !hasMoreBefore.value) return
        val generation = ++loadingOlderGeneration
        val navigation = navigationGeneration
        loadingOlderState.value = true
        viewModelScope.launch {
            try {
                if (presented == null || presented.joined) {
                    val readAt = connectionChanges
                    rereadIfReadAcrossADrop(id, readAt, messages.loadOlder(id))
                } else {
                    loadWindowOlder(id, presented.window, generation, navigation)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent(id, navigation) && loadingOlderGeneration == generation) noteSync(failed = true)
            } finally {
                if (loadingOlderGeneration == generation) loadingOlderState.value = false
            }
        }
    }

    private suspend fun loadWindowOlder(id: String, started: HistoryWindow, generation: Int, navigation: Int) {
        val first = started.firstSeq ?: return
        val removals = messages.removals(id)
        val readAt = connectionChanges
        windowReads += 1
        try {
            val page = messages.readWindowBefore(id, first, WINDOW_PAGE_LIMIT)
            joinMutex.withLock {
                if (!isCurrent(id, navigation) || loadingOlderGeneration != generation) return
                val rows = withLiveChanges(page.messages)
                val current = windowState.value?.takeIf { !it.joined && it.window.targetSeq == started.targetSeq }
                if (current != null) {
                    // A jump to the same message started over: its window does not touch this page.
                    if (current.window.firstSeq != first) return
                    windowState.value = current.copy(window = current.window.merged(rows).copy(hasMoreBefore = page.hasMoreBefore))
                        .with(page, late = readAt != connectionChanges)
                    // The page may have closed the gap between a window at the live end and Room's run.
                    joinShown(id)
                } else if (windowState.value == null || windowState.value?.joined == true) {
                    // A newer page joined the window to Room first; the older page belongs there then.
                    messages.joinWindow(id, rows, page.hasMoreBefore, removals)
                }
            }
            noteWindowPage(id, page, removals)
            rereadIfReadAcrossADrop(id, readAt, page.place())
        } finally {
            endWindowRead()
        }
    }

    /** The next page toward the end; false when refused, so a visible row can ask again. */
    fun loadNewer(): Boolean {
        val id = channel.value ?: return false
        val startedPresentation = windowState.value?.takeUnless { it.joined } ?: return false
        val window = startedPresentation.window
        if (loadingNewerState.value || refreshingState.value || !window.hasMoreAfter) return false
        val end = window.endSeq ?: return false
        val generation = ++loadingNewerGeneration
        val navigation = navigationGeneration
        loadingNewerState.value = true
        newerFailedState.value = false
        viewModelScope.launch {
            windowReads += 1
            val readAt = connectionChanges
            val removals = messages.removals(id)
            try {
                val page = messages.readWindowAfter(id, end, WINDOW_PAGE_LIMIT)
                joinMutex.withLock {
                    if (!isCurrent(id, navigation) || loadingNewerGeneration != generation) return@launch
                    val current = windowState.value?.takeIf { !it.joined && it.window.targetSeq == window.targetSeq } ?: return@launch
                    // A jump to the same message started over: its window does not touch this page.
                    if (current.window.endSeq != end) return@launch
                    val updated = current.window.merged(withLiveChanges(page.messages))
                    val hasMore = page.hasMoreAfter || (updated.highestArrivalSeq ?: 0) > (updated.endSeq ?: 0)
                    if (!hasMore) noteKnownEnd(updated.endSeq)
                    noteVisitSeq(updated.endSeq)
                    windowState.value = current.copy(window = updated.copy(hasMoreAfter = hasMore), endReadAt = readAt)
                        .with(page, late = readAt != connectionChanges)
                    joinShown(id)
                }
                noteWindowPage(id, page, removals)
                rereadIfReadAcrossADrop(id, readAt, page.place())
                // The join took a while: an error since then belongs to a newer navigation or page.
                if (!isCurrent(id, navigation) || loadingNewerGeneration != generation) return@launch
                newerFailedState.value = false
                if (syncErrorOf == SyncErrorOf.NEWER_PAGE) noteSync(failed = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent(id, navigation) && loadingNewerGeneration == generation) {
                    newerFailedState.value = true
                    if (!syncFailedState.value) noteSync(failed = true, of = SyncErrorOf.NEWER_PAGE)
                }
            } finally {
                endWindowRead()
                if (loadingNewerGeneration == generation) loadingNewerState.value = false
            }
        }
        return true
    }

    /** The list's end, [shownSeq], is on screen. A live message known but not shown yet still counts. */
    fun clearNewBelow(shownSeq: Long) {
        moveReaderTo(shownSeq)
    }

    private fun onLiveMessage(event: LiveMessage) {
        val id = channel.value ?: return
        if (!event.message.channelId.toString().equals(id, ignoreCase = true)) return
        when (event.kind) {
            LiveMessageKind.NEW -> {
                val seq = event.message.seq.toLongOrNull() ?: return
                noteKnownEnd(seq)
                // Also with a window on screen: the jump under way replaces it.
                if (navigationLoadingState.value) missedArrivalSeq = maxOf(seq, missedArrivalSeq ?: 0)
                val presented = windowState.value
                if (presented != null && !presented.joined) {
                    var updated = presented.window.noteArrival(seq)
                    if ((updated.highestArrivalSeq ?: 0) > (updated.endSeq ?: 0)) {
                        updated = updated.copy(hasMoreAfter = true)
                    }
                    windowState.value = presented.copy(window = updated)
                }
            }
            LiveMessageKind.UPDATED, LiveMessageKind.DELETED -> {
                val entity = messages.entityFromWire(event.message)
                // The row may be neither in Room nor in a window any more.
                editor.hear(entity)
                val id = entity.id
                if (windowReads > 0 && id != null && changesDuringReads[id]?.let { MessageRepository.isStaleCopy(it, entity) } != true) {
                    changesDuringReads[id] = entity
                }
                windowState.value?.takeUnless { it.joined }?.let { presented ->
                    windowState.value = presented.copy(window = presented.window.replaceChanged(entity))
                }
            }
        }
    }

    /** False when [field] cannot be sent (blank or too long), so the composer keeps it. */
    fun send(field: ComposerText): Boolean {
        val id = channel.value ?: return false
        val body = field.body
        if (archivedState.value) return false
        if (body.length > MESSAGE_BODY_MAX_LENGTH || (body.isBlank() && attachmentUploads?.of(id).isNullOrEmpty())) return false
        // Before the files are taken: a removal from here on stops the message.
        val pressed = messages.press(id)
        val files = if (attachmentUploads == null) emptyList() else attachmentUploads.take(id) ?: return false
        val navigation = navigationGeneration
        val signIn = tokens.session.value?.signIn
        val hasLeft = messages.left.value.any { it.equals(id, ignoreCase = true) }
        val left = leaves[id.lowercase()]
        val draft = drafts.claim(id)
        typing?.sent(id)
        writing {
            var queued = false
            try {
                queued = messages.send(id, body, files.mapNotNull { (it.state as? UploadState.Ready)?.attachment }, pressed, draft = draft) == SendResult.Queued
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Not stored: the text and the files go back.
            } finally {
                draft?.let { drafts.settle(it, stored = queued) }
                if (queued) attachmentUploads?.sent(id, files) else attachmentUploads?.giveBack(id, files)
            }
            if (queued) skippedUploadsState.value = null
            if (queued) messages.lostTexts.noteSentAgain(id, rootId = null, field.text)
            // Only back to the user who typed it: the refusal may come after a sign-out or the next sign-in.
            // And not after a leave, which took the draft: it would wait for whoever comes back.
            val isTheirs = tokens.session.value?.signIn == signIn && !hasLeft && leaves[id.lowercase()] == left
            if (!queued && body.isNotBlank() && isTheirs) composer(id).giveBack(field)
            // A jump or another channel opened meanwhile keeps the feed.
            if (queued && isCurrent(id, navigation)) returnToEnd()
        }
        return true
    }

    /**
     * What a system picker answered; what is past the limit of a message is left out and said so. The tap that
     * opened it has counted as writing ([noteDraft]), so closing it without a file does not.
     */
    fun attach(picked: List<Uri>) {
        val id = channel.value ?: return
        if (picked.isEmpty()) return
        if (markedChannel.value == id) return attachMarked(id, picked)
        // After process death the answer can be here before Room: it waits to learn whether the channel takes it.
        val signIn = tokens.session.value?.signIn
        viewModelScope.launch {
            markedChannel.first { it == id }
            if (tokens.session.value?.signIn == signIn) attachMarked(id, picked)
        }
    }

    private fun attachMarked(id: String, picked: List<Uri>) {
        if (archivedState.value) return
        messages.noteWriting(id)
        noteSkipped(attachmentUploads?.attach(id, picked.map { UploadSource.Picked(it) }) ?: 0)
    }

    /** Where the camera is to write a photo; null when there is no place for it. */
    fun newPhoto(): File? = attachmentUploads?.newPhoto()

    /** The camera is done with the file of [newPhoto]. */
    fun attachPhoto(path: String, taken: Boolean) {
        val id = channel.value ?: return
        if (taken) messages.noteWriting(id)
        noteSkipped(attachmentUploads?.attachPhoto(id, path, taken) ?: 0)
    }

    /** "Attach" was pressed while the message is full. */
    fun noteUploadsFull() {
        skippedToken += 1
        skippedUploadsState.value = SkippedUploads(skippedToken, 0)
    }

    private fun noteSkipped(count: Int) {
        skippedToken += 1
        skippedUploadsState.value = if (count > 0) SkippedUploads(skippedToken, count) else null
    }

    fun retryUpload(uploadId: String) {
        val id = channel.value ?: return
        if (archivedState.value) return
        messages.noteWriting(id)
        attachmentUploads?.retry(id, uploadId)
    }

    fun removeUpload(uploadId: String) {
        val id = channel.value ?: return
        messages.noteWriting(id)
        attachmentUploads?.remove(id, uploadId)
        skippedUploadsState.value = null
    }

    /** The user typed in the composer, or is about to pick a file for it: a leave asked for before is not about it (UL-938). */
    fun noteDraft() {
        if (archivedState.value) return
        channel.value?.let(messages::noteWriting)
    }

    /** [text] stays in memory only when there is no room for it, see [SavedTexts]; [content] is what of it the user wrote. */
    private fun saveText(key: String, content: Any?, text: String?) {
        // A send that outlived the model may still give its text back: it has no room to take.
        if (cleared) return
        if (text == null || content == null) {
            savedTexts.remove(this to key)
            savedState.remove<String>(key)
        } else {
            savedTexts.put(this to key, content, text.length) { fits -> if (fits) savedState[key] = text else savedState.remove<String>(key) }
        }
    }

    /** What the user sent must be stored even when the screen goes; in the order of the taps, as on the main thread. */
    private fun writing(write: suspend () -> Unit) {
        applicationScope.launch(Dispatchers.Main.immediate) { write() }
    }

    /** The reader's own message is stored: it, and not a message they were on the way to, is their place now. */
    private fun returnToEnd() {
        endFailedJump()
        // The list goes to the end of the stored rows at once, also when the newest page cannot be read.
        if (windowState.value == null) ownSendTokenState.value += 1
        // A jump still loading, the reader's own or a repeated one, must not take them away again.
        if (windowState.value == null && !navigationLoadingState.value) return
        // Without a screen nothing new is read: the reader may have left for good.
        if (offScreen) endOwed = true else jumpToLatest()
    }

    fun retry(item: FeedItem) {
        // The item may be older than the mark.
        if (archivedState.value || !item.canRetry) return
        channel.value?.let(messages::noteWriting)
        writing {
            try {
                messages.retry(item.authorId, item.clientMsgId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Room failed: the message still says "not sent".
            }
        }
    }

    /** Puts [emoji] on the message, or takes it back if the reader has it (UL-602). */
    fun react(item: FeedItem, emoji: String) {
        // The item may be older than what the channel takes now.
        if (!item.canReact || !takesReactionsState.value || item.id == null || item.seq == null) return
        reactions?.toggle((channel.value ?: return).lowercase(), item.id, item.seq, item.reactions.takeIf { item.knowsReactions }, emoji)
    }

    /** Pins the message for everybody in the channel, or takes the pin away (UL-604). */
    fun setPinned(item: FeedItem, on: Boolean) {
        if (item.canPin) setPinned(item.id ?: return, on)
    }

    fun setPinned(messageId: String, on: Boolean) {
        val id = channel.value ?: return
        // The row may be older than what the channel takes now.
        if (!archivedState.value) pinned?.run { if (on) pin(id, messageId) else unpin(id, messageId) }
    }

    /** Keeps the message among the reader's saved ones, or removes it from them (UL-606). */
    fun setSaved(item: FeedItem, on: Boolean) {
        if (item.canSave && !archivedState.value) saved?.set(channel.value ?: return, item.id ?: return, on)
    }

    /** The reader opened the list of pinned messages, or asks for it again. */
    fun reloadPins() {
        channel.value?.let { pinned?.reload(it) }
    }

    fun startEdit(item: FeedItem) {
        if (!archivedState.value) editor.start(channel.value ?: return, item, item.seq)
    }

    fun setEditText(field: ComposerText) = editor.setText(field)

    fun cancelEdit() = editor.cancel()

    /** See [MessageEditor.save]. */
    fun saveEdit(field: ComposerText, reviewed: Int? = null): Boolean = !archivedState.value && editor.save(field, reviewed)

    fun readLatestText() = editor.readLatest()

    fun sendEditAsNew(field: ComposerText): Boolean =
        (!archivedState.value && editor.sendAsNew(field)).also { if (it) channel.value?.let { id -> typing?.sent(id) } }

    /** The messages of the open channel, from Room or from the window on screen. */
    private inner class ChannelEdits : EditTarget {
        override fun noteWriting(edit: MessageEdit) = messages.noteWriting(edit.channelId)

        override fun noteSave(edit: MessageEdit, save: LostText.Save?) = messages.noteSave(edit.authorId, edit.clientMsgId, save)

        override fun noteNotSaved(edit: MessageEdit, save: LostText.Save) = messages.lostTexts.refuse(LostTexts.editKey(edit.authorId, edit.clientMsgId), save)

        override fun noteHeard(copy: MessageEntity) = messages.lostTexts.hear(copy.authorId, copy.clientMsgId, copy.body, copy.version)

        override suspend fun update(edit: MessageEdit, body: String): ChangeResult {
            val inWindow = windowEntity(edit.key) ?: return messages.edit(edit.authorId, edit.clientMsgId, body, edit.message)
            val removals = messages.removals(inWindow.channelId)
            return completeWindowChange(messages.editWindow(inWindow, body, edit.version), removals)
        }

        override suspend fun confirmed(edit: MessageEdit): MessageEntity = messages.confirmedCopy(shown(edit))

        override fun shown(edit: MessageEdit): MessageEntity = windowEntity(edit.key) ?: edit.message

        override suspend fun read(edit: MessageEdit): EditTarget.Latest? {
            val removals = messages.removals(edit.channelId)
            val copy = messages.readMessage(edit.message) ?: return null
            return EditTarget.Latest(copy) { takeWindowAnswer(copy, removals) }
        }

        override fun sendNew(edit: MessageEdit, new: NewMessage, done: (stored: Boolean) -> Boolean) {
            val pressed = messages.press(edit.channelId)
            val navigation = navigationGeneration
            writing {
                val queued = try {
                    messages.send(edit.channelId, new.text, pressed = pressed, clientMsgId = new.clientMsgId) == SendResult.Queued
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    false
                }
                if (done(queued) && queued && isCurrent(edit.channelId, navigation)) returnToEnd()
            }
        }
    }

    /** The saved copy of the edit, for a process that ends. */
    private fun saveEditText(edit: MessageEdit?) {
        val signIn = tokens.session.value?.signInId
        saveText(SAVED_EDIT, edit?.let { it.text to it.picks }, if (edit == null || signIn == null) null else Json.encodeToString(SavedEdit.serializer(), SavedEdit(signIn, edit)))
    }

    /**
     * Takes back the edit that the last view model of this channel had, for the same sign-in and author
     * only: the saved state may outlive a sign-out that happened while this channel was not open.
     */
    private suspend fun restoreEdit(userId: String) {
        if (editing.value != null) return
        val saved = savedState.get<String>(SAVED_EDIT)?.let {
            try {
                Json.decodeFromString(SavedEdit.serializer(), it)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        val signIn = tokens.session.value?.signInId
        if (saved == null || saved.signIn != signIn || !saved.edit.authorId.equals(userId, ignoreCase = true)) return editor.close()
        val opened = editor.tokens
        // The process may have ended after the send queue had stored the new message.
        val stored = try {
            saved.edit.newMessage?.let { messages.isStored(saved.edit.authorId, it.clientMsgId) } == true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Not known: sent again it is still stored once.
            false
        }
        // Reading that took a while: another edit may have been opened, and closed, or the sign-in changed.
        if (editor.tokens != opened || tokens.session.value?.signInId != signIn) return
        editor.restore((if (stored) saved.edit.afterNewMessage() else saved.edit) ?: return editor.close())
    }

    fun delete(item: FeedItem) {
        if (!item.canDelete || (archivedState.value && item.status != MessageStatus.FAILED)) return
        // Its text is not saved yet: the edit has to end first.
        if (editing.value?.key == item.key) return
        val byModerator = !item.own
        if (byModerator && !moderation.held.value) {
            // The right went while the menu or the question was open. Another person did not ask.
            if (tokens.session.value?.signIn == visitSignIn) noticeState.value = FeedNotice.FORBIDDEN
            return
        }
        channel.value?.let(messages::noteWriting)
        // In an archived channel only what never went out is discarded, whatever it has become since.
        val localOnly = archivedState.value
        val inWindow = if (localOnly) null else windowEntity(item.key)
        val asked = place()
        val visit = activeVisitId
        changes.launch {
            var result: ChangeResult = ChangeResult.Unavailable
            try {
                if (inWindow != null) {
                    val removals = messages.removals(inWindow.channelId)
                    val answer = messages.deleteWindow(inWindow, byModerator)
                    result = answer.withoutCopy()
                    completeWindowChange(answer, removals)
                } else if (byModerator) {
                    result = messages.deleteAsModerator(item.authorId, item.clientMsgId)
                } else {
                    result = messages.delete(item.authorId, item.clientMsgId, localOnly)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // An answer that could not be read, or Room failed. What the server said before that stays.
            }
            if (asked != place()) return@launch
            if (byModerator && result == ChangeResult.Forbidden) {
                // The next visit has asked about the right itself.
                if (visit != activeVisitId) return@launch
                messages.noteModerationRefused(channel.value ?: return@launch)
            }
            report(result)
        }
    }

    /** Where the reader is: what was asked for in another place is not reported here. */
    private fun place() = Triple(channel.value, channel.value?.let(messages::removals), placeChanges)

    /** For [moderation]: null when it is not known, also while another workspace than the channel's is shown. */
    private suspend fun readModeration(): Boolean? {
        val id = channel.value ?: return null
        val removals = messages.removals(id)
        val moderates = conversations.moderates(slug.filterNotNull().first(), id)
        return if (removals == messages.removals(id)) moderates else false
    }

    /** [key] is that of [FeedItem.key]. */
    private fun windowEntity(key: String): MessageEntity? =
        windowState.value?.takeUnless { it.joined }?.window?.messages?.firstOrNull { "${it.authorId}:${it.clientMsgId}" == key }

    private suspend fun completeWindowChange(result: WindowChangeResult, removals: Int): ChangeResult {
        val answer = when (result) {
            is WindowChangeResult.Done -> result.message
            is WindowChangeResult.Conflict -> result.current
            else -> null
        }
        if (answer != null) takeWindowAnswer(answer, removals)
        return result.withoutCopy()
    }

    private suspend fun takeWindowAnswer(answer: MessageEntity, removals: Int) {
        joinMutex.withLock {
            windowState.value = windowState.value?.let { presented ->
                presented.copy(window = presented.window.replaceChanged(answer))
            }
            messages.storeWindowAnswer(answer, removals)
        }
    }

    fun consumeNotice() {
        noticeState.value = null
    }

    private fun report(result: ChangeResult) {
        // Whoever reads the notice now did not ask.
        if (result == ChangeResult.SignInEnded) return
        noticeState.value = result.notice()
    }

    private var cleared = false

    override fun onCleared() {
        cleared = true
        leaveTyping()
        savedTexts.remove(this to SAVED_EDIT)
        drafts.flush()
        readTracker?.dispose(sending = true)
        readTracker = null
        super.onCleared()
    }

    companion object {
        internal const val READ_PAUSE_MS = 1_000L
        internal const val SEND_PAUSE_MS = 500L
        internal const val WINDOW_PAGE_LIMIT = 100
        internal const val SAVED_EDIT = "edit"

        /** As on the web: the line is one line. */
        internal const val REPLIERS_SHOWN = 3

        /** After that long in a closed channel a notice is of the past. */
        private const val NOTICE_AGE_MS = 10_000L

        /** Between two tries to read the names after Room failed. */
        internal const val NAMES_PAUSE_MS = 5_000L

        /** Between two tries to observe something, such as the edited message, after Room failed. */
        internal const val EDITED_COPY_PAUSE_MS = 5_000L

        /** Unanswered saves an edit remembers; one forgotten is only worded as a text from elsewhere. */
        internal const val SENT_KEPT = 10

        /** Pages that one re-read asks for at most: a long run must not be read whole on every reconnect. */
        internal const val REREAD_PAGES = 10

        /** The rows on screen stay this long before their page is asked for: a fling asks for nothing on its way. */
        internal const val VISIBLE_CHECK_PAUSE_MS = 300L

        /**
         * A refusal of a read mark stays one: no access, no channel, a sign-in that is over. So does an answer
         * that cannot be read. An outage, a full queue or a timeout passes, a 401 whose session is still here, and a 403 or 404 that is not the api's.
         */
        private fun canRetryMark(error: Exception): Boolean = when (error) {
            is HttpException -> error.code() >= 500 || error.code() in setOf(401, 408, 429) || isBareRefusal(error.code(), error.peekCode())
            else -> error is IOException
        }

        /** [text] is the body the server gets. With files it may be empty, but Send waits until every one of them is uploaded. */
        fun canSend(text: String, uploads: List<UploadItem> = emptyList()) =
            (text.isNotBlank() || uploads.isNotEmpty()) && text.length <= MESSAGE_BODY_MAX_LENGTH &&
                uploads.all { it.state is UploadState.Ready && !it.sending }

        private fun MessageEntity.toItem(authors: Map<String, String>, reader: Reader, reactions: List<Reaction>, reacts: Boolean, knowsReactions: Boolean, thread: ThreadSummary?, isPinned: Boolean, isSaved: Boolean?, tasks: List<MessageTask>, isSettled: Boolean) = FeedItem(
            authorId = authorId,
            clientMsgId = clientMsgId,
            authorName = authors[authorId],
            body = body,
            createdAt = createdAt,
            edited = editedAt != null,
            deleted = deleted,
            deletedByModerator = deletedByModerator,
            status = status,
            seq = seq,
            own = reader.id != null && authorId == reader.id,
            attachments = attachments(),
            filesInvalid = hasInvalidFiles(),
            id = id,
            version = version,
            canModerate = reader.moderates && reader.id != null && authorId != reader.id,
            archived = reader.archived,
            reactions = reactions,
            knowsReactions = knowsReactions,
            canReact = reacts && status == MessageStatus.SENT && !deleted && seq != null,
            thread = thread?.let { FeedThread(it.replyCount, it.lastReplyAt, it.repliers.take(REPLIERS_SHOWN).map(authors::get)) },
            pinned = isPinned && !deleted,
            saved = isSaved,
            tasks = tasks,
            forwarded = forwarded(),
            isSettled = isSettled,
        )
    }
}
