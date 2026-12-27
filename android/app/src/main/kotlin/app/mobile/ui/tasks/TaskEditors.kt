package app.mobile.ui.tasks

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.DisplayMode
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.tasks.NewTaskController
import app.mobile.tasks.TaskBase
import app.mobile.tasks.TaskChoices
import app.mobile.tasks.TaskColumn
import app.mobile.tasks.TaskDraft
import app.mobile.tasks.TaskDraftProblem
import app.mobile.tasks.TaskDueInput
import app.mobile.tasks.TaskEdit
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskPerson
import app.mobile.tasks.TaskPriorityKind
import app.mobile.tasks.TaskSaveFailure
import app.mobile.tasks.TaskTrouble
import app.mobile.tasks.base
import app.mobile.tasks.trimmedByApi
import java.time.Instant
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset

/** What the reader does to a field. The base is what was on screen then: a change made meanwhile shows as a conflict. */
interface TaskEditActions {
    fun save(value: TaskFieldValue, base: TaskBase)
    fun retry(field: TaskField, seen: TaskBase)
    fun dismiss(field: TaskField)
    fun beginTyping(field: TaskField, seen: TaskBase)
    fun type(field: TaskField, text: String)
    fun cancelTyping(field: TaskField)
    fun saveTyped(field: TaskField)
    fun readChoices()
}

/** The states of one card's fields (UL-637, UL-1048). Without [actions] the card is read-only. */
class TaskEditing(
    val actions: TaskEditActions? = null,
    val edits: Map<TaskField, TaskEdit> = emptyMap(),
    val drafts: Map<TaskField, TaskDraft> = emptyMap(),
    val columns: TaskChoices<TaskColumn> = TaskChoices(),
    val people: TaskChoices<TaskPerson> = TaskChoices(),
    /** The typed texts that a new process would not get in full. */
    val notKept: Set<TaskField> = emptySet(),
) {
    fun isSaving(field: TaskField) = edits[field]?.isSaving == true
}

// The outcome of a save

/** That the field can be changed, or is being saved: both have the same place, so a save moves nothing. The row says it in words. */
@Composable
private fun FieldMark(enabled: Boolean, isSaving: Boolean) {
    Box(Modifier.size(24.dp).clearAndSetSemantics {}, contentAlignment = Alignment.Center) {
        if (isSaving) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
        } else if (enabled) {
            Icon(painterResource(R.drawable.ic_arrow_drop_down), contentDescription = null, tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/**
 * Under a field whose value was not saved: what is shown now and the reader's own value, with Retry and Dismiss. It stays
 * in place while a retry is out, and is spoken when it appears.
 */
@Composable
private fun TroubleBox(field: TaskField, item: TaskItem, editing: TaskEditing) {
    val edit = editing.edits[field] ?: return
    val trouble = edit.trouble ?: return
    val actions = editing.actions ?: return
    val retry = { actions.retry(field, item.base(field)) }
    val dismiss = { actions.dismiss(field) }
    val retryLabel = stringResource(R.string.task_edit_retry)
    val dismissLabel = stringResource(R.string.task_edit_dismiss)
    Surface(
        color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp)) {
            Column(
                Modifier.semantics(mergeDescendants = true) {
                    liveRegion = LiveRegionMode.Polite
                    if (!edit.isSaving) {
                        customActions = listOfNotNull(
                            CustomAccessibilityAction(retryLabel) { retry(); true }.takeIf { edit.canRetry },
                            CustomAccessibilityAction(dismissLabel) { dismiss(); true },
                        )
                    }
                },
            ) {
                Text(stringResource(if (trouble == TaskTrouble.Conflict) R.string.task_edit_conflict else failedTitle(field)), style = MaterialTheme.typography.titleSmall)
                Text(troubleText(trouble, edit), style = MaterialTheme.typography.bodyMedium)
                if (field in editing.notKept) Text(stringResource(R.string.task_edit_not_kept), style = MaterialTheme.typography.bodyMedium)
            }
            FlowRow {
                val colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer)
                if (edit.canRetry) TextButton(onClick = retry, enabled = !edit.isSaving, colors = colors) { Text(retryLabel) }
                TextButton(onClick = dismiss, enabled = !edit.isSaving, colors = colors) { Text(dismissLabel) }
            }
        }
    }
}

private fun failedTitle(field: TaskField): Int = when (field) {
    TaskField.TITLE -> R.string.task_edit_failed_title
    TaskField.DESCRIPTION -> R.string.task_edit_failed_description
    TaskField.STATUS -> R.string.task_edit_failed_status
    TaskField.ASSIGNEE -> R.string.task_edit_failed_assignee
    TaskField.PRIORITY -> R.string.task_edit_failed_priority
    TaskField.DUE -> R.string.task_edit_failed_due
}

@Composable
private fun troubleText(trouble: TaskTrouble, edit: TaskEdit): String {
    val mine = quote(edit.value)
    if (trouble !is TaskTrouble.Failed) return stringResource(R.string.task_edit_conflict_hint, mine)
    return listOfNotNull(
        stringResource(failureText(trouble.failure)),
        // Another failure does not take back that an earlier try may have been stored.
        if (edit.mayBeSaved) stringResource(R.string.task_edit_may_be_saved) else null,
        stringResource(R.string.task_edit_failed_hint, mine),
    ).joinToString(" ")
}

private fun failureText(failure: TaskSaveFailure): Int = when (failure) {
    TaskSaveFailure.OFFLINE -> R.string.error_offline
    TaskSaveFailure.NO_ANSWER -> R.string.task_edit_no_answer
    TaskSaveFailure.FORBIDDEN -> R.string.task_edit_forbidden
    TaskSaveFailure.NOT_A_MEMBER -> R.string.task_edit_not_member
    TaskSaveFailure.NO_SUCH_COLUMN -> R.string.task_edit_no_column
    TaskSaveFailure.INVALID -> R.string.task_edit_invalid
    TaskSaveFailure.TOO_MANY -> R.string.error_rate_limited
    TaskSaveFailure.TASK_CHANGED -> R.string.task_edit_task_changed
    TaskSaveFailure.UNAVAILABLE -> R.string.error_unavailable
}

/** The value inside a sentence; a long text is cut, as on the web. All of it is in the editor. */
@Composable
private fun quote(value: TaskFieldValue): String = when (value) {
    is TaskFieldValue.Title, is TaskFieldValue.Description -> {
        val words = value.typed.orEmpty().trim().replace(Regex("\\s+"), " ")
        if (words.isEmpty()) stringResource(R.string.task_edit_empty) else if (words.length > 120) "${NewTaskDrafts.beginning(words, 120)}…" else words
    }
    is TaskFieldValue.Status -> statusLabel(value.column)
    is TaskFieldValue.Assignee -> value.person?.name ?: stringResource(R.string.task_assignee_none)
    is TaskFieldValue.Priority -> priorityLabel(value.name)
    is TaskFieldValue.Due -> value.at?.let { formatTaskInstant(it) } ?: stringResource(R.string.task_due_none)
}

@Composable
internal fun priorityLabel(priority: String): String = when (TaskPriorityKind.of(priority)) {
    TaskPriorityKind.LOW -> stringResource(R.string.task_priority_low)
    TaskPriorityKind.MEDIUM -> stringResource(R.string.task_priority_medium)
    TaskPriorityKind.HIGH -> stringResource(R.string.task_priority_high)
    TaskPriorityKind.URGENT -> stringResource(R.string.task_priority_urgent)
    TaskPriorityKind.UNKNOWN -> priority
}

// The title and the description

/**
 * The title or the description: [shown] with Edit, or its editor. The typed text is not the screen's, so it outlives it;
 * what is the screen's belongs to one task, since the card beside a list goes from one to the next.
 */
@Composable
internal fun TextFieldRows(field: TaskField, item: TaskItem, editing: TaskEditing, shown: @Composable () -> Unit) = key(item.id) {
    val draft = editing.drafts[field]
    val actions = editing.actions
    // The keyboard comes up for a tap on Edit, not for an editor found open.
    var isOpened by remember { mutableStateOf(false) }
    if (draft != null && actions != null) {
        TextEditor(field, draft, editing, actions, isOpened)
    } else {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // At the top: a long description is higher than the window.
            if (actions == null) shown() else Row {
                Box(Modifier.weight(1f).heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) { shown() }
                EditButton(field, editing.isSaving(field)) {
                    isOpened = true
                    actions.beginTyping(field, item.base(field))
                }
            }
            TroubleBox(field, item, editing)
        }
    }
}

/** Shows the progress of a save in its own place, so that a save moves nothing. */
@Composable
private fun EditButton(field: TaskField, isSaving: Boolean, onClick: () -> Unit) {
    val saving = stringResource(R.string.task_edit_saving)
    val label = stringResource(if (field == TaskField.TITLE) R.string.task_edit_title else R.string.task_edit_description)
    IconButton(
        onClick = onClick,
        enabled = !isSaving,
        modifier = Modifier.semantics {
            contentDescription = label
            if (isSaving) stateDescription = saving
        },
    ) {
        if (isSaving) {
            CircularProgressIndicator(Modifier.size(20.dp).clearAndSetSemantics {}, strokeWidth = 2.dp)
        } else {
            Icon(painterResource(R.drawable.ic_edit), contentDescription = null)
        }
    }
}

@Composable
private fun TextEditor(field: TaskField, draft: TaskDraft, editing: TaskEditing, actions: TaskEditActions, takesFocus: Boolean) {
    val isTitle = field == TaskField.TITLE
    val max = if (isTitle) NewTaskController.TITLE_MAX else NewTaskController.DESCRIPTION_MAX
    val requester = remember { FocusRequester() }
    // The field's own while it is on screen: a state that comes back a frame later would move the caret.
    var text by remember { mutableStateOf(TextFieldValue(draft.text, TextRange(draft.text.length))) }
    val problem = draft.problem?.let { problemText(it) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = text,
            onValueChange = { next ->
                // A title is one line: a pasted line break becomes a space, so the caret stays where it was.
                val typed = if (isTitle) next.copy(text = next.text.replace('\n', ' ').replace('\r', ' ')) else next
                if (typed.text != text.text) actions.type(field, typed.text)
                text = typed
            },
            label = { Text(stringResource(if (isTitle) R.string.task_form_title else R.string.task_form_description)) },
            singleLine = isTitle,
            // Scrolls inside itself, so the buttons stay near.
            minLines = if (isTitle) 1 else 4,
            maxLines = if (isTitle) 1 else 8,
            isError = problem != null,
            supportingText = {
                Column {
                    if (problem != null) Text(problem, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    if (draft.cut) Text(stringResource(R.string.task_create_text_cut))
                    if (field in editing.notKept) Text(stringResource(R.string.task_edit_not_kept))
                    val length = text.text.trimmedByApi().length
                    if (length >= max - 20) Text(stringResource(R.string.task_form_counter, length, max))
                }
            },
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.Sentences, imeAction = if (isTitle) ImeAction.Done else ImeAction.Default),
            keyboardActions = KeyboardActions(onDone = { actions.saveTyped(field) }),
            modifier = Modifier.fillMaxWidth().focusRequester(requester),
        )
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // A save that began before the task was taken away can still be out.
            Button(onClick = { actions.saveTyped(field) }, enabled = !editing.isSaving(field)) { Text(stringResource(R.string.action_save)) }
            TextButton(onClick = { actions.cancelTyping(field) }) { Text(stringResource(R.string.action_cancel)) }
        }
    }
    LaunchedEffect(Unit) { if (takesFocus) requester.requestFocus() }
}

@Composable
private fun problemText(problem: TaskDraftProblem): String = when (problem) {
    TaskDraftProblem.TITLE_REQUIRED -> stringResource(R.string.task_validation_title_required)
    TaskDraftProblem.TITLE_TOO_LONG -> stringResource(R.string.task_validation_title_too_long, NewTaskController.TITLE_MAX)
    TaskDraftProblem.DESCRIPTION_TOO_LONG ->
        stringResource(R.string.task_validation_description_too_long, NewTaskController.TITLE_MAX, NewTaskController.DESCRIPTION_MAX)
}

// The picked fields

private class Option(val label: String, val value: TaskFieldValue)

/** A field as one row: what it is, its value, and with [onClick] a button that changes it. */
@Composable
private fun ValueRow(field: TaskField, label: String, editing: TaskEditing, role: Role, enabled: Boolean, onClick: () -> Unit, shown: @Composable () -> Unit) {
    val isSaving = editing.isSaving(field)
    val saving = stringResource(R.string.task_edit_saving)
    val change = if (editing.actions == null) {
        Modifier
    } else {
        Modifier.heightIn(min = 48.dp)
            .clickable(enabled && !isSaving, onClickLabel = stringResource(R.string.task_edit_change), role = role, onClick = onClick)
            .semantics { if (isSaving) stateDescription = saving }
    }
    Row(Modifier.fillMaxWidth().then(change), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(0.36f))
        Row(Modifier.weight(0.64f), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { shown() }
            if (editing.actions != null) FieldMark(enabled, isSaving)
        }
    }
}

/** Status, assignee or priority: the current value opens a menu of all. */
@Composable
private fun PickerRows(
    field: TaskField,
    label: String,
    item: TaskItem,
    editing: TaskEditing,
    options: List<Option>,
    isReady: Boolean = true,
    shown: @Composable () -> Unit,
) {
    // What was on screen when the menu opened is what the pick is based on.
    var seen by remember { mutableStateOf<TaskBase?>(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Box {
            ValueRow(field, label, editing, Role.DropdownList, isReady, onClick = { seen = item.base(field) }, shown)
            DropdownMenu(expanded = seen != null, onDismissRequest = { seen = null }) {
                val base = seen ?: return@DropdownMenu
                options.forEach { option ->
                    val isCurrent = option.value.isSame(base.value)
                    DropdownMenuItem(
                        text = { Text(option.label) },
                        onClick = {
                            seen = null
                            // Also the one shown: that settles an older failure, and nothing is sent.
                            editing.actions?.save(option.value, base)
                        },
                        trailingIcon = if (isCurrent) ({ Icon(painterResource(R.drawable.ic_check), contentDescription = null) }) else null,
                        modifier = Modifier.semantics { selected = isCurrent },
                    )
                }
            }
        }
        TroubleBox(field, item, editing)
    }
}

/** The options of a picker did not load: the current value stays, this says why it cannot be changed. */
@Composable
private fun ChoicesFailure(text: Int, actions: TaskEditActions) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
        Text(stringResource(text), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = actions::readChoices) { Text(stringResource(R.string.action_retry)) }
    }
}

@Composable
internal fun StatusRows(item: TaskItem, editing: TaskEditing) {
    // The task's own column is always one of them: a kept list can lack it.
    val known = editing.columns.items.orEmpty()
    val columns = if (known.any { it.id == item.column.id }) known else known + item.column
    PickerRows(
        TaskField.STATUS, stringResource(R.string.task_view_status), item, editing,
        columns.map { Option(statusLabel(it), TaskFieldValue.Status(it)) }, isReady = editing.columns.items != null,
    ) { TaskStatusChip(item) }
    if (editing.actions != null && editing.columns.failure != null) ChoicesFailure(R.string.task_edit_statuses_failed, editing.actions)
}

@Composable
internal fun AssigneeRows(item: TaskItem, editing: TaskEditing) {
    val nobody = stringResource(R.string.task_assignee_none)
    // Also somebody who left the project but still has the task.
    val known = editing.people.items.orEmpty()
    val people = listOf(null) + known + listOfNotNull(item.assignee?.takeIf { own -> known.none { it.id == own.id } })
    PickerRows(
        TaskField.ASSIGNEE, stringResource(R.string.task_view_assignee), item, editing,
        people.map { Option(it?.name ?: nobody, TaskFieldValue.Assignee(it)) }, isReady = editing.people.items != null,
    ) { Text(item.assignee?.name ?: nobody, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis) }
    if (editing.actions != null && editing.people.failure != null) ChoicesFailure(R.string.task_edit_members_failed, editing.actions)
}

@Composable
internal fun PriorityRows(item: TaskItem, editing: TaskEditing) {
    val names = TaskPriorityKind.entries.filter { it != TaskPriorityKind.UNKNOWN }.map { it.name }
    PickerRows(
        TaskField.PRIORITY, stringResource(R.string.task_view_priority), item, editing,
        (if (item.priority in names) names else names + item.priority).map { Option(priorityLabel(it), TaskFieldValue.Priority(it)) },
    ) { Text(priorityLabel(item.priority), style = MaterialTheme.typography.bodyMedium) }
}

/** The base of an open due date dialog, which can be turned with the device. */
private val DueBaseSaver = listSaver<TaskBase?, String>(
    { base -> if (base == null) emptyList() else listOf("${base.version}", (base.value as TaskFieldValue.Due).at?.toString().orEmpty()) },
    { (version, at) -> TaskBase(version.toInt(), TaskFieldValue.Due(at.takeIf { it.isNotEmpty() }?.let(OffsetDateTime::parse))) },
)

@Composable
internal fun DueRows(item: TaskItem, overdue: Boolean, now: OffsetDateTime, editing: TaskEditing, zone: ZoneId = ZoneId.systemDefault()) {
    // What was on screen when the dialog opened is what the edit is based on.
    var seen by rememberSaveable(stateSaver = DueBaseSaver) { mutableStateOf(null) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        ValueRow(TaskField.DUE, stringResource(R.string.task_view_due), editing, Role.Button, enabled = true, onClick = { seen = item.base(TaskField.DUE) }) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(item.dueAt?.let { formatTaskInstant(it) } ?: stringResource(R.string.task_due_none), style = MaterialTheme.typography.bodyMedium)
                if (overdue) Text(stringResource(R.string.task_due_overdue), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
            }
        }
        TroubleBox(TaskField.DUE, item, editing)
    }
    val base = seen
    if (base != null && editing.actions != null) {
        DueDialog((base.value as TaskFieldValue.Due).at, now, zone, onClose = { seen = null }) { due ->
            seen = null
            editing.actions.save(TaskFieldValue.Due(due), base)
        }
    }
}

/** The day, then the time, both in the device's zone. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DueDialog(stored: OffsetDateTime?, now: OffsetDateTime, zone: ZoneId, onClose: () -> Unit, onSave: (OffsetDateTime?) -> Unit) {
    val start = rememberSaveable { TaskDueInput.start(stored, now, zone).toString() }.let(LocalDateTime::parse)
    val years = minOf(1900, start.year)..maxOf(2100, start.year)
    val day = rememberDatePickerState(start.toLocalDate().atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli(), yearRange = years)
    val time = rememberTimePickerState(start.hour, start.minute, android.text.format.DateFormat.is24HourFormat(LocalContext.current))
    var picksTime by rememberSaveable { mutableStateOf(false) }
    var isInvalid by rememberSaveable { mutableStateOf(false) }
    val cancel = @Composable { TextButton(onClick = onClose) { Text(stringResource(R.string.action_cancel)) } }
    if (!picksTime) {
        val next = @Composable {
            TextButton(onClick = { picksTime = true }, enabled = day.selectedDateMillis != null) { Text(stringResource(R.string.task_due_time)) }
        }
        val others = @Composable {
            // The dialog lays two children over each other.
            FlowRow {
                if (stored != null) TextButton(onClick = { onSave(null) }) { Text(stringResource(R.string.task_due_clear)) }
                cancel()
            }
        }
        // Material's calendar is never narrower than this: on a smaller window its sides are cut off, so the date is typed.
        val isNarrow = with(LocalDensity.current) { LocalWindowInfo.current.containerSize.width.toDp() } < 360.dp
        if (isNarrow) {
            SideEffect { day.displayMode = DisplayMode.Input }
            AlertDialog(
                onDismissRequest = onClose,
                title = { Text(stringResource(R.string.task_view_due)) },
                text = { DatePicker(day, Modifier.verticalScroll(rememberScrollState()), title = null, headline = null, showModeToggle = false) },
                confirmButton = next,
                dismissButton = others,
            )
        } else {
            DatePickerDialog(onDismissRequest = onClose, confirmButton = next, dismissButton = others) {
                DatePicker(day, Modifier.verticalScroll(rememberScrollState()))
            }
        }
        return
    }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.task_view_due)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), horizontalAlignment = Alignment.CenterHorizontally) {
                if (isInvalid) {
                    Text(stringResource(R.string.task_due_invalid), color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                }
                TimePicker(time)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val date = Instant.ofEpochMilli(day.selectedDateMillis ?: return@TextButton).atOffset(ZoneOffset.UTC).toLocalDate()
                val due = TaskDueInput.due(date.atTime(LocalTime.of(time.hour, time.minute)), stored, zone)
                if (due == null) isInvalid = true else onSave(due)
            }) { Text(stringResource(R.string.action_save)) }
        },
        dismissButton = {
            TextButton(onClick = { picksTime = false }) { Text(stringResource(R.string.action_back)) }
            cancel()
        },
    )
}
