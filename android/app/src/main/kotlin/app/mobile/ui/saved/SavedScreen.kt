package app.mobile.ui.saved

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mobile.R
import app.mobile.chats.SavedEntry
import app.mobile.chats.SavedListState
import app.mobile.chats.SavedNotice
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.attachments
import app.mobile.data.local.previewBody
import app.mobile.ui.feed.Collapsed
import app.mobile.ui.feed.OpenRequest
import app.mobile.ui.feed.SPOKEN_TEXT
import app.mobile.ui.feed.time
import app.mobile.ui.markdown.Markdown
import app.mobile.ui.markdown.MentionNames
import app.mobile.ui.markdown.plainText

/** What the reader does with the saved messages. */
internal data class SavedActions(
    val onBack: () -> Unit = {},
    val onReload: () -> Unit = {},
    val onOlder: () -> Unit = {},
    val onOpen: (OpenRequest) -> Unit = {},
    val onRemove: (SavedEntry) -> Unit = {},
    val onDismissNotice: () -> Unit = {},
)

/** The reader's saved messages of the workspace (UL-606). [conversationName] names a conversation that is in the lists. */
@Composable
fun SavedRoute(conversationName: (String) -> String?, onOpen: (OpenRequest) -> Unit, onBack: () -> Unit, viewModel: SavedViewModel = viewModel()) {
    val state by viewModel.list.collectAsStateWithLifecycle()
    val names by viewModel.names.collectAsStateWithLifecycle()
    val readerId by viewModel.readerId.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    DisposableEffect(viewModel) {
        viewModel.show()
        onDispose { viewModel.hide() }
    }
    val leave = {
        viewModel.consumeNotice()
        onBack()
    }
    BackHandler(onBack = leave)
    val unknown = stringResource(R.string.feed_unknown_author)
    val mentions = remember(names, readerId, unknown) { MentionNames(names, readerId, unknown) }
    SavedScreen(
        state, mentions, notice, conversationName,
        SavedActions(leave, viewModel::reload, viewModel::loadOlder, onOpen, viewModel::remove, viewModel::consumeNotice),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SavedScreen(
    state: SavedListState?,
    mentions: MentionNames,
    notice: SavedNotice.Kind?,
    conversationName: (String) -> String?,
    actions: SavedActions,
) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = { Text(stringResource(R.string.saved_title), maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                IconButton(onClick = actions.onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                }
            },
        )
        if (notice != null) {
            Problem(noticeText(notice), stringResource(R.string.action_close), actions.onDismissNotice, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        }
        val entries = state?.entries
        val isLoading = state == null || state.loading || (entries == null && !state.failed)
        // Under the last row, so that the "New message" button never covers it.
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
            // A list that could not be read again stays, but may be out of date.
            if (state?.failed == true && (entries != null || !isLoading)) {
                // The rows may have gone with it (UL-1122).
                item(key = "failed") { Problem(R.string.saved_load_failed, stringResource(R.string.action_retry), actions.onReload, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, isEnabled = !isLoading) }
            }
            if (entries == null) {
                if (isLoading) item(key = "loading") { Loading() }
                return@LazyColumn
            }
            if (entries.isEmpty() && !state.hasOlder) {
                item(key = "empty") { Hint(if (state.hidesClosed) R.string.saved_all_closed else R.string.saved_empty) }
                return@LazyColumn
            }
            item(key = "hint") { Hint(R.string.saved_hint) }
            items(entries, key = { it.messageId }) { entry ->
                SavedRow(entry, channelLabel(entry.kind, entry.channelName, conversationName(entry.message.channelId)), mentions, actions)
                HorizontalDivider()
            }
            if (state.olderFailed) {
                item(key = "older-failed") { Problem(R.string.saved_load_failed, stringResource(R.string.action_retry), actions.onOlder, isEnabled = !state.loadingOlder) }
            } else if (state.loadingOlder) {
                item(key = "older-loading") { Loading() }
            } else if (state.hasOlder) {
                item(key = "older") {
                    Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) {
                        TextButton(onClick = actions.onOlder) { Text(stringResource(R.string.saved_older)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Hint(text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
    )
}

@Composable
private fun Loading() {
    val label = stringResource(R.string.saved_loading)
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.semantics { contentDescription = label })
    }
}

@Composable
private fun Problem(text: Int, action: String, onAction: () -> Unit, modifier: Modifier = Modifier, isEnabled: Boolean = true) {
    Row(modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(text),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onAction, enabled = isEnabled) { Text(action) }
    }
}

/** A channel by its name; a conversation by the people in it, as the list of conversations names it. */
@Composable
internal fun channelLabel(kind: ConversationKind?, channelName: String?, known: String?): String = when (kind) {
    ConversationKind.CHANNEL -> "# ${channelName ?: known.orEmpty()}"
    ConversationKind.DIRECT -> known ?: stringResource(R.string.saved_direct)
    ConversationKind.GROUP -> known ?: stringResource(R.string.saved_group)
    null -> channelName ?: known ?: stringResource(R.string.saved_conversation)
}

/** TalkBack: the message as one node that leads to it, then "Remove from saved". */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SavedRow(entry: SavedEntry, channel: String, mentions: MentionNames, actions: SavedActions) {
    val message = entry.message
    val author = mentions.nameOf(message.authorId.lowercase())
    val at = time(message.createdAt)
    val files = remember(message.attachmentsJson) { message.attachments().joinToString { it.name } }
    val body = message.previewBody()
    val deleted = stringResource(if (message.deletedByModerator) R.string.feed_deleted_by_moderator else R.string.feed_deleted)
    val text = remember(message.deleted, deleted, body, mentions, files) {
        if (message.deleted) deleted else listOf(plainText(body, mentions), files).filter { it.isNotBlank() }.joinToString(" ")
    }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Column(Modifier.padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 8.dp).clearAndSetSemantics {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(channel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    Text(author, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(at, style = MaterialTheme.typography.labelSmall, color = quiet)
                }
                if (message.deleted) {
                    Text(deleted, style = MaterialTheme.typography.bodyMedium, fontStyle = FontStyle.Italic, color = quiet)
                } else {
                    if (body.isNotBlank()) Collapsed { Markdown(body, mentions = mentions) }
                    if (files.isNotEmpty()) Text(files, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            // Over the text, whose links and code would take the tap.
            Box(
                Modifier.matchParentSize()
                    .clickable(onClickLabel = stringResource(R.string.saved_open), role = Role.Button) { actions.onOpen(OpenRequest(message.channelId, message.seq)) }
                    .semantics { contentDescription = "$channel. $author, $at. $text" },
            )
        }
        IconButton(onClick = { actions.onRemove(entry) }, enabled = !entry.isRemoving) {
            val label = stringResource(R.string.saved_remove_of, author, text.take(SPOKEN_TEXT))
            if (entry.isRemoving) {
                CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = label }, strokeWidth = 2.dp)
            } else {
                Icon(painterResource(R.drawable.ic_bookmark_remove), contentDescription = label)
            }
        }
    }
}

private fun noticeText(notice: SavedNotice.Kind): Int = when (notice) {
    SavedNotice.Kind.SAVE_FAILED -> R.string.saved_change_failed
    SavedNotice.Kind.REMOVE_FAILED -> R.string.saved_remove_failed
    SavedNotice.Kind.MESSAGE_GONE -> R.string.feed_change_gone
    SavedNotice.Kind.UNCLEAR -> R.string.saved_unclear_here
}
