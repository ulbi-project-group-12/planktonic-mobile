package app.mobile.ui.feed

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.chats.ChannelClosure
import app.mobile.chats.LostText
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MentionPeople
import app.mobile.chats.MessageRepository
import app.mobile.chats.OpenThread
import app.mobile.chats.ThreadFailure
import app.mobile.chats.ThreadReply
import app.mobile.chats.ThreadRepository
import app.mobile.chats.ThreadState
import app.mobile.chats.TypingRepository
import app.mobile.data.Clock
import app.mobile.data.local.MessageAttachment
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.attachments
import app.mobile.data.local.forwarded
import app.mobile.files.AttachmentDownloadState
import app.mobile.files.AttachmentDownloader
import app.mobile.files.AttachmentLinkState
import app.mobile.files.FileLinkRepository
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.Realtime
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What the thread's screen shows; [root] is null while it is loading and after a [failure]. */
data class ThreadUi(
    val root: FeedItem? = null,
    val replies: List<FeedItem> = emptyList(),
    /** The user's own past the pages loaded, then those the server has not confirmed (UL-989). */
    val written: List<FeedItem> = emptyList(),
    /** Deleted ones too, and those not loaded yet. */
    val replyCount: Int = 0,
    val hasMore: Boolean = false,
    val loadingMore: Boolean = false,
    val moreFailed: Boolean = false,
    val failure: ThreadFailure? = null,
    val following: Boolean = false,
    /** New replies below a reader who is not at the end. */
    val newCount: Int = 0,
    val memberNames: Map<String, String> = emptyMap(),
    val readerId: String? = null,
    /** The open edit of an own reply. */
    val editing: MessageEdit? = null,
    val notice: FeedNotice? = null,
    /** The channel is archived: nothing is written. */
    val archived: Boolean = false,
    /** Whom an `@` offers. */
    val mentionable: MentionPeople? = null,
    /** Unless it is open, nothing else is here (UL-1055). */
    val closure: ChannelClosure = ChannelClosure.OPEN,
    /** Sent here, and gone with the channel. */
    val lost: List<LostText> = emptyList(),
    /** Something written in the closed thread is kept. */
    val keepsText: Boolean = false,
)

/**
 * One thread on screen (UL-600). The thread itself is an [OpenThread], which ends when the last screen of it goes; a
 * rotation keeps it. What the user writes in it is a [ThreadComposer], which outlives both.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ThreadViewModel @Inject constructor(
    private val threads: ThreadRepository,
    private val messages: MessageRepository,
    workspaces: WorkspaceRepository,
    private val realtime: Realtime,
    private val composers: ThreadComposers,
    private val conversations: ConversationRepository,
    clock: Clock,
    private val fileLinks: FileLinkRepository? = null,
    private val attachmentDownloader: AttachmentDownloader? = null,
    private val typing: TypingRepository? = null,
) : ViewModel() {
    val connection: StateFlow<ConnectionState> = realtime.state
    val attachmentLinkStates: StateFlow<Map<String, AttachmentLinkState>> = fileLinks?.states ?: MutableStateFlow(emptyMap())
    val attachmentDownloadStates: StateFlow<Map<String, AttachmentDownloadState>> = attachmentDownloader?.states ?: MutableStateFlow(emptyMap())

    private val open = MutableStateFlow<OpenThread?>(null)
    private val follow = MutableStateFlow(ThreadFollow())

    private val composerState = MutableStateFlow<ThreadComposer?>(null)

    /** What is written in the open thread; null without one. */
    val composer: StateFlow<ThreadComposer?> = composerState.asStateFlow()

    /** Screens that show it: during a change of the layout the next one may come before the last one goes. */
    private var screens = 0

    private val slug = workspaces.current.map { it?.slug }.distinctUntilChanged()

    /** By user id in lower case; the last ones when Room fails, but never those of another account. */
    private val names = messages.signInChanges.flatMapLatest {
        slug.flatMapLatest { it?.let(messages::observeMemberNames) ?: flowOf(emptyMap()) }
            .map { all -> all.mapKeys { it.key.lowercase() } }
            .retryWhen { failure, _ ->
                if (failure !is CancellationException) delay(FeedViewModel.NAMES_PAUSE_MS)
                failure !is CancellationException
            }
            .onStart { emit(emptyMap()) }
    }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val readerId = messages.observeReader().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val archived = MutableStateFlow(false)
    private val moderation = ModerationRight(viewModelScope, ::readModeration)
    private val roster = MentionRoster(viewModelScope, clock::elapsedRealtime) {
        open.value?.let { conversations.mentionable(slug.filterNotNull().first(), it.channelId) }
    }
    private val mentionable = combine(roster.people, readerId) { found, me ->
        if (found == null || me == null) null else found.copy(people = found.people.filterNot { it.userId.equals(me, ignoreCase = true) })
    }

    /** What of the [composer] and of the user's rights the screen shows. */
    private data class Writing(
        val written: ThreadWritten = ThreadWritten(), val editing: MessageEdit? = null,
        val archived: Boolean = false, val moderates: Boolean = false, val mentionable: MentionPeople? = null,
    )

    private val writing = composerState.flatMapLatest { composer ->
        if (composer == null) flowOf(Writing()) else combine(composer.written, composer.editing, archived, moderation.held, mentionable, ::Writing)
    }

    private val state = open.flatMapLatest { it?.state ?: flowOf(ThreadState()) }

    /** The root as its feed shows it: with the user's own change of it, and its files settled. */
    private val root = combine(state.map { it.root }.distinctUntilChanged(), messages.ownChanges, messages.fileSettlements) { root, own, settlements ->
        root?.let { messages.withFileSettlements(own.over(it), settlements) }
    }

    private data class Reader(val id: String?, val names: Map<String, String>, val closure: ChannelClosure, val lost: List<LostText>)

    private val closure = open.flatMapLatest { thread ->
        thread?.let { messages.closedChannels.observe(it.channelId, conversations.observeLost(it.channelId)) } ?: flowOf(ChannelClosure.OPEN)
    }

    private val lost = combine(open, messages.lostTexts.of(messages.signInChanges)) { thread, all -> all.value.orEmpty().filter { thread != null && it.rootId.equals(thread.rootId, ignoreCase = true) } }

    fun closeLost(keys: List<String>) = messages.lostTexts.close(keys)

    val ui: StateFlow<ThreadUi> = combine(state, root, follow, combine(readerId, names, closure, lost, ::Reader), writing) { state, root, follow, who, writing ->
        val (reader, names, closure, lost) = who
        if (closure != ChannelClosure.OPEN) return@combine ThreadUi(closure = closure, lost = lost, keepsText = writing.written.unsent.isNotEmpty() || writing.editing != null)
        fun List<ThreadReply>.shown() = map { writing.written.changes[it.id].over(it).toItem(names, reader, writing.moderates, writing.archived) }
        val replies = state.replies.shown()
        val ahead = state.ahead.shown()
        // The server's copy may be here a moment before its row goes.
        val stored = (replies + ahead).mapTo(mutableSetOf()) { it.key }
        ThreadUi(
            // Never one of the two without the other.
            root = root?.takeIf { state.root != null }?.toItem(names, reader),
            replies = replies,
            written = if (state.root == null) emptyList() else ahead + writing.written.unsent.map { it.toItem(names, writing.archived) }.filterNot { it.key in stored },
            replyCount = maxOf(state.newestKnown, state.loadedThrough),
            hasMore = state.hasMore,
            loadingMore = state.loadingMore,
            moreFailed = state.moreFailed,
            failure = state.failure,
            following = follow.following,
            newCount = follow.newCount(state.replies + state.ahead, state.newestKnown, reader),
            memberNames = names,
            readerId = reader,
            editing = writing.editing,
            notice = writing.written.notice,
            archived = writing.archived,
            mentionable = writing.mentionable,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, ThreadUi())

    init {
        viewModelScope.launch {
            state.collect { state ->
                follow.update { if (state.root == null) ThreadFollow() else it.shown(state.loadedThrough, state.newestKnown) }
            }
        }
        viewModelScope.launch {
            var watched: String? = null
            slug.filterNotNull().collect { current ->
                // What was asked for in another workspace is not for this one.
                if (watched != null && watched != current) open.value?.let { start(it.channelId, it.rootId) }
                watched = current
            }
        }
        viewModelScope.launch {
            // A row that goes keeps the last word, as in the feed.
            open.flatMapLatest { it?.let { thread -> conversations.observeListed(thread.channelId) } ?: flowOf(null) }.collect { if (it != null) archived.value = it.archived }
        }
        viewModelScope.launch {
            open.filterNotNull().map { it.channelId }.distinctUntilChanged().flatMapLatest { merge(conversations.observeLosses(it), messages.observeRemovals(it)) }.collect { roster.forget() }
        }
        viewModelScope.launch {
            conversations.storedLists.collect { listed -> if (listed.any { it.equals(open.value?.channelId, ignoreCase = true) }) moderation.ask() }
        }
        viewModelScope.launch {
            // Not asked for while it is closed.
            var last: Pair<String?, Boolean> = null to false
            combine(open, messages.closedChannels.ids) { thread, _ -> thread?.channelId to (thread != null && thread.channelId in messages.closedChannels) }.distinctUntilChanged().collect { now ->
                val opens = last == now.first to true && !now.second
                last = now
                if (now.second) moderation.forget() else if (opens) moderation.ask()
            }
        }
        viewModelScope.launch {
            messages.moderationRefusals.filter { it.equals(open.value?.channelId, ignoreCase = true) }.collect {
                moderation.forget()
                moderation.ask()
            }
        }
    }

    /** For [moderation]: null when it is not known. */
    private suspend fun readModeration(): Boolean? {
        val id = open.value?.channelId ?: return null
        val removals = messages.removals(id)
        val moderates = conversations.moderates(slug.filterNotNull().first(), id)
        return if (removals == messages.removals(id)) moderates else false
    }

    fun noteShown(channelId: String, rootId: String) {
        screens += 1
        if (open.value == null) start(channelId, rootId)
    }

    /** [keeps]: another screen of the same visit follows, as in a rotation. */
    fun noteHidden(keeps: Boolean) {
        screens -= 1
        if (screens == 0 && !keeps) end()
    }

    private fun start(channelId: String, rootId: String) {
        end()
        open.value = threads.open(channelId, rootId) ?: return
        typing?.open(channelId)
        // Opened first: what is written of the thread stays when only its screen begins anew.
        composerState.value = composers.open(channelId, rootId)?.also { it.names = { names.value } }
        moderation.ask()
    }

    private fun end() {
        moderation.forget()
        roster.forget()
        archived.value = false
        composerState.value?.let(composers::close)
        composerState.value = null
        open.value?.let {
            threads.close(it)
            typing?.close(it.channelId)
        }
        open.value = null
    }

    /** "Try again" of a channel that is not open; the thread is read when it opens. */
    fun retryAccess() {
        open.value?.let { messages.closedChannels.retry(it.channelId) }
    }

    fun reload() {
        open.value?.reload()
    }

    fun loadMore() {
        follow.update { it.stay() }
        open.value?.loadMore()
    }

    fun goToEnd() {
        follow.update { it.goToEnd() }
        open.value?.loadToEnd()
        noteSeen()
    }

    // What the user writes (UL-989). The row or the question may be older than the archive.

    /** False when [field] cannot be sent, so that it stays. */
    fun send(field: ComposerText): Boolean {
        if (archived.value || composer.value?.send(field) != true) return false
        noteSent()
        follow.update { it.goToEnd() }
        return true
    }

    fun retry(item: FeedItem) {
        if (item.canRetry) composer.value?.retry(item.clientMsgId)
    }

    fun startEdit(item: FeedItem) {
        val now = open.value ?: return
        if (!archived.value) composer.value?.editor?.start(now.channelId, item, threadSeq(item))
    }

    fun setEditText(field: ComposerText) {
        composer.value?.editor?.setText(field)
    }

    fun saveEdit(field: ComposerText, reviewed: Int? = null): Boolean = !archived.value && composer.value?.editor?.save(field, reviewed) == true

    fun readLatestText() {
        composer.value?.editor?.readLatest()
    }

    fun sendEditAsNew(field: ComposerText) {
        if (archived.value || composer.value?.editor?.sendAsNew(field) != true) return
        noteSent()
        follow.update { it.goToEnd() }
    }

    private fun noteSent() {
        open.value?.let { typing?.sent(it.channelId) }
    }

    /** The user's own input made the draft longer: the channel is told, as on the web (UL-987). */
    fun noteTyped() {
        val composer = composer.value ?: return
        if (composer.editing.value == null) typing?.tell(composer.channelId, realtime)
    }

    fun cancelEdit() {
        composer.value?.editor?.cancel()
    }

    fun delete(item: FeedItem) {
        val composer = composer.value ?: return
        // Only what is not sent goes from here alone, whatever it has become since.
        if (item.status == MessageStatus.FAILED) return composer.discard(item.clientMsgId)
        if (archived.value || !item.canDelete || item.id == null) return
        val byModerator = !item.own
        // The right went while the menu or the question was open.
        if (byModerator && !moderation.held.value) return composer.noteForbidden()
        composer.delete(item.id, threadSeq(item), byModerator)
    }

    private fun threadSeq(item: FeedItem): Long? = item.id?.let { open.value?.state?.value?.reply(it) }?.threadSeq?.toLong()

    fun noteDraft() {
        if (!archived.value) composer.value?.noteDraft()
    }

    fun askMentionable() {
        if (!archived.value) roster.ask()
    }

    fun consumeNotice() {
        composer.value?.consumeNotice()
    }

    /** Where the list is, see [ThreadFollow.moved]. Its end is the thread's end only when everything is loaded. */
    fun noteMoved(atEnd: Boolean, back: Boolean) {
        val now = open.value?.state?.value ?: return
        follow.update { it.moved(atEnd && !now.hasMore, back) }
        noteSeen()
    }

    private fun noteSeen() {
        val now = open.value?.state?.value?.takeIf { it.root != null } ?: return
        follow.update { it.shown(now.loadedThrough, now.newestKnown) }
    }

    fun requestAttachmentLink(fileId: String) {
        fileLinks?.request(fileId)
    }

    fun refreshAttachmentLink(fileId: String) {
        fileLinks?.request(fileId, force = true)
    }

    fun downloadAttachment(attachment: MessageAttachment) {
        attachmentDownloader?.download(attachment.fileId, attachment.name, attachment.mime)
    }

    override fun onCleared() {
        end()
        super.onCleared()
    }

    private companion object {
        fun MessageEntity.toItem(names: Map<String, String>, reader: String?) = FeedItem(
            authorId = authorId, clientMsgId = clientMsgId, authorName = names[authorId.lowercase()], body = body, createdAt = createdAt,
            edited = editedAt != null, deleted = deleted, deletedByModerator = deletedByModerator, status = MessageStatus.SENT, seq = seq,
            own = authorId.equals(reader, ignoreCase = true), attachments = attachments(), id = id, version = version, forwarded = forwarded(),
        )

        /** Without a `seq`: it has none in the channel. */
        fun ThreadReply.toItem(names: Map<String, String>, reader: String?, moderates: Boolean, archived: Boolean) = FeedItem(
            authorId = authorId, clientMsgId = clientMsgId, authorName = names[authorId.lowercase()], body = body, createdAt = createdAt,
            edited = edited, deleted = deleted, deletedByModerator = deletedByModerator, status = MessageStatus.SENT, seq = null,
            own = authorId.equals(reader, ignoreCase = true), id = id, version = version,
            canModerate = moderates && reader != null && !authorId.equals(reader, ignoreCase = true), archived = archived,
        )

        fun UnsentReply.toItem(names: Map<String, String>, archived: Boolean) = FeedItem(
            authorId = authorId, clientMsgId = clientMsgId, authorName = names[authorId.lowercase()], body = body, createdAt = createdAt,
            edited = false, deleted = false, deletedByModerator = false, status = status, seq = null, own = true, isFinal = isFinal, archived = archived,
        )
    }
}
