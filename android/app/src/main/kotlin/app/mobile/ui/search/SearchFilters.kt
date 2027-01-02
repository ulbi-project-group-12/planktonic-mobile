package app.mobile.ui.search

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DatePicker
import androidx.compose.material3.DatePickerDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuAnchorType
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExposedDropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.material3.rememberDatePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.search.SearchFilters
import app.mobile.workspace.WorkspaceMembersState
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle

/** A draft of the filters, which only "Done" applies. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SearchFiltersSheet(
    workspace: String?,
    applied: SearchFilters,
    offer: SearchOffer,
    authors: WorkspaceMembersState,
    onReloadAuthors: () -> Unit,
    onApply: (SearchFilters) -> Unit,
    onClose: () -> Unit,
) {
    // Never half open: "Done" would be below the screen.
    val sheet = rememberBottomSheetState(SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded))
    ModalBottomSheet(onDismissRequest = onClose, sheetState = sheet) {
        SearchFiltersForm(workspace, applied, offer, authors, onReloadAuthors, onApply, onClose)
    }
}

private val FILTERS_SAVER = Saver<SearchFilters, ArrayList<String?>>(
    { arrayListOf(it.projectId, it.channelId, it.authorId, it.from?.toString(), it.to?.toString()) },
    { SearchFilters(it[0], it[1], it[2], it[3]?.let(LocalDate::parse), it[4]?.let(LocalDate::parse)) },
)

@Composable
internal fun SearchFiltersForm(
    workspace: String?,
    applied: SearchFilters,
    offer: SearchOffer,
    authors: WorkspaceMembersState,
    onReloadAuthors: () -> Unit,
    onApply: (SearchFilters) -> Unit,
    onClose: () -> Unit,
    // A draft is of one workspace: ids of another would be sent to this one.
) = key(workspace) {
    var draft by rememberSaveable(stateSaver = FILTERS_SAVER) { mutableStateOf(applied) }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(stringResource(R.string.search_filters), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
        val anyProject = stringResource(R.string.search_any_project)
        Choice(
            stringResource(R.string.search_project),
            offer.projects.firstOrNull { it.id == draft.projectId }?.name ?: anyProject,
            listOf(null to anyProject) + offer.projects.map { it.id to it.name },
        ) { draft = draft.withProject(it) }
        val archived = stringResource(R.string.chats_archived)
        val channels = offer.channelsOf(draft.projectId).map { it.id to if (it.archived) "# ${it.name} ($archived)" else "# ${it.name}" }
        val anyChannel = stringResource(if (draft.projectId == null) R.string.search_choose_project else R.string.search_any_channel)
        Choice(
            stringResource(R.string.search_channel),
            channels.firstOrNull { it.first == draft.channelId }?.second ?: anyChannel,
            listOf(null to anyChannel) + channels,
            isEnabled = draft.projectId != null,
        ) { draft = draft.copy(channelId = it) }
        val anyAuthor = stringResource(R.string.search_any_author)
        val people = authors.people.orEmpty()
        val chosen = draft.authorId?.let { id -> people.firstOrNull { it.userId == id }?.name ?: stringResource(R.string.search_author_unnamed) }
        Choice(stringResource(R.string.search_author), chosen ?: anyAuthor, listOf(null to anyAuthor) + people.map { it.userId to it.name }) {
            draft = draft.copy(authorId = it)
        }
        if (authors.people == null && authors.failure != null) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.search_authors_failed), color = MaterialTheme.colorScheme.error, modifier = Modifier.weight(1f))
                TextButton(onClick = onReloadAuthors) { Text(stringResource(R.string.action_retry)) }
            }
        }
        DayChoice(stringResource(R.string.search_from), stringResource(R.string.search_clear_from), draft.from) { draft = draft.copy(from = it) }
        DayChoice(stringResource(R.string.search_to), stringResource(R.string.search_clear_to), draft.to) { draft = draft.copy(to = it) }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
            if (!draft.isEmpty) TextButton(onClick = { draft = SearchFilters() }) { Text(stringResource(R.string.search_reset)) }
            TextButton(onClick = onClose) { Text(stringResource(R.string.action_cancel)) }
            TextButton(onClick = {
                onApply(draft)
                onClose()
            }) { Text(stringResource(R.string.search_done)) }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Choice(label: String, value: String, options: List<Pair<String?, String>>, isEnabled: Boolean = true, onPick: (String?) -> Unit) {
    var isOpen by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(expanded = isOpen && isEnabled, onExpandedChange = { isOpen = it && isEnabled }) {
        OutlinedTextField(
            value = value,
            onValueChange = {},
            readOnly = true,
            enabled = isEnabled,
            singleLine = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = isOpen && isEnabled) },
            modifier = Modifier.fillMaxWidth().menuAnchor(ExposedDropdownMenuAnchorType.PrimaryNotEditable, isEnabled),
        )
        ExposedDropdownMenu(expanded = isOpen && isEnabled, onDismissRequest = { isOpen = false }) {
            for ((id, name) in options) {
                DropdownMenuItem(
                    text = { Text(name) },
                    onClick = {
                        isOpen = false
                        onPick(id)
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun DayChoice(label: String, clearLabel: String, day: LocalDate?, onPick: (LocalDate?) -> Unit) {
    var isPicking by rememberSaveable { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        OutlinedButton(onClick = { isPicking = true }, modifier = Modifier.weight(1f)) {
            Text(if (day == null) label else "$label: ${DateTimeFormatter.ofLocalizedDate(FormatStyle.MEDIUM).format(day)}")
        }
        if (day != null) {
            IconButton(onClick = { onPick(null) }) { Icon(painterResource(R.drawable.ic_close), contentDescription = clearLabel) }
        }
    }
    if (!isPicking) return
    // The picker speaks in UTC midnights: the day is read in UTC, or it would move west of Greenwich.
    val picker = rememberDatePickerState(day?.atStartOfDay(ZoneOffset.UTC)?.toInstant()?.toEpochMilli())
    DatePickerDialog(
        onDismissRequest = { isPicking = false },
        confirmButton = {
            TextButton(onClick = {
                onPick(picker.selectedDateMillis?.let(::pickedDay))
                isPicking = false
            }, enabled = picker.selectedDateMillis != null) { Text(stringResource(R.string.search_done)) }
        },
        dismissButton = { TextButton(onClick = { isPicking = false }) { Text(stringResource(R.string.action_cancel)) } },
    ) {
        DatePicker(picker, Modifier.verticalScroll(rememberScrollState()))
    }
}

/** The day of a date picker's UTC midnight. */
internal fun pickedDay(millis: Long): LocalDate = Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()
