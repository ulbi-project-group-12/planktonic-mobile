package app.mobile.ui.chats

import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.ButtonDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mobile.R
import app.mobile.chats.Unsent
import app.mobile.data.local.ConversationKind

/**
 * [ChannelInfoScreen] of [channelId] wired to its [ChannelInfoViewModel]. [title] is the channel's name
 * in the list, null when it is not listed: on each change the people are read again, or the screen
 * closes through [onBack].
 */
@Composable
fun ChannelInfoRoute(
    channelId: String,
    title: String?,
    onBack: () -> Unit,
    viewModel: ChannelInfoViewModel = viewModel(key = "info:$channelId"),
    /** The text and the open edit in the composer of this conversation (UL-939), by name. */
    typed: Set<String> = emptySet(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val activity = LocalActivity.current
    DisposableEffect(viewModel) {
        // As in [MembersVisit].
        onDispose { if (activity?.isChangingConfigurations != true) viewModel.endVisit() }
    }
    LaunchedEffect(viewModel, channelId, title) { viewModel.load(channelId) }
    LifecycleStartEffect(viewModel, channelId) {
        viewModel.watchUnsent(channelId)
        onStopOrDispose { viewModel.stopWatchingUnsent() }
    }
    // Not the state of an earlier visit: load() has taken that flag back already.
    LaunchedEffect(state.closed) { if (state.closed && viewModel.state.value.closed) onBack() }
    val slug = state.slug
    if (state.kind == ConversationKind.CHANNEL && slug != null) {
        ProjectChannelInfo(state, slug, onBack = onBack, onRetryAccess = viewModel::retryAccess, onLeave = viewModel::leave, typed = typed)
    } else {
        ChannelInfoScreen(
            state,
            onBack = onBack,
            onRetry = { if (state.isRefused) viewModel.retryAccess() else viewModel.reload(channelId) },
            onLeave = viewModel::leave,
            typed = typed,
            isKnown = state.kind != null || state.loadFailed,
        )
    }
}

/** [ChannelInfoScreen] of a project channel with its [ChannelMembersViewModel] (UL-621). */
@Composable
private fun ProjectChannelInfo(
    state: ChannelInfoState,
    slug: String,
    onBack: () -> Unit,
    onRetryAccess: () -> Unit,
    onLeave: () -> Unit,
    typed: Set<String>,
    viewModel: ChannelMembersViewModel = viewModel(key = "members:${state.channelId}"),
) {
    val members by viewModel.state.collectAsStateWithLifecycle()
    MembersVisit(viewModel, slug, state.channelId, state.isPrivate)
    val actions = remember(viewModel) {
        MembersActions(
            onRetry = { viewModel.load() },
            onInvite = viewModel::invite,
            onForgetInvite = viewModel::forgetInvite,
            onRevoke = viewModel::revoke,
            onRemove = viewModel::remove,
        )
    }
    ChannelInfoScreen(state, onBack = onBack, onRetry = if (state.isRefused) onRetryAccess else actions.onRetry, onLeave = onLeave, typed = typed, members = members, actions = actions)
}

/** Tells [viewModel] when its screen is in front, and when it is left for good. */
@Composable
internal fun MembersVisit(viewModel: ChannelMembersViewModel, slug: String, channelId: String, isPrivate: Boolean) {
    val activity = LocalActivity.current
    DisposableEffect(viewModel) {
        // The composition also goes with an activity that is made anew, after a rotation.
        onDispose { if (activity?.isChangingConfigurations != true) viewModel.leave() }
    }
    LifecycleStartEffect(viewModel, slug, channelId, isPrivate) {
        viewModel.start(slug, channelId, isPrivate)
        onStopOrDispose { viewModel.stop() }
    }
}

/**
 * "About channel": who is in a group conversation, and leaving it (UL-625); or the [members] of a project channel and
 * their invitations (UL-621), and leaving a private one. Not [isKnown]: which of these it is has not been read yet.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChannelInfoScreen(
    state: ChannelInfoState,
    onBack: () -> Unit,
    onRetry: () -> Unit,
    onLeave: () -> Unit,
    typed: Set<String> = emptySet(),
    isKnown: Boolean = true,
    members: ChannelMembersState? = null,
    actions: MembersActions = MembersActions(),
) {
    var confirming by rememberSaveable { mutableStateOf(false) }
    // What the open question is about; null until that is known. More text in one of them changes nothing.
    var covered by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var hasNew by rememberSaveable { mutableStateOf(false) }
    val lostNow = state.unsent?.let { it.names + typed }
    LaunchedEffect(confirming, lostNow == null) {
        if (!confirming) {
            covered = null
            hasNew = false
        } else if (covered == null) {
            covered = lostNow?.toList()
        }
    }
    var inviting by rememberSaveable { mutableStateOf(false) }
    // Here and not in the form, which is a window of its own.
    var inviteDraft by rememberSaveable(stateSaver = InviteDraft.Saver) { mutableStateOf(InviteDraft()) }
    LaunchedEffect(members?.created?.id) { if (members?.created != null) inviteDraft = InviteDraft() }
    // The id and the name, which stays in the question when the row goes; of a person also whether their account is blocked.
    var revoking by rememberSaveable { mutableStateOf<List<String>?>(null) }
    var removing by rememberSaveable { mutableStateOf<List<String>?>(null) }
    val isGroup = members == null
    // What names somebody goes with the channel.
    LaunchedEffect(state.isRefused) {
        if (state.isRefused) {
            inviting = false
            inviteDraft = InviteDraft()
            revoking = null
            removing = null
        }
    }
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = { Text(stringResource(R.string.channel_info), modifier = Modifier.semantics { heading() }) },
            navigationIcon = {
                IconButton(onClick = onBack) {
                    Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                }
            },
        )
        if (!isKnown) {
            CircularProgressIndicator(Modifier.padding(16.dp))
            return@Column
        }
        LazyColumn(Modifier.fillMaxSize()) {
            if (state.isRefused) {
                item(key = "refused") {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                        Text(stringResource(R.string.channel_closed), modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                        if (!state.isLost) TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
                    }
                }
            } else if (members == null) {
                participants(state, onRetry)
            } else {
                channelMembers(
                    members,
                    isPrivate = state.isPrivate,
                    isInviting = inviting,
                    onStartInvite = {
                        actions.onForgetInvite()
                        inviting = true
                    },
                    onRetry = onRetry,
                    onRevoke = { revoking = listOf(it.id, it.name) },
                    onRemove = { removing = listOf(it.userId, it.name, "${it.isBlocked}") },
                )
            }
            // A public channel is not left: everybody in the project is in it.
            if (!isGroup && !state.isPrivate) return@LazyColumn
            item(key = "leave") {
                Column(Modifier.fillMaxWidth().padding(16.dp)) {
                    if (state.leaveFailed) {
                        Text(
                            stringResource(if (isGroup) R.string.group_leave_failed else R.string.channel_leave_failed),
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(bottom = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        )
                    }
                    OutlinedButton(
                        onClick = { confirming = true },
                        // Until the group's workspace is known there is nowhere to send the request.
                        enabled = state.slug != null && !state.leaving,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            stringResource(
                                when {
                                    state.leaving -> R.string.group_leaving
                                    isGroup -> R.string.group_leave
                                    else -> R.string.channel_leave
                                },
                            ),
                        )
                    }
                }
            }
        }
    }
    if (inviting && members != null && !state.isRefused) {
        InviteSheet(
            members,
            inviteDraft,
            onDraft = { inviteDraft = it },
            actions = actions,
            onDismiss = {
                inviting = false
                actions.onForgetInvite()
            },
        )
    }
    revoking?.takeUnless { state.isRefused }?.let { (id, name) ->
        ConfirmDialog(
            title = stringResource(R.string.channel_revoke_question, name),
            text = null,
            confirm = R.string.channel_revoke,
            onConfirm = { actions.onRevoke(id) },
            onDismiss = { revoking = null },
        )
    }
    removing?.takeUnless { state.isRefused }?.let { asked ->
        val (id, name) = asked
        val isBlocked = members?.roster?.people?.firstOrNull { it.userId == id }?.isBlocked ?: (asked.getOrNull(2) == "true")
        ConfirmDialog(
            title = stringResource(R.string.channel_remove_question, name),
            text = stringResource(if (isBlocked) R.string.channel_remove_description_blocked else R.string.channel_remove_description),
            confirm = R.string.channel_remove,
            onConfirm = { actions.onRemove(id) },
            onDismiss = { removing = null },
        )
    }
    if (confirming) {
        AlertDialog(
            onDismissRequest = { confirming = false },
            title = { Text(stringResource(if (isGroup) R.string.group_leave_title else R.string.channel_leave_title)) },
            text = {
                val access = stringResource(if (isGroup) R.string.group_leave_description else R.string.channel_leave_description)
                val lost = lostByLeaving(state.unsent, state.unsentFailed, typed.isNotEmpty(), isGroup)
                // One text, read with the dialog; it scrolls when large, and a change is announced.
                Text(
                    listOfNotNull(stringResource(R.string.leave_something_new).takeIf { hasNew }, lost, access).joinToString(" "),
                    modifier = Modifier.verticalScroll(rememberScrollState()).semantics { liveRegion = LiveRegionMode.Polite },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val asked = covered
                        if (asked != null && lostNow != null && lostNow.any { it !in asked }) {
                            // Written since: nobody was asked about that.
                            covered = lostNow.toList()
                            hasNew = true
                        } else {
                            confirming = false
                            onLeave()
                        }
                    },
                ) { Text(stringResource(R.string.group_leave_confirm), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

/** Who else is in a group conversation. */
private fun LazyListScope.participants(state: ChannelInfoState, onRetry: () -> Unit) {
    item(key = "header") {
        Text(
            stringResource(R.string.group_participants),
            style = MaterialTheme.typography.titleSmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
        )
    }
    val participants = state.participants
    if (state.loadFailed) {
        item(key = "failed") {
            Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
                Text(stringResource(R.string.group_participants_failed), color = MaterialTheme.colorScheme.error, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
            }
        }
    } else if (participants == null) {
        item(key = "loading") { CircularProgressIndicator(Modifier.padding(16.dp)) }
    } else if (participants.isEmpty()) {
        item(key = "nobody") { Text(stringResource(R.string.group_only_you), modifier = Modifier.padding(horizontal = 16.dp)) }
    }
    items(participants.orEmpty(), key = { it.userId }) { person ->
        ListItem(
            headlineContent = { Text(person.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = if (person.active) null else ({ Text(stringResource(R.string.chats_deactivated)) }),
            leadingContent = { WithOnlineDot({ person.active && it.isOnline(person.userId) }) { Icon(painterResource(R.drawable.ic_nav_profile), contentDescription = null) } },
            modifier = if (person.active) Modifier else Modifier.alpha(INACTIVE_ALPHA),
        )
    }
}

/**
 * Null when nothing of the user's is known to go with the group. What could not be read may be there; what is not read
 * yet shows a moment later, in the open dialog.
 */
@Composable
private fun lostByLeaving(unsent: Unsent?, failed: Boolean, draft: Boolean, isGroup: Boolean): String? {
    if (failed) return stringResource(if (isGroup) R.string.group_leave_lost_unknown else R.string.channel_leave_lost_unknown)
    val hasDraft = draft || unsent?.files == true || unsent?.texts == true
    val count = unsent?.messages ?: 0
    return when {
        count == 0 -> if (hasDraft) stringResource(if (isGroup) R.string.group_leave_lost_draft else R.string.channel_leave_lost_draft) else null
        hasDraft -> pluralStringResource(if (isGroup) R.plurals.group_leave_lost_draft_and_messages else R.plurals.channel_leave_lost_draft_and_messages, count, count)
        else -> pluralStringResource(if (isGroup) R.plurals.group_leave_lost_messages else R.plurals.channel_leave_lost_messages, count, count)
    }
}

private const val INACTIVE_ALPHA = 0.6f
