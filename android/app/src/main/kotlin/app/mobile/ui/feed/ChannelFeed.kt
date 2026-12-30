package app.mobile.ui.feed

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableIntState
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.layout
import androidx.compose.foundation.focusable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mobile.R
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MentionPeople
import app.mobile.chats.SeqAuthorship
import app.mobile.chats.newDividerSeq
import app.mobile.chats.qualifiesForReading
import app.mobile.chats.unreadBarLimit
import app.mobile.chats.ChannelClosure
import app.mobile.chats.LostText
import app.mobile.data.local.ForwardedOriginal
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.MessageTask
import app.mobile.ui.markdown.MarkdownFormat
import app.mobile.ui.tasks.MessageTasks
import app.mobile.files.AttachmentDownloadState
import app.mobile.files.AttachmentLinkState
import app.mobile.files.UploadItem
import app.mobile.realtime.ConnectionState
import app.mobile.ui.markdown.Markdown
import app.mobile.ui.markdown.MentionNames
import app.mobile.ui.realtime.ConnectionBanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.UUID

/** What the feed shows; [items] is oldest first, null while loading for the first time. */
data class FeedUi(
    val items: List<FeedItem>?,
    val hasMoreBefore: Boolean = false,
    val loadingOlder: Boolean = false,
    val refreshing: Boolean = false,
    val syncFailed: Boolean = false,
    val connection: ConnectionState = ConnectionState.CONNECTED,
    /** The edit of an own message, open in the composer (UL-519, UL-872). */
    val editing: MessageEdit? = null,
    val notice: FeedNotice? = null,
    val hasMoreAfter: Boolean = false,
    val loadingNewer: Boolean = false,
    val newerFailed: Boolean = false,
    val firstUnreadSeq: Long? = null,
    val jumpSeq: Long? = null,
    val jumpToken: Int = 0,
    val ownSendToken: Int = 0,
    val newBelowCount: Int = 0,
    val unreadAbove: UnreadAboveUi? = null,
    val navigationLoading: Boolean = false,
    val windowActive: Boolean = false,
    /** The view-model lifetime; process death starts a new one. */
    val restorationId: String = "",
    /** The [jumpToken] that leads to the first unread message because the reader asked for it. */
    val firstUnreadToken: Int = 0,
    val markAllOutcome: MarkAllOutcome? = null,
    val attachmentLinks: Map<String, AttachmentLinkState> = emptyMap(),
    val attachmentDownloads: Map<String, AttachmentDownloadState> = emptyMap(),
    /** The files attached in the composer (UL-615). */
    val uploads: List<UploadItem> = emptyList(),
    val skippedUploads: SkippedUploads? = null,
    /** The channel is archived (UL-834). */
    val archived: Boolean = false,
    /** Whom an `@` offers (UL-596), and what the mentions of the feed are shown with. */
    val mentionable: MentionPeople? = null,
    val memberNames: Map<String, String> = emptyMap(),
    val readerId: String? = null,
    /** Unless it is open, nothing of the channel shows (UL-1055). */
    val closure: ChannelClosure = ChannelClosure.OPEN,
    /** "Try again" of the closed channel is out. */
    val asking: Boolean = false,
    /** Told in the closed channel. */
    val lost: List<LostText> = emptyList(),
    /** Something unsent, attached or edited is kept in the closed channel. */
    val keepsText: Boolean = false,
)

/** What the user can do to their own messages (UL-519), and a moderator to others' (UL-613: [onDelete]). */
data class MessageActions(
    /** The notice of what went with the channel is read (UL-1055). */
    val onCloseLost: (keys: List<String>) -> Unit = {},
    val onEdit: (FeedItem) -> Unit = {},
    val onDelete: (FeedItem) -> Unit = {},
    /** Puts an emoji on a message, or takes it back (UL-602). */
    val onReact: (FeedItem, String) -> Unit = { _, _ -> },
    /** Opens the thread of a message (UL-600); null where there is no place for one. */
    val onOpenThread: ((FeedItem) -> Unit)? = null,
    /** "Reply in thread" on a message without replies; null hides it. */
    val onStartThread: ((FeedItem) -> Unit)? = null,
    /** Pins a message, or takes the pin away (UL-604); null where there are no pins. */
    val onPin: ((FeedItem, Boolean) -> Unit)? = null,
    /** Saves a message for the reader, or removes it (UL-606); null where that is not offered. */
    val onSave: ((FeedItem, Boolean) -> Unit)? = null,
    /** "Create task" from a message, and opening one that was made from it (UL-643); null where there are no tasks. */
    val onMakeTask: ((FeedItem) -> Unit)? = null,
    val onOpenTask: ((MessageTask) -> Unit)? = null,
    /** "Forward" of a message, and the way to the original of a forwarded one (UL-608); null where that is not offered. */
    val onForward: ((FeedItem) -> Unit)? = null,
    val onOpenOriginal: ((ForwardedOriginal) -> Unit)? = null,
    val onSaveEdit: (ComposerText) -> Boolean = { false },
    val onEditText: (ComposerText) -> Unit = {},
    /** Over the newer version that the conflict shows. */
    val onSaveEditOver: (ComposerText, Int) -> Unit = { _, _ -> },
    val onReadLatestText: () -> Unit = {},
    val onSendEditAsNew: (ComposerText) -> Unit = {},
    val onCancelEdit: () -> Unit = {},
    val onDismissNotice: () -> Unit = {},
    /** Something was typed that is not an edit. */
    val onDraft: () -> Unit = {},
    /** The user's own input made the draft longer, see [isTyping]: others may hear of it (UL-987). */
    val onTyped: () -> Unit = {},
    /** An `@` is being typed. */
    val onMention: () -> Unit = {},
    /** Whether an edit is open, when the composer appears and on each change. */
    val onEditOpen: (Boolean) -> Unit = {},
)

/** The feed of [channelId] wired to its [FeedViewModel]. [onOpenThread] shows the thread under a message. */
@Composable
fun ChannelFeedRoute(
    channelId: String,
    onOpenThread: ((rootId: String) -> Unit)? = null,
    onMakeTask: ((FeedItem) -> Unit)? = null,
    onOpenTask: ((MessageTask) -> Unit)? = null,
    onForward: ((FeedItem) -> Unit)? = null,
    onOpenOriginal: ((ForwardedOriginal) -> Unit)? = null,
) {
    val viewModel: FeedViewModel = viewModel(key = "feed:$channelId")
    // Restored across rotation, new when this destination is entered again.
    val visitId = rememberSaveable(channelId) { UUID.randomUUID().toString() }
    // Taken once: not again by a rotation or on the way back.
    val requests = LocalOpenRequests.current
    // Back in the foreground: read what arrived meanwhile. The first start is the open above.
    var started by remember { mutableStateOf(false) }
    LifecycleStartEffect(viewModel) {
        viewModel.setReadingActive(true)
        if (started) viewModel.resume() else started = true
        onStopOrDispose { viewModel.setReadingActive(false) }
    }
    // The view model outlives the visit. In the background the connection itself ends.
    DisposableEffect(viewModel, visitId) {
        viewModel.open(channelId, visitId, requests?.take(channelId))
        viewModel.noteShown()
        onDispose { viewModel.noteHidden() }
    }
    // Asked for while the channel is open.
    LaunchedEffect(requests?.waiting) { requests?.take(channelId)?.let(viewModel::jumpTo) }
    val items by viewModel.items.collectAsStateWithLifecycle()
    val closure by viewModel.closure.collectAsStateWithLifecycle()
    val asking by viewModel.asking.collectAsStateWithLifecycle()
    val lost by viewModel.lostTexts.collectAsStateWithLifecycle()
    val keepsText by viewModel.keepsText.collectAsStateWithLifecycle()
    val hasMore by viewModel.hasMoreBefore.collectAsStateWithLifecycle()
    val loadingOlder by viewModel.loadingOlder.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val syncFailed by viewModel.syncFailed.collectAsStateWithLifecycle()
    val connection by viewModel.connection.collectAsStateWithLifecycle()
    val editing by viewModel.editing.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val hasMoreAfter by viewModel.hasMoreAfter.collectAsStateWithLifecycle()
    val loadingNewer by viewModel.loadingNewer.collectAsStateWithLifecycle()
    val newerFailed by viewModel.newerFailed.collectAsStateWithLifecycle()
    val firstUnreadSeq by viewModel.firstUnreadSeq.collectAsStateWithLifecycle()
    val jumpSeq by viewModel.jumpSeq.collectAsStateWithLifecycle()
    val jumpToken by viewModel.jumpToken.collectAsStateWithLifecycle()
    val ownSendToken by viewModel.ownSendToken.collectAsStateWithLifecycle()
    val newBelowCount by viewModel.newBelowCount.collectAsStateWithLifecycle()
    val unreadAbove by viewModel.unreadAbove.collectAsStateWithLifecycle()
    val firstUnreadToken by viewModel.firstUnreadToken.collectAsStateWithLifecycle()
    val markAllOutcome by viewModel.markAllOutcome.collectAsStateWithLifecycle()
    val navigationLoading by viewModel.navigationLoading.collectAsStateWithLifecycle()
    val windowActive by viewModel.windowActive.collectAsStateWithLifecycle()
    val attachmentLinks by viewModel.attachmentLinkStates.collectAsStateWithLifecycle()
    val attachmentDownloads by viewModel.attachmentDownloadStates.collectAsStateWithLifecycle()
    val uploads by viewModel.uploads.collectAsStateWithLifecycle()
    val archived by viewModel.archived.collectAsStateWithLifecycle()
    val mentionable by viewModel.mentionable.collectAsStateWithLifecycle()
    val memberNames by viewModel.memberNames.collectAsStateWithLifecycle()
    val readerId by viewModel.readerId.collectAsStateWithLifecycle()
    val drafts = LocalComposerDrafts.current
    val skippedUploads by viewModel.skippedUploads.collectAsStateWithLifecycle()
    ChannelFeed(
        FeedUi(
            items, hasMore, loadingOlder, refreshing, syncFailed, connection, editing, notice,
            hasMoreAfter, loadingNewer, newerFailed, firstUnreadSeq, jumpSeq, jumpToken,
            ownSendToken, newBelowCount, unreadAbove, navigationLoading, windowActive, viewModel.restorationId,
            firstUnreadToken, markAllOutcome,
            attachmentLinks = attachmentLinks,
            attachmentDownloads = attachmentDownloads,
            uploads = uploads,
            skippedUploads = skippedUploads,
            archived = archived,
            mentionable = mentionable,
            memberNames = memberNames,
            readerId = readerId,
            closure = closure,
            asking = asking,
            lost = lost.orEmpty(),
            keepsText = keepsText == true,
        ),
        onLoadOlder = viewModel::loadOlder,
        onLoadNewer = viewModel::loadNewer,
        onJumpToLatest = viewModel::jumpToLatest,
        onClearNewBelow = viewModel::clearNewBelow,
        onRefresh = viewModel::refresh,
        onSend = viewModel::send,
        onRetry = viewModel::retry,
        onVisibleSeqs = viewModel::noteVisibleSeqs,
        onJumpToFirstUnread = viewModel::jumpToFirstUnread,
        onMarkAllRead = viewModel::markAllRead,
        onFeedCovered = viewModel::setFeedCovered,
        actions = MessageActions(
            onEdit = viewModel::startEdit,
            onDelete = viewModel::delete,
            onReact = viewModel::react,
            onOpenThread = onOpenThread?.let { open -> { item -> item.id?.let(open) } },
            onStartThread = onOpenThread?.let { open -> { item -> item.id?.let(open) } },
            onPin = viewModel::setPinned,
            onSave = viewModel::setSaved,
            onMakeTask = onMakeTask,
            onOpenTask = onOpenTask,
            onForward = onForward,
            onOpenOriginal = onOpenOriginal,
            onSaveEdit = { viewModel.saveEdit(it) },
            onEditText = viewModel::setEditText,
            onSaveEditOver = { field, version -> viewModel.saveEdit(field, version) },
            onReadLatestText = viewModel::readLatestText,
            onSendEditAsNew = { viewModel.sendEditAsNew(it) },
            onCancelEdit = viewModel::cancelEdit,
            onCloseLost = viewModel::closeLost,
            onDismissNotice = viewModel::consumeNotice,
            onDraft = viewModel::noteDraft,
            onTyped = viewModel::noteTyped,
            onMention = viewModel::askMentionable,
            onEditOpen = { open -> drafts?.noteEdit(channelId, open, viewModel.restorationId) },
        ),
        attachmentActions = AttachmentActions(
            requestLink = viewModel::requestAttachmentLink,
            refreshLink = viewModel::refreshAttachmentLink,
            download = viewModel::downloadAttachment,
        ),
        uploadActions = UploadActions(
            opening = viewModel::noteDraft,
            attach = viewModel::attach,
            newPhoto = viewModel::newPhoto,
            attachPhoto = viewModel::attachPhoto,
            full = viewModel::noteUploadsFull,
            retry = viewModel::retryUpload,
            remove = viewModel::removeUpload,
        ),
        composer = viewModel.composer(channelId),
        typing = remember(viewModel) { TypingOnScreen(viewModel.typists, viewModel::typistsToSpeak) },
    )
}

@Composable
fun ChannelFeed(
    state: FeedUi,
    onLoadOlder: () -> Unit,
    onRefresh: () -> Unit,
    onSend: (ComposerText) -> Boolean,
    onRetry: (FeedItem) -> Unit,
    modifier: Modifier = Modifier,
    onLoadNewer: () -> Boolean = { false },
    onJumpToLatest: () -> Unit = {},
    onClearNewBelow: (Long) -> Unit = {},
    onVisibleSeqs: (seen: Set<Long>, first: Long?) -> Unit = { _, _ -> },
    onJumpToFirstUnread: () -> Unit = {},
    onMarkAllRead: () -> Unit = {},
    onFeedCovered: (Boolean) -> Unit = {},
    actions: MessageActions = MessageActions(),
    attachmentActions: AttachmentActions = AttachmentActions(),
    uploadActions: UploadActions = UploadActions(),
    composer: ComposerState = remember { ComposerState() },
    typing: TypingOnScreen? = null,
) {
    // Out of the list, which goes while the channel is closed: the reader comes back to the same place. Any other time
    // without rows makes both anew.
    var listVisit by remember { mutableIntStateOf(0) }
    val place = rememberFeedPlace(state.restorationId, listVisit)
    val isClosed = state.closure != ChannelClosure.OPEN
    SideEffect {
        if (isClosed) {
            if (!place.isKept) place.saveAnchor()
            place.isKept = true
        } else if (state.items == null && !place.isKept) {
            if (place.isUsed) listVisit += 1
        }
    }
    val unknownName = stringResource(R.string.feed_unknown_author)
    val mentions = remember(state.memberNames, state.readerId, unknownName) { MentionNames(state.memberNames, state.readerId, unknownName) }
    val fieldFocus = remember { FocusRequester() }
    var deleting by remember { mutableStateOf<FeedItem?>(null) }
    // The message whose picker is open, by its key: the sheet goes with the right to react or the message itself.
    var reactingKey by remember { mutableStateOf<String?>(null) }
    val reacting = reactingKey?.let { key -> state.items?.firstOrNull { it.key == key && it.canReact } }
    LaunchedEffect(reacting == null) { if (reacting == null) reactingKey = null }
    // The viewer is outside the lazy rows: arrivals do not recompose it away, and these two
    // strings are what rotation restores. The row's disappearance closes it again.
    var openedImageMessageKey by rememberSaveable { mutableStateOf<String?>(null) }
    var openedImageFileId by rememberSaveable { mutableStateOf<String?>(null) }
    // One opening of the viewer. What it saved may stay unclaimed when the process ends with it open,
    // because the feed comes back without messages first; the next opening must not take that over.
    var openedImageVisit by rememberSaveable { mutableStateOf("") }
    if (isClosed) {
        SideEffect {
            deleting = null
            reactingKey = null
            openedImageMessageKey = null
            openedImageFileId = null
        }
        Column(modifier.fillMaxSize()) {
            ConnectionBanner(state.connection)
            val keepsText = state.keepsText || state.editing != null || composer.draft.text.isNotBlank()
            ClosedChannel(state.closure, isTrying = state.asking || state.refreshing || state.navigationLoading, keepsText = keepsText, onRetry = onRefresh, lost = state.lost, onCloseLost = actions.onCloseLost)
        }
        return
    }
    val field = rememberComposerField(composer, state.editing, state.mentionable, state.archived)
    // A dialog or a sheet, of this screen or another one, takes the window's focus. The web asks for
    // the page's focus too. Leaving the composition uncovers: nothing else would.
    val covered = deleting != null || reacting != null || !LocalWindowInfo.current.isWindowFocused
    val currentOnFeedCovered by rememberUpdatedState(onFeedCovered)
    DisposableEffect(covered) {
        currentOnFeedCovered(covered)
        onDispose { if (covered) currentOnFeedCovered(false) }
    }
    // A question asked before the channel was archived has no answer any more.
    LaunchedEffect(state.archived) { if (state.archived && deleting?.status != MessageStatus.FAILED) deleting = null }
    deleting?.let { item ->
        // The names may still be loading: one that comes while the question is open shows in it.
        val author = (state.items?.firstOrNull { it.key == item.key } ?: item).authorName
        DeleteQuestion(item, author, onDelete = actions.onDelete, onDismiss = { deleting = null })
    }
    reacting?.let { item ->
        ReactionPickerSheet(
            item,
            onPick = { emoji ->
                reactingKey = null
                actions.onReact(item, emoji)
            },
            onDismiss = { reactingKey = null },
        )
    }
    Column(modifier.fillMaxSize()) {
        ConnectionBanner(state.connection)
        if (state.syncFailed) {
            Row(
                Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    stringResource(R.string.feed_sync_failed),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onRefresh, enabled = !state.refreshing) { Text(stringResource(R.string.action_retry)) }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.fillMaxSize().closesOnTouch(field.suggestions.isNotEmpty(), field::close)) {
                val items = state.items
                when {
                    items == null -> CircularProgressIndicator(Modifier.align(Alignment.Center))
                    items.isEmpty() && !state.hasMoreBefore -> Text(
                        stringResource(R.string.feed_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.align(Alignment.Center).padding(24.dp),
                    )
                    else -> MessageList(
                        items, state, place, onLoadOlder, onLoadNewer, onJumpToLatest, onClearNewBelow, onRetry, onVisibleSeqs,
                        onJumpToFirstUnread, onMarkAllRead,
                        onEdit = actions.onEdit,
                        onDelete = { deleting = it },
                        onReact = actions.onReact,
                        onAddReaction = { reactingKey = it.key },
                        onOpenThread = actions.onOpenThread,
                        onStartThread = actions.onStartThread,
                        onPin = actions.onPin,
                        onSave = actions.onSave,
                        onMakeTask = actions.onMakeTask,
                        onOpenTask = actions.onOpenTask,
                        onForward = actions.onForward,
                        onOpenOriginal = actions.onOpenOriginal,
                        attachmentActions = attachmentActions,
                        onOpenImage = { item, fileId ->
                            openedImageMessageKey = item.key
                            openedImageFileId = fileId
                            openedImageVisit = UUID.randomUUID().toString()
                        },
                        composing = { field.focus.onField },
                        mentions = mentions,
                    )
                }
            }
            MentionSuggestions(
                field,
                onPick = { person ->
                    changeField(field, field.text.picked(person), state.editing != null, actions)
                    // A keyboard or a screen reader may have moved the focus to the list, which is gone now.
                    fieldFocus.requestFocus()
                },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        state.notice?.let { NoticeRow(it, actions.onDismissNotice) }
        if (typing != null) TypingLine(typing, speaks = !covered)
        Composer(field, composer, onSend, state, actions, uploadActions, mentions, fieldFocus)
    }

    val openedMessage = openedImageMessageKey?.let { key -> state.items?.firstOrNull { it.key == key } }
    val openedImages = openedMessage
        ?.takeIf { !it.deleted && it.status == MessageStatus.SENT }
        ?.attachments
        ?.filter { it.isImagePreview && it.status == "READY" }
        .orEmpty()
    val openedIndex = openedImages.indexOfFirst { it.fileId.equals(openedImageFileId, ignoreCase = true) }
    if (openedImageMessageKey != null && (openedMessage == null || openedMessage.deleted || openedIndex < 0)) {
        SideEffect {
            openedImageMessageKey = null
            openedImageFileId = null
        }
    } else if (openedMessage != null && openedIndex >= 0) {
        key(openedImageVisit) {
            ImageViewerDialog(
                images = openedImages,
                initialPage = openedIndex,
                linkStates = state.attachmentLinks,
                downloadStates = state.attachmentDownloads,
                actions = attachmentActions,
                onClose = {
                    openedImageMessageKey = null
                    openedImageFileId = null
                },
            )
        }
    }
}

/** Before a message or a reply is deleted. */
@Composable
internal fun DeleteQuestion(item: FeedItem, author: String?, onDelete: (FeedItem) -> Unit, onDismiss: () -> Unit) {
    val name = author ?: stringResource(R.string.feed_delete_others_unknown)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(if (item.own) R.string.feed_delete_title else R.string.feed_delete_others_title)) },
        text = { Text(if (item.own) stringResource(R.string.feed_delete_body) else stringResource(R.string.feed_delete_others_body, name)) },
        confirmButton = {
            TextButton(onClick = {
                onDismiss()
                onDelete(item)
            }) { Text(stringResource(R.string.feed_action_delete), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
internal fun NoticeRow(notice: FeedNotice, onDismiss: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(noticeText(notice)),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
    }
}

/**
 * The rows the reader can see, by the web's rule (use-mark-read.ts): at least half of the row, or of
 * the list for a row taller than it. `visibleItemsInfo` alone also has rows that only touch the
 * content padding, such as a message that arrived below the edge.
 */
private fun LazyListLayoutInfo.seenItems(
    dividerKey: String?,
    dividerHeight: Int,
    threadLines: Map<String, Int>,
    line: Int,
    coveredEnd: Int = 0,
): List<LazyListItemInfo> {
    // Offsets start after the padding before the content; the padding after it does not count either.
    val bottom = viewportEndOffset - afterContentPadding
    return visibleItemsInfo.filter { item ->
        // The divider stands above its message in the same row, at the far end of the reversed list.
        val size = if (item.key == dividerKey) item.size - dividerHeight else item.size
        // The line of its thread stands below it: whoever sees only that has not seen the message.
        val start = item.offset + (threadLines[item.key] ?: 0)
        qualifiesForReading(start, item.offset + size, 0, bottom, coveredEnd, line)
    }
}

private data class VisibleFeedState(
    val seen: Set<Long>,
    /** The oldest row on screen, the unread bar left aside. */
    val firstSeq: Long?,
    val endVisible: Boolean,
    val newestSeq: Long?,
    val newestOwn: Boolean,
    /** The newest message the server has confirmed; unsent ones may stand below it. */
    val newestConfirmedSeq: Long?,
    val newerVisible: Boolean,
    val navigationLoading: Boolean,
    val hasMoreAfter: Boolean,
    val windowActive: Boolean,
    val newBelowCount: Int,
    val jumpSettled: Boolean,
    val refreshing: Boolean,
    val loadingNewer: Boolean,
    val newerFailed: Boolean,
)

/** Between the pill and the list's end. */
private val PILL_MARGIN = 12.dp

/** Above and below the messages; the unread bar starts under the upper one. */
private val LIST_PADDING = 8.dp

/** Runs [scroll], which a finger on the list cancels: then again once the finger lets go. */
internal suspend fun scrollAfterFinger(listState: LazyListState, scroll: suspend () -> Unit) {
    while (true) {
        try {
            return scroll()
        } catch (stopped: CancellationException) {
            currentCoroutineContext().ensureActive()
            // A touch that has just taken the list does not show as a scroll yet: without a frame in
            // between, this would go round without ever suspending and freeze the app.
            withFrameNanos { }
            snapshotFlow { listState.isScrollInProgress }.first { !it }
        }
    }
}

/** Centre [index]; a row taller than the viewport starts at its top instead. */
private suspend fun centreJumpTarget(listState: LazyListState, index: Int) {
    listState.scrollToItem(index)
    listState.scroll {
        val layout = listState.layoutInfo
        val item = layout.visibleItemsInfo.firstOrNull { it.index == index } ?: return@scroll
        val start = layout.viewportStartOffset + layout.beforeContentPadding
        val visible = layout.viewportEndOffset - layout.afterContentPadding - start
        val desired = if (item.size >= visible) start else start + (visible - item.size) / 2
        val distance = item.offset - desired
        if (distance != 0) scrollBy(distance.toFloat())
    }
}

/** Where the reader is in the feed, and which moves of the list are done. */
private class FeedPlace(
    val listState: LazyListState, val handledJumpToken: MutableIntState, val handledOwnSendToken: MutableIntState,
    private val anchor: MutableState<String?>,
) {
    val composed = ComposedRows()

    /** A list was shown with it. */
    var isUsed = false

    /** The channel was closed, and the list has not come back yet. */
    var isKept = false
    var isAtEnd = false

    /** For a screen made anew while the channel is closed, by a rotation for one: its list knows only an index. Null: the end. */
    fun saveAnchor() {
        // A list that was not shown on this screen has nothing newer to save.
        val first = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == listState.firstVisibleItemIndex } ?: return
        anchor.value = if (isAtEnd) null else first.key as? String
    }

    /** The list is back on such a screen. */
    fun restoreAnchor(newestFirst: List<FeedItem>, newerRows: Int) {
        val key = anchor.value ?: return
        val index = newestFirst.indexOfFirst { it.key == key }
        if (index >= 0) listState.requestScrollToItem(index + newerRows, listState.firstVisibleItemScrollOffset)
    }
}

@Composable
private fun rememberFeedPlace(restorationId: String, visit: Int): FeedPlace {
    val listState = rememberSaveable(visit, saver = LazyListState.Saver) { LazyListState() }
    val jumps = key(restorationId) { rememberSaveable(visit) { mutableIntStateOf(0) } }
    val ownSends = key(restorationId) { rememberSaveable(visit) { mutableIntStateOf(0) } }
    val anchor = rememberSaveable(visit) { mutableStateOf<String?>(null) }
    return remember(listState, jumps, ownSends, anchor) { FeedPlace(listState, jumps, ownSends, anchor) }
}

/** What the list composed last, for [keepPlace]. */
private class ComposedRows {
    var newestFirst = emptyList<FeedItem>()
    var inWindow = false
}

/**
 * LazyColumn looks for the key of its first item only near the index it had: in the block of 30
 * indexes around it and 100 more on each side (`LazyLayoutNearestRangeState`, Compose 1.13). Past
 * that it stays at the old index. The end of that range, exclusive.
 */
private fun keySearchEnd(firstIndex: Int): Int = firstIndex / 30 * 30 + 30 + 100

/**
 * Newer rows must not move the ones on screen. The list keeps the place of its first item by key, but
 * - at a window's end that item may be the "newer" row or an unsent message, and both stay below the
 *   new page; a frame without the "newer" row cannot be relied on, since a page that arrives in the
 *   background comes with none;
 * - a page together with the stored rows it joins moves a message further than the list looks for it.
 * Then the first message on screen that is still there keeps its place. A request stops a scroll
 * under way, so the list is left alone whenever it finds the item by itself.
 */
private fun keepPlace(listState: LazyListState, before: ComposedRows, newestFirst: List<FeedItem>, newerRows: Int) {
    if (before.newestFirst === newestFirst) return
    val visible = listState.layoutInfo.visibleItemsInfo
    val first = visible.firstOrNull { it.index == listState.firstVisibleItemIndex } ?: return
    val confirmed = before.newestFirst.filter { it.seq != null }
    val confirmedKeys = confirmed.mapTo(mutableSetOf()) { it.key }
    if (first.key !in confirmedKeys && !before.inWindow) return
    val indexByKey = newestFirst.withIndex().associate { (index, item) -> item.key to index }
    val shown = visible.firstOrNull { it.index >= first.index && it.key in confirmedKeys && it.key in indexByKey }
    val anchorKey = shown?.key ?: confirmed.firstOrNull { it.key in indexByKey }?.key ?: return
    val index = indexByKey.getValue(anchorKey as String)
    if (anchorKey == first.key && index + newerRows < keySearchEnd(first.index)) return
    // Only confirmed rows that came below it would move it: an own message being sent is to be seen.
    val below = confirmed.indexOfFirst { it.key == anchorKey }
    if (newestFirst.take(index).count { it.seq != null } <= below) return
    // On a very low list the "newer" row may hide the anchor, which starts where that row ends. An
    // unsent message that fills the list hides it too, and stays itself.
    val offset = shown?.offset
        ?: visible.last().takeIf { it.key == "newer" }?.let { it.offset + it.size }
        ?: return
    listState.requestScrollToItem(index + newerRows, -offset)
}

@Composable
private fun MessageList(
    items: List<FeedItem>,
    state: FeedUi,
    place: FeedPlace,
    onLoadOlder: () -> Unit,
    onLoadNewer: () -> Boolean,
    onJumpToLatest: () -> Unit,
    onClearNewBelow: (Long) -> Unit,
    onRetry: (FeedItem) -> Unit,
    onVisibleSeqs: (seen: Set<Long>, first: Long?) -> Unit,
    onJumpToFirstUnread: () -> Unit,
    onMarkAllRead: () -> Unit,
    onEdit: (FeedItem) -> Unit,
    onDelete: (FeedItem) -> Unit,
    onReact: (FeedItem, String) -> Unit,
    onAddReaction: (FeedItem) -> Unit,
    onOpenThread: ((FeedItem) -> Unit)?,
    onStartThread: ((FeedItem) -> Unit)?,
    onPin: ((FeedItem, Boolean) -> Unit)?,
    onSave: ((FeedItem, Boolean) -> Unit)?,
    onMakeTask: ((FeedItem) -> Unit)?,
    onOpenTask: ((MessageTask) -> Unit)?,
    onForward: ((FeedItem) -> Unit)?,
    onOpenOriginal: ((ForwardedOriginal) -> Unit)?,
    attachmentActions: AttachmentActions,
    onOpenImage: (FeedItem, String) -> Unit,
    /** The text field has the focus. */
    composing: () -> Boolean,
    mentions: MentionNames,
) {
    // Newest at the bottom: the list is reversed, so it opens at the end and grows upward.
    val newestFirst = remember(items) { items.asReversed() }
    val listState = place.listState
    val scope = rememberCoroutineScope()
    val currentComposing by rememberUpdatedState(composing)
    val newestFirstState = rememberUpdatedState(newestFirst)
    val currentState = rememberUpdatedState(state)
    val seqsByKey = rememberUpdatedState(
        newestFirst.mapNotNull { item -> item.seq?.let { seq -> item.key to seq } }.toMap(),
    )
    var atBottom by remember { mutableStateOf(true) }
    var previousNewestSeq by remember { mutableStateOf<Long?>(null) }
    var wasDetached by remember { mutableStateOf(state.windowActive || state.hasMoreAfter) }
    var handledJumpToken by place.handledJumpToken
    var handledOwnSendToken by place.handledOwnSendToken
    var newerReached by remember { mutableStateOf(false) }
    /** At the list's end a tall unsent message covers messages still to be seen. */
    var newestCovered by remember { mutableStateOf(false) }
    /** The newest confirmed message is on screen, whatever the user has not sent yet below it. */
    var newestSeen by remember { mutableStateOf(false) }
    var pillHeight by remember { mutableIntStateOf(0) }
    var unreadBarHeight by remember { mutableIntStateOf(0) }
    val jumpedToFirstUnreadText = stringResource(R.string.feed_jumped_to_first_unread)
    val markedReadText = stringResource(R.string.feed_channel_marked_read)
    val markedPartlyText = stringResource(R.string.feed_channel_marked_partly)
    val markedText = stringResource(R.string.feed_messages_marked_read)
    val markAllFailedText = stringResource(R.string.feed_mark_all_failed)
    var focusKey by remember { mutableStateOf<String?>(null) }
    /** Focus moves once, and only while the action that asked for it is the newest one. */
    var focusWanted by remember { mutableStateOf(false) }
    var landedKey by remember { mutableStateOf<String?>(null) }
    var announcedFirstUnread by remember { mutableIntStateOf(state.firstUnreadToken) }
    var announcedMarkAll by remember { mutableIntStateOf(state.markAllOutcome?.token ?: 0) }
    var accessibilityAnnouncement by remember { mutableStateOf<String?>(null) }
    var announcementToken by remember { mutableIntStateOf(0) }
    val announceAction: (String) -> Unit = {
        announcementToken += 1
        accessibilityAnnouncement = it
    }
    val showNewerRow = state.hasMoreAfter && (!state.loadingNewer || state.newerFailed)
    val newerRows = if (showNewerRow) 1 else 0
    val currentNewerRows = rememberUpdatedState(newerRows)
    val dividerKey = remember(items, state.firstUnreadSeq, state.hasMoreBefore) {
        unreadDividerKey(items, state.firstUnreadSeq, state.hasMoreBefore)
    }

    val currentDividerKey = rememberUpdatedState(dividerKey)
    var dividerHeight by remember { mutableIntStateOf(0) }
    // By the message's key.
    val threadLines = remember { mutableStateMapOf<String, Int>() }
    // A line of a message, as high as the reader's font size makes it.
    val line = rememberUpdatedState(with(LocalDensity.current) { MaterialTheme.typography.bodyMedium.lineHeight.roundToPx() })

    // In a list too low for both, the bar goes until there is room again: not one that only a screen reader finds.
    var listHeight by remember { mutableIntStateOf(0) }
    val barRoom = unreadBarLimit(listHeight - with(LocalDensity.current) { LIST_PADDING.roundToPx() } * 2, line.value)
    val shownBar = state.unreadAbove?.takeIf { barRoom > 0 }
    val currentShownBar by rememberUpdatedState(shownBar)

    val composed = place.composed
    SideEffect {
        place.isUsed = true
        // A jump in the same composition is placed after this and decides the position itself.
        if (place.isKept && composed.newestFirst.isEmpty()) place.restoreAnchor(newestFirst, newerRows)
        else if (place.isKept && place.isAtEnd && !state.windowActive && !state.hasMoreAfter) listState.requestScrollToItem(0) else keepPlace(listState, composed, newestFirst, newerRows)
        place.isKept = false
        composed.newestFirst = newestFirst
        composed.inWindow = state.windowActive || state.hasMoreAfter
    }

    // A jump waits for its target to be in the page it loaded; a newer answer replaces the token.
    LaunchedEffect(state.jumpToken, items) {
        if (state.jumpToken == handledJumpToken) return@LaunchedEffect
        val target = state.jumpSeq
        val targetRow = if (target == null) {
            0
        } else {
            // The rows on screen may still be the ones from before the jump: a later row never stands
            // in for the target, unless the rows around the target prove that it is missing.
            items.indexOfFirst { (it.seq ?: 0) >= target }
                .takeIf { it >= 0 && (items[it].seq == target || !state.hasMoreBefore || items.any { row -> (row.seq ?: target) < target }) }
                ?.let { items.size - 1 - it }
                ?: return@LaunchedEffect
        }
        previousNewestSeq = newestFirstState.value.firstOrNull()?.seq
        atBottom = target == null || target == newestFirstState.value.firstOrNull()?.seq
        scrollAfterFinger(listState) {
            if (target == null) listState.scrollToItem(0) else centreJumpTarget(listState, targetRow + currentNewerRows.value)
        }
        handledJumpToken = state.jumpToken
        landedKey = target?.let { seq -> items.firstOrNull { it.seq == seq }?.key }
        focusWanted = false
    }

    // The view model says which jump was the action's and reached its message; any other one is silent.
    LaunchedEffect(state.firstUnreadToken, handledJumpToken) {
        val key = landedKey ?: return@LaunchedEffect
        if (state.firstUnreadToken != handledJumpToken || state.firstUnreadToken == announcedFirstUnread) return@LaunchedEffect
        announcedFirstUnread = state.firstUnreadToken
        focusKey = key
        focusWanted = true
        announceAction(jumpedToFirstUnreadText)
    }

    // Only the action's result is announced: the changing count itself must not chatter.
    LaunchedEffect(state.markAllOutcome) {
        val outcome = state.markAllOutcome?.takeIf { it.token != announcedMarkAll } ?: return@LaunchedEffect
        announcedMarkAll = outcome.token
        val text = when (outcome.all) {
            true -> markedReadText
            false -> markedPartlyText
            null -> markedText
        }
        if (outcome.ok && outcome.all != true && shownBar != null) {
            // The bar stays for the rest, and so does the focus.
            announceAction(text)
        } else if (outcome.ok) {
            // The bar and its focused button go; the row at the top takes the focus.
            focusKey = listState.layoutInfo.visibleItemsInfo
                .mapNotNull { info -> (info.key as? String)?.takeIf(seqsByKey.value::containsKey)?.let { it to info.offset } }
                .maxByOrNull { it.second }?.first
            focusWanted = true
            announceAction(text)
        } else {
            announceAction(markAllFailedText)
        }
    }

    LaunchedEffect(state.ownSendToken) {
        if (state.ownSendToken != handledOwnSendToken) {
            handledOwnSendToken = state.ownSendToken
            listState.scrollToItem(0)
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow {
            val newest = newestFirstState.value.firstOrNull()
            val endVisible = newest?.key == null || listState.layoutInfo.visibleItemsInfo.any { it.key == newest.key }
            val newerVisible = listState.layoutInfo.visibleItemsInfo.any { it.key == "newer" }
            // The bar floats over the visual top, where the reversed list ends.
            val coveredEnd = if (currentShownBar != null) unreadBarHeight else 0
            val seqsOf = { rows: List<LazyListItemInfo> -> rows.mapNotNull { info -> (info.key as? String)?.let(seqsByKey.value::get) }.toSet() }
            val seen = seqsOf(listState.layoutInfo.seenItems(currentDividerKey.value, dividerHeight, threadLines, line.value, coveredEnd))
            // It decides whether there is a bar, so the bar's own height must not change it: the bar
            // would go and come back for ever, and no row would ever be on screen for a second.
            val firstSeq = seqsOf(listState.layoutInfo.seenItems(currentDividerKey.value, dividerHeight, threadLines, line.value)).minOrNull()
            VisibleFeedState(
                seen,
                firstSeq,
                endVisible,
                newest?.seq,
                newest?.own == true,
                newestFirstState.value.firstNotNullOfOrNull { it.seq },
                newerVisible,
                currentState.value.navigationLoading,
                currentState.value.hasMoreAfter,
                currentState.value.windowActive,
                currentState.value.newBelowCount,
                !currentState.value.navigationLoading && currentState.value.jumpToken == handledJumpToken,
                currentState.value.refreshing,
                currentState.value.loadingNewer,
                currentState.value.newerFailed,
            )
        }.collect { visible ->
            // Judge an arrival with the position from before it expanded the list; only then update it.
            val detached = visible.windowActive || visible.hasMoreAfter
            if (visible.newestSeq != previousNewestSeq) {
                val seq = visible.newestSeq
                val liveGrowth = seq != null && previousNewestSeq != null && seq > previousNewestSeq!! &&
                    !detached && !wasDetached && !visible.navigationLoading
                val follows = liveGrowth && (atBottom || visible.newestOwn)
                if (follows) {
                    try {
                        listState.scrollToItem(0)
                    } catch (stopped: CancellationException) {
                        // The reader's finger holds the list: it wins, and the rows are still watched.
                        currentCoroutineContext().ensureActive()
                    }
                } else {
                    atBottom = visible.endVisible
                }
                previousNewestSeq = seq
            } else {
                atBottom = visible.endVisible
            }
            wasDetached = detached
            place.isAtEnd = atBottom && !detached
            // A navigation drops the page that was out, so its end is a reason to ask again.
            if ((!visible.newerVisible && !visible.loadingNewer) || visible.navigationLoading) newerReached = false
            if (visible.newerVisible && !newerReached && visible.jumpSettled && !visible.refreshing &&
                !visible.loadingNewer && !visible.newerFailed
            ) {
                if (onLoadNewer()) newerReached = true
            }
            newestCovered = visible.endVisible && visible.jumpSettled && visible.newBelowCount > 0 && visible.seen.isEmpty() &&
                visible.newestConfirmedSeq != null
            newestSeen = visible.newestConfirmedSeq != null && visible.newestConfirmedSeq in visible.seen
            // Before the opening jump is placed the screen shows stored rows the reader never asked for.
            if ((visible.endVisible || newestSeen) && !visible.hasMoreAfter && !visible.windowActive && visible.jumpSettled) {
                // Reaching the live end by hand clears the pill just as tapping it does.
                // A tall unsent message may fill the list, so only confirmed rows on screen count.
                if (visible.newBelowCount > 0) visible.seen.maxOrNull()?.let(onClearNewBelow)
            }
            // Nor did they ask for rows that a finger holds on screen until the jump can be placed.
            if (visible.jumpSettled) onVisibleSeqs(visible.seen, visible.firstSeq) else onVisibleSeqs(emptySet(), null)
        }
    }

    Box(Modifier.fillMaxSize().onSizeChanged { listHeight = it.height }) {
        LazyColumn(
            state = listState,
            reverseLayout = true,
            contentPadding = PaddingValues(vertical = LIST_PADDING),
            modifier = Modifier.fillMaxSize(),
        ) {
            if (showNewerRow) {
                item(key = "newer") {
                    // The pill floats over the list's end; the retry and the spinner stand above it.
                    val pillSpace = with(LocalDensity.current) { pillHeight.toDp() } + PILL_MARGIN
                    Box(
                        Modifier.fillMaxWidth().padding(start = 12.dp, top = 12.dp, end = 12.dp, bottom = pillSpace),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (state.newerFailed) {
                            TextButton(onClick = { onLoadNewer() }) { Text(stringResource(R.string.action_retry)) }
                        } else {
                            CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                    }
                }
            }
            items(newestFirst, key = { it.key }) { item ->
                val focusRequester = remember { FocusRequester() }
                val focusTarget = item.key == focusKey
                if (focusTarget) {
                    LaunchedEffect(focusWanted) {
                        if (!focusWanted) return@LaunchedEffect
                        // The focus target modifier is attached in this same composition.
                        withFrameNanos { }
                        focusWanted = false
                        // Whoever is writing keeps the field and its keyboard; the result is announced anyway.
                        if (!currentComposing()) focusRequester.requestFocus()
                    }
                }
                Column(
                    if (focusTarget) Modifier.focusRequester(focusRequester).focusable() else Modifier,
                ) {
                    if (item.key == dividerKey) NewMessagesDivider(Modifier.onSizeChanged { dividerHeight = it.height })
                    MessageView(
                        item,
                        onRetry,
                        onEdit,
                        onDelete,
                        onReact,
                        onAddReaction,
                        onStartThread?.takeIf { item.canStartThread },
                        onPin?.takeIf { item.canPin },
                        onSave?.takeIf { item.canSave },
                        onMakeTask?.takeIf { item.canMakeTask },
                        onOpenTask,
                        state.attachmentLinks,
                        state.attachmentDownloads,
                        attachmentActions,
                        onOpenImage = { fileId -> onOpenImage(item, fileId) },
                        editing = state.editing,
                        mentions = mentions,
                        onForward = onForward?.takeIf { item.canForward },
                        onOpenOriginal = onOpenOriginal,
                    )
                    if (item.thread != null) {
                        ThreadLine(
                            item.thread,
                            onOpen = onOpenThread?.takeIf { item.hasThread }?.let { open -> { open(item) } },
                            modifier = Modifier.onSizeChanged { threadLines[item.key] = it.height },
                        )
                        DisposableEffect(item.key) { onDispose { threadLines -= item.key } }
                    }
                }
            }
            if (state.hasMoreBefore || state.loadingOlder) {
                item(key = "older") {
                    // Reaching the top asks for the page above; a refresh only defers that ask.
                    LaunchedEffect(items.size, state.refreshing) { if (!state.refreshing) onLoadOlder() }
                    Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
            }
            if (shownBar != null) {
                item(key = "unread-above-space") {
                    // The bar floats over the visual top. This end space lets even the oldest row
                    // scroll out from under it instead of taking height away from the newest row.
                    Spacer(Modifier.height(with(LocalDensity.current) { unreadBarHeight.toDp() } + 8.dp))
                }
            }
        }
        // A live message is counted before its row is here: without any row the count leads nowhere.
        val pillCount = if (newestFirst.any { it.seq != null }) state.newBelowCount else 0
        if ((!atBottom && !newestSeen) || newestCovered || state.hasMoreAfter || state.windowActive) {
            NewMessagesPill(
                count = pillCount,
                backOnly = pillCount == 0,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = PILL_MARGIN).onSizeChanged { pillHeight = it.height },
                onClick = {
                    if (state.windowActive) {
                        // The count is cleared only when this jump succeeds; until then the pill is its retry.
                        onJumpToLatest()
                    } else {
                        // Reaching the end reports the rows and clears the count through the visibility pass.
                        val newest = if (newestCovered) newestFirst.indexOfFirst { it.seq != null } else 0
                        scope.launch { listState.scrollToItem(newest.coerceAtLeast(0)) }
                    }
                },
            )
        }
        shownBar?.let { unread ->
            UnreadAboveBar(
                unread,
                onJumpToFirstUnread = onJumpToFirstUnread,
                onMarkAllRead = onMarkAllRead,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = LIST_PADDING).onSizeChanged { unreadBarHeight = it.height }
                    .layout { bar, room ->
                        // The room starts below the list's upper padding: the lower one goes too.
                        val limit = unreadBarLimit(room.maxHeight - LIST_PADDING.roundToPx(), line.value)
                        val placed = bar.measure(room.copy(minHeight = 0, maxHeight = limit))
                        layout(placed.width, placed.height) { placed.place(0, 0) }
                    },
            )
        }
        accessibilityAnnouncement?.let { announcement ->
            // A one-pixel live region is the semantic replacement for imperative announcements.
            // A new key is a new action result, so a repeated result is heard once again rather
            // than every count change chattering while the reader scrolls.
            key(announcementToken) {
                Box(
                    Modifier.size(1.dp).semantics {
                        liveRegion = LiveRegionMode.Polite
                        contentDescription = announcement
                    },
                )
            }
        }
    }
}

/** The row above which the frozen first-unread divider stands; null when the past before it is unknown. */
internal fun unreadDividerKey(items: List<FeedItem>, boundary: Long?, hasMoreBefore: Boolean): String? {
    if (boundary == null) return null
    // FeedItem already knows authorship; the impossible null-character id is only the pure rule's `me`.
    val me = "\u0000me"
    val rows = items.mapNotNull { item -> item.seq?.let { SeqAuthorship(it, if (item.own) me else item.authorId) } }
    val target = newDividerSeq(rows, boundary, hasMoreBefore, me) ?: return null
    return items.firstOrNull { it.seq == target }?.key
}

/** The frozen boundary above the messages that were unread when the channel opened. */
@Composable
private fun NewMessagesDivider(modifier: Modifier = Modifier) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp)
            .semantics(mergeDescendants = true) { heading() },
    ) {
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
        Text(
            stringResource(R.string.feed_new_divider),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.primary,
        )
        HorizontalDivider(Modifier.weight(1f), color = MaterialTheme.colorScheme.primary)
    }
}

/** Floating unread-above actions. It overlays the feed instead of taking height and hiding the last row. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun UnreadAboveBar(
    state: UnreadAboveUi,
    onJumpToFirstUnread: () -> Unit,
    onMarkAllRead: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val label = pluralStringResource(R.plurals.feed_unread_above, state.count, state.count)
    Surface(
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        shape = MaterialTheme.shapes.extraLarge,
        tonalElevation = 3.dp,
        shadowElevation = 3.dp,
        modifier = modifier,
    ) {
        // Text too large for the room it may take scrolls inside the bar.
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 6.dp)) {
            // Large text and narrow screens wrap one action under another rather than truncating it.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(label, style = MaterialTheme.typography.labelLarge, modifier = Modifier.padding(end = 8.dp).align(Alignment.CenterVertically))
                TextButton(onClick = onJumpToFirstUnread, enabled = !state.marking) {
                    Text(stringResource(R.string.feed_go_to_first_unread))
                }
                TextButton(onClick = onMarkAllRead, enabled = !state.marking) {
                    if (state.marking) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    } else {
                        Text(stringResource(if (state.failed) R.string.action_retry else R.string.feed_mark_all_read))
                    }
                }
            }
            if (state.failed) {
                Text(
                    stringResource(R.string.feed_mark_all_failed),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            }
        }
    }
}

/** Floating way back down: with a count while new messages wait below, otherwise out of a window. */
@Composable
private fun NewMessagesPill(count: Int, backOnly: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    Button(onClick = onClick, modifier = modifier) {
        Text(
            if (backOnly) {
                stringResource(R.string.feed_back_to_latest)
            } else {
                pluralStringResource(R.plurals.feed_new_below, count, count)
            },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun MessageView(
    item: FeedItem,
    onRetry: (FeedItem) -> Unit,
    onEdit: (FeedItem) -> Unit,
    onDelete: (FeedItem) -> Unit,
    onReact: (FeedItem, String) -> Unit = { _, _ -> },
    onAddReaction: (FeedItem) -> Unit = {},
    /** Null: its thread has a line to tap, or none can be opened. */
    onStartThread: ((FeedItem) -> Unit)? = null,
    /** Null where nothing can be pinned, as in a thread. */
    onPin: ((FeedItem, Boolean) -> Unit)? = null,
    /** Null where nothing can be saved, as in a thread. */
    onSave: ((FeedItem, Boolean) -> Unit)? = null,
    /** Null where no task can be made of it, as in a thread. */
    onMakeTask: ((FeedItem) -> Unit)? = null,
    onOpenTask: ((MessageTask) -> Unit)? = null,
    attachmentLinks: Map<String, AttachmentLinkState> = emptyMap(),
    attachmentDownloads: Map<String, AttachmentDownloadState> = emptyMap(),
    attachmentActions: AttachmentActions = AttachmentActions(),
    onOpenImage: (String) -> Unit = {},
    editing: MessageEdit? = null,
    mentions: MentionNames,
    /** Null where nothing can be forwarded, as in a thread. */
    onForward: ((FeedItem) -> Unit)? = null,
    onOpenOriginal: ((ForwardedOriginal) -> Unit)? = null,
) {
    val failed = item.status == MessageStatus.FAILED
    // One edit at a time, and its message stays while its text is not saved.
    val canEdit = item.canEdit && editing == null
    val canDelete = item.canDelete && editing?.key != item.key
    val hasMenu = canEdit || canDelete || item.canReact || onStartThread != null || onPin != null || onSave != null || onMakeTask != null || onForward != null
    var menu by remember { mutableStateOf(false) }
    val editLabel = stringResource(R.string.feed_action_edit)
    val deleteLabel = stringResource(R.string.feed_action_delete)
    val reactLabel = stringResource(R.string.feed_add_reaction)
    val threadLabel = stringResource(R.string.thread_reply_in)
    val taskLabel = stringResource(R.string.task_from_message)
    val forwardLabel = stringResource(R.string.forward_action)
    val pinLabel = stringResource(if (item.pinned) R.string.pins_unpin else R.string.pins_pin)
    val saveLabels = item.saveChoices.map { on -> on to stringResource(if (on) R.string.saved_add else R.string.saved_remove) }
    Box {
        Column(
            Modifier
                .fillMaxWidth()
                .combinedClickable(
                    enabled = failed || hasMenu,
                    role = Role.Button,
                    // A tap sends a failed message again; the menu is on the long press.
                    onClick = {
                        if (item.canRetry) onRetry(item)
                    },
                    onLongClick = if (hasMenu) ({ menu = true }) else null,
                )
                // The long press is not discoverable with TalkBack: the same actions, named.
                .semantics {
                    customActions = buildList {
                        if (item.canReact) add(CustomAccessibilityAction(reactLabel) { onAddReaction(item); true })
                        if (onStartThread != null) add(CustomAccessibilityAction(threadLabel) { onStartThread(item); true })
                        if (onPin != null) add(CustomAccessibilityAction(pinLabel) { onPin(item, !item.pinned); true })
                        if (onSave != null) saveLabels.forEach { (on, label) -> add(CustomAccessibilityAction(label) { onSave(item, on); true }) }
                        if (onForward != null) add(CustomAccessibilityAction(forwardLabel) { onForward(item); true })
                        if (onMakeTask != null) add(CustomAccessibilityAction(taskLabel) { onMakeTask(item); true })
                        if (canEdit) add(CustomAccessibilityAction(editLabel) { onEdit(item); true })
                        if (canDelete) add(CustomAccessibilityAction(deleteLabel) { onDelete(item); true })
                    }
                }
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            MessageContent(
                item, mentions, attachmentLinks, attachmentDownloads, attachmentActions, onOpenImage,
                onLongPress = if (hasMenu) ({ menu = true }) else null,
                onOpenOriginal = onOpenOriginal,
            )
            when (item.status) {
                MessageStatus.PENDING -> Text(
                    stringResource(R.string.feed_sending),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                MessageStatus.FAILED -> Text(
                    stringResource(
                        when {
                            item.filesInvalid -> R.string.feed_failed_files
                            item.archived || item.isFinal -> R.string.feed_failed_archived
                            else -> R.string.feed_failed
                        },
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
                MessageStatus.SENT -> Unit
            }
            MessageTasks(item.tasks, onOpenTask)
            ReactionChips(item, onReact = { onReact(item, it) }, onAdd = { onAddReaction(item) })
        }
        // The right to moderate may go while the menu is open: no empty one stays, or comes back with the right.
        LaunchedEffect(hasMenu) { if (!hasMenu) menu = false }
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            if (item.canRetry) {
                DropdownMenuItem(text = { Text(stringResource(R.string.feed_action_retry)) }, onClick = {
                    menu = false
                    onRetry(item)
                })
            }
            if (item.canReact) {
                DropdownMenuItem(text = { Text(reactLabel) }, onClick = {
                    menu = false
                    onAddReaction(item)
                })
            }
            if (onStartThread != null) {
                DropdownMenuItem(text = { Text(threadLabel) }, onClick = {
                    menu = false
                    onStartThread(item)
                })
            }
            if (onPin != null) {
                DropdownMenuItem(text = { Text(pinLabel) }, onClick = {
                    menu = false
                    onPin(item, !item.pinned)
                })
            }
            if (onSave != null) {
                saveLabels.forEach { (on, label) ->
                    DropdownMenuItem(text = { Text(label) }, onClick = {
                        menu = false
                        onSave(item, on)
                    })
                }
            }
            if (onForward != null) {
                DropdownMenuItem(text = { Text(forwardLabel) }, onClick = {
                    menu = false
                    onForward(item)
                })
            }
            if (onMakeTask != null) {
                DropdownMenuItem(text = { Text(taskLabel) }, onClick = {
                    menu = false
                    onMakeTask(item)
                })
            }
            if (canEdit) {
                DropdownMenuItem(text = { Text(editLabel) }, onClick = {
                    menu = false
                    onEdit(item)
                })
            }
            if (canDelete) {
                DropdownMenuItem(text = { Text(deleteLabel, color = MaterialTheme.colorScheme.error) }, onClick = {
                    menu = false
                    onDelete(item)
                })
            }
        }
    }
}

/** Who wrote a message or a reply, when, and what. */
@Composable
internal fun MessageContent(
    item: FeedItem,
    mentions: MentionNames,
    attachmentLinks: Map<String, AttachmentLinkState> = emptyMap(),
    attachmentDownloads: Map<String, AttachmentDownloadState> = emptyMap(),
    attachmentActions: AttachmentActions = AttachmentActions(),
    onOpenImage: (String) -> Unit = {},
    onLongPress: (() -> Unit)? = null,
    onOpenOriginal: ((ForwardedOriginal) -> Unit)? = null,
) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        // First, so that a long name or a large text does not push it out.
        if (item.pinned) {
            Icon(
                painterResource(R.drawable.ic_pin),
                contentDescription = stringResource(R.string.pins_mark),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(with(LocalDensity.current) { 14.sp.toDp() }),
            )
        }
        if (item.saved == true) {
            Icon(
                painterResource(R.drawable.ic_bookmark),
                contentDescription = stringResource(R.string.saved_mark),
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(with(LocalDensity.current) { 14.sp.toDp() }),
            )
        }
        Text(
            item.authorName ?: stringResource(R.string.feed_unknown_author),
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false),
        )
        Text(time(item.createdAt), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (item.edited && !item.deleted) {
            Text(stringResource(R.string.feed_edited), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    if (item.deleted) {
        Text(
            stringResource(if (item.deletedByModerator) R.string.feed_deleted_by_moderator else R.string.feed_deleted),
            style = MaterialTheme.typography.bodyMedium,
            fontStyle = FontStyle.Italic,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    } else {
        Markdown(item.body, mentions = mentions)
        item.forwarded?.let { ForwardedCard(it, mentions, onOpenOriginal?.let { open -> { open(it) } }) }
        MessageAttachments(
            item.attachments,
            attachmentLinks,
            attachmentDownloads,
            attachmentActions,
            unsent = item.status != MessageStatus.SENT,
            onOpenImage = onOpenImage,
            onLongPress = onLongPress,
        )
    }
}

/** The draft in [composer], or a copy of the open edit while there is one. */
@Composable
internal fun rememberComposerField(composer: ComposerState, editing: MessageEdit?, people: MentionPeople?, archived: Boolean): ComposerField {
    // The text field stays when an edit begins or ends, and says nothing of the focus it has kept.
    val focus = remember { ComposerFocus() }
    val field = remember(composer, editing?.token) { ComposerField(composer, editing?.field(), focus) }
    SideEffect {
        field.people = people
        field.archived = archived
    }
    return field
}

internal fun changeField(field: ComposerField, next: ComposerText, editing: Boolean, actions: MessageActions) {
    // A pick may leave the text as it was, and is sent as something else; a moved caret writes nothing.
    val typed = next.text != field.text.text || next.picks != field.text.picks
    field.set(next)
    if (editing) actions.onEditText(next) else if (typed) actions.onDraft()
}

/** The field of a channel, or of a thread, where [attaches] is false. */
@Composable
internal fun Composer(
    field: ComposerField,
    composer: ComposerState,
    onSend: (ComposerText) -> Boolean,
    state: FeedUi,
    actions: MessageActions,
    uploadActions: UploadActions,
    mentions: MentionNames,
    focus: FocusRequester,
    attaches: Boolean = true,
    hint: Int = R.string.feed_composer_hint,
) {
    val editing = state.editing
    // An edit cannot add files: they wait, out of sight, until it ends.
    val uploads = if (editing == null) state.uploads else emptyList()
    val text = field.text
    val body = text.body
    LaunchedEffect(editing != null) { actions.onEditOpen(editing != null) }
    val trigger = field.triggerStart
    val currentOnMention by rememberUpdatedState(actions.onMention)
    LaunchedEffect(trigger) {
        if (trigger != field.closedAt) field.closedAt = null
        if (trigger != null) currentOnMention()
    }
    DisposableEffect(composer) { onDispose(composer::endComposition) }
    // Send takes the place of Save: the second tap of a double one must not send the draft.
    var editJustEnded by remember { mutableStateOf(false) }
    LaunchedEffect(editing == null) {
        if (editing != null) {
            editJustEnded = true
        } else if (editJustEnded) {
            delay(SEND_AFTER_EDIT_MS)
            editJustEnded = false
        }
    }
    val canSend = !state.archived && if (editing != null) {
        editing.canSave() && (editing.isUnchanged(body) || FeedViewModel.canSend(body))
    } else {
        FeedViewModel.canSend(body, uploads) && !editJustEnded
    }
    val sendWaits = sendWaitsText(uploads)
    val onFormat = { format: MarkdownFormat ->
        changeField(field, field.text.formatted(format), editing != null, actions)
        // The list goes with its `@`, and the focus would go with the list.
        if (field.focus.onList) focus.requestFocus()
    }
    Column(Modifier.fillMaxWidth()) {
        // Here and not instead of the field, which keeps what was typed.
        if (state.archived) {
            Text(
                stringResource(R.string.feed_archived),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (editing != null) MessageEditBar(editing, text, actions, mentions, state.archived)
        if (editing == null) UploadStrip(uploads, state.skippedUploads, uploadActions, state.archived)
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            if (attaches && editing == null) AttachButton(uploads.size, uploadActions, enabled = !state.archived)
            OutlinedTextField(
                value = text.value,
                enabled = !state.archived,
                // Only here: a restored draft, a picked mention and the formatting bar are not typing.
                onValueChange = {
                    val typed = editing == null && isTyping(field.text.text, it.text)
                    changeField(field, field.text.typed(it), editing != null, actions)
                    if (typed) actions.onTyped()
                },
                placeholder = { Text(stringResource(hint)) },
                supportingText = if (body.length > MESSAGE_BODY_MAX_LENGTH - COUNTER_FROM) {
                    { Text("${body.length} / $MESSAGE_BODY_MAX_LENGTH") }
                } else {
                    null
                },
                isError = body.length > MESSAGE_BODY_MAX_LENGTH,
                maxLines = 6,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier.weight(1f).leadsToList(field).formatsOnKeys(onFormat).focusRequester(focus).onFocusChanged { field.focus.onField = it.isFocused },
            )
            IconButton(
                onClick = {
                    if (editing != null) {
                        actions.onSaveEdit(text)
                    } else {
                        // Emptied first: a refusal may give the text back before this returns.
                        val sent = composer.take()
                        if (!onSend(sent)) composer.set(sent)
                    }
                },
                enabled = canSend,
                modifier = if (sendWaits == null) Modifier else Modifier.semantics { stateDescription = sendWaits },
            ) {
                Icon(
                    painterResource(if (editing != null) R.drawable.ic_check else R.drawable.ic_send),
                    contentDescription = stringResource(if (editing != null) R.string.feed_edit_save else R.string.feed_send),
                )
            }
        }
        // Comes and goes with the keyboard; its presses take no focus, so nothing moves under the finger.
        if (!state.archived && (field.focus.onField || field.focus.onList)) FormattingBar(onFormat)
    }
}

private fun noticeText(notice: FeedNotice): Int = when (notice) {
    FeedNotice.NOT_STORED -> R.string.feed_not_stored
    FeedNotice.FORBIDDEN -> R.string.feed_change_forbidden
    FeedNotice.GONE -> R.string.feed_change_gone
    FeedNotice.OFFLINE -> R.string.error_offline
    FeedNotice.UNAVAILABLE -> R.string.error_unavailable
    FeedNotice.REACTION_FAILED -> R.string.feed_reaction_failed
    FeedNotice.REACTION_FORBIDDEN -> R.string.feed_reaction_forbidden
    FeedNotice.PIN_FAILED -> R.string.pins_pin_failed
    FeedNotice.UNPIN_FAILED -> R.string.pins_unpin_failed
    FeedNotice.PIN_FORBIDDEN -> R.string.pins_forbidden
    FeedNotice.PINS_UNCLEAR -> R.string.pins_unclear
    FeedNotice.SAVED_FAILED -> R.string.saved_change_failed
    FeedNotice.SAVED_UNCLEAR -> R.string.saved_unclear
}

/** Longer than the pause within a double tap. */
private const val SEND_AFTER_EDIT_MS = 500L

/** The counter shows in the last 200 characters before the limit. */
private const val COUNTER_FROM = 200

internal fun time(epochMillis: Long): String {
    val zone = ZoneId.systemDefault()
    val instant = Instant.ofEpochMilli(epochMillis)
    val today = LocalDate.now(zone) == instant.atZone(zone).toLocalDate()
    val formatter = if (today) DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT) else DateTimeFormatter.ofLocalizedDateTime(FormatStyle.SHORT)
    return formatter.withZone(zone).format(instant)
}
