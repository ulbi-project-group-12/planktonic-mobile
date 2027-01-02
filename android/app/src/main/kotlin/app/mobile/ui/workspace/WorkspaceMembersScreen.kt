package app.mobile.ui.workspace

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.chats.OpenResult
import app.mobile.ui.BodyWithNotices
import app.mobile.ui.ScrollingNotices
import app.mobile.ui.chats.ConfirmDialog
import app.mobile.ui.chats.RoleOfBlocked
import app.mobile.ui.chats.WithOnlineDot
import app.mobile.ui.chats.WorkspaceGone
import app.mobile.ui.profile.ErrorText
import app.mobile.ui.profile.FocusAfter
import app.mobile.ui.profile.ReauthDialog
import app.mobile.ui.projects.Frame
import app.mobile.ui.projects.Told
import app.mobile.workspace.MemberAction
import app.mobile.workspace.MemberChange
import app.mobile.workspace.MemberNotice
import app.mobile.workspace.MemberProblem
import app.mobile.workspace.MembersFailure
import app.mobile.workspace.WorkspaceMember
import app.mobile.workspace.WorkspaceMembersState
import app.mobile.workspace.WorkspaceRole
import app.mobile.workspace.actionsFor
import app.mobile.workspace.inOrder
import app.mobile.workspace.shownTo

class WorkspaceMembersActions(
    val onRefresh: () -> Unit = {},
    val onMessage: (WorkspaceMember) -> Unit = {},
    val onSetRole: (userId: String, WorkspaceRole) -> Unit = { _, _ -> },
    val onRemove: (userId: String) -> Unit = {},
    val onTransfer: (userId: String) -> Unit = {},
    /** The dialog of a transfer opens or closes. */
    val onTransferEnded: () -> Unit = {},
)

/** [WorkspaceMembersScreen] of the workspace that is open. */
@Composable
fun WorkspaceMembersRoute(viewModel: WorkspaceMembersViewModel, onBack: (() -> Unit)?) {
    val shown by viewModel.shown.collectAsStateWithLifecycle()
    val viewerId by viewModel.viewerId.collectAsStateWithLifecycle()
    val conversation by viewModel.conversation.collectAsStateWithLifecycle()
    val place by viewModel.place.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    DisposableEffect(viewModel, place) {
        val hide = viewModel.show()
        onDispose {
            hide()
            if (activity?.isChangingConfigurations != true) viewModel.leave()
        }
    }
    val at = shown.place
    // An open question or menu is of one workspace, also when the next one has the same person.
    key(at) {
        WorkspaceMembersScreen(
            shown.state,
            viewerId,
            conversation,
            WorkspaceMembersActions(
                onRefresh = { viewModel.refresh(at) },
                onMessage = { viewModel.message(at, it) },
                onSetRole = { userId, role -> viewModel.setRole(at, userId, role) },
                onRemove = { viewModel.remove(at, it) },
                onTransfer = { viewModel.transfer(at, it) },
                onTransferEnded = { viewModel.endTransfer(at) },
            ),
            onBack,
        )
    }
    // After the screen: it stands over the dialog of the transfer.
    ReauthDialog(viewModel.reauthentication)
}

/** Who is in the workspace, with their roles, and a menu for what the reader may do with each (UL-627). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceMembersScreen(state: WorkspaceMembersState, viewerId: String?, conversation: MemberConversation?, actions: WorkspaceMembersActions, onBack: (() -> Unit)?) {
    val locale = LocalConfiguration.current.locales[0]
    val people = remember(state.people, state.viewerRole, locale) { state.people?.shownTo(state.viewerRole)?.inOrder(locale) }
    val list = remember { FocusRequester() }

    /** Whose removal is being asked about, and whose was agreed to last. */
    var asked by rememberSaveable { mutableStateOf<String?>(null) }
    var agreed by rememberSaveable { mutableStateOf<String?>(null) }

    /** Who is to get the workspace, as long as the dialog is open. */
    var heir by rememberSaveable { mutableStateOf<String?>(null) }
    val transfer = heir?.let { transferTo(it, state, viewerId) }
    // What the dialog says is not said behind it as well.
    val notice = state.notice.takeIf { transfer?.notice == null }
    Frame(stringResource(R.string.members_title), onBack, isBusy = state.busy != null || conversation == MemberConversation.Opening, actions = {}) {
        if (state.failure == MembersFailure.WORKSPACE_GONE) {
            Column(Modifier.verticalScroll(rememberScrollState())) { WorkspaceGone(actions.onRefresh) }
            return@Frame
        }
        val failure = (conversation as? MemberConversation.Failed)?.result
        val hasFailed = state.failure == MembersFailure.FAILED
        // Under the list: what comes there moves no row under the finger (UL-836).
        BodyWithNotices(
            hasNotices = notice != null || state.handedOver != null || failure != null || hasFailed,
            modifier = Modifier.fillMaxWidth().weight(1f),
            rowHeight = 72.dp,
            rowPadding = 32.dp,
            rowText = 24.sp,
            body = {
                if (people == null) {
                    if (!hasFailed) Loading()
                } else {
                    PullToRefreshBox(isRefreshing = state.isPulled, onRefresh = actions.onRefresh, modifier = Modifier.fillMaxSize()) {
                        LazyColumn(Modifier.fillMaxSize().focusRequester(list).focusable()) {
                            if (people.isEmpty()) item(key = "empty") { Text(stringResource(R.string.members_empty), Modifier.padding(16.dp)) }
                            items(people, key = { it.userId }) { person ->
                                PersonRow(
                                    person,
                                    actionsFor(viewerId, state.viewerRole, person),
                                    canChange = state.canChange,
                                    canMessage = conversation != MemberConversation.Opening,
                                ) { action ->
                                    when (action) {
                                        MemberAction.Message -> actions.onMessage(person)
                                        is MemberAction.SetRole -> if (!action.isCurrent) actions.onSetRole(person.userId, action.role)
                                        MemberAction.Remove -> asked = person.userId
                                        MemberAction.Transfer -> {
                                            // What an earlier one was told is over.
                                            actions.onTransferEnded()
                                            heir = person.userId
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            },
            notices = {
                ScrollingNotices(notice, state.handedOver, failure, hasFailed) {
                    if (hasFailed) {
                        Told(stringResource(R.string.members_load_failed))
                        TextButton(onClick = actions.onRefresh) { Text(stringResource(R.string.action_retry)) }
                    }
                    notice?.let { Told(textOf(it)) }
                    state.handedOver?.let { Told(stringResource(R.string.members_transfer_done, it.name), MaterialTheme.colorScheme.onSurface) }
                    failure?.let { Told(stringResource(textOf(it))) }
                }
            },
        )
    }
    val person = people?.firstOrNull { it.userId == asked }
    val mayRemove = person != null && MemberAction.Remove in actionsFor(viewerId, state.viewerRole, person)
    // A new process has to read the people first. After that the question goes with the person or the right, and does not come back by itself.
    var wasRead by remember { mutableStateOf(false) }
    LaunchedEffect(people != null, mayRemove, transfer != null) {
        if (people != null) wasRead = true
        if (wasRead && !mayRemove) asked = null
        if (wasRead && transfer == null) heir = null
    }
    if (transfer != null) {
        TransferDialog(
            transfer,
            onConfirm = { heir?.let(actions.onTransfer) },
            onDismiss = {
                heir = null
                actions.onTransferEnded()
            },
        )
    }
    if (person != null) {
        ConfirmDialog(
            stringResource(R.string.members_remove_title),
            stringResource(if (person.isBlocked) R.string.members_remove_body_blocked else R.string.members_remove_body, person.name),
            R.string.members_remove,
            onConfirm = {
                agreed = person.userId
                actions.onRemove(person.userId)
            },
            onDismiss = { asked = null },
        )
    }
    // The button that had the focus went with its row.
    FocusAfter(agreed?.takeIf { gone -> people != null && people.none { it.userId == gone } }, list)
}

/** What the dialog of a transfer shows. */
private class TransferQuestion(
    val name: String,
    val isBusy: Boolean,
    val canSend: Boolean,
    val notice: MemberNotice?,
    /** A repeat cannot help: the person is gone, or the reader is not the owner. */
    val isOver: Boolean,
)

/** Null when there is nothing to ask: [userId] cannot get the workspace, and nothing is out or has gone wrong for them. */
private fun transferTo(userId: String, state: WorkspaceMembersState, viewerId: String?): TransferQuestion? {
    val person = state.people?.firstOrNull { it.userId == userId }
    val mayTransfer = person != null && MemberAction.Transfer in actionsFor(viewerId, state.viewerRole, person)
    val out = (state.busy as? MemberChange.Transfer)?.takeIf { it.userId == userId }
    val notice = state.notice?.takeIf { it.change is MemberChange.Transfer && it.change.userId == userId }
    val name = out?.name ?: notice?.change?.name ?: person?.name?.takeIf { mayTransfer } ?: return null
    // Without the list or the reader's role nobody knows yet.
    val isKnownToBeOver = state.people != null && state.viewerRole != null && !mayTransfer
    return TransferQuestion(
        name,
        isBusy = out != null,
        canSend = mayTransfer && state.canChange,
        notice,
        isOver = out == null && (notice?.problem == MemberProblem.FORBIDDEN || notice?.problem == MemberProblem.LEFT || isKnownToBeOver),
    )
}

/** Who becomes the owner, and that only they can give the workspace back. It stays until the server said yes, and says why when it did not. */
@Composable
private fun TransferDialog(question: TransferQuestion, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.members_transfer_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.members_transfer_body, question.name))
                Text(stringResource(R.string.members_transfer_warning), fontWeight = FontWeight.Bold)
                question.notice?.let { ErrorText(textOf(it), it) }
            }
        },
        confirmButton = {
            if (!question.isOver) {
                TextButton(onConfirm, enabled = question.canSend, colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text(stringResource(if (question.isBusy) R.string.members_transfer_pending else R.string.members_transfer_confirm))
                }
            }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(if (question.isOver) R.string.action_close else R.string.action_cancel)) } },
    )
}

@Composable
private fun Loading() {
    val loading = stringResource(R.string.members_loading)
    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator(Modifier.semantics { contentDescription = loading }) }
}

@Composable
private fun PersonRow(person: WorkspaceMember, actions: List<MemberAction>, canChange: Boolean, canMessage: Boolean, onAction: (MemberAction) -> Unit) {
    ListItem(
        // In full: two people can have the same beginning of their names.
        headlineContent = { Text(person.name) },
        supportingContent = when {
            person.isBlocked -> ({ RoleOfBlocked(person.role?.let { stringResource(nameOf(it)) }) })
            else -> person.role?.let { { Text(stringResource(nameOf(it))) } }
        },
        leadingContent = { WithOnlineDot({ it.isOnline(person.userId) }) { Icon(painterResource(R.drawable.ic_nav_profile), contentDescription = null) } },
        trailingContent = if (actions.isEmpty()) null else ({ ActionsMenu(person, actions, canChange, canMessage, onAction) }),
    )
}

/** A list of actions, for more of them to join. */
@Composable
private fun ActionsMenu(person: WorkspaceMember, actions: List<MemberAction>, canChange: Boolean, canMessage: Boolean, onAction: (MemberAction) -> Unit) {
    var isOpen by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { isOpen = true }) {
            Icon(painterResource(R.drawable.ic_more_vert), contentDescription = stringResource(R.string.members_actions, person.name))
        }
        DropdownMenu(expanded = isOpen, onDismissRequest = { isOpen = false }) {
            // As they were when the menu opened: an answer that comes meanwhile moves no item under the finger, and what is over cannot be pressed.
            val shown = remember { actions }
            shown.forEach { action ->
                val isCurrent = action is MemberAction.SetRole && action.isCurrent
                DropdownMenuItem(
                    text = {
                        Text(
                            when (action) {
                                MemberAction.Message -> stringResource(R.string.members_message)
                                is MemberAction.SetRole -> stringResource(R.string.members_set_role, stringResource(nameOf(action.role)))
                                MemberAction.Transfer -> stringResource(R.string.members_transfer)
                                MemberAction.Remove -> stringResource(R.string.members_remove)
                            },
                        )
                    },
                    enabled = action in actions && if (action == MemberAction.Message) canMessage else canChange,
                    onClick = {
                        isOpen = false
                        onAction(action)
                    },
                    trailingIcon = if (isCurrent) ({ Icon(painterResource(R.drawable.ic_check), contentDescription = null) }) else null,
                    modifier = if (action is MemberAction.SetRole) Modifier.semantics { selected = isCurrent } else Modifier,
                )
            }
        }
    }
}

private fun nameOf(role: WorkspaceRole): Int = when (role) {
    WorkspaceRole.OWNER -> R.string.members_role_owner
    WorkspaceRole.ADMIN -> R.string.members_role_admin
    WorkspaceRole.MEMBER -> R.string.members_role_member
}

@Composable
private fun textOf(notice: MemberNotice): String {
    if (notice.change is MemberChange.Transfer) return transferTextOf(notice)
    val isRemoval = notice.change is MemberChange.Remove
    return when (notice.problem) {
        MemberProblem.FORBIDDEN -> stringResource(R.string.members_forbidden)
        MemberProblem.CHANGED -> stringResource(R.string.members_changed)
        MemberProblem.LEFT -> stringResource(R.string.members_left)
        MemberProblem.UNKNOWN -> stringResource(if (isRemoval) R.string.members_remove_unknown else R.string.members_role_unknown, notice.change.name)
        MemberProblem.OFFLINE -> stringResource(R.string.error_offline)
        MemberProblem.RATE_LIMITED -> stringResource(R.string.new_channel_rate_limited)
        // Only a transfer asks who the reader is.
        MemberProblem.FAILED, MemberProblem.NOT_CONFIRMED -> stringResource(if (isRemoval) R.string.members_remove_failed else R.string.members_role_failed)
    }
}

@Composable
private fun transferTextOf(notice: MemberNotice): String {
    val why = when (notice.problem) {
        MemberProblem.UNKNOWN -> return stringResource(R.string.members_transfer_unknown)
        MemberProblem.FORBIDDEN -> R.string.members_transfer_forbidden
        MemberProblem.CHANGED -> R.string.members_transfer_changed
        MemberProblem.LEFT -> R.string.members_left
        MemberProblem.OFFLINE -> R.string.error_offline
        MemberProblem.NOT_CONFIRMED -> R.string.security_error_not_confirmed
        MemberProblem.RATE_LIMITED -> R.string.new_channel_rate_limited
        MemberProblem.FAILED -> R.string.error_unavailable
    }
    // An earlier try may have handed it over.
    return if (notice.isUnclear) stringResource(why) else stringResource(R.string.members_transfer_failed, stringResource(why))
}

private fun textOf(result: OpenResult): Int = when (result) {
    OpenResult.Forbidden -> R.string.new_message_forbidden
    OpenResult.Offline -> R.string.error_offline
    else -> R.string.members_message_failed
}
