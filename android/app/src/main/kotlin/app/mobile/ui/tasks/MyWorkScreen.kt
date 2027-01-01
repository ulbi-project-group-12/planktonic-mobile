package app.mobile.ui.tasks

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.chats.MentionListState
import app.mobile.chats.MyMention
import app.mobile.tasks.MyTask
import app.mobile.tasks.MyTasks
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.WorkspaceTasks
import app.mobile.ui.feed.OpenRequest
import app.mobile.ui.feed.time
import app.mobile.ui.saved.channelLabel
import java.time.OffsetDateTime

/** The two lists of the Tasks tab (UL-661). */
enum class TasksSection(val label: Int) {
    MY_WORK(R.string.my_work_title),
    PROJECTS(R.string.my_work_projects),
}

/** What the reader does in "My work". */
data class MyWorkActions(
    /** The list came on screen, or left it. */
    val onShow: () -> Unit = {},
    val onHide: () -> Unit = {},
    val onRefresh: () -> Unit = {},
    val onRetryTasks: () -> Unit = {},
    val onRetryMentions: () -> Unit = {},
    val onOlder: () -> Unit = {},
    val onOpenMessage: (OpenRequest) -> Unit = {},
    /** The name of a conversation that is in the lists. */
    val conversationName: (String) -> String? = { null },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TasksSections(section: TasksSection, onSection: (TasksSection) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
        TasksSection.entries.forEachIndexed { index, item ->
            SegmentedButton(
                selected = item == section,
                onClick = { onSection(item) },
                shape = SegmentedButtonDefaults.itemShape(index, TasksSection.entries.size),
            ) { Text(stringResource(item.label), textAlign = TextAlign.Center) }
        }
    }
}

/** The reader's open tasks of all projects and the messages that mention them (UL-661). Each half has its own failure; a workspace that is closed names nothing. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun MyWorkList(tasks: WorkspaceTasks, mentions: MentionListState?, now: OffsetDateTime, selected: TaskRoute?, onOpenTask: (TaskRoute) -> Unit, actions: MyWorkActions) {
    val shown by rememberUpdatedState(actions)
    DisposableEffect(Unit) {
        shown.onShow()
        onDispose { shown.onHide() }
    }
    val mine = tasks.mine ?: MyTasks(loading = true)
    val isLoading = mine.loading || mentions?.loading == true
    // Only what the reader pulled for turns the indicator: reads of its own are quiet.
    var isPulled by remember { mutableStateOf(false) }
    LaunchedEffect(isLoading) { if (!isLoading) isPulled = false }
    PullToRefreshBox(
        isRefreshing = isPulled && isLoading,
        onRefresh = {
            isPulled = true
            actions.onRefresh()
        },
        modifier = Modifier.fillMaxSize(),
    ) {
        // Under the last row, so that the "New message" button never covers it.
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 96.dp)) {
            if (tasks.isRefused) {
                item(key = "refused") { FailureMessage(TaskFailure.WORKSPACE_GONE, actions.onRefresh) }
                return@LazyColumn
            }
            item(key = "tasks") {
                SectionTitle(R.string.my_work_tasks, R.string.my_work_tasks_refresh_failed, hasFailed = mine.items != null && mine.failure != null, actions.onRetryTasks, isEnabled = !mine.loading)
            }
            myTasks(mine, tasks, now, selected, onOpenTask, actions)
            item(key = "mentions") {
                SectionTitle(
                    R.string.my_work_mentions, R.string.my_work_mentions_refresh_failed, hasFailed = mentions?.mentions != null && mentions.hasFailed, actions.onRetryMentions,
                    isEnabled = mentions?.loading == false,
                )
            }
            myMentions(mentions, actions)
        }
    }
}

private fun LazyListScope.myTasks(mine: MyTasks, tasks: WorkspaceTasks, now: OffsetDateTime, selected: TaskRoute?, onOpen: (TaskRoute) -> Unit, actions: MyWorkActions) {
    if (mine.items == null && mine.failure != null) {
        item(key = "tasks-failed") { Problem(R.string.my_work_tasks_failed, actions.onRetryTasks, isEnabled = !mine.loading) }
    }
    when {
        mine.items == null -> if (mine.failure == null) item(key = "tasks-loading") { CenteredMessage(stringResource(R.string.my_work_tasks_loading), progress = true) }
        mine.items.isEmpty() -> item(key = "tasks-empty") { CenteredMessage(stringResource(R.string.my_work_tasks_empty)) }
        else -> mine.byProject.forEach { project ->
            item(key = "project ${project.key}") {
                Text(
                    project.name,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp).semantics { heading() },
                )
            }
            items(project.items, key = { "task ${it.id}" }) { task ->
                MyTaskRow(task, task.isOverdue(now), tasks.hasUnsaved(task.key), selected?.taskKey == task.key) { onOpen(TaskRoute(task.projectKey, task.key)) }
                HorizontalDivider()
            }
        }
    }
}

/** The chats can be closed while the tasks are open again: only a list of them opens these. */
private val MentionListState.hasFailed: Boolean get() = failed || (isClosed && !loading)

private fun LazyListScope.myMentions(state: MentionListState?, actions: MyWorkActions) {
    val mentions = state?.mentions
    if (mentions == null) {
        if (state?.hasFailed == true) item(key = "mentions-failed") { Problem(R.string.my_work_mentions_failed, actions.onRetryMentions, isEnabled = !state.loading) }
        else item(key = "mentions-loading") { CenteredMessage(stringResource(R.string.my_work_mentions_loading), progress = true) }
        return
    }
    if (mentions.isEmpty() && !state.hasOlder) {
        // Rows can have gone a moment ago: the read that is out says what is left.
        item(key = "mentions-empty") {
            if (state.loading && !state.hasFailed) {
                CenteredMessage(stringResource(R.string.my_work_mentions_loading), progress = true)
            } else {
                CenteredMessage(stringResource(if (state.hidesClosed) R.string.my_work_mentions_closed else R.string.my_work_mentions_empty))
            }
        }
        return
    }
    items(mentions, key = { "mention ${it.id}" }) { mention ->
        MentionRow(mention, channelLabel(mention.kind, mention.channelName, actions.conversationName(mention.channelId))) {
            actions.onOpenMessage(OpenRequest(mention.channelId, mention.seq, mention.threadRootId))
        }
        HorizontalDivider()
    }
    if (state.olderFailed) {
        item(key = "older-failed") { Problem(R.string.my_work_mentions_older_failed, actions.onOlder, isEnabled = !state.loadingOlder) }
    } else if (state.loadingOlder) {
        item(key = "older-loading") { CenteredMessage(stringResource(R.string.my_work_mentions_loading), progress = true) }
    } else if (state.hasOlder) {
        item(key = "older") {
            Column(Modifier.fillMaxWidth().padding(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                TextButton(onClick = actions.onOlder) { Text(stringResource(R.string.my_work_mentions_older)) }
            }
        }
    }
}

/**
 * The title of a half. A refresh that failed says so in its place, which has the room for both from the start: a read that nobody asked for moves no
 * row under the reader's finger. Whichever of them shows is the heading of the half for TalkBack (UL-1110).
 */
@Composable
private fun SectionTitle(title: Int, failure: Int, hasFailed: Boolean, onRetry: () -> Unit, isEnabled: Boolean) {
    Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.CenterStart) {
        Text(
            stringResource(title),
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp).shownIf(!hasFailed).then(if (hasFailed) Modifier else Modifier.semantics { heading() }),
        )
        Problem(failure, onRetry, isEnabled && hasFailed, Modifier.shownIf(hasFailed), isHeading = true)
    }
}

/** It takes its room all the same, and is neither seen nor read aloud. */
private fun Modifier.shownIf(isShown: Boolean): Modifier = if (isShown) this else alpha(0f).clearAndSetSemantics {}

@Composable
private fun Problem(text: Int, onRetry: () -> Unit, isEnabled: Boolean, modifier: Modifier = Modifier, isHeading: Boolean = false) {
    Row(modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            stringResource(text),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.weight(1f).semantics {
                liveRegion = LiveRegionMode.Polite
                if (isHeading) heading()
            },
        )
        TextButton(onClick = onRetry, enabled = isEnabled, modifier = Modifier.atMostHalf()) { Text(stringResource(R.string.action_retry), textAlign = TextAlign.Center) }
    }
}

@Composable
private fun MyTaskRow(task: MyTask, isOverdue: Boolean, isUnsaved: Boolean, isSelected: Boolean, onOpen: () -> Unit) {
    val status = statusLabel(task.column)
    val priority = priorityLabel(task.priority)
    val due = task.dueAt?.let { formatTaskInstant(it) }
    val notSaved = stringResource(R.string.task_edit_not_saved)
    val label = listOfNotNull(
        stringResource(R.string.my_work_task_label, task.key, task.title, status, priority),
        due?.let { stringResource(if (isOverdue) R.string.my_work_task_overdue else R.string.my_work_task_due, it) },
        notSaved.takeIf { isUnsaved },
    ).joinToString()
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    ListRow(label, isSelected, stringResource(R.string.my_work_open_task), onOpen) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(task.key, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.alignByBaseline().atMostHalf())
            Text(task.title, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.alignByBaseline().weight(1f))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            TaskStatusChip(task.column.statusKind, status)
            Text(priority, style = MaterialTheme.typography.bodySmall, color = quiet)
            if (due != null) {
                Text(
                    if (isOverdue) stringResource(R.string.task_due_overdue) else due,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isOverdue) MaterialTheme.colorScheme.error else quiet,
                )
            }
            if (isUnsaved) Text(notSaved, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

@Composable
private fun MentionRow(mention: MyMention, channel: String, onOpen: () -> Unit) {
    val at = time(mention.createdAt)
    val marks = listOfNotNull(
        stringResource(R.string.my_work_mention_here).takeIf { mention.isOfAll },
        stringResource(R.string.my_work_mention_in_thread).takeIf { mention.threadRootId != null },
    )
    val label = (listOf(channel, "${mention.authorName}, $at") + marks + mention.excerpt).filter { it.isNotBlank() }.joinToString(". ")
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    ListRow(label, isSelected = null, stringResource(R.string.saved_open), onOpen) {
        Text(channel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Text(mention.authorName, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(at, style = MaterialTheme.typography.labelSmall, color = quiet)
        }
        if (marks.isNotEmpty()) Text(marks.joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = quiet)
        if (mention.excerpt.isNotBlank()) Text(mention.excerpt, style = MaterialTheme.typography.bodyMedium, maxLines = 4, overflow = TextOverflow.Ellipsis)
    }
}

/** One node for TalkBack, which leads to what the row is about. [isSelected]: null where nothing is open beside the list. */
@Composable
private fun ListRow(label: String, isSelected: Boolean?, openLabel: String, onOpen: () -> Unit, content: @Composable () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(color = if (isSelected == true) colors.secondaryContainer else colors.surface, modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.clickable(onClickLabel = openLabel, role = Role.Button, onClick = onOpen)
                .semantics(mergeDescendants = true) {
                    contentDescription = label
                    if (isSelected != null) selected = isSelected
                }
                .padding(horizontal = 16.dp, vertical = 10.dp),
        ) {
            Column(Modifier.clearAndSetSemantics {}, verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
        }
    }
}
