package app.mobile.ui.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mobile.R
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.tasks.NewTaskController
import app.mobile.tasks.NewTaskFailure
import app.mobile.tasks.NewTaskNotice
import app.mobile.tasks.NewTaskState
import app.mobile.tasks.Project
import app.mobile.tasks.TaskSourceState
import app.mobile.ui.BodyWithNotices
import app.mobile.ui.Notice
import app.mobile.ui.ScrollingNotices

/** The sheet of a new task while it is open. */
@Composable
fun NewTaskHost(viewModel: TasksViewModel) {
    val state by viewModel.newTask.collectAsStateWithLifecycle()
    val projects by viewModel.taskProjects.collectAsStateWithLifecycle()
    val projectsFailed by viewModel.taskProjectsFailed.collectAsStateWithLifecycle()
    val projectsRefused by viewModel.taskProjectsRefused.collectAsStateWithLifecycle()
    state?.let { current ->
        NewTaskSheet(
            current,
            onTitle = viewModel::updateNewTaskTitle,
            onDetails = viewModel::updateNewTaskDetails,
            onSubmit = viewModel::submitNewTask,
            onDismiss = viewModel::dismissNewTask,
            projects = projects,
            onProject = { viewModel.pickNewTaskProject(it) },
            projectsFailed = projectsFailed,
            projectsRefused = projectsRefused,
            onReadProjects = viewModel::refresh,
            onOpenEarlier = viewModel::openEarlierTask,
        )
    }
}

/**
 * "New task": title and description only; assignee, priority and due date are UL-995. Also "Task from message" (UL-643),
 * which offers [projects], and shows no text once the reader lost the channel that it quotes.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewTaskSheet(
    state: NewTaskState,
    onTitle: (String) -> Unit,
    onDetails: (String) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
    projects: List<Project>? = null,
    onProject: (String) -> Unit = {},
    projectsFailed: Boolean = false,
    projectsRefused: Boolean = false,
    onReadProjects: () -> Unit = {},
    onOpenEarlier: () -> Unit = {},
) {
    val locked by rememberUpdatedState(state.submitting)
    // Never half open: the button would be below the screen, or move down there with each text above it.
    val sheet = rememberBottomSheetState(
        SheetValue.Hidden,
        enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded),
        confirmValueChange = { !(locked && it == SheetValue.Hidden) },
    )
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheet,
        sheetGesturesEnabled = !locked,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !locked, shouldDismissOnClickOutside = !locked),
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            // Weighted, so that the button is measured first: it has its full height in a window of any height.
            Column(Modifier.fillMaxWidth().weight(1f, fill = false)) {
                Text(
                    stringResource(if (state.source == null) R.string.task_create_title else R.string.task_from_message_title),
                    style = MaterialTheme.typography.titleLarge,
                    modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
                )
                BodyWithNotices(
                    hasNotices = state.hasNotices,
                    modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
                    // One field.
                    rowHeight = 64.dp,
                    rowPadding = 40.dp,
                    rowText = 24.sp,
                    body = {
                        Column(
                            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) { Fields(state, onTitle, onDetails, projects, onProject, projectsFailed, projectsRefused, onReadProjects) }
                    },
                    // Above the button, which stands at the bottom of the sheet: it does not move under the finger.
                    notices = { if (state.hasNotices) Notices(state, onOpenEarlier) },
                )
            }
            if (!state.isHidden) {
                Button(onClick = onSubmit, enabled = state.canSubmit, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
                    Text(stringResource(if (state.isCreating) R.string.task_create_submitting else R.string.task_create_submit))
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.Fields(
    state: NewTaskState,
    onTitle: (String) -> Unit,
    onDetails: (String) -> Unit,
    projects: List<Project>?,
    onProject: (String) -> Unit,
    projectsFailed: Boolean,
    projectsRefused: Boolean,
    onReadProjects: () -> Unit,
) {
    if (state.source == TaskSourceState.UNKNOWN) {
        val loading = stringResource(R.string.task_view_loading)
        CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally).semantics { contentDescription = loading })
        return
    }
    if (state.isHidden) {
        Text(stringResource(R.string.task_from_message_hidden), style = MaterialTheme.typography.bodyMedium)
        return
    }
    if (state.source != null && (projectsFailed || projectsRefused)) {
        // The press may have said so already.
        if (!projectsRefused) Message(stringResource(R.string.task_projects_load_failed))
        else if (state.failure != NewTaskFailure.WORKSPACE_GONE) Message(stringResource(R.string.task_workspace_not_found))
        TextButton(onClick = onReadProjects) { Text(stringResource(R.string.action_retry)) }
    }
    // Of a workspace that is closed not even the picked one is named. It stays picked.
    if (state.source != null && !projectsRefused) ProjectField(state.projectKey, projects, enabled = !state.isLocked, onProject)
    OutlinedTextField(
        value = state.title,
        onValueChange = onTitle,
        enabled = !state.isLocked,
        label = { Text(stringResource(R.string.task_form_title)) },
        placeholder = { Text(stringResource(R.string.task_create_title_placeholder)) },
        singleLine = true,
        supportingText = { Counter(state.title.length, NewTaskController.TITLE_MAX) },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = state.details,
        onValueChange = onDetails,
        enabled = !state.isLocked,
        label = { Text(stringResource(R.string.task_form_description)) },
        placeholder = { Text(stringResource(R.string.task_create_description_placeholder)) },
        supportingText = { Counter(state.details.length, NewTaskController.DESCRIPTION_MAX) },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
    )
}

/** The message takes no first press, and says so itself. */
private val NewTaskState.saysSourceGone: Boolean get() = isSourceGone && isBlocked

private val NewTaskState.shownFailure: NewTaskFailure? get() = failure.takeUnless { saysSourceGone && it == NewTaskFailure.SOURCE_GONE }

private val NewTaskState.hasNotices: Boolean
    get() = saysSourceGone || shownFailure != null || mayExist || cut || !keptInFull || (!isHidden && (hasDoubt || notice != null))

/** What went wrong now, what is known of the tasks asked for before, and what became of the text. */
@Composable
private fun Notices(state: NewTaskState, onOpenEarlier: () -> Unit) {
    val notice = state.notice.takeUnless { state.isHidden }
    ScrollingNotices(notice, state.failure, state.saysSourceGone) {
        if (state.saysSourceGone) Message(stringResource(if (state.source == TaskSourceState.ARCHIVED) R.string.task_from_message_archived else R.string.task_from_message_gone))
        state.shownFailure?.let { Message(stringResource(newTaskFailureText(it), NewTaskController.TITLE_MAX, NewTaskController.DESCRIPTION_MAX)) }
        if (state.hasDoubt && !state.isHidden) {
            // Both take their room, seen or not: the fields above stay where they are while somebody types.
            Box {
                Notice(stringResource(R.string.task_create_may_exist), isShown = notice == NewTaskNotice.MayExist)
                Notice(stringResource(R.string.task_create_earlier_may_exist), isShown = notice == NewTaskNotice.EarlierMayExist)
            }
        }
        when (notice) {
            is NewTaskNotice.EarlierExists -> Notice(stringResource(R.string.task_create_earlier_exists, notice.taskKey), isShown = true)
            is NewTaskNotice.SameExists -> Notice(stringResource(R.string.task_create_same_exists, notice.taskKey), isShown = true)
            NewTaskNotice.EarlierHidden -> Notice(stringResource(R.string.task_create_earlier_hidden), isShown = true)
            NewTaskNotice.MayExist, NewTaskNotice.EarlierMayExist, null -> Unit
        }
        if (notice != null) state.earlierKey?.let {
            OutlinedButton(onClick = onOpenEarlier, enabled = !state.isBusy) { Text(stringResource(R.string.task_create_open_earlier, it)) }
        }
        // Another failure does not take back that a press before the app closed may have made the task.
        if (state.mayExist) Message(stringResource(R.string.task_create_unknown))
        if (state.cut) Message(stringResource(R.string.task_create_text_cut))
        if (!state.keptInFull) Message(stringResource(R.string.task_create_text_not_kept))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProjectField(picked: String?, projects: List<Project>?, enabled: Boolean, onPick: (String) -> Unit) {
    if (projects?.isEmpty() == true) {
        Text(stringResource(R.string.task_from_message_no_projects), style = MaterialTheme.typography.bodyMedium)
        return
    }
    var open by remember { mutableStateOf(false) }
    val project = projects?.firstOrNull { it.key == picked }
    ExposedDropdownMenuBox(expanded = open && enabled, onExpandedChange = { open = it && enabled && projects != null }) {
        OutlinedTextField(
            value = project?.let { stringResource(R.string.task_project_option, it.key, it.name) } ?: picked.orEmpty(),
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            singleLine = true,
            label = { Text(stringResource(R.string.task_project_picker)) },
            placeholder = { Text(stringResource(R.string.task_from_message_pick)) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = open && enabled) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, enabled),
        )
        ExposedDropdownMenu(expanded = open && enabled, onDismissRequest = { open = false }) {
            projects.orEmpty().forEach { one ->
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.task_project_option, one.key, one.name)) },
                    onClick = {
                        open = false
                        onPick(one.key)
                    },
                )
            }
        }
    }
}

@Composable
private fun Message(text: String) {
    Text(
        text,
        color = MaterialTheme.colorScheme.error,
        style = MaterialTheme.typography.bodyMedium,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

@Composable
private fun Counter(length: Int, max: Int) {
    // Near the limit the counter appears; before that it would only noise up every screen reader pass.
    if (length >= max - 20) {
        Text(stringResource(R.string.task_form_counter, length, max), style = MaterialTheme.typography.bodySmall)
    }
}

private fun newTaskFailureText(failure: NewTaskFailure): Int = when (failure) {
    NewTaskFailure.PROJECT_REQUIRED -> R.string.task_from_message_project_required
    NewTaskFailure.SOURCE_GONE -> R.string.task_from_message_gone
    NewTaskFailure.TITLE_REQUIRED -> R.string.task_validation_title_required
    NewTaskFailure.TITLE_TOO_LONG -> R.string.task_validation_title_too_long
    NewTaskFailure.DESCRIPTION_TOO_LONG -> R.string.task_validation_description_too_long
    NewTaskFailure.FORBIDDEN -> R.string.task_create_forbidden
    NewTaskFailure.PROJECT_GONE -> R.string.task_project_not_found
    NewTaskFailure.WORKSPACE_GONE -> R.string.task_workspace_not_found
    NewTaskFailure.NOT_SENT -> R.string.task_create_not_sent
    NewTaskFailure.REFUSED -> R.string.task_create_failed
    NewTaskFailure.OFFLINE -> R.string.error_offline
    NewTaskFailure.NOT_OPENED -> R.string.task_create_not_opened
    NewTaskFailure.NOT_OPENED_OFFLINE -> R.string.task_create_not_opened_offline
}
