package app.mobile.ui.chats

import androidx.compose.foundation.layout.Arrangement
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
import app.mobile.R
import app.mobile.chats.OpenResult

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
) {
    // While a group's POST is out the sheet cannot be closed: no swipe, back or tap beside it.
    val locked by rememberUpdatedState((state as? NewMessageState.Ready)?.creating == true)
    val sheet = rememberBottomSheetState(SheetValue.Hidden, confirmValueChange = { !(locked && it == SheetValue.Hidden) })
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheet,
        sheetGesturesEnabled = !locked,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !locked, shouldDismissOnClickOutside = !locked),
    ) {
        NewMessageContent(state, onToggle, onSearch, onSubmit, onRetry)
    }
}

@Composable
fun NewMessageContent(
    state: NewMessageState,
    onToggle: (String) -> Unit,
    onSearch: (String) -> Unit,
    onSubmit: () -> Unit,
    onRetry: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
        Text(
            stringResource(R.string.new_message),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
        )
        when (state) {
            NewMessageState.Loading -> Centered { CircularProgressIndicator() }
            NewMessageState.Failed -> Centered {
                Text(stringResource(R.string.error_offline), color = MaterialTheme.colorScheme.error)
                TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
            }
            is NewMessageState.Ready -> People(state, onToggle, onSearch, onSubmit)
        }
    }
}

@Composable
private fun ColumnScope.People(state: NewMessageState.Ready, onToggle: (String) -> Unit, onSearch: (String) -> Unit, onSubmit: () -> Unit) {
    state.failed?.let { failure ->
        Text(
            stringResource(openErrorText(failure)),
            color = MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
        )
    }
    if (state.members.isEmpty()) {
        Centered { Text(stringResource(R.string.new_message_nobody), color = MaterialTheme.colorScheme.onSurfaceVariant) }
        return
    }
    OutlinedTextField(
        value = state.query,
        onValueChange = onSearch,
        label = { Text(stringResource(R.string.new_message_search)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp),
    )
    val shown = state.shown
    // The list takes what is left, so the button below it stays on screen over a keyboard.
    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(max = 480.dp)) {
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
    Text(
        stringResource(R.string.new_message_group_hint, GROUP_MAX_OTHERS),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
    )
    Button(onClick = onSubmit, enabled = state.canSubmit, modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp)) {
        val label = when {
            state.creating -> R.string.new_message_creating
            state.isGroup -> R.string.new_message_create_group
            else -> R.string.new_message_send
        }
        Text(stringResource(label))
    }
}

private fun openErrorText(result: OpenResult): Int = when (result) {
    OpenResult.Forbidden -> R.string.new_message_forbidden
    OpenResult.GroupRefused -> R.string.new_message_group_failed
    OpenResult.MayHaveBeenCreated -> R.string.new_message_group_unknown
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
