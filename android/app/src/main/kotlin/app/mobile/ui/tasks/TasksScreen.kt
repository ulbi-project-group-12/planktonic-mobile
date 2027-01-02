package app.mobile.ui.tasks

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.compose.material3.adaptive.navigation3.rememberListDetailSceneStrategy
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.layout
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import app.mobile.R
import app.mobile.chats.MentionListState
import app.mobile.realtime.ConnectionState
import app.mobile.tasks.Project
import app.mobile.tasks.TaskColumn
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskStatusKind
import app.mobile.ui.realtime.ConnectionBanner
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.serialization.Serializable

/** The Tasks tab's back stack: the project list, and at most one open task on top. */
@Serializable
data object TaskListKey : NavKey

@Serializable
data class TaskKey(val projectKey: String, val taskKey: String) : NavKey

fun NavBackStack<NavKey>.openTask(projectKey: String, taskKey: String) {
    removeAll { it is TaskKey }
    add(TaskKey(projectKey.uppercase(), taskKey.uppercase()))
}

fun NavBackStack<NavKey>.closeTask() {
    removeAll { it is TaskKey }
}

/** Tasks as list-detail, one pane on a phone and both side by side when the window has room. */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun TasksListDetail(
    backStack: NavBackStack<NavKey>,
    state: TasksUiState,
    now: OffsetDateTime,
    connection: ConnectionState,
    adaptiveInfo: WindowAdaptiveInfo,
    title: @Composable () -> Unit = { Text(stringResource(R.string.nav_tasks)) },
    onPickProject: (String) -> Unit,
    onRefresh: () -> Unit,
    onNewTask: () -> Unit,
    card: @Composable (TaskRoute, Boolean, () -> Unit) -> Unit,
    section: TasksSection = TasksSection.PROJECTS,
    /** Null: there is nothing to choose. */
    onSection: ((TasksSection) -> Unit)? = null,
    mentions: MentionListState? = null,
    myWork: MyWorkActions = MyWorkActions(),
) {
    val directive = calculatePaneScaffoldDirective(adaptiveInfo)
    val twoPane = directive.maxHorizontalPartitions > 1
    val strategy = rememberListDetailSceneStrategy<NavKey>(directive = directive)
    val selected = (backStack.lastOrNull { it is TaskKey } as? TaskKey)?.let { TaskRoute(it.projectKey, it.taskKey) }
    NavDisplay(
        backStack = backStack,
        onBack = { backStack.removeLastOrNull() },
        sceneStrategies = listOf(strategy),
        entryProvider = entryProvider {
            entry<TaskListKey>(metadata = ListDetailSceneStrategy.listPane(detailPlaceholder = { NoTaskSelected() })) {
                TaskListPane(
                    state,
                    now,
                    connection,
                    selected,
                    title,
                    onPickProject = {
                        backStack.closeTask()
                        onPickProject(it)
                    },
                    onRefresh,
                    onNewTask,
                    onOpen = { backStack.openTask(it.projectKey, it.taskKey) },
                    section,
                    onSection,
                    mentions,
                    myWork,
                )
            }
            entry<TaskKey>(metadata = ListDetailSceneStrategy.detailPane()) { key ->
                card(TaskRoute(key.projectKey, key.taskKey), !twoPane) { backStack.removeLastOrNull() }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TaskListPane(
    state: TasksUiState,
    now: OffsetDateTime,
    connection: ConnectionState,
    selected: TaskRoute?,
    title: @Composable () -> Unit,
    onPickProject: (String) -> Unit,
    onRefresh: () -> Unit,
    onNewTask: () -> Unit,
    onOpen: (TaskRoute) -> Unit,
    section: TasksSection = TasksSection.PROJECTS,
    onSection: ((TasksSection) -> Unit)? = null,
    mentions: MentionListState? = null,
    myWork: MyWorkActions = MyWorkActions(),
) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(title = title)
        if (onSection != null) TasksSections(section, onSection)
        if (section == TasksSection.MY_WORK) {
            ConnectionBanner(connection)
            MyWorkList(state.tasks, mentions, now, selected, onOpen, myWork)
            return@Column
        }
        val project = state.selectedProject
        val list = project?.let { state.tasks.lists[it] }
        val rows = remember(state.tasks, project) { project?.let(state.tasks::rows) }.orEmpty()
        // A row of their own: a long project name and a large font leave the workspace switcher its room.
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            // A workspace that is closed names nothing of what is in it.
            if (state.tasks.isRefused) Spacer(Modifier.weight(1f)) else ProjectPicker(state.projects, project, onPickProject, Modifier.weight(1f))
            TextButton(onClick = onNewTask, enabled = list?.items != null, modifier = Modifier.atMostHalf()) {
                Text(stringResource(R.string.task_create_open), textAlign = TextAlign.Center)
            }
        }
        ConnectionBanner(connection)
        val waitingForList = !state.tasks.isRefused && project != null && list?.items == null && list?.failure == null
        val isWaiting = (state.projects == null && !state.tasks.isRefused) || waitingForList
        // The list says itself that it loads, and a pull asks again meanwhile (UL-1122).
        var isPulled by remember { mutableStateOf(false) }
        LaunchedEffect(isWaiting) { if (!isWaiting) isPulled = false }
        val onPull = {
            isPulled = isWaiting
            onRefresh()
        }
        PullToRefreshBox(isRefreshing = isPulled && isWaiting, onRefresh = onPull, modifier = Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize()) {
                when {
                    // Also when the projects could not be read: that is why.
                    state.tasks.isRefused -> item(key = "refused") { FailureMessage(TaskFailure.WORKSPACE_GONE, onRefresh) }
                    state.projectsFailed && state.projects.isNullOrEmpty() -> item(key = "projects-failed") {
                        ProjectListFailure(onRefresh)
                    }
                    state.projects == null -> item(key = "loading") { CenteredMessage(stringResource(R.string.task_list_loading), progress = true) }
                    state.projects.isEmpty() -> item(key = "no-projects") { CenteredMessage(stringResource(R.string.tasks_no_projects)) }
                    project == null -> item(key = "no-project") { CenteredMessage(stringResource(R.string.tasks_no_projects)) }
                    list?.failure?.isLoss == true -> item(key = "loss") {
                        FailureMessage(list.failure, onRefresh)
                    }
                    list?.items == null && list?.failure != null -> item(key = "failed") {
                        FailureMessage(list.failure, onRefresh)
                    }
                    list?.items == null -> item(key = "loading") { CenteredMessage(stringResource(R.string.task_list_loading), progress = true) }
                    else -> {
                        if (state.projectsFailed) {
                            item(key = "projects-refresh-failed") {
                                Text(
                                    stringResource(R.string.task_projects_load_failed),
                                    color = MaterialTheme.colorScheme.error,
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                                )
                            }
                        }
                        if (list.failure != null) {
                            item(key = "refresh-failed") {
                                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                                    Text(stringResource(R.string.task_list_refresh_failed), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        stringResource(R.string.task_list_refresh_failed_hint),
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        style = MaterialTheme.typography.bodySmall,
                                    )
                                }
                            }
                        }
                        if (list.items.isEmpty()) {
                            item(key = "empty") { CenteredMessage(stringResource(R.string.task_list_empty)) }
                        }
                        items(rows, key = { it.id }) { item ->
                            TaskListItem(item, item.isOverdue(now), state.tasks.hasUnsaved(item.key), selected = selected?.taskKey == item.key, onOpen = { onOpen(TaskRoute(project, item.key)) })
                            HorizontalDivider()
                        }
                    }
                }
            }
        }
    }
}

/** Not more than half of the width its row has left, so that its neighbour keeps some at any font scale. */
internal fun Modifier.atMostHalf(): Modifier = layout { measurable, constraints ->
    val half = if (constraints.hasBoundedWidth) constraints.maxWidth / 2 else constraints.maxWidth
    val placeable = measurable.measure(constraints.copy(minWidth = constraints.minWidth.coerceAtMost(half), maxWidth = half))
    layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
}

@Composable
private fun ProjectPicker(projects: List<Project>?, selected: String?, onPick: (String) -> Unit, modifier: Modifier = Modifier) {
    var open by rememberSaveable { mutableStateOf(false) }
    val selectedName = projects?.firstOrNull { it.key == selected }?.name ?: selected
    val pickerLabel = selectedName ?: stringResource(R.string.task_project_picker)
    Box(modifier) {
        TextButton(
            onClick = { open = true },
            enabled = !projects.isNullOrEmpty(),
            modifier = Modifier.semantics(mergeDescendants = true) { contentDescription = pickerLabel },
        ) {
            Text(pickerLabel, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            projects.orEmpty().forEach { project ->
                val isCurrent = project.key == selected
                DropdownMenuItem(
                    text = { Text(project.name) },
                    onClick = {
                        open = false
                        onPick(project.key)
                    },
                    trailingIcon = if (isCurrent) ({ Icon(painterResource(R.drawable.ic_check), contentDescription = null) }) else null,
                    modifier = Modifier.semantics { this.selected = isCurrent },
                )
            }
        }
    }
}

@Composable
private fun TaskListItem(item: TaskItem, overdue: Boolean, unsaved: Boolean, selected: Boolean, onOpen: () -> Unit) {
    val status = statusLabel(item)
    val assignee = item.assignee?.name ?: stringResource(R.string.task_assignee_none)
    val due = item.dueAt?.let { formatTaskInstant(it) } ?: stringResource(R.string.task_due_none)
    val label = stringResource(
        if (overdue) R.string.task_row_overdue_label else R.string.task_row_label,
        item.key, item.title, status, assignee, due,
    ).let { if (unsaved) "$it, ${stringResource(R.string.task_edit_not_saved)}" else it }
    ListItem(
        headlineContent = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(item.key, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.atMostHalf())
                Text(item.title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
            }
        },
        supportingContent = {
            // What does not fit beside the others goes to the next line instead of shrinking to nothing.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                TaskStatusChip(item)
                Text(assignee, maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodySmall)
                Text(
                    if (overdue) stringResource(R.string.task_due_overdue) else due,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (overdue) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (unsaved) Text(stringResource(R.string.task_edit_not_saved), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        },
        colors = if (selected) ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer) else ListItemDefaults.colors(),
        modifier = Modifier.semantics(mergeDescendants = true) {
            contentDescription = label
            this.selected = selected
        }.clickable(onClick = onOpen),
    )
}

@Composable
fun TaskStatusChip(item: TaskItem) = TaskStatusChip(item.statusKind, statusLabel(item))

/** The colour is of the category; an unknown one is neutral. */
@Composable
fun TaskStatusChip(kind: TaskStatusKind, label: String) {
    val (container, content) = when (kind) {
        TaskStatusKind.TODO -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
        TaskStatusKind.IN_PROGRESS -> MaterialTheme.colorScheme.primaryContainer to MaterialTheme.colorScheme.onPrimaryContainer
        TaskStatusKind.REVIEW -> MaterialTheme.colorScheme.tertiaryContainer to MaterialTheme.colorScheme.onTertiaryContainer
        TaskStatusKind.DONE -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
        TaskStatusKind.UNKNOWN -> MaterialTheme.colorScheme.surfaceVariant to MaterialTheme.colorScheme.onSurfaceVariant
    }
    Surface(color = container, contentColor = content, shape = MaterialTheme.shapes.small) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
fun statusLabel(item: TaskItem): String = statusLabel(item.column)

@Composable
fun statusLabel(column: TaskColumn): String = when {
    !column.hasBaseName -> column.name
    column.statusKind == TaskStatusKind.TODO -> stringResource(R.string.task_status_todo)
    column.statusKind == TaskStatusKind.IN_PROGRESS -> stringResource(R.string.task_status_in_progress)
    column.statusKind == TaskStatusKind.REVIEW -> stringResource(R.string.task_status_review)
    column.statusKind == TaskStatusKind.DONE -> stringResource(R.string.task_status_done)
    else -> column.name
}

@Composable
private fun ProjectListFailure(onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        // The projects may have gone with it (UL-1122).
        Text(stringResource(R.string.task_projects_load_failed), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
        TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
    }
}

@Composable
internal fun FailureMessage(failure: TaskFailure?, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            when (failure) {
                TaskFailure.FORBIDDEN -> stringResource(R.string.task_list_forbidden)
                TaskFailure.PROJECT_GONE -> stringResource(R.string.task_project_not_found)
                TaskFailure.WORKSPACE_GONE -> stringResource(R.string.task_workspace_not_found)
                else -> stringResource(R.string.task_list_load_failed)
            },
            textAlign = TextAlign.Center,
            color = if (failure?.isLoss == true) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            // The rows can go while they are read, by an answer to something else.
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        if (failure == TaskFailure.WORKSPACE_GONE) {
            Text(stringResource(R.string.task_workspace_not_found_hint), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
    }
}

@Composable
internal fun CenteredMessage(text: String, progress: Boolean = false) {
    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
        if (progress) {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                CircularProgressIndicator()
                Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        } else {
            Text(text, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
        }
    }
}

@Composable
private fun NoTaskSelected() {
    Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.Center) {
        Text(stringResource(R.string.tasks_select), color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun formatTaskInstant(at: OffsetDateTime): String =
    DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withZone(java.time.ZoneId.systemDefault()).format(at)
