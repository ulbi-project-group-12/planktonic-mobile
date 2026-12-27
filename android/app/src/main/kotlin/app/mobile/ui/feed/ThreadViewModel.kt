package app.mobile.ui.feed

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.chats.MessageRepository
import app.mobile.chats.OpenThread
import app.mobile.chats.ThreadFailure
import app.mobile.chats.ThreadReply
import app.mobile.chats.ThreadRepository
import app.mobile.chats.ThreadState
import app.mobile.data.local.MessageAttachment
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.attachments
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
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

/** What the thread's screen shows; [root] is null while it is loading and after a [failure]. */
data class ThreadUi(
    val root: FeedItem? = null,
    val replies: List<FeedItem> = emptyList(),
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
)

/**
 * One thread on screen (UL-600). The thread itself is an [OpenThread], which ends when the last screen of it goes; a
 * rotation keeps it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class ThreadViewModel @Inject constructor(
    private val threads: ThreadRepository,
    private val messages: MessageRepository,
    workspaces: WorkspaceRepository,
    realtime: Realtime,
    private val fileLinks: FileLinkRepository? = null,
    private val attachmentDownloader: AttachmentDownloader? = null,
) : ViewModel() {
    val connection: StateFlow<ConnectionState> = realtime.state
    val attachmentLinkStates: StateFlow<Map<String, AttachmentLinkState>> = fileLinks?.states ?: MutableStateFlow(emptyMap())
    val attachmentDownloadStates: StateFlow<Map<String, AttachmentDownloadState>> = attachmentDownloader?.states ?: MutableStateFlow(emptyMap())

    private val open = MutableStateFlow<OpenThread?>(null)
    private val follow = MutableStateFlow(ThreadFollow())

    /** Screens that show it: during a change of the layout the next one may come before the last one goes. */
    private var screens = 0

    private val slug = workspaces.current.map { it?.slug }.distinctUntilChanged()

    /** By user id in lower case; the last ones when Room fails. */
    private val names = slug.flatMapLatest { it?.let(messages::observeMemberNames) ?: flowOf(emptyMap()) }
        .map { all -> all.mapKeys { it.key.lowercase() } }
        .retryWhen { failure, _ ->
            if (failure !is CancellationException) delay(FeedViewModel.NAMES_PAUSE_MS)
            failure !is CancellationException
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, emptyMap())

    private val readerId = messages.observeCurrentUserId().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private val state = open.flatMapLatest { it?.state ?: flowOf(ThreadState()) }

    /** The root as its feed shows it: with the user's own change of it, and its files settled. */
    private val root = combine(state.map { it.root }.distinctUntilChanged(), messages.ownChanges, messages.fileSettlements) { root, own, settlements ->
        root?.let { messages.withFileSettlements(own.over(it), settlements) }
    }

    val ui: StateFlow<ThreadUi> = combine(state, root, follow, names, readerId) { state, root, follow, names, reader ->
        ThreadUi(
            // Never one of the two without the other.
            root = root?.takeIf { state.root != null }?.toItem(names, reader),
            replies = state.replies.map { it.toItem(names, reader) },
            replyCount = maxOf(state.newestKnown, state.loadedThrough),
            hasMore = state.hasMore,
            loadingMore = state.loadingMore,
            moreFailed = state.moreFailed,
            failure = state.failure,
            following = follow.following,
            newCount = follow.newCount(state.replies, state.newestKnown, reader),
            memberNames = names,
            readerId = reader,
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
        open.value = threads.open(channelId, rootId)
    }

    private fun end() {
        open.value?.let(threads::close)
        open.value = null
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
            own = authorId.equals(reader, ignoreCase = true), attachments = attachments(), id = id, version = version,
        )

        /** Without a `seq`: it has none in the channel. */
        fun ThreadReply.toItem(names: Map<String, String>, reader: String?) = FeedItem(
            authorId = authorId, clientMsgId = clientMsgId, authorName = names[authorId.lowercase()], body = body, createdAt = createdAt,
            edited = edited, deleted = deleted, deletedByModerator = deletedByModerator, status = MessageStatus.SENT, seq = null,
            own = authorId.equals(reader, ignoreCase = true), id = id, version = version,
        )
    }
}
