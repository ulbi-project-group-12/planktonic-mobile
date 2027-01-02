package app.mobile.ui.workspace

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.retain.retain
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mobile.R
import app.mobile.workspace.WorkspaceResult
import app.mobile.workspace.WorkspaceSlug

/**
 * Between the session and the shell (UL-515): an open invitation first, then a workspace to be in.
 * With none yet, the user creates one or joins by link; otherwise [content] gets the state and the
 * switcher for the top bar.
 */
@Composable
fun WorkspaceGate(
    viewModel: WorkspaceViewModel = viewModel(),
    /** Null while the user may not create a project in the workspace (UL-631). */
    onNewProject: (() -> Unit)? = null,
    onMembers: () -> Unit = {},
    content: @Composable (state: WorkspacesState, switcher: @Composable () -> Unit) -> Unit,
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val invite by viewModel.invite.collectAsStateWithLifecycle()
    val form by viewModel.form.collectAsStateWithLifecycle()
    val creating by viewModel.creating.collectAsStateWithLifecycle()
    var joining by rememberSaveable { mutableStateOf(false) }

    val current = state
    when {
        invite != null -> InviteScreen(invite!!, form, onAccept = viewModel::acceptInvite, onDecline = viewModel::dismissInvite)
        current == null -> Unit
        creating -> CreateWorkspaceScreen(
            form,
            onCreate = { name, slug -> viewModel.create(name, slug) },
            onCancel = if (current.workspaces.isEmpty()) null else viewModel::cancelCreate,
        )
        current.workspaces.isEmpty() -> NoWorkspace(
            current,
            onRetry = viewModel::refresh,
            onCreate = viewModel::startCreate,
            onJoin = { joining = true },
        )
        else -> content(current) {
            WorkspaceSwitcher(
                current,
                onSelect = viewModel::select,
                onCreate = viewModel::startCreate,
                onJoin = { joining = true },
                onNewProject = onNewProject,
                onMembers = onMembers,
            )
        }
    }
    if (joining) {
        JoinDialog(onJoin = viewModel::openInvite, onDismiss = { joining = false })
    }
}

@Composable
fun WorkspaceSwitcher(state: WorkspacesState, onSelect: (String) -> Unit, onCreate: () -> Unit, onJoin: () -> Unit, onNewProject: (() -> Unit)? = null, onMembers: () -> Unit = {}) {
    var open by rememberSaveable { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) {
            Text(
                state.current?.name ?: stringResource(R.string.nav_chats),
                style = MaterialTheme.typography.titleLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            state.workspaces.forEach { workspace ->
                val isCurrent = workspace.slug == state.current?.slug
                DropdownMenuItem(
                    text = { Text(workspace.name) },
                    onClick = {
                        open = false
                        if (!isCurrent) onSelect(workspace.slug)
                    },
                    trailingIcon = if (isCurrent) ({ Text("✓") }) else null,
                    modifier = Modifier.semantics { selected = isCurrent },
                )
            }
            HorizontalDivider()
            DropdownMenuItem(text = { Text(stringResource(R.string.members_title)) }, onClick = {
                open = false
                onMembers()
            })
            // As it was when the menu opened: an answer that comes meanwhile moves no item under the finger (UL-836).
            val hasNewProject = remember { onNewProject != null }
            if (hasNewProject) DropdownMenuItem(text = { Text(stringResource(R.string.project_new)) }, enabled = onNewProject != null, onClick = {
                open = false
                onNewProject?.invoke()
            })
            DropdownMenuItem(text = { Text(stringResource(R.string.workspace_create)) }, onClick = {
                open = false
                onCreate()
            })
            DropdownMenuItem(text = { Text(stringResource(R.string.workspace_join)) }, onClick = {
                open = false
                onJoin()
            })
        }
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.widthIn(max = 420.dp).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            content()
        }
    }
}

@Composable
private fun NoWorkspace(state: WorkspacesState, onRetry: () -> Unit, onCreate: () -> Unit, onJoin: () -> Unit) {
    Centered {
        when {
            state.syncFailed && !state.synced -> {
                Text(stringResource(R.string.error_offline), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
                Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_retry)) }
            }
            !state.synced -> Text(
                stringResource(R.string.workspace_loading),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
            else -> {
                Text(stringResource(R.string.workspace_none_title), style = MaterialTheme.typography.headlineMedium)
                Text(stringResource(R.string.workspace_none_body), color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = onCreate, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.workspace_create)) }
                OutlinedButton(onClick = onJoin, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.workspace_join)) }
            }
        }
    }
}

@Composable
fun CreateWorkspaceScreen(form: WorkspaceFormState, onCreate: (String, String) -> Unit, onCancel: (() -> Unit)?) {
    var name by rememberSaveable { mutableStateOf("") }
    var slug by rememberSaveable { mutableStateOf("") }
    // The slug follows the name until the user edits it, as on the web.
    var slugEdited by rememberSaveable { mutableStateOf(false) }
    val slugValid = WorkspaceSlug.isValid(slug)
    Centered {
        Text(stringResource(R.string.workspace_create_title), style = MaterialTheme.typography.headlineMedium)
        OutlinedTextField(
            value = name,
            onValueChange = {
                name = it.take(WorkspaceSlug.NAME_MAX_LENGTH)
                if (!slugEdited) slug = WorkspaceSlug.suggest(name)
            },
            label = { Text(stringResource(R.string.workspace_name)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, imeAction = ImeAction.Next),
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = slug,
            onValueChange = {
                slugEdited = true
                slug = it.lowercase().trim()
            },
            label = { Text(stringResource(R.string.workspace_slug)) },
            supportingText = { Text(stringResource(R.string.workspace_slug_hint)) },
            isError = slug.isNotEmpty() && !slugValid,
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri, imeAction = ImeAction.Done),
            modifier = Modifier.fillMaxWidth(),
        )
        WorkspaceResultText(form.result)
        Button(
            onClick = { onCreate(name, slug) },
            enabled = !form.busy && name.isNotBlank() && slugValid,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.workspace_create_action)) }
        if (onCancel != null) {
            TextButton(onClick = onCancel, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.action_cancel))
            }
        }
    }
}

@Composable
fun InviteScreen(invite: InviteState, form: WorkspaceFormState, onAccept: () -> Unit, onDecline: () -> Unit) {
    Centered {
        when (invite) {
            InviteState.Loading -> Text(stringResource(R.string.invite_loading), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth())
            is InviteState.Failed -> {
                WorkspaceResultText(invite.result)
                Button(onClick = onDecline, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.action_close)) }
            }
            is InviteState.Ready -> {
                Text(stringResource(R.string.invite_title), style = MaterialTheme.typography.headlineMedium)
                Text(
                    stringResource(
                        if (invite.preview.admin) R.string.invite_body_admin else R.string.invite_body_member,
                        invite.preview.workspaceName,
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                )
                WorkspaceResultText(form.result)
                Button(onClick = onAccept, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.invite_accept))
                }
                TextButton(onClick = onDecline, enabled = !form.busy, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.invite_decline))
                }
            }
        }
    }
}

@Composable
internal fun JoinDialog(onJoin: (String) -> Boolean, onDismiss: () -> Unit) {
    // Whoever has the link may join: in memory only, and what is said of it goes with it.
    var link by retain { mutableStateOf("") }
    var invalid by retain { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.workspace_join)) },
        text = {
            OutlinedTextField(
                value = link,
                onValueChange = {
                    link = it
                    invalid = false
                },
                label = { Text(stringResource(R.string.invite_field)) },
                isError = invalid,
                supportingText = if (invalid) ({ Text(stringResource(R.string.invite_field_invalid)) }) else null,
                singleLine = true,
            )
        },
        confirmButton = {
            TextButton(onClick = { if (onJoin(link)) onDismiss() else invalid = true }, enabled = link.isNotBlank()) {
                Text(stringResource(R.string.invite_open))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

@Composable
private fun WorkspaceResultText(result: WorkspaceResult?) {
    val text = when (result) {
        null, is WorkspaceResult.Success, WorkspaceResult.SignInEnded -> return
        WorkspaceResult.SlugTaken -> stringResource(R.string.error_slug_taken)
        is WorkspaceResult.Invalid -> stringResource(
            when (result.code) {
                "workspace.slug_reserved" -> R.string.error_slug_reserved
                "workspace.slug_invalid" -> R.string.error_slug_invalid
                else -> R.string.error_invalid_fields
            },
        )
        WorkspaceResult.Forbidden -> stringResource(R.string.error_workspace_forbidden)
        WorkspaceResult.NotFound -> stringResource(R.string.error_workspace_not_found)
        is WorkspaceResult.InviteGone -> stringResource(
            when (result.code) {
                "invite.consumed" -> R.string.error_invite_consumed
                "invite.revoked" -> R.string.error_invite_revoked
                else -> R.string.error_invite_expired
            },
        )
        WorkspaceResult.Offline -> stringResource(R.string.error_offline)
        WorkspaceResult.Unavailable -> stringResource(R.string.error_unavailable)
    }
    Text(text, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}
