package app.mobile.ui.tasks

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.SheetValue
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.tasks.NewTaskController
import app.mobile.tasks.NewTaskFailure
import app.mobile.tasks.NewTaskState

/** "New task": title and description only; assignee, priority and due date are UL-995. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewTaskSheet(
    state: NewTaskState,
    onTitle: (String) -> Unit,
    onDetails: (String) -> Unit,
    onSubmit: () -> Unit,
    onDismiss: () -> Unit,
) {
    val locked by rememberUpdatedState(state.submitting)
    val sheet = rememberBottomSheetState(SheetValue.Hidden, confirmValueChange = { !(locked && it == SheetValue.Hidden) })
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheet,
        sheetGesturesEnabled = !locked,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !locked, shouldDismissOnClickOutside = !locked),
    ) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                stringResource(R.string.task_create_title),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(vertical = 8.dp).semantics { heading() },
            )
            state.failure?.let { Message(stringResource(newTaskFailureText(it), NewTaskController.TITLE_MAX, NewTaskController.DESCRIPTION_MAX)) }
            // Another failure does not take back that an earlier press may have made the task.
            if (state.mayExist && state.failure != NewTaskFailure.MAY_HAVE_BEEN_CREATED) Message(stringResource(R.string.task_create_unknown))
            state.lookalike?.let { Message(stringResource(R.string.task_create_lookalike, it)) }
            if (state.cut) Message(stringResource(R.string.task_create_text_cut))
            if (!state.keptInFull) Message(stringResource(R.string.task_create_text_not_kept))
            OutlinedTextField(
                value = state.title,
                onValueChange = onTitle,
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
                label = { Text(stringResource(R.string.task_form_description)) },
                placeholder = { Text(stringResource(R.string.task_create_description_placeholder)) },
                supportingText = { Counter(state.details.length, NewTaskController.DESCRIPTION_MAX) },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
                modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
            )
            val busy = state.submitting || state.waiting
            Button(onClick = onSubmit, enabled = !busy, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(if (busy) R.string.task_create_submitting else R.string.task_create_submit))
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
    NewTaskFailure.TITLE_REQUIRED -> R.string.task_validation_title_required
    NewTaskFailure.TITLE_TOO_LONG -> R.string.task_validation_title_too_long
    NewTaskFailure.DESCRIPTION_TOO_LONG -> R.string.task_validation_description_too_long
    NewTaskFailure.FORBIDDEN -> R.string.task_create_forbidden
    NewTaskFailure.PROJECT_GONE -> R.string.task_project_not_found
    NewTaskFailure.REFUSED -> R.string.task_create_failed
    NewTaskFailure.OFFLINE -> R.string.error_offline
    NewTaskFailure.MAY_HAVE_BEEN_CREATED -> R.string.task_create_unknown
}
