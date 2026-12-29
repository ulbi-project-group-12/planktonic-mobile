package app.mobile.ui.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalAccessibilityManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.data.local.MessageTask
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskStatusKind
import app.mobile.tasks.statusKind
import kotlinx.coroutines.delay

/** The tasks made from a message, under it (UL-643), the web's `MessageTasks`: key, title and status; a tap opens the card. */
@Composable
internal fun MessageTasks(tasks: List<MessageTask>, onOpen: ((MessageTask) -> Unit)?) {
    if (tasks.isEmpty()) return
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        for (task in tasks) MessageTaskPlaque(task, onOpen)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MessageTaskPlaque(task: MessageTask, onOpen: ((MessageTask) -> Unit)?) {
    val status = statusLabel(task)
    val label = stringResource(R.string.task_plaque_label, task.key, task.title, status)
    val openLabel = stringResource(R.string.task_plaque_open)
    Surface(
        onClick = { onOpen?.invoke(task) },
        enabled = onOpen != null,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.clearAndSetSemantics {
            contentDescription = label
            if (onOpen != null) {
                role = Role.Button
                onClick(openLabel) { onOpen(task); true }
            }
        },
    ) {
        val key = @Composable { modifier: Modifier ->
            Text(
                task.key,
                style = MaterialTheme.typography.labelMedium,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = modifier,
            )
        }
        // With a large text the three do not fit in one line: the title gets one of its own.
        if (LocalDensity.current.fontScale > ONE_LINE_FONT_SCALE) {
            Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                    key(Modifier)
                    TaskStatusChip(task.statusKind, status)
                }
                Text(task.title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        } else {
            Row(
                Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                key(Modifier.atMostHalf())
                // One line, so that another title moves nothing in the feed.
                Text(task.title, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                Box(Modifier.atMostHalf()) { TaskStatusChip(task.statusKind, status) }
            }
        }
    }
}

/** A plaque has the category of the column, not its name. */
@Composable
private fun statusLabel(task: MessageTask): String = when (task.statusKind) {
    TaskStatusKind.TODO -> stringResource(R.string.task_status_todo)
    TaskStatusKind.IN_PROGRESS -> stringResource(R.string.task_status_in_progress)
    TaskStatusKind.REVIEW -> stringResource(R.string.task_status_review)
    TaskStatusKind.DONE -> stringResource(R.string.task_status_done)
    TaskStatusKind.UNKNOWN -> task.status
}

/** "Task WEB-12 created", over the screen the reader is on; it goes by itself, later for who needs more time. */
@Composable
internal fun MadeTaskNotice(route: TaskRoute, onOpen: () -> Unit, onClose: () -> Unit, onShown: () -> Unit = {}) {
    LaunchedEffect(route) { onShown() }
    MadeNotice(route, stringResource(R.string.task_made, route.taskKey), onOpen, onClose)
}

/** [made] is what the notice is about: another one gets its own time. [onOpen]: null when there is nothing to open. */
@Composable
internal fun MadeNotice(made: Any, text: String, onOpen: (() -> Unit)?, onClose: () -> Unit) {
    val accessibility = LocalAccessibilityManager.current
    LaunchedEffect(made) {
        delay(accessibility?.calculateRecommendedTimeoutMillis(NOTICE_MS, containsIcons = true, containsText = true, containsControls = true) ?: NOTICE_MS)
        onClose()
    }
    // Under the bar of the screen, so that neither its title nor the composer is covered.
    Box(Modifier.fillMaxWidth().safeDrawingPadding().padding(top = 72.dp, start = 16.dp, end = 16.dp), contentAlignment = Alignment.TopCenter) {
        Surface(
            shape = MaterialTheme.shapes.medium,
            color = MaterialTheme.colorScheme.inverseSurface,
            contentColor = MaterialTheme.colorScheme.inverseOnSurface,
            shadowElevation = 6.dp,
            modifier = Modifier.widthIn(max = 560.dp),
        ) {
            Row(Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f, fill = false).padding(vertical = 12.dp).semantics { liveRegion = LiveRegionMode.Polite },
                )
                if (onOpen != null) {
                    TextButton(onClick = onOpen, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.inversePrimary)) {
                        Text(stringResource(R.string.task_made_open))
                    }
                }
                IconButton(onClick = onClose) {
                    Icon(painterResource(R.drawable.ic_close), contentDescription = stringResource(R.string.action_close), tint = LocalContentColor.current)
                }
            }
        }
    }
}

private const val ONE_LINE_FONT_SCALE = 1.3f
private const val NOTICE_MS = 8_000L
