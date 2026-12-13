package app.mobile.ui.feed

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.chats.ChangeResult
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MessageRepository
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.Realtime
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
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
    /** Written by the signed-in user. */
    val own: Boolean = false,
) {
    /** Stable across the local copy and the server's: (author, clientMsgId). */
    val key: String get() = "$authorId:$clientMsgId"

    /** The menu's edit (UL-519): the user's own message, on the server, not deleted. */
    val canEdit: Boolean get() = own && status == MessageStatus.SENT && !deleted

    /** Delete also takes back a message that never went out. */
    val canDelete: Boolean get() = own && !deleted && status != MessageStatus.PENDING
}

/** Why the last edit or delete did not go through (UL-519); shown once, then cleared. */
enum class FeedNotice { EDIT_CONFLICT, FORBIDDEN, GONE, OFFLINE, UNAVAILABLE }

/**
 * A channel's feed (UL-517), one view model per open channel ([open]). Messages come from Room; the
 * newest page is read on open and when the app returns, older ones as the user scrolls up, and live
 * ones arrive through the realtime connection (UL-518).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class FeedViewModel @Inject constructor(
    private val messages: MessageRepository,
    workspaces: WorkspaceRepository,
    realtime: Realtime,
) : ViewModel() {
    /** The live connection (UL-518): new messages arrive through it while CONNECTED. */
    val connection: StateFlow<ConnectionState> = realtime.state

    private val channel = MutableStateFlow<String?>(null)
    private val slug = workspaces.current.map { it?.slug }.distinctUntilChanged()

    private val names = slug.flatMapLatest { current -> current?.let(messages::observeMemberNames) ?: flowOf(emptyMap()) }

    /** Oldest first; null until Room answers. */
    val items: StateFlow<List<FeedItem>?> = channel
        .flatMapLatest { id ->
            if (id == null) {
                flowOf(null)
            } else {
                combine(messages.observe(id), names, messages.observeCurrentUserId()) { rows, authors, me ->
                    rows.map { it.toItem(authors, me) }
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val hasMoreBefore: StateFlow<Boolean> = channel
        .flatMapLatest { id -> id?.let(messages::observeHasMoreBefore) ?: flowOf(false) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val refreshingState = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = refreshingState.asStateFlow()

    private val loadingOlderState = MutableStateFlow(false)
    val loadingOlder: StateFlow<Boolean> = loadingOlderState.asStateFlow()

    private val syncFailedState = MutableStateFlow(false)

    /** The last read failed: what shows is what was stored. */
    val syncFailed: StateFlow<Boolean> = syncFailedState.asStateFlow()

    private val editingState = MutableStateFlow<FeedItem?>(null)

    /** The message being edited in the composer, or null. */
    val editing: StateFlow<FeedItem?> = editingState.asStateFlow()

    private val noticeState = MutableStateFlow<FeedNotice?>(null)
    val notice: StateFlow<FeedNotice?> = noticeState.asStateFlow()

    init {
        // Author names follow the workspace; a failure keeps the stored ones.
        viewModelScope.launch {
            slug.filterNotNull().collectLatest { current ->
                try {
                    messages.refreshMembers(current)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
        }
    }

    fun open(channelId: String) {
        if (channel.value == channelId) return
        channel.value = channelId
        refresh()
    }

    fun refresh() {
        val id = channel.value ?: return
        if (refreshingState.value) return
        refreshingState.value = true
        viewModelScope.launch {
            try {
                messages.refreshLatest(id)
                syncFailedState.value = false
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                syncFailedState.value = true
            } finally {
                refreshingState.value = false
            }
        }
    }

    /** The page above the oldest shown message; one at a time, and only while there is more. */
    fun loadOlder() {
        val id = channel.value ?: return
        if (loadingOlderState.value || refreshingState.value || !hasMoreBefore.value) return
        loadingOlderState.value = true
        viewModelScope.launch {
            try {
                messages.loadOlder(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                syncFailedState.value = true
            } finally {
                loadingOlderState.value = false
            }
        }
    }

    /** False when [text] cannot be sent (blank or too long), so the composer keeps it. */
    fun send(text: String): Boolean {
        val id = channel.value ?: return false
        if (!canSend(text)) return false
        viewModelScope.launch { messages.send(id, text) }
        return true
    }

    fun retry(item: FeedItem) {
        viewModelScope.launch { messages.retry(item.authorId, item.clientMsgId) }
    }

    fun startEdit(item: FeedItem) {
        if (item.canEdit) editingState.value = item
    }

    fun cancelEdit() {
        editingState.value = null
    }

    /** False when [text] cannot be saved (blank or too long), so the composer keeps it. */
    fun saveEdit(text: String): Boolean {
        val item = editingState.value ?: return false
        if (!canSend(text)) return false
        editingState.value = null
        viewModelScope.launch { report(messages.edit(item.authorId, item.clientMsgId, text)) }
        return true
    }

    fun delete(item: FeedItem) {
        if (!item.canDelete) return
        if (editingState.value?.key == item.key) editingState.value = null
        viewModelScope.launch { report(messages.delete(item.authorId, item.clientMsgId)) }
    }

    fun consumeNotice() {
        noticeState.value = null
    }

    private fun report(result: ChangeResult) {
        noticeState.value = when (result) {
            ChangeResult.Done, ChangeResult.Invalid -> null
            ChangeResult.Conflict -> FeedNotice.EDIT_CONFLICT
            ChangeResult.Forbidden -> FeedNotice.FORBIDDEN
            ChangeResult.Gone -> FeedNotice.GONE
            ChangeResult.Offline -> FeedNotice.OFFLINE
            ChangeResult.Unavailable -> FeedNotice.UNAVAILABLE
        }
    }

    companion object {
        fun canSend(text: String) = text.isNotBlank() && text.length <= MESSAGE_BODY_MAX_LENGTH

        private fun MessageEntity.toItem(authors: Map<String, String>, me: String?) = FeedItem(
            authorId = authorId,
            clientMsgId = clientMsgId,
            authorName = authors[authorId],
            body = body,
            createdAt = createdAt,
            edited = editedAt != null,
            deleted = deleted,
            deletedByModerator = deletedByModerator,
            status = status,
            own = me != null && authorId == me,
        )
    }
}
