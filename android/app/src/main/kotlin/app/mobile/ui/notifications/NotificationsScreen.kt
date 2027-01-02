package app.mobile.ui.notifications

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.notifications.NotificationListState
import app.mobile.notifications.NotificationRow
import app.mobile.notifications.NotificationText
import app.mobile.ui.feed.time
import app.mobile.ui.tasks.CenteredMessage
import app.mobile.ui.tasks.atMostHalf
import app.mobile.ui.tasks.formatTaskInstant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.launch

/** What the reader does in the notification centre. */
internal data class NotificationsActions(
    val onBack: () -> Unit = {},
    val onReload: () -> Unit = {},
    val onOlder: () -> Unit = {},
    val onOpen: (NotificationRow) -> Unit = {},
    val onRead: (NotificationRow) -> Unit = {},
    val onReadAll: () -> Unit = {},
    val onRetryRead: () -> Unit = {},
)

/** The notification centre (UL-671), in the place of the list of chats. */
@Composable
fun NotificationsRoute(viewModel: NotificationsViewModel, openTask: OpenTask, onBack: () -> Unit) {
    val state by viewModel.list.collectAsStateWithLifecycle()
    val opening by viewModel.opening.collectAsStateWithLifecycle()
    DisposableEffect(viewModel) {
        viewModel.show()
        onDispose { viewModel.hide() }
    }
    NotificationsScreen(
        state, opening,
        NotificationsActions(onBack, viewModel::reload, viewModel::loadOlder, { viewModel.open(it, openTask) }, viewModel::markRead, viewModel::readAll, viewModel::retryRead),
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun NotificationsScreen(state: NotificationListState, opening: NotificationOpening?, actions: NotificationsActions) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = { Text(stringResource(R.string.notifications_title), modifier = Modifier.semantics { heading() }) },
            navigationIcon = {
                IconButton(onClick = actions.onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                }
            },
        )
        ReadAll(state, actions.onReadAll)
        val rows = state.rows
        // Not for a row that leads nowhere any more.
        val failed = opening?.takeIf { it.hasFailed }?.let { rows?.firstOrNull { row -> row.id == it.id && row.target != null } }
        // Only what the reader pulled for turns the indicator: reads of its own are quiet.
        var isPulled by remember { mutableStateOf(false) }
        LaunchedEffect(state.loading) { if (!state.loading) isPulled = false }
        val list = rememberLazyListState()
        val news = rememberNews(rows, list)
        var problemsHeight by remember { mutableIntStateOf(0) }
        PullToRefreshBox(
            isRefreshing = isPulled && state.loading,
            onRefresh = {
                isPulled = true
                actions.onReload()
            },
            modifier = Modifier.fillMaxSize(),
        ) {
            // The last row can always be scrolled out from under what failed.
            LazyColumn(Modifier.fillMaxSize(), list, contentPadding = PaddingValues(bottom = 16.dp + with(LocalDensity.current) { problemsHeight.toDp() })) {
                if (rows == null) {
                    if (state.failed) item(key = "failed") { Problem(R.string.notifications_load_failed, isEnabled = !state.loading, actions.onReload) }
                    else item(key = "loading") { CenteredMessage(stringResource(R.string.notifications_loading), progress = true) }
                    return@LazyColumn
                }
                if (rows.isEmpty() && !state.hasOlder) {
                    item(key = "empty") { CenteredMessage(stringResource(R.string.notifications_empty)) }
                    return@LazyColumn
                }
                items(rows, key = { it.id }) { row ->
                    NotificationItem(row, isOpening = opening?.id == row.id && !opening.hasFailed, { actions.onOpen(row) }, { actions.onRead(row) })
                    HorizontalDivider()
                }
                if (state.olderFailed) {
                    item(key = "older-failed") { Problem(R.string.notifications_older_failed, isEnabled = !state.loadingOlder, actions.onOlder) }
                } else if (state.loadingOlder) {
                    item(key = "older-loading") { CenteredMessage(stringResource(R.string.notifications_loading), progress = true) }
                } else if (state.hasOlder) {
                    item(key = "older") {
                        Column(Modifier.fillMaxWidth().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            TextButton(onClick = actions.onOlder) { Text(stringResource(R.string.notifications_older), textAlign = TextAlign.Center) }
                        }
                    }
                }
            }
            if (news.isAbove) {
                val scope = rememberCoroutineScope()
                FilledTonalButton(
                    onClick = { scope.launch { list.scrollToItem(0) } },
                    modifier = Modifier.align(Alignment.TopCenter).padding(8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                ) { Text(stringResource(R.string.notifications_newer), textAlign = TextAlign.Center) }
            }
            // Over the list, wherever the reader is in it: it moves no row under a finger. In a short window it scrolls, and leaves the list half of it.
            Column(Modifier.align(Alignment.BottomCenter).atMostHalfHigh().onSizeChanged { problemsHeight = it.height }.verticalScroll(rememberScrollState())) {
                if (failed != null) FloatingProblem { Problem(R.string.notifications_open_failed, isEnabled = true) { actions.onOpen(failed) } }
                if (state.readFailed) FloatingProblem { Problem(R.string.notifications_read_failed, isEnabled = true, actions.onRetryRead) }
                if (state.failed && rows != null) FloatingProblem { Problem(R.string.notifications_load_failed, isEnabled = !state.loading, actions.onReload) }
            }
        }
    }
}

/** Always in its place, so that it moves no row. Whoever pressed it hears what came of it. */
@Composable
private fun ReadAll(state: NotificationListState, onReadAll: () -> Unit) {
    var isPressed by remember { mutableStateOf(false) }
    val told = when {
        state.isReadingAll -> stringResource(R.string.notifications_reading_all)
        !state.hasUnread -> stringResource(R.string.notifications_all_read).takeIf { isPressed }
        else -> null
    }
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), Arrangement.End, Alignment.CenterVertically) {
        if (state.isReadingAll) CircularProgressIndicator(Modifier.size(20.dp).clearAndSetSemantics {}, strokeWidth = 2.dp)
        TextButton(
            onClick = {
                isPressed = true
                onReadAll()
            },
            enabled = state.hasUnread && !state.isReadingAll,
            modifier = Modifier.semantics {
                if (told != null) stateDescription = told
                if (isPressed) liveRegion = LiveRegionMode.Polite
            },
        ) { Text(stringResource(R.string.notifications_read_all), textAlign = TextAlign.Center) }
    }
}

/** [isAbove]: rows came above the ones on screen, and the reader has not been there since. */
private class News {
    var top by mutableStateOf<String?>(null)
    var isAbove by mutableStateOf(false)

    companion object {
        val Saver = listSaver<News, String?>({ listOf(it.top, "new".takeIf { _ -> it.isAbove }) }) { (top, isAbove) -> News().also { it.top = top; it.isAbove = isAbove != null } }
    }
}

/** Known before the first layout too, when a restored place is there and `canScrollBackward` is not. */
private val LazyListState.isAtTop: Boolean get() = firstVisibleItemIndex == 0 && firstVisibleItemScrollOffset == 0

/** The list keeps the row that is on top of the screen in its place. Whoever is at the very top goes on seeing the newest, and anybody else is told. */
@Composable
private fun rememberNews(rows: List<NotificationRow>?, list: LazyListState): News {
    val news = rememberSaveable(saver = News.Saver) { News() }
    val top = rows?.firstOrNull()?.id
    // Before the new rows are laid out: the place is still that among the old ones.
    SideEffect {
        if (top == news.top) return@SideEffect
        news.top = top
        if (list.isAtTop) list.requestScrollToItem(0) else news.isAbove = true
    }
    LaunchedEffect(list) { snapshotFlow { list.isAtTop }.collect { if (it) news.isAbove = false } }
    return news
}

private fun Modifier.atMostHalfHigh(): Modifier = layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minHeight = 0, maxHeight = constraints.maxHeight / 2))
    layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
}

/** The newest one comes into view, where the room for them is too short for all: one that is scrolled out is not told to TalkBack. */
@Composable
private fun FloatingProblem(content: @Composable () -> Unit) {
    val place = remember { BringIntoViewRequester() }
    LaunchedEffect(place) { place.bringIntoView() }
    Surface(Modifier.bringIntoViewRequester(place).fillMaxWidth().padding(8.dp), shape = MaterialTheme.shapes.medium, tonalElevation = 3.dp, shadowElevation = 3.dp, content = content)
}

/**
 * One node for TalkBack. A tap opens what the row is about, which also marks it as read; one that leads nowhere is marked, and ends the opening
 * of another. The button marks it without opening, as on the web; for TalkBack that is an action of the row.
 */
@Composable
private fun NotificationItem(row: NotificationRow, isOpening: Boolean, onOpen: () -> Unit, onRead: () -> Unit) {
    val text = notificationText(row.text)
    val at = time(row.createdAt)
    val label = listOfNotNull(stringResource(R.string.notifications_unread).takeIf { row.isUnread }, text, at).joinToString(". ")
    val openingLabel = stringResource(R.string.notifications_opening)
    val readLabel = stringResource(R.string.notifications_mark_read)
    val click = when {
        row.target != null -> Modifier.clickable(onClickLabel = stringResource(R.string.notifications_open), role = Role.Button, onClick = onOpen)
        row.isUnread -> Modifier.clickable(onClickLabel = readLabel, role = Role.Button, onClick = onOpen)
        else -> Modifier
    }
    Row(
        Modifier.fillMaxWidth().then(click)
            .semantics(mergeDescendants = true) {
                contentDescription = label
                if (isOpening) stateDescription = openingLabel
                if (row.isUnread && row.target != null) customActions = listOf(CustomAccessibilityAction(readLabel) { true.also { onRead() } })
            }
            .padding(start = 4.dp, end = 4.dp, top = 12.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        // Its room and that of the button are there from the start: a tap moves no text.
        Box(Modifier.padding(top = 8.dp).size(8.dp).then(if (row.isUnread) Modifier.background(MaterialTheme.colorScheme.primary, CircleShape) else Modifier))
        Column(Modifier.weight(1f).clearAndSetSemantics {}, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(text, style = MaterialTheme.typography.bodyLarge, fontWeight = if (row.isUnread) FontWeight.SemiBold else null)
            Text(at, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Box(Modifier.size(48.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
            if (isOpening) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            else if (row.isUnread) IconButton(onClick = onRead) { Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        }
    }
}

@Composable
private fun notificationText(text: NotificationText): String {
    val someone = stringResource(R.string.notifications_someone)
    return when (text) {
        is NotificationText.MentionInChannel -> stringResource(R.string.notifications_mention_channel, text.author ?: someone, text.channel)
        is NotificationText.MentionInDirect -> stringResource(R.string.notifications_mention_direct, text.author ?: someone)
        is NotificationText.MentionDeleted -> stringResource(R.string.notifications_mention_deleted, text.author ?: someone)
        NotificationText.MentionHidden -> stringResource(R.string.notifications_mention_hidden, someone)
        is NotificationText.RepliesInChannel -> pluralStringResource(R.plurals.notifications_replies_channel, text.count, text.count, text.channel)
        is NotificationText.RepliesInDirect -> pluralStringResource(R.plurals.notifications_replies_direct, text.count, text.count)
        NotificationText.RepliesHidden -> stringResource(R.string.notifications_replies_hidden)
        is NotificationText.TaskAssigned -> stringResource(R.string.notifications_task_assigned, text.author ?: someone, text.key, text.title)
        is NotificationText.TaskBlocked -> stringResource(R.string.notifications_task_blocked, text.author ?: someone, text.key, text.title)
        is NotificationText.TaskDue -> stringResource(R.string.notifications_task_due, text.key, formatTaskInstant(text.dueAt.atOffset(ZoneOffset.UTC)), text.title)
        NotificationText.TaskHidden -> stringResource(R.string.notifications_task_hidden)
        is NotificationText.Standup -> stringResource(R.string.notifications_standup, text.project, DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).format(text.date))
        NotificationText.StandupHidden -> stringResource(R.string.notifications_standup_hidden)
        NotificationText.Other -> stringResource(R.string.notifications_other)
    }
}

@Composable
private fun Problem(text: Int, isEnabled: Boolean, onRetry: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(text),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f).semantics { liveRegion = LiveRegionMode.Polite },
        )
        TextButton(onClick = onRetry, enabled = isEnabled, modifier = Modifier.atMostHalf()) { Text(stringResource(R.string.action_retry), textAlign = TextAlign.Center) }
    }
}
