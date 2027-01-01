package app.mobile.ui.feed

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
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
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mobile.R
import app.mobile.chats.ChannelPin
import app.mobile.chats.PinsState
import app.mobile.data.local.attachments
import app.mobile.data.local.previewBody
import app.mobile.ui.markdown.Markdown
import app.mobile.ui.markdown.MentionNames
import app.mobile.ui.markdown.plainText

/** What the reader does with the pinned messages. */
internal data class PinsActions(
    /** The list came on screen, or its read had failed. */
    val onReload: () -> Unit = {},
    /** Leads the feed to the message with this `seq`. */
    val onJump: (Long) -> Unit = {},
    /** By the message's id. */
    val onUnpin: (String) -> Unit = {},
    val onDismissNotice: () -> Unit = {},
)

/** "Pinned" in the title bar of [channelId], with the view model of the feed below it. */
@Composable
fun PinsRoute(channelId: String) {
    val viewModel: FeedViewModel = viewModel(key = "feed:$channelId")
    val state by viewModel.pins.collectAsStateWithLifecycle()
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val archived by viewModel.archived.collectAsStateWithLifecycle()
    val names by viewModel.memberNames.collectAsStateWithLifecycle()
    val readerId by viewModel.readerId.collectAsStateWithLifecycle()
    val unknown = stringResource(R.string.feed_unknown_author)
    val mentions = remember(names, readerId, unknown) { MentionNames(names, readerId, unknown) }
    PinsButton(
        state, mentions, archived, notice,
        PinsActions(
            onReload = viewModel::reloadPins,
            onJump = viewModel::jumpTo,
            onUnpin = { viewModel.setPinned(it, on = false) },
            onDismissNotice = viewModel::consumeNotice,
        ),
    )
}

/** The button with the number of pinned messages, and their list over the feed once it is pressed. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PinsButton(state: PinsState?, mentions: MentionNames, archived: Boolean, notice: FeedNotice?, actions: PinsActions) {
    var isOpen by rememberSaveable { mutableStateOf(false) }
    val count = state?.pins?.size ?: 0
    IconButton(onClick = { isOpen = true }) {
        BadgedBox(badge = { if (count > 0) Badge(Modifier.clearAndSetSemantics {}) { Text(if (count > MOST_COUNTED) "$MOST_COUNTED+" else "$count") } }) {
            Icon(
                painterResource(R.drawable.ic_pin),
                contentDescription = if (count > 0) stringResource(R.string.pins_title_count, count) else stringResource(R.string.pins_title),
            )
        }
    }
    if (!isOpen) return
    LaunchedEffect(Unit) { actions.onReload() }
    // It takes the window's focus, so nothing counts as read behind it.
    ModalBottomSheet(onDismissRequest = { isOpen = false }) {
        PinnedMessages(
            state, mentions, archived, notice,
            actions.copy(
                onJump = { seq ->
                    // First: the feed reads again only without the sheet over it.
                    isOpen = false
                    actions.onJump(seq)
                },
            ),
        )
    }
}

@Composable
internal fun PinnedMessages(state: PinsState?, mentions: MentionNames, archived: Boolean, notice: FeedNotice?, actions: PinsActions) {
    Column(Modifier.fillMaxWidth()) {
        Text(
            stringResource(R.string.pins_list),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
        )
        // The feed has the same one, out of sight now.
        if (notice != null) Box(Modifier.semantics { liveRegion = LiveRegionMode.Polite }) { NoticeRow(notice, actions.onDismissNotice) }
        val pins = state?.pins
        val isLoading = state == null || state.loading || (pins == null && !state.failed)
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 24.dp)) {
            // A list that could not be read again stays, but may be out of date.
            if (state?.failed == true && (pins != null || !isLoading)) item(key = "failed") { LoadFailed(isLoading, actions.onReload) }
            if (pins == null) {
                if (isLoading) item(key = "loading") { Loading() }
            } else if (pins.isEmpty()) {
                item(key = "empty") {
                    Text(
                        stringResource(R.string.pins_empty),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(24.dp),
                    )
                }
            } else {
                items(pins, key = { it.messageId }) { pin ->
                    PinRow(pin, mentions, canUnpin = !archived, isChanging = pin.messageId in state.changing, actions)
                    HorizontalDivider()
                }
            }
        }
    }
}

@Composable
private fun Loading() {
    val label = stringResource(R.string.pins_loading)
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.semantics { contentDescription = label })
    }
}

@Composable
private fun LoadFailed(isLoading: Boolean, onReload: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(R.string.pins_load_failed),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            // The pins may have gone with it (UL-1122).
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
        )
        TextButton(onClick = onReload, enabled = !isLoading) { Text(stringResource(R.string.action_retry)) }
    }
}

/** TalkBack: the message as one node that leads to it, then "Unpin". */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PinRow(pin: ChannelPin, mentions: MentionNames, canUnpin: Boolean, isChanging: Boolean, actions: PinsActions) {
    val message = pin.message
    val author = mentions.nameOf(message.authorId.lowercase())
    val at = time(message.createdAt)
    val files = remember(message.attachmentsJson) { message.attachments().joinToString { it.name } }
    val body = message.previewBody()
    val text = remember(body, mentions, files) { listOf(plainText(body, mentions), files).filter { it.isNotBlank() }.joinToString(" ") }
    val goTo = stringResource(R.string.pins_go_to, author)
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) {
            Column(Modifier.padding(start = 16.dp, top = 10.dp, bottom = 10.dp, end = 8.dp).clearAndSetSemantics {}, verticalArrangement = Arrangement.spacedBy(2.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    Text(author, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text(at, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (body.isNotBlank()) Collapsed { Markdown(body, mentions = mentions) }
                if (files.isNotEmpty()) Text(files, style = MaterialTheme.typography.bodySmall, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            // Over the text, whose links and code would take the tap.
            Box(
                Modifier.matchParentSize()
                    .clickable(onClickLabel = goTo, role = Role.Button) { message.seq?.let(actions.onJump) }
                    .semantics { contentDescription = "$author, $at. $text" },
            )
        }
        if (canUnpin) {
            IconButton(onClick = { actions.onUnpin(pin.messageId) }, enabled = !isChanging) {
                Icon(painterResource(R.drawable.ic_unpin), contentDescription = stringResource(R.string.pins_unpin_of, author, text.take(SPOKEN_TEXT)))
            }
        }
    }
}

/** At most [LINES] lines of [content], with a sign that there is more. */
@Composable
internal fun Collapsed(content: @Composable () -> Unit) {
    val highest = with(LocalDensity.current) { (MaterialTheme.typography.bodyMedium.lineHeight * LINES).roundToPx() }
    var isCut by remember { mutableStateOf(false) }
    Box(
        Modifier.clipToBounds().layout { measurable, constraints ->
            val whole = measurable.measure(constraints.copy(maxHeight = Constraints.Infinity))
            isCut = whole.height > highest
            layout(whole.width, minOf(whole.height, highest)) { whole.place(0, 0) }
        },
    ) { content() }
    if (isCut) Text("…", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private const val LINES = 6
private const val MOST_COUNTED = 99

/** Enough to tell two messages of one author apart. */
internal const val SPOKEN_TEXT = 100
