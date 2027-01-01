package app.mobile.ui.tasks

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.tasks.Place
import app.mobile.tasks.TaskBase
import app.mobile.tasks.TaskChoices
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskSource
import app.mobile.ui.profile.FocusAfter
import java.time.OffsetDateTime

/** The card of one task, built as sections so checklist, files and history slot in later. Its fields are edited in place (UL-637, UL-1048). */
@Composable
fun TaskCardRoute(
    route: TaskRoute,
    viewModel: TasksViewModel,
    showBack: Boolean,
    onBack: () -> Unit,
    onOpenChannel: (String) -> Unit,
    /** The list beside or under the card is that of "Projects", and not "My work". */
    isOverProject: Boolean = true,
) {
    val ui by viewModel.ui.collectAsStateWithLifecycle()
    val now by viewModel.now.collectAsStateWithLifecycle()
    val placeKey by viewModel.placeKey.collectAsStateWithLifecycle()
    LaunchedEffect(route, placeKey) {
        if (placeKey != null) viewModel.showCard(route, isOverProject)
    }
    DisposableEffect(route) {
        onDispose { viewModel.hideCard(route) }
    }
    val item = ui.tasks.item(route)
    val card = ui.tasks.cards[route.taskKey]
    val place = ui.tasks.place
    val notKept by viewModel.editsNotKept.collectAsStateWithLifecycle()
    val actions = remember(viewModel, place, route) { cardActions(viewModel, place, route) }
    TaskCard(
        route = route,
        item = item,
        now = now,
        source = card?.source,
        failure = card?.failure,
        showBack = showBack,
        onBack = onBack,
        onRetry = { viewModel.showCard(route, isOverProject) },
        onOpenChannel = onOpenChannel,
        editing = TaskEditing(
            actions,
            ui.tasks.edits[route.taskKey].orEmpty(),
            ui.tasks.drafts[route.taskKey].orEmpty(),
            ui.tasks.columns[route.projectKey] ?: TaskChoices(),
            ui.tasks.people[route.projectKey] ?: TaskChoices(),
            notKept.fieldsOf(place?.slug, route.taskKey),
        ),
        hasUnsavedText = ui.tasks.hasUnsavedText(route.taskKey),
    )
}

/** For the task of [place], also when another workspace opens under the finger: there the same key is another task. */
internal fun cardActions(viewModel: TasksViewModel, place: Place?, route: TaskRoute): TaskEditActions = object : TaskEditActions {
    private val unsaved get() = viewModel.unsaved(place)

    override fun save(value: TaskFieldValue, base: TaskBase) { unsaved?.save(route, value, base) }
    override fun retry(field: TaskField, seen: TaskBase) { unsaved?.retry(route, field, seen) }
    override fun dismiss(field: TaskField) { unsaved?.dismiss(route, field) }
    override fun beginTyping(field: TaskField, seen: TaskBase) { unsaved?.beginTyping(route, field, seen) }
    override fun type(field: TaskField, text: String) { unsaved?.type(route, field, text) }
    override fun cancelTyping(field: TaskField) { unsaved?.cancelTyping(route, field) }
    override fun saveTyped(field: TaskField) { unsaved?.saveTyped(route, field) }
    override fun readChoices() = viewModel.readChoices(route)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskCard(
    route: TaskRoute,
    item: TaskItem?,
    now: OffsetDateTime,
    source: TaskSource?,
    failure: TaskFailure?,
    showBack: Boolean,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onOpenChannel: (String) -> Unit,
    editing: TaskEditing = TaskEditing(),
    hasUnsavedText: Boolean = false,
) {
    // A card that closes under the reader says why, and TalkBack or a keyboard goes on from there.
    var wasShown by rememberSaveable(route.projectKey, route.taskKey) { mutableStateOf(false) }
    LaunchedEffect(item != null) { if (item != null) wasShown = true }
    val reason = remember { FocusRequester() }
    FocusAfter(failure.takeIf { wasShown && it?.isLoss == true }, reason)
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = { Text(item?.title ?: route.taskKey, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            navigationIcon = {
                if (showBack) {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                    }
                }
            },
        )
        PullToRefreshBox(
            isRefreshing = item == null && failure == null,
            onRefresh = onRetry,
            modifier = Modifier.fillMaxSize(),
        ) {
            when {
                failure?.isLoss == true -> CardFailure(failure, onBack, hasUnsavedText, editing, reason)
                item == null && failure != null -> CardFailure(failure, onBack, hasUnsavedText, editing, reason, retry = onRetry)
                item == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator()
                        Text(stringResource(R.string.task_view_loading), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
                else -> LazyColumn(Modifier.fillMaxSize()) {
                    if (failure != null) {
                        item(key = "refresh-failed") {
                            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                                Text(stringResource(R.string.task_view_refresh_failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    stringResource(R.string.task_view_refresh_failed_hint),
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    style = MaterialTheme.typography.bodySmall,
                                )
                            }
                        }
                    }
                    item(key = "head") {
                        TaskHead(item, now, editing)
                    }
                    item(key = "description") {
                        CardSection(stringResource(R.string.task_view_description)) {
                            TextFieldRows(TaskField.DESCRIPTION, item, editing) {
                                SelectionContainer {
                                    Text(
                                        item.description.ifEmpty { stringResource(R.string.task_view_no_description) },
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = if (item.description.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                                    )
                                }
                            }
                        }
                    }
                    if (source != null) {
                        item(key = "source") {
                            SourceSection(source, onOpenChannel)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskHead(item: TaskItem, now: OffsetDateTime, editing: TaskEditing) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(item.key, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
        TextFieldRows(TaskField.TITLE, item, editing) {
            Text(item.title, style = MaterialTheme.typography.headlineSmall, modifier = Modifier.semantics { heading() })
        }
        HorizontalDivider()
        StatusRows(item, editing)
        AssigneeRows(item, editing)
        PriorityRows(item, editing)
        DueRows(item, item.isOverdue(now), now, editing)
        FactRow(stringResource(R.string.task_view_author), item.authorName)
        FactRow(stringResource(R.string.task_view_created), formatTaskInstant(item.createdAt))
    }
}

@Composable
private fun FactRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(0.36f))
        Text(value, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(0.64f))
    }
}

@Composable
private fun CardSection(title: String, content: @Composable () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, modifier = Modifier.semantics { heading() })
        content()
    }
}

@Composable
private fun SourceSection(source: TaskSource, onOpenChannel: (String) -> Unit) {
    val channelId = source.openChannelId
    CardSection(stringResource(R.string.task_source_title)) {
        Surface(shape = MaterialTheme.shapes.medium, tonalElevation = 1.dp, modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    source.deleted -> Text(stringResource(R.string.task_source_deleted), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    channelId == null -> Text(stringResource(R.string.task_source_no_access), color = MaterialTheme.colorScheme.onSurfaceVariant)
                    else -> {
                        source.authorName?.let { Text(it, style = MaterialTheme.typography.labelLarge) }
                        source.preview?.let { Text(it, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis) }
                    }
                }
                if (channelId != null) {
                    TextButton(onClick = { onOpenChannel(channelId) }) {
                        Text(stringResource(R.string.task_source_open))
                    }
                }
            }
        }
    }
}

@Composable
private fun CardFailure(failure: TaskFailure, onBack: () -> Unit, hasUnsavedText: Boolean, editing: TaskEditing, reason: FocusRequester, retry: (() -> Unit)? = null) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            when (failure) {
                TaskFailure.TASK_GONE -> stringResource(R.string.task_view_not_found)
                TaskFailure.FORBIDDEN -> stringResource(R.string.task_view_forbidden)
                TaskFailure.PROJECT_GONE -> stringResource(R.string.task_project_not_found)
                TaskFailure.WORKSPACE_GONE -> stringResource(R.string.task_workspace_not_found)
                else -> stringResource(R.string.task_view_load_failed)
            },
            style = MaterialTheme.typography.titleMedium,
            textAlign = TextAlign.Center,
            modifier = Modifier.focusRequester(reason).focusable().semantics { liveRegion = LiveRegionMode.Polite },
        )
        when (failure) {
            TaskFailure.TASK_GONE -> Text(stringResource(R.string.task_view_not_found_hint), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TaskFailure.FORBIDDEN -> Text(stringResource(R.string.task_view_forbidden_hint), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TaskFailure.WORKSPACE_GONE -> Text(stringResource(R.string.task_workspace_not_found_hint), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> Unit
        }
        if (hasUnsavedText) {
            Text(stringResource(R.string.task_edit_text_waits), textAlign = TextAlign.Center)
            if (editing.notKept.isNotEmpty()) Text(stringResource(R.string.task_edit_not_kept), textAlign = TextAlign.Center)
        }
        if (retry != null) {
            TextButton(onClick = retry) { Text(stringResource(R.string.action_retry)) }
        }
        OutlinedButton(onClick = onBack) { Text(stringResource(R.string.task_view_back)) }
    }
}
