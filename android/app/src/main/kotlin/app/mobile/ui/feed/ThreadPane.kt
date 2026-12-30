package app.mobile.ui.feed

import android.text.format.DateUtils
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mobile.R
import app.mobile.chats.ChannelClosure
import app.mobile.chats.ThreadFailure
import app.mobile.data.local.ForwardedOriginal
import app.mobile.data.local.MessageStatus
import app.mobile.files.AttachmentDownloadState
import app.mobile.files.AttachmentLinkState
import app.mobile.realtime.ConnectionState
import app.mobile.ui.markdown.MentionNames
import app.mobile.ui.realtime.ConnectionBanner
import kotlinx.coroutines.delay

/** What the reader does in an open thread. */
data class ThreadActions(
    val onRetry: () -> Unit = {},
    val onRetryAccess: () -> Unit = {},
    val onCloseLost: (keys: List<String>) -> Unit = {},
    val onLoadMore: () -> Unit = {},
    val onGoToEnd: () -> Unit = {},
    val onMoved: (atEnd: Boolean, back: Boolean) -> Unit = { _, _ -> },
    val attachments: AttachmentActions = AttachmentActions(),
    /** False when the text cannot be sent: it stays (UL-989). */
    val onSend: (ComposerText) -> Boolean = { false },
    val onSendAgain: (FeedItem) -> Unit = {},
    /** The edit, the deletion and the field. */
    val writing: MessageActions = MessageActions(),
)

/** The thread of [rootId] wired to its [ThreadViewModel]. [beside]: next to its conversation, not over it. */
@Composable
fun ThreadRoute(channelId: String, rootId: String, beside: Boolean, onClose: () -> Unit, onOpenOriginal: ((ForwardedOriginal) -> Unit)? = null) {
    val viewModel: ThreadViewModel = viewModel(key = "thread:$rootId")
    val activity = LocalActivity.current
    DisposableEffect(viewModel) {
        viewModel.noteShown(channelId, rootId)
        onDispose { viewModel.noteHidden(keeps = activity?.isChangingConfigurations == true) }
    }
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val connection by viewModel.connection.collectAsStateWithLifecycle()
    val links by viewModel.attachmentLinkStates.collectAsStateWithLifecycle()
    val downloads by viewModel.attachmentDownloadStates.collectAsStateWithLifecycle()
    val composer by viewModel.composer.collectAsStateWithLifecycle()
    ThreadPane(
        ui,
        beside,
        onClose,
        // Beside the conversation that one says it.
        connection = if (beside) ConnectionState.CONNECTED else connection,
        links = links,
        downloads = downloads,
        actions = ThreadActions(
            onRetry = viewModel::reload,
            onRetryAccess = viewModel::retryAccess,
            onCloseLost = viewModel::closeLost,
            onLoadMore = viewModel::loadMore,
            onGoToEnd = viewModel::goToEnd,
            onMoved = viewModel::noteMoved,
            attachments = AttachmentActions(viewModel::requestAttachmentLink, viewModel::refreshAttachmentLink, viewModel::downloadAttachment),
            onSend = viewModel::send,
            onSendAgain = viewModel::retry,
            writing = MessageActions(
                onOpenOriginal = onOpenOriginal,
                onEdit = viewModel::startEdit,
                onDelete = viewModel::delete,
                onSaveEdit = { viewModel.saveEdit(it) },
                onEditText = viewModel::setEditText,
                onSaveEditOver = { field, version -> viewModel.saveEdit(field, version) },
                onReadLatestText = viewModel::readLatestText,
                onSendEditAsNew = viewModel::sendEditAsNew,
                onCancelEdit = viewModel::cancelEdit,
                onDismissNotice = viewModel::consumeNotice,
                onDraft = viewModel::noteDraft,
                onTyped = viewModel::noteTyped,
                onMention = viewModel::askMentionable,
            ),
        ),
        composer = composer?.draft ?: remember { ComposerState() },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThreadPane(
    ui: ThreadUi,
    beside: Boolean,
    onClose: () -> Unit,
    connection: ConnectionState = ConnectionState.CONNECTED,
    links: Map<String, AttachmentLinkState> = emptyMap(),
    downloads: Map<String, AttachmentDownloadState> = emptyMap(),
    actions: ThreadActions = ThreadActions(),
    composer: ComposerState = remember { ComposerState() },
) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = { Text(stringResource(R.string.thread_title), modifier = Modifier.semantics { heading() }) },
            navigationIcon = {
                if (!beside) {
                    IconButton(onClick = onClose) { Icon(painterResource(R.drawable.ic_arrow_back), stringResource(R.string.action_back)) }
                }
            },
            actions = {
                if (beside) {
                    IconButton(onClick = onClose) { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.thread_close)) }
                }
            },
        )
        ConnectionBanner(connection)
        val root = ui.root
        when {
            ui.closure != ChannelClosure.OPEN ->
                ClosedChannel(ui.closure, isTrying = false, keepsText = ui.keepsText || composer.draft.text.isNotBlank(), actions.onRetryAccess, lost = ui.lost, onCloseLost = actions.onCloseLost)
            root != null -> Written(root, ui, links, downloads, actions, composer)
            ui.failure == null -> {
                val loading = stringResource(R.string.thread_loading)
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(Modifier.semantics { contentDescription = loading })
                }
            }
            else -> Column(
                Modifier.fillMaxSize().padding(24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                val isGone = ui.failure == ThreadFailure.NOT_AVAILABLE
                Text(
                    stringResource(if (isGone) R.string.thread_not_available else R.string.thread_load_failed),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                if (!isGone) TextButton(onClick = actions.onRetry) { Text(stringResource(R.string.action_retry)) }
            }
        }
    }
}

/** The thread with its field. Neither shows while the thread does not: what is written waits (UL-989). */
@Composable
private fun Written(
    root: FeedItem,
    ui: ThreadUi,
    links: Map<String, AttachmentLinkState>,
    downloads: Map<String, AttachmentDownloadState>,
    actions: ThreadActions,
    composer: ComposerState,
) {
    val unknownName = stringResource(R.string.feed_unknown_author)
    val mentions = remember(ui.memberNames, ui.readerId, unknownName) { MentionNames(ui.memberNames, ui.readerId, unknownName) }
    val field = rememberComposerField(composer, ui.editing, ui.mentionable, ui.archived)
    val fieldFocus = remember { FocusRequester() }
    var deleting by remember { mutableStateOf<FeedItem?>(null) }
    // A question asked before the channel was archived has no answer any more.
    LaunchedEffect(ui.archived) { if (ui.archived && deleting?.status != MessageStatus.FAILED) deleting = null }
    deleting?.let { item ->
        DeleteQuestion(item, (ui.replies + ui.written).firstOrNull { it.key == item.key }?.authorName ?: item.authorName, actions.writing.onDelete, onDismiss = { deleting = null })
    }
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Box(Modifier.fillMaxSize().closesOnTouch(field.suggestions.isNotEmpty(), field::close)) {
                Replies(root, ui, mentions, links, downloads, actions, onDelete = { deleting = it })
            }
            MentionSuggestions(
                field,
                onPick = { person ->
                    changeField(field, field.text.picked(person), ui.editing != null, actions.writing)
                    fieldFocus.requestFocus()
                },
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
        ui.notice?.let { NoticeRow(it, actions.writing.onDismissNotice) }
        Composer(
            field, composer, actions.onSend, FeedUi(items = null, editing = ui.editing, archived = ui.archived), actions.writing, UploadActions(),
            mentions, fieldFocus, attaches = false, hint = R.string.thread_composer_hint,
        )
    }
}

/** Enough to reach the end of any last row. */
private const val TO_THE_END = 1_000_000f

/** The message and the line under it stand above the replies. */
private const val ROWS_ABOVE = 2

/** Where the list is; [rows] is 0 before it was laid out. */
private data class Place(val index: Int, val offset: Int, val atEnd: Boolean, val rows: Int)

@Composable
private fun Replies(
    root: FeedItem,
    ui: ThreadUi,
    mentions: MentionNames,
    links: Map<String, AttachmentLinkState>,
    downloads: Map<String, AttachmentDownloadState>,
    actions: ThreadActions,
    onDelete: (FeedItem) -> Unit,
) {
    val listState = rememberLazyListState()
    val onMoved by rememberUpdatedState(actions.onMoved)
    var openedImage by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(listState) {
        var last: Place? = null
        snapshotFlow {
            Place(listState.firstVisibleItemIndex, listState.firstVisibleItemScrollOffset, !listState.canScrollForward, listState.layoutInfo.totalItemsCount)
        }.collect { place ->
            if (place.rows == 0) return@collect
            val back = last?.let { place.index < it.index || (place.index == it.index && place.offset < it.offset) } == true
            last = place
            onMoved(place.atEnd, back)
        }
    }
    val lastRow = ROWS_ABOVE + ui.replies.size + ui.written.size - (if (ui.hasMore) 0 else 1)
    LaunchedEffect(ui.following, lastRow, ui.written.lastOrNull() ?: ui.replies.lastOrNull()) {
        if (ui.following) scrollAfterFinger(listState) {
            listState.scrollToItem(lastRow)
            listState.scrollBy(TO_THE_END)
        }
    }
    Box(Modifier.fillMaxSize()) {
        LazyColumn(state = listState, contentPadding = PaddingValues(vertical = 8.dp), modifier = Modifier.fillMaxSize()) {
            item(key = "root") {
                Message { MessageContent(root, mentions, links, downloads, actions.attachments, onOpenImage = { openedImage = it }, onOpenOriginal = actions.writing.onOpenOriginal) }
            }
            item(key = "count") {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        if (ui.replyCount == 0) stringResource(R.string.thread_empty) else pluralStringResource(R.plurals.thread_replies, ui.replyCount, ui.replyCount),
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.semantics { heading() },
                    )
                    HorizontalDivider(Modifier.weight(1f))
                }
            }
            // By the key and not the id: an own reply stays the same row once the server has it.
            items(ui.replies, key = { it.key }) { reply -> Reply(reply, ui.editing, mentions, actions, onDelete) }
            if (ui.hasMore) {
                item(key = "more") {
                    Column(Modifier.fillMaxWidth().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        if (ui.loadingMore) {
                            CircularProgressIndicator(Modifier.padding(12.dp).size(24.dp), strokeWidth = 2.dp)
                        } else {
                            TextButton(onClick = actions.onLoadMore) { Text(stringResource(R.string.thread_load_more)) }
                        }
                        if (ui.moreFailed) {
                            Text(
                                stringResource(R.string.thread_load_failed),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                        }
                    }
                }
            }
            items(ui.written, key = { it.key }) { reply -> Reply(reply, ui.editing, mentions, actions, onDelete) }
        }
        if (ui.newCount > 0 && !ui.following) {
            Button(
                onClick = actions.onGoToEnd,
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
            ) {
                Text(pluralStringResource(R.plurals.thread_new_replies, ui.newCount, ui.newCount))
            }
        }
    }
    val images = if (root.deleted) emptyList() else root.attachments.filter { it.isImagePreview && it.status == "READY" }
    val page = images.indexOfFirst { it.fileId.equals(openedImage, ignoreCase = true) }
    LaunchedEffect(page) { if (page < 0) openedImage = null }
    if (page >= 0) {
        ImageViewerDialog(images, page, links, downloads, actions.attachments, onClose = { openedImage = null })
    }
}

@Composable
private fun Reply(reply: FeedItem, editing: MessageEdit?, mentions: MentionNames, actions: ThreadActions, onDelete: (FeedItem) -> Unit) =
    MessageView(reply, onRetry = actions.onSendAgain, onEdit = actions.writing.onEdit, onDelete = onDelete, editing = editing, mentions = mentions)

@Composable
private fun Message(content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) { content() }
}

/** Under a message with replies: who answered last, how many there are, and when the last one came. One node for TalkBack. */
@Composable
internal fun ThreadLine(thread: FeedThread, onOpen: (() -> Unit)?, modifier: Modifier = Modifier) {
    // The time goes on without a change of the thread.
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(DateUtils.MINUTE_IN_MILLIS)
            value = System.currentTimeMillis()
        }
    }
    val replies = pluralStringResource(R.plurals.thread_replies, thread.replyCount, thread.replyCount)
    val ago = if (now - thread.lastReplyAt < DateUtils.MINUTE_IN_MILLIS) {
        // Also when the server's clock is ahead.
        stringResource(R.string.thread_just_now)
    } else {
        DateUtils.getRelativeTimeSpanString(thread.lastReplyAt, now, DateUtils.MINUTE_IN_MILLIS).toString()
    }
    val label = stringResource(if (onOpen == null) R.string.thread_line_closed else R.string.thread_line, replies, ago)
    val unknown = stringResource(R.string.feed_unknown_author)
    Box(modifier.fillMaxWidth().then(if (onOpen == null) Modifier else Modifier.clickable(role = Role.Button, onClick = onOpen))) {
        Row(
            Modifier.heightIn(min = 48.dp).padding(horizontal = 16.dp).clearAndSetSemantics { contentDescription = label },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (thread.repliers.isNotEmpty()) {
                Row(horizontalArrangement = Arrangement.spacedBy((-6).dp)) { thread.repliers.forEach { Initials(it ?: unknown) } }
            }
            Text(replies, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, maxLines = 1)
            Text(
                stringResource(R.string.thread_last_reply, ago),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** The first letters of the first two words, whole characters also outside the basic plane. */
internal fun initialsOf(name: String): String =
    name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }.take(2).joinToString("") { String(Character.toChars(it.codePointAt(0))) }.uppercase()

@Composable
private fun Initials(name: String) {
    Surface(
        shape = CircleShape,
        color = MaterialTheme.colorScheme.secondaryContainer,
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        modifier = Modifier.size(24.dp).border(1.dp, MaterialTheme.colorScheme.background, CircleShape),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Text(initialsOf(name), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Medium, maxLines = 1)
        }
    }
}
