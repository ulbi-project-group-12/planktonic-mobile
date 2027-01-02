package app.mobile.ui.chats

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.chats.ChannelPerson
import app.mobile.chats.Member
import app.mobile.chats.PendingInvitation
import app.mobile.chats.Roster
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** What the people of a channel can be asked to do, see [ChannelMembersViewModel]. */
class MembersActions(
    val onRetry: () -> Unit = {},
    val onInvite: (userId: String, name: String) -> Unit = { _, _ -> },
    val onForgetInvite: () -> Unit = {},
    val onRevoke: (inviteId: String) -> Unit = {},
    val onRemove: (userId: String) -> Unit = {},
)

/** The rows of a project channel in "About channel" (UL-621): what it is, its invitations, its people. */
internal fun LazyListScope.channelMembers(
    state: ChannelMembersState,
    isPrivate: Boolean,
    isInviting: Boolean,
    onStartInvite: () -> Unit,
    onRetry: () -> Unit,
    onRevoke: (PendingInvitation) -> Unit,
    onRemove: (ChannelPerson) -> Unit,
) {
    item(key = "type") {
        Text(
            stringResource(if (isPrivate) R.string.chats_private else R.string.channel_public),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    // The form says itself what is about it, as long as it is open.
    state.notice?.takeUnless { it.aboutInvite && isInviting }?.let { notice ->
        item(key = "notice") { ErrorText(stringResource(textOf(notice, state.roster)), Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) }
    }
    state.joinedMeanwhile.forEach { person ->
        item(key = "joined:${person.id}") {
            Text(
                stringResource(R.string.channel_joined_meanwhile, person.name),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
    val roster = state.roster
    if (roster?.canInvite == true) {
        item(key = "invite") {
            Button(onClick = onStartInvite, enabled = state.busy == null, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                Text(stringResource(R.string.channel_invite_someone))
            }
        }
        item(key = "invitations") { Header(stringResource(R.string.channel_invitations)) }
        if (state.invitationsFailed) {
            item(key = "invitations-failed") { FailedRead(R.string.channel_invitations_failed, onRetry) }
        } else if (state.invitations?.isEmpty() == true) {
            item(key = "invitations-none") {
                Text(stringResource(R.string.channel_invitations_none), modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
            }
        }
        items(state.invitations.orEmpty(), key = { "invitation:${it.id}" }) { invitation ->
            InvitationRow(invitation, isBusy = state.busy != null, onRevoke = { onRevoke(invitation) })
        }
    }
    item(key = "members") { Header(stringResource(R.string.channel_members)) }
    if (state.failed) {
        item(key = "members-failed") { FailedRead(R.string.channel_members_failed, onRetry) }
    } else if (roster == null) {
        item(key = "members-loading") { CircularProgressIndicator(Modifier.padding(16.dp)) }
    }
    items(roster?.people.orEmpty(), key = { "member:${it.userId}" }) { person ->
        PersonRow(person, isBusy = state.busy != null, onRemove = { onRemove(person) })
    }
}

@Composable
private fun Header(text: String) = Text(
    text,
    style = MaterialTheme.typography.titleSmall,
    color = MaterialTheme.colorScheme.primary,
    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp).semantics { heading() },
)

@Composable
private fun ErrorText(text: String, modifier: Modifier = Modifier) =
    Text(text, color = MaterialTheme.colorScheme.error, modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite })

@Composable
private fun FailedRead(text: Int, onRetry: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
        ErrorText(stringResource(text))
        TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
    }
}

@Composable
private fun PersonRow(person: ChannelPerson, isBusy: Boolean, onRemove: () -> Unit) {
    val label = stringResource(R.string.channel_remove_label, person.name)
    ListItem(
        headlineContent = { Text(person.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = {
            val role = stringResource(if (person.isAdmin) R.string.channel_role_admin else R.string.channel_role_member)
            if (person.isBlocked) RoleOfBlocked(role) else Text(role)
        },
        leadingContent = { WithOnlineDot({ it.isOnline(person.userId) }) { Icon(painterResource(R.drawable.ic_nav_profile), contentDescription = null) } },
        trailingContent = if (!person.canRemove) {
            null
        } else {
            {
                TextButton(onClick = onRemove, enabled = !isBusy, modifier = Modifier.semantics { contentDescription = label }) {
                    Text(stringResource(R.string.channel_remove), color = if (isBusy) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
                }
            }
        },
    )
}

/** Under the name of somebody whose account is blocked, in the lists of members (UL-1109): their [role], if it is known, and the mark. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun RoleOfBlocked(role: String?) = FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    role?.let { Text(it) }
    Text(stringResource(R.string.members_blocked), color = MaterialTheme.colorScheme.error)
}

@Composable
private fun InvitationRow(invitation: PendingInvitation, isBusy: Boolean, onRevoke: () -> Unit) {
    val expires = DateTimeFormatter.ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withZone(ZoneId.systemDefault()).format(invitation.expiresAt)
    val label = stringResource(R.string.channel_revoke_label, invitation.name)
    Column(Modifier.fillMaxWidth()) {
        ListItem(
            headlineContent = { Text(invitation.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(stringResource(R.string.channel_invitation_expires, expires)) },
        )
        LinkButtons(invitation.link, invitation.name) {
            TextButton(onClick = onRevoke, enabled = !isBusy, modifier = Modifier.semantics { contentDescription = label }) {
                Text(stringResource(R.string.channel_revoke), color = if (isBusy) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error)
            }
        }
    }
}

/** The ways to send [link], which is how the person called [name] hears of the invitation. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun LinkButtons(link: String, name: String, more: @Composable () -> Unit = {}) {
    val context = LocalContext.current
    var told by rememberSaveable(link) { mutableStateOf<Int?>(null) }
    val shareLabel = stringResource(R.string.channel_share_link_label, name)
    val copyLabel = stringResource(R.string.channel_copy_link_label, name)
    Column(Modifier.fillMaxWidth().padding(horizontal = 8.dp)) {
        FlowRow {
            TextButton(
                onClick = { told = if (share(context, link)) null else R.string.channel_link_not_sent },
                modifier = Modifier.semantics { contentDescription = shareLabel },
            ) { Text(stringResource(R.string.channel_share_link)) }
            TextButton(
                onClick = { told = if (copy(context, link)) R.string.channel_link_copied else R.string.channel_link_not_sent },
                modifier = Modifier.semantics { contentDescription = copyLabel },
            ) { Text(stringResource(R.string.channel_copy_link)) }
            more()
        }
        told?.let { Text(stringResource(it), modifier = Modifier.padding(horizontal = 8.dp).semantics { liveRegion = LiveRegionMode.Polite }) }
    }
}

private fun share(context: Context, link: String): Boolean = try {
    context.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), null))
    true
} catch (_: ActivityNotFoundException) {
    false
}

private fun copy(context: Context, link: String): Boolean = try {
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard?.setPrimaryClip(ClipData.newPlainText(null, link))
    clipboard != null
} catch (_: RuntimeException) {
    // Some devices refuse it by policy.
    false
}

/** Whom the reader is about to invite. Kept while the form is closed, and saved for a process that ends. */
data class InviteDraft(val query: String = "", val userId: String? = null, val name: String = "") {
    companion object {
        val Saver = listSaver<InviteDraft, String?>({ listOf(it.query, it.userId, it.name) }, { InviteDraft(it[0].orEmpty(), it[1], it[2].orEmpty()) })
    }
}

/** Whom to invite (UL-621): a search, one person, then the link to send them. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun InviteSheet(state: ChannelMembersState, draft: InviteDraft, onDraft: (InviteDraft) -> Unit, actions: MembersActions, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) { InviteForm(state, draft, onDraft, actions) }
}

@Composable
fun InviteForm(state: ChannelMembersState, draft: InviteDraft, onDraft: (InviteDraft) -> Unit, actions: MembersActions) {
    val inset = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
    val roster = state.roster
    Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
        Text(stringResource(R.string.channel_invite_someone), style = MaterialTheme.typography.titleLarge, modifier = inset.semantics { heading() })
        state.notice?.takeIf { it.aboutInvite }?.let { ErrorText(stringResource(textOf(it, roster)), inset) }
        when {
            state.created != null -> Created(state.created, onAnother = actions.onForgetInvite)
            roster == null && state.failed -> FailedRead(R.string.channel_members_failed, actions.onRetry)
            roster == null -> CircularProgressIndicator(Modifier.padding(24.dp))
            !roster.canInvite -> if (state.notice != MembersNotice.INVITE_FORBIDDEN && state.notice != MembersNotice.INVITE_UNCLEAR) ErrorText(stringResource(R.string.channel_members_forbidden), inset)
            else -> Candidates(state, roster.candidates, draft, onDraft, actions)
        }
    }
}

@Composable
private fun Created(created: CreatedInvitation, onAnother: () -> Unit) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        val inset = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
        Text(stringResource(R.string.channel_invite_created), modifier = inset.semantics { liveRegion = LiveRegionMode.Polite })
        SelectionContainer(inset) { Text(created.link, style = MaterialTheme.typography.bodySmall) }
        Column(Modifier.padding(horizontal = 8.dp)) { LinkButtons(created.link, created.name) }
        TextButton(onClick = onAnother, modifier = Modifier.padding(horizontal = 16.dp)) { Text(stringResource(R.string.channel_invite_another)) }
    }
}

@Composable
private fun ColumnScope.Candidates(state: ChannelMembersState, candidates: List<Member>, draft: InviteDraft, onDraft: (InviteDraft) -> Unit, actions: MembersActions) {
    val inset = Modifier.padding(horizontal = 24.dp, vertical = 8.dp)
    val picked = candidates.firstOrNull { it.userId == draft.userId }
    if (candidates.isEmpty()) {
        Text(stringResource(R.string.channel_invite_nobody), modifier = inset)
    } else {
        OutlinedTextField(
            value = draft.query,
            onValueChange = { onDraft(draft.copy(query = it)) },
            label = { Text(stringResource(R.string.new_message_search)) },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
        )
        val shown = candidates.filter { it.name.contains(draft.query.trim(), ignoreCase = true) }
        // The list takes what is left, so the button below it stays on screen over a keyboard.
        LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 480.dp).selectableGroup()) {
            if (shown.isEmpty()) {
                item(key = "none") { Text(stringResource(R.string.new_message_not_found), modifier = inset) }
            }
            items(shown, key = { it.userId }) { person ->
                val isPicked = person.userId == draft.userId
                ListItem(
                    headlineContent = { Text(person.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    leadingContent = { RadioButton(selected = isPicked, onClick = null, enabled = state.busy == null) },
                    modifier = Modifier.selectable(selected = isPicked, enabled = state.busy == null, role = Role.RadioButton) {
                        if (!isPicked) actions.onForgetInvite()
                        onDraft(draft.copy(userId = person.userId, name = person.name))
                    },
                )
            }
        }
    }
    // Picked before the process ended, or before somebody else let them in. Not beside the server's own words.
    if (draft.userId != null && picked == null && state.notice == null) {
        ErrorText(stringResource(R.string.channel_invite_not_possible, draft.name), inset)
    }
    if (candidates.isEmpty()) return
    Button(
        onClick = { picked?.let { actions.onInvite(it.userId, it.name) } },
        enabled = picked != null && state.busy == null,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
    ) {
        val label = when {
            state.busy is MemberTarget.Invite -> stringResource(R.string.channel_inviting)
            // The one picked may be out of the search.
            picked != null -> stringResource(R.string.channel_invite_person, picked.name)
            else -> stringResource(R.string.channel_invite)
        }
        Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Asks before a change that takes something from somebody. */
@Composable
internal fun ConfirmDialog(title: String, text: String?, confirm: Int, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title, modifier = Modifier.verticalScroll(rememberScrollState())) },
        text = text?.let { { Text(it, modifier = Modifier.verticalScroll(rememberScrollState())) } },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    onConfirm()
                },
            ) { Text(stringResource(confirm), color = MaterialTheme.colorScheme.error) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_cancel)) } },
    )
}

private fun textOf(notice: MembersNotice, roster: Roster?): Int = when (notice) {
    MembersNotice.ALREADY_MEMBER -> R.string.channel_invite_already_member
    MembersNotice.NOT_IN_PROJECT -> R.string.channel_invite_not_in_project
    MembersNotice.INVITE_FORBIDDEN -> R.string.channel_members_forbidden
    MembersNotice.INVITE_FAILED -> R.string.channel_invite_failed_to_create
    MembersNotice.INVITE_UNCLEAR, MembersNotice.REVOKE_UNCLEAR ->
        if (roster?.canInvite == false) R.string.channel_change_unclear_hidden else R.string.channel_change_unclear
    MembersNotice.REVOKE_FAILED -> R.string.channel_revoke_failed
    MembersNotice.REMOVE_FAILED -> R.string.channel_remove_failed
    MembersNotice.REMOVE_UNCLEAR -> R.string.channel_change_unclear
    MembersNotice.FORBIDDEN -> R.string.channel_members_forbidden
}
