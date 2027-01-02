package app.mobile.ui.projects

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.projects.NewProjectFailure
import app.mobile.projects.NewProjectField
import app.mobile.projects.NewProjectState
import app.mobile.projects.ProjectConflict
import app.mobile.projects.ProjectDetails
import app.mobile.projects.ProjectField
import app.mobile.projects.ProjectPage
import app.mobile.projects.ProjectPageFailure
import app.mobile.projects.ProjectSaveFailure
import app.mobile.projects.ProjectTextProblem
import app.mobile.ui.BodyWithNotices
import app.mobile.ui.ScrollingNotices
import app.mobile.ui.profile.FocusAfter

/** The overview [ProjectScreen] of a project (UL-631). [onTasks] leads to its tasks. */
@Composable
fun ProjectRoute(viewModel: ProjectsViewModel, slug: String, projectKey: String, onBack: (() -> Unit)?, onEdit: () -> Unit, onTasks: () -> Unit) {
    val page = shownPage(viewModel, slug, projectKey)
    val workspace by viewModel.workspaceName.collectAsStateWithLifecycle()
    ProjectScreen(page, projectKey, workspace.orEmpty(), onBack, onEdit, onTasks, onRetry = { viewModel.retry(slug, projectKey) })
}

@Composable
private fun shownPage(viewModel: ProjectsViewModel, slug: String, projectKey: String): ProjectPage {
    val page by remember(viewModel, slug, projectKey) { viewModel.page(slug, projectKey) }.collectAsStateWithLifecycle(ProjectPage())
    val place by viewModel.places.collectAsStateWithLifecycle()
    DisposableEffect(viewModel, slug, projectKey, place) {
        val hide = viewModel.show(slug, projectKey)
        onDispose(hide)
    }
    return page
}

/** The edit of a project, which closes through [onBack] once it is saved. Going back keeps what is typed. */
@Composable
fun ProjectEditRoute(viewModel: ProjectsViewModel, slug: String, projectKey: String, onBack: () -> Unit) {
    val place by viewModel.places.collectAsStateWithLifecycle()
    // Once for each opening, and not after a rotation: a save may have ended while the screen was made anew.
    var isStarted by rememberSaveable { mutableStateOf(false) }
    DisposableEffect(viewModel, slug, projectKey, place) {
        if (!isStarted && place != null) {
            viewModel.startEdit(slug, projectKey)
            isStarted = true
        }
        onDispose {}
    }
    val page = shownPage(viewModel, slug, projectKey)
    LaunchedEffect(page.edit.isDone) {
        if (page.edit.isDone) {
            viewModel.startEdit(slug, projectKey)
            onBack()
        }
    }
    ProjectEditScreen(
        page,
        projectKey,
        EditActions(
            onType = { field, text -> viewModel.type(slug, projectKey, field, text) },
            onSave = { viewModel.save(slug, projectKey) },
            onDrop = {
                viewModel.dropEdit(slug, projectKey)
                onBack()
            },
            onRetry = { viewModel.retry(slug, projectKey) },
            onKeepMine = { viewModel.keepMine(slug, projectKey) },
            onKeepTheirs = { viewModel.keepTheirs(slug, projectKey) },
            onCloseQuestion = { viewModel.closeQuestion(slug, projectKey) },
        ),
        onBack,
    )
}

/** "New project". [onOpen] leads to the project that was made. */
@Composable
fun NewProjectRoute(viewModel: ProjectsViewModel, onBack: () -> Unit, onOpen: (projectKey: String) -> Unit) {
    val state by viewModel.newProject.collectAsStateWithLifecycle()
    val workspace by viewModel.workspaceName.collectAsStateWithLifecycle()
    LaunchedEffect(state.created) {
        val key = state.created ?: return@LaunchedEffect
        viewModel.openedNew()
        onOpen(key)
    }
    NewProjectScreen(
        state,
        workspace.orEmpty(),
        NewProjectActions(
            onName = viewModel::typeNewName,
            onKey = viewModel::typeNewKey,
            onDescription = viewModel::typeNewDescription,
            onSubmit = viewModel::submitNew,
            onDrop = {
                viewModel.dropNew()
                onBack()
            },
            onOpenFound = {
                state.found?.let {
                    viewModel.openedNew()
                    onOpen(it.key)
                }
            },
        ),
        onBack,
    )
}

/**
 * The name, the description and where to go from here. The links stand above the texts, and "Edit" in the bar: a newer text moves neither (UL-836).
 * Members, stand-ups and decisions have no screens in the app yet, and are left out.
 */
@Composable
fun ProjectScreen(page: ProjectPage, projectKey: String, workspace: String, onBack: (() -> Unit)?, onEdit: () -> Unit, onTasks: () -> Unit, onRetry: () -> Unit) {
    val details = page.details
    Frame(details?.texts?.name ?: stringResource(R.string.project_title), onBack, actions = {
        if (details?.canEdit == true) TextButton(onClick = onEdit) { Text(stringResource(R.string.project_edit)) }
    }) {
        if (details == null) {
            Missing(page.failure, onRetry)
            return@Frame
        }
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (details.canReadTasks) {
                OutlinedButton(onClick = onTasks, modifier = Modifier.fillMaxWidth()) {
                    Icon(painterResource(R.drawable.ic_nav_tasks), contentDescription = null)
                    Text(stringResource(R.string.nav_tasks), Modifier.padding(start = 8.dp))
                }
                HorizontalDivider()
            }
            About(details, projectKey, workspace)
        }
    }
}

@Composable
private fun About(details: ProjectDetails, projectKey: String, workspace: String) {
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // In full: the bar has one line.
            Text(details.texts.name, style = MaterialTheme.typography.titleLarge)
            Text(stringResource(R.string.project_meta, workspace, projectKey), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (details.texts.description.isNotEmpty()) Text(details.texts.description)
            else Text(stringResource(R.string.project_no_description), color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** In place of a project that is waited for, could not be read or is not there. */
@Composable
private fun Missing(failure: ProjectPageFailure?, onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (failure == null) {
            val loading = stringResource(R.string.project_loading)
            CircularProgressIndicator(Modifier.semantics { contentDescription = loading })
            return
        }
        val (text, hint) = when (failure) {
            ProjectPageFailure.FAILED -> R.string.project_load_failed to null
            ProjectPageFailure.NOT_FOUND -> R.string.project_not_found to R.string.project_not_found_hint
            ProjectPageFailure.WORKSPACE_GONE -> R.string.task_workspace_not_found to R.string.task_workspace_not_found_hint
        }
        Told(stringResource(text))
        hint?.let { Text(stringResource(it), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
    }
}

class EditActions(
    val onType: (ProjectField, String) -> Unit = { _, _ -> },
    val onSave: () -> Unit = {},
    val onDrop: () -> Unit = {},
    val onRetry: () -> Unit = {},
    val onKeepMine: () -> Unit = {},
    val onKeepTheirs: () -> Unit = {},
    val onCloseQuestion: () -> Unit = {},
)

/** "Save" is in the bar, where no text that comes moves it, and a low window keeps it above the keyboard. */
@Composable
fun ProjectEditScreen(page: ProjectPage, projectKey: String, actions: EditActions, onBack: () -> Unit) {
    val edit = page.edit
    val details = page.details
    // What is typed stays in view while the page is read again after a connect (UL-1127).
    val isHidden = details == null && edit.drafts.isNotEmpty() && (page.failure == null || page.failure == ProjectPageFailure.FAILED)
    val isForm = isHidden || details?.canEdit == true
    Frame(stringResource(R.string.project_edit_title), onBack, isBusy = edit.isSaving, actions = {
        if (isForm) TextButton(onClick = actions.onSave, enabled = page.canSave) { Text(stringResource(R.string.action_save)) }
    }) {
        if (!isForm) {
            if (details == null) Missing(page.failure, actions.onRetry)
            else Box(Modifier.padding(24.dp)) { Told(stringResource(R.string.project_edit_forbidden)) }
            return@Frame
        }
        val isCut = edit.drafts.values.any { it.isCut }
        val isLong = edit.drafts.any { (field, draft) -> ProjectDrafts.isLong(field, draft.text) }
        val hasNotices = isHidden || edit.failure != null || isCut || isLong
        Form(hasNotices, fields = {
            TextOf(ProjectField.NAME, page, actions.onType)
            OutlinedTextField(projectKey, onValueChange = {}, readOnly = true, enabled = false, label = { Text(stringResource(R.string.project_form_key)) }, singleLine = true, modifier = Modifier.fillMaxWidth())
            TextOf(ProjectField.DESCRIPTION, page, actions.onType)
            Drop(isEnabled = edit.drafts.isNotEmpty() && !edit.isLocked, actions.onDrop)
        }) {
            ScrollingNotices(edit.failure, isHidden, page.failure) {
                if (isHidden) {
                    Told(stringResource(if (page.failure == null) R.string.project_save_waits else R.string.project_load_failed))
                    if (page.failure != null) TextButton(onClick = actions.onRetry) { Text(stringResource(R.string.action_retry)) }
                }
                edit.failure?.let { Told(stringResource(saveFailureText(it))) }
                Lengths(isCut, isLong)
            }
        }
    }
    if (edit.conflicts.isNotEmpty() && isForm) ConflictWindow(edit.conflicts, isHidden, actions)
}

private fun saveFailureText(failure: ProjectSaveFailure): Int = when (failure) {
    ProjectSaveFailure.OFFLINE -> R.string.error_offline
    ProjectSaveFailure.UNKNOWN -> R.string.project_save_unknown
    ProjectSaveFailure.RATE_LIMITED -> R.string.new_channel_rate_limited
    ProjectSaveFailure.REFUSED -> R.string.project_save_failed
}

@Composable
private fun TextOf(field: ProjectField, page: ProjectPage, onType: (ProjectField, String) -> Unit) {
    val text = page.textOf(field)
    // A field that nobody typed in has nothing to show while the page is hidden.
    TextInput(field, text.orEmpty(), page.edit.problems[field], isEnabled = text != null && !page.edit.isLocked) { onType(field, it) }
}

@Composable
private fun TextInput(field: ProjectField, text: String, problem: ProjectTextProblem?, isEnabled: Boolean, onChange: (String) -> Unit) {
    val isName = field == ProjectField.NAME
    OutlinedTextField(
        value = text,
        onValueChange = onChange,
        enabled = isEnabled,
        isError = problem != null,
        label = { Text(stringResource(if (isName) R.string.project_form_name else R.string.project_form_description)) },
        placeholder = if (isName) null else ({ Text(stringResource(R.string.project_form_description_placeholder)) }),
        singleLine = isName,
        supportingText = {
            val long = stringResource(if (isName) R.string.project_name_too_long else R.string.project_description_too_long, field.max)
            val null_ = stringResource(R.string.new_channel_null_character)
            val refused = stringResource(if (isName) R.string.new_channel_name_refused else R.string.new_channel_description_refused)
            val required = stringResource(R.string.project_name_required)
            UnderField(
                listOf(long, null_, refused, required),
                when (problem) {
                    null -> null
                    ProjectTextProblem.REQUIRED -> required
                    ProjectTextProblem.TOO_LONG -> long
                    ProjectTextProblem.NULL_CHARACTER -> null_
                    else -> refused
                },
                hint = if (text.length >= field.max - COUNTED_FROM) stringResource(R.string.task_form_counter, text.length, field.max) else null,
            )
        },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier.fillMaxWidth().then(if (isName) Modifier else Modifier.heightIn(min = 120.dp)),
    )
}

/** The place of the longest of [all] is kept under the field, so that what comes moves nothing below it (UL-836). */
@Composable
private fun UnderField(all: List<String>, problem: String?, hint: String?) = Box {
    all.forEach { Text(it, Modifier.alpha(0f).clearAndSetSemantics {}) }
    if (problem != null) Text(problem, Modifier.semantics { liveRegion = LiveRegionMode.Polite }) else if (hint != null) Text(hint)
}

@Composable
private fun Drop(isEnabled: Boolean, onDrop: () -> Unit) = TextButton(onClick = onDrop, enabled = isEnabled) { Text(stringResource(R.string.project_discard)) }

@Composable
private fun Lengths(isCut: Boolean, isLong: Boolean) {
    if (isCut) Told(stringResource(R.string.new_channel_text_cut))
    if (isLong) Told(stringResource(R.string.new_channel_text_not_kept))
}

/** Somebody else has changed the same text. What it shows stays as it was when it opened; while the page is hidden their text is too, and the answers wait. */
@Composable
private fun ConflictWindow(conflicts: List<ProjectConflict>, isHidden: Boolean, actions: EditActions) {
    AlertDialog(
        onDismissRequest = actions.onCloseQuestion,
        title = { Text(stringResource(R.string.project_conflict_title), Modifier.semantics { heading() }) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.project_conflict_hint))
                conflicts.forEach { conflict ->
                    Text(
                        stringResource(if (conflict.field == ProjectField.NAME) R.string.project_form_name else R.string.project_form_description),
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.semantics { heading() },
                    )
                    Side(stringResource(R.string.project_conflict_theirs), conflict.theirs, isHidden)
                    Side(stringResource(R.string.project_conflict_mine), conflict.mine, isHidden = false)
                }
            }
        },
        confirmButton = { TextButton(onClick = actions.onKeepMine, enabled = !isHidden) { Text(stringResource(R.string.project_conflict_keep_mine)) } },
        dismissButton = { TextButton(onClick = actions.onKeepTheirs, enabled = !isHidden) { Text(stringResource(R.string.project_conflict_keep_theirs)) } },
    )
}

@Composable
private fun Side(label: String, text: String, isHidden: Boolean) = Column(Modifier.semantics(mergeDescendants = true) {}) {
    Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    Text(
        text.ifEmpty { stringResource(R.string.project_conflict_empty) },
        color = if (text.isEmpty()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
        modifier = if (isHidden) Modifier.alpha(0f).clearAndSetSemantics {} else Modifier,
    )
}

class NewProjectActions(
    val onName: (String) -> Unit = {},
    val onKey: (String) -> Unit = {},
    val onDescription: (String) -> Unit = {},
    val onSubmit: () -> Unit = {},
    val onDrop: () -> Unit = {},
    val onOpenFound: () -> Unit = {},
)

@Composable
fun NewProjectScreen(state: NewProjectState, workspace: String, actions: NewProjectActions, onBack: () -> Unit) {
    val form = state.form
    Frame(stringResource(R.string.project_new), onBack, isBusy = state.isSending, actions = {
        TextButton(onClick = actions.onSubmit, enabled = state.canSubmit) { Text(stringResource(R.string.project_create)) }
    }) {
        val mayExist = form.doubt != null && !state.isSending && state.found == null
        val isLong = ProjectDrafts.isLong(ProjectField.NAME, form.name) || ProjectDrafts.isLong(ProjectField.DESCRIPTION, form.description)
        val isForbidden = state.canCreate == false
        val hasNotices = state.failure != null || mayExist || state.found != null || isForbidden || state.isWorkspaceGone || form.isCut || isLong
        Form(hasNotices, fields = {
            if (!state.isWorkspaceGone) Text(stringResource(R.string.project_new_in, workspace), color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextInput(ProjectField.NAME, form.name, state.problems[NewProjectField.NAME], isEnabled = !state.isLocked, actions.onName)
            KeyInput(form.key, state.problems[NewProjectField.KEY], isEnabled = !state.isLocked, actions.onKey)
            TextInput(ProjectField.DESCRIPTION, form.description, state.problems[NewProjectField.DESCRIPTION], isEnabled = !state.isLocked, actions.onDescription)
            Text(stringResource(R.string.project_new_tip), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Drop(isEnabled = !form.isEmpty && !state.isLocked, actions.onDrop)
        }) {
            ScrollingNotices(state.failure, state.found, isForbidden, state.isWorkspaceGone) {
                if (state.isWorkspaceGone) Told(stringResource(R.string.task_workspace_not_found))
                if (isForbidden) {
                    Told(stringResource(R.string.project_create_forbidden))
                    Text(stringResource(R.string.project_create_forbidden_hint), style = MaterialTheme.typography.bodyMedium)
                }
                // The doubt below says what an unknown outcome means.
                state.failure?.takeIf { it != NewProjectFailure.UNKNOWN }?.let { Told(stringResource(createFailureText(it))) }
                form.doubt?.takeIf { mayExist }?.let { Told(stringResource(R.string.project_create_unknown, it.key)) }
                state.found?.let {
                    Told(stringResource(R.string.project_create_found, it.name, it.key))
                    OutlinedButton(onClick = actions.onOpenFound, enabled = !state.isLocked) { Text(stringResource(R.string.new_channel_open)) }
                }
                Lengths(form.isCut, isLong)
            }
        }
    }
}

private fun createFailureText(failure: NewProjectFailure): Int = when (failure) {
    NewProjectFailure.OFFLINE -> R.string.error_offline
    NewProjectFailure.RATE_LIMITED -> R.string.new_channel_rate_limited
    NewProjectFailure.UNCHECKED -> R.string.project_create_unchecked
    NewProjectFailure.REFUSED, NewProjectFailure.UNKNOWN -> R.string.project_create_failed
}

@Composable
private fun KeyInput(key: String, problem: ProjectTextProblem?, isEnabled: Boolean, onChange: (String) -> Unit) {
    val pattern = stringResource(R.string.project_key_pattern)
    val taken = stringResource(R.string.project_key_taken)
    OutlinedTextField(
        value = key,
        onValueChange = onChange,
        enabled = isEnabled,
        isError = problem != null,
        label = { Text(stringResource(R.string.project_form_key)) },
        singleLine = true,
        // What is asked for is there from the start.
        supportingText = { UnderField(listOf(pattern, taken), when (problem) { null -> null; ProjectTextProblem.KEY_TAKEN -> taken; else -> pattern }, hint = pattern) },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false, keyboardType = KeyboardType.Ascii),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ColumnScope.Form(hasNotices: Boolean, fields: @Composable ColumnScope.() -> Unit, notices: @Composable () -> Unit) = BodyWithNotices(
    hasNotices = hasNotices,
    modifier = Modifier.fillMaxWidth().weight(1f),
    // One field.
    rowHeight = 64.dp,
    rowPadding = 40.dp,
    rowText = 24.sp,
    // All the room, from the top: what is told below moves no field.
    body = { Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = fields) },
    notices = { if (hasNotices) notices() },
)

/** An error, told once: it stays the same node while nothing else is to be said. */
@Composable
internal fun Told(text: String, color: Color = MaterialTheme.colorScheme.error) = Text(
    text,
    color = color,
    style = MaterialTheme.typography.bodyMedium,
    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
)

/** The title takes the focus of TalkBack and of a keyboard when the screen opens. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun Frame(title: String, onBack: (() -> Unit)?, isBusy: Boolean = false, actions: @Composable RowScope.() -> Unit, content: @Composable ColumnScope.() -> Unit) {
    val heading = remember { FocusRequester() }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.focusRequester(heading).focusable().semantics { heading() })
            },
            navigationIcon = {
                if (onBack != null) IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                }
            },
            actions = actions,
        )
        // Its place is kept.
        Box(Modifier.fillMaxWidth().height(4.dp)) { if (isBusy) LinearProgressIndicator(Modifier.fillMaxWidth()) }
        content()
    }
    FocusAfter(Unit, heading)
}

/** The counter of a text shows from so many characters before its limit, as in the forms of tasks. */
private const val COUNTED_FROM = 20
