package app.mobile.ui.chats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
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
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.mobile.R
import app.mobile.chats.OpenResult
import app.mobile.ui.BodyWithNotices
import app.mobile.ui.Notice
import app.mobile.ui.ScrollingNotices

/**
 * "New message" (UL-516, UL-625): the workspace's people, ticked one or several. One opens the direct
 * message with them (`POST /workspaces/:slug/direct-messages` finds the existing one or creates it),
 * two or more make a new group conversation.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewMessageSheet(
    state: NewMessageState,
    onToggle: (String) -> Unit,
    onSearch: (String) -> Unit,
    onSubmit: () -> Unit,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
    onOpenEarlier: () -> Unit = {},
) {
    // While a group's POST is out the sheet cannot be closed: no swipe, back or tap beside it.
    val locked by rememberUpdatedState((state as? NewMessageState.Ready)?.creating == true)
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
        NewMessageContent(state, onToggle, onSearch, onSubmit, onRetry, onOpenEarlier)
    }
}

@Composable
fun NewMessageContent(
    state: NewMessageState,
    onToggle: (String) -> Unit,
    onSearch: (String) -> Unit,
    onSubmit: () -> Unit,
    onRetry: () -> Unit,
    onOpenEarlier: () -> Unit = {},
) {
    Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
        // Weighted, so that the button is measured first: it has its full height in a window of any height.
        Column(Modifier.fillMaxWidth().weight(1f, fill = false)) {
            Text(
                stringResource(R.string.new_message),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
            )
            when (state) {
                NewMessageState.Loading -> Centered { CircularProgressIndicator() }
                NewMessageState.Failed -> CouldNotLoad(onRetry)
                NewMessageState.WorkspaceGone -> WorkspaceGone(onRetry)
                is NewMessageState.Ready -> if (state.isRefused) WorkspaceGone(onRetry) else People(state, onToggle, onSearch, onOpenEarlier, onRetry)
            }
        }
        if (state is NewMessageState.Ready && state.members.isNotEmpty() && !state.isRefused) SubmitButton(state, onSubmit)
    }
}

@Composable
private fun SubmitButton(state: NewMessageState.Ready, onSubmit: () -> Unit) {
    Button(onClick = onSubmit, enabled = state.canSubmit, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
        val label = when {
            state.creating || (state.isGroup && state.waits) -> R.string.new_message_creating
            state.isGroup -> R.string.new_message_create_group
            else -> R.string.new_message_send
        }
        Text(stringResource(label))
    }
}

@Composable
private fun ColumnScope.People(
    state: NewMessageState.Ready,
    onToggle: (String) -> Unit,
    onSearch: (String) -> Unit,
    onOpenEarlier: () -> Unit,
    onRetry: () -> Unit,
) {
    if (state.people != SheetPeople.Read) return PeopleAreMissing(state, onOpenEarlier, onRetry)
    if (state.members.isEmpty()) {
        val nobody = stringResource(R.string.new_message_nobody)
        if (state.hasNotices) Notices(state, onOpenEarlier, hint = nobody) else Centered { Text(nobody, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        return
    }
    OutlinedTextField(
        value = state.query,
        onValueChange = onSearch,
        label = { Text(stringResource(R.string.new_message_search)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
    )
    BodyWithNotices(
        hasNotices = state.hasNotices,
        modifier = Modifier.fillMaxWidth().weight(1f, fill = false),
        // One person.
        rowHeight = 56.dp,
        rowPadding = 16.dp,
        rowText = 24.sp,
        body = { PeopleList(state, onToggle) },
        notices = { Notices(state, onOpenEarlier, hint = stringResource(R.string.new_message_group_hint, GROUP_MAX_OTHERS)) },
    )
}

/** The workspace is back from a refusal (UL-1100), and its people are not read yet. What is known of the groups stays. */
@Composable
private fun PeopleAreMissing(state: NewMessageState.Ready, onOpenEarlier: () -> Unit, onRetry: () -> Unit) {
    if (state.people == SheetPeople.Failed && !state.opening) CouldNotLoad(onRetry) else Centered { CircularProgressIndicator() }
    if (state.hasNotices) Notices(state, onOpenEarlier, hint = null)
}

@Composable
private fun CouldNotLoad(onRetry: () -> Unit) = Centered {
    Text(stringResource(R.string.error_offline), color = MaterialTheme.colorScheme.error)
    TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
}

@Composable
private fun PeopleList(state: NewMessageState.Ready, onToggle: (String) -> Unit) {
    val shown = state.shown
    LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
        if (shown.isEmpty()) {
            item(key = "none") { Centered { Text(stringResource(R.string.new_message_not_found)) } }
        }
        items(shown, key = { it.userId }) { member ->
            val picked = member.userId in state.picked
            ListItem(
                headlineContent = { Text(member.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                leadingContent = { Icon(painterResource(R.drawable.ic_nav_profile), contentDescription = null) },
                trailingContent = { Checkbox(checked = picked, onCheckedChange = null, enabled = !state.opening) },
                modifier = Modifier.toggleable(value = picked, enabled = !state.opening, role = Role.Checkbox) { onToggle(member.userId) },
            )
        }
    }
}

private val NewMessageState.Ready.hasNotices: Boolean get() = hasDoubt || notice != null || failed != null

/**
 * What went wrong now, what is known of the groups asked for before, and the [hint]. It scrolls where there is no room for all
 * of it, with an arrow at the edge while there is more below, and starts from the top with each new text.
 */
@Composable
private fun Notices(state: NewMessageState.Ready, onOpenEarlier: () -> Unit, hint: String?) {
    val notice = state.notice
    val isDoubt = notice == GroupNotice.MayExist || notice == GroupNotice.EarlierMayExist
    ScrollingNotices(notice, state.failed) {
        state.failed?.let {
            Text(
                stringResource(openErrorText(it)),
                color = MaterialTheme.colorScheme.error,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        if (state.hasDoubt) {
            // Both take their room, seen or not: the rows above stay where they are while people are ticked.
            Box {
                Notice(stringResource(R.string.new_message_group_unknown), isShown = notice == GroupNotice.MayExist)
                Notice(stringResource(R.string.new_message_group_earlier_unknown), isShown = notice == GroupNotice.EarlierMayExist)
            }
        }
        if (notice != null && !isDoubt) Notice(earlierText(notice), isShown = true)
        if (notice is GroupNotice.EarlierExists || notice == GroupNotice.JustMade) {
            OutlinedButton(onClick = onOpenEarlier, enabled = state.canOpenEarlier) { Text(stringResource(R.string.new_message_open_group)) }
        }
        if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun earlierText(notice: GroupNotice): String = when (notice) {
    is GroupNotice.EarlierExists ->
        notice.names?.let { stringResource(R.string.new_message_group_exists_named, it) } ?: stringResource(R.string.new_message_group_exists)
    GroupNotice.EarlierLeft -> stringResource(R.string.new_message_group_left)
    GroupNotice.JustMade -> stringResource(R.string.new_message_group_just_made)
    GroupNotice.MayExist -> stringResource(R.string.new_message_group_unknown)
    GroupNotice.EarlierMayExist -> stringResource(R.string.new_message_group_earlier_unknown)
}

private fun openErrorText(result: OpenResult): Int = when (result) {
    OpenResult.Forbidden -> R.string.new_message_forbidden
    OpenResult.GroupRefused -> R.string.new_message_group_failed
    OpenResult.Offline -> R.string.error_offline
    else -> R.string.error_unavailable
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) { content() }
}
