package app.mobile.ui.chats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.ui.tasks.MadeNotice

/** The "New channel" sheet while it is open. */
@Composable
fun NewChannelHost(viewModel: NewChannelViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    state?.let { current ->
        NewChannelSheet(
            current,
            NewChannelActions(
                onName = viewModel::updateName,
                onDescription = viewModel::updateDescription,
                onPrivate = viewModel::updatePrivate,
                onSubmit = viewModel::submit,
                onOpenFound = viewModel::openFound,
            ),
            onDismiss = viewModel::dismiss,
        )
    }
}

/**
 * "Channel … created", when the user went on to something else meanwhile. It waits for the sheets, which would cover it:
 * these two, with [hasOtherSheet] another one, and with [isCovered] what else is over it. Another sheet is also a newer wish
 * than a channel that is still being created.
 */
@Composable
fun MadeChannelHost(viewModel: NewChannelViewModel, chats: ChatsViewModel, hasOtherSheet: Boolean = false, isCovered: Boolean = false) {
    LaunchedEffect(hasOtherSheet) { if (hasOtherSheet) chats.leave() }
    val made by viewModel.made.collectAsStateWithLifecycle()
    val sheet by viewModel.state.collectAsStateWithLifecycle()
    val newMessage by chats.newMessage.collectAsStateWithLifecycle()
    if (hasOtherSheet || isCovered || sheet != null || newMessage != null) return
    made?.let { MadeNotice(it, stringResource(R.string.new_channel_made, it.name), onOpen = viewModel::openMade, onClose = viewModel::forgetMade) }
}

data class NewChannelActions(
    val onName: (String) -> Unit = {},
    val onDescription: (String) -> Unit = {},
    val onPrivate: (Boolean) -> Unit = {},
    val onSubmit: () -> Unit = {},
    val onOpenFound: () -> Unit = {},
)

/** "New channel" of one project (UL-619). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewChannelSheet(state: NewChannelState, actions: NewChannelActions, onDismiss: () -> Unit) {
    // While the request is out the sheet cannot be closed: it ends within 30 seconds.
    val locked by rememberUpdatedState(state.submitting)
    val sheet = rememberBottomSheetState(SheetValue.Hidden, confirmValueChange = { !(locked && it == SheetValue.Hidden) })
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheet,
        sheetGesturesEnabled = !locked,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !locked, shouldDismissOnClickOutside = !locked),
    ) {
        NewChannelForm(state, actions)
    }
}

@Composable
fun NewChannelForm(state: NewChannelState, actions: NewChannelActions) {
    Column(
        Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            stringResource(R.string.new_channel_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(top = 8.dp).semantics { heading() },
        )
        state.projectName?.let { Text(stringResource(R.string.new_channel_in_project, it), style = MaterialTheme.typography.bodyMedium) }
        when {
            state.access == ProjectAccess.LOADING -> Message(stringResource(R.string.new_channel_loading))
            // Also on a sheet opened during the wait, which has no failure of its own.
            state.resting -> Message(stringResource(R.string.new_channel_rate_limited))
            state.isWorkspaceGone -> Message(stringResource(R.string.task_workspace_not_found))
            state.access == ProjectAccess.GONE -> Message(stringResource(R.string.new_channel_gone))
            state.access == ProjectAccess.FORBIDDEN -> Message(stringResource(R.string.new_channel_forbidden))
            state.failure != null && !state.failure.isOfName && !state.failure.isOfDescription && state.failure !in SAID_ELSEWHERE ->
                Message(stringResource(textOf(state.failure)))
        }
        // No later failure takes back that an earlier press may have made a channel.
        state.found?.let {
            Message(stringResource(R.string.new_channel_found, it.name))
            TextButton(onClick = actions.onOpenFound, enabled = !state.submitting) { Text(stringResource(R.string.new_channel_open)) }
        } ?: if (state.mayExist) Message(stringResource(R.string.new_channel_unknown)) else Unit
        if (state.cut) Message(stringResource(R.string.new_channel_text_cut))
        if (!state.keptInFull) Message(stringResource(R.string.new_channel_text_not_kept))
        Field(
            value = state.name,
            onValue = actions.onName,
            label = stringResource(R.string.new_channel_name),
            error = state.failure?.takeIf { it.isOfName }?.let { stringResource(textOf(it), limitOf(it)) },
            counter = state.name.length to CHANNEL_NAME_MAX,
            countFrom = NAME_COUNTER_FROM,
            enabled = !state.submitting,
            singleLine = true,
        )
        Field(
            value = state.description,
            onValue = actions.onDescription,
            label = stringResource(R.string.new_channel_description),
            error = state.failure?.takeIf { it.isOfDescription }?.let { stringResource(textOf(it), limitOf(it)) },
            counter = state.description.length to CHANNEL_DESCRIPTION_MAX,
            countFrom = DESCRIPTION_COUNTER_FROM,
            enabled = !state.submitting,
            singleLine = false,
        )
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(value = state.isPrivate, enabled = !state.submitting, role = Role.Switch, onValueChange = actions.onPrivate),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.new_channel_private), style = MaterialTheme.typography.bodyLarge)
                Text(stringResource(R.string.new_channel_private_hint), style = MaterialTheme.typography.bodySmall)
            }
            Switch(checked = state.isPrivate, onCheckedChange = null, enabled = !state.submitting)
        }
        Button(onClick = actions.onSubmit, enabled = state.canSubmit, modifier = Modifier.fillMaxWidth()) {
            val label = when {
                state.submitting -> R.string.new_message_creating
                // In the button, so that nothing moves for the moment it takes.
                state.access == ProjectAccess.OPEN && !state.isListRead -> R.string.new_channel_list_loading
                else -> R.string.new_channel_submit
            }
            Text(stringResource(label))
        }
    }
}

@Composable
private fun Field(
    value: String,
    onValue: (String) -> Unit,
    label: String,
    error: String?,
    counter: Pair<Int, Int>,
    countFrom: Int,
    enabled: Boolean,
    singleLine: Boolean,
) {
    val (length, max) = counter
    OutlinedTextField(
        value = value,
        onValueChange = onValue,
        label = { Text(label) },
        singleLine = singleLine,
        enabled = enabled,
        isError = error != null,
        supportingText = if (error != null || length >= countFrom) {
            {
                Column {
                    error?.let { Text(it, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
                    if (length >= countFrom) Text(stringResource(R.string.task_form_counter, length, max))
                }
            }
        } else {
            null
        },
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
        modifier = Modifier.fillMaxWidth()
            .then(if (singleLine) Modifier else Modifier.heightIn(min = 112.dp))
            .semantics { if (error != null) error(error) },
    )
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

/** A lost answer has its own line below; a wait is over when [NewChannelState.resting] is. */
private val SAID_ELSEWHERE = setOf(NewChannelFailure.UNKNOWN, NewChannelFailure.RATE_LIMITED)

private const val NAME_COUNTER_FROM = 70
private const val DESCRIPTION_COUNTER_FROM = 900

private fun limitOf(failure: NewChannelFailure): Int = if (failure.isOfName) CHANNEL_NAME_MAX else CHANNEL_DESCRIPTION_MAX

private fun textOf(failure: NewChannelFailure): Int = when (failure) {
    NewChannelFailure.NAME_REQUIRED -> R.string.new_channel_name_required
    NewChannelFailure.NAME_TOO_LONG -> R.string.new_channel_name_too_long
    NewChannelFailure.NAME_NULL, NewChannelFailure.DESCRIPTION_NULL -> R.string.new_channel_null_character
    NewChannelFailure.NAME_TAKEN -> R.string.new_channel_name_taken
    NewChannelFailure.NAME_REFUSED -> R.string.new_channel_name_refused
    NewChannelFailure.DESCRIPTION_TOO_LONG -> R.string.new_channel_description_too_long
    NewChannelFailure.DESCRIPTION_REFUSED -> R.string.new_channel_description_refused
    NewChannelFailure.REFUSED -> R.string.new_channel_failed
    NewChannelFailure.RATE_LIMITED -> R.string.new_channel_rate_limited
    NewChannelFailure.OFFLINE -> R.string.error_offline
    NewChannelFailure.UNKNOWN -> R.string.new_channel_unknown
}
