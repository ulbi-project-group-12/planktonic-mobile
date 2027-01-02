package app.mobile.ui.feed

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.ModalBottomSheetProperties
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.SheetValue
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.chats.ForwardTarget
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.ForwardedOriginal
import app.mobile.ui.markdown.Markdown
import app.mobile.ui.markdown.MentionNames
import app.mobile.ui.markdown.plainText
import app.mobile.ui.tasks.MadeNotice

/** The "Forward message" sheet while it is open. */
@Composable
fun ForwardHost(viewModel: ForwardViewModel) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val names by viewModel.names.collectAsStateWithLifecycle()
    state?.let { current ->
        ForwardSheet(
            current,
            names,
            ForwardActions(
                onSearch = viewModel::search,
                onPick = viewModel::pick,
                onNote = viewModel::updateNote,
                onSubmit = viewModel::submit,
                onCheck = viewModel::check,
                onReadLists = viewModel::refreshLists,
            ),
            onDismiss = viewModel::dismiss,
        )
    }
}

/** What there is to tell after a forward, or after "Open original". It waits while something covers it; true while it shows. */
@Composable
fun ForwardNoticeHost(viewModel: ForwardViewModel, isCovered: Boolean): Boolean {
    val notice by viewModel.notice.collectAsStateWithLifecycle()
    val sheet by viewModel.state.collectAsStateWithLifecycle()
    val shown = notice?.takeUnless { isCovered || sheet != null } ?: return false
    val text = when (shown) {
        is ForwardNotice.Forwarded -> R.string.forward_done
        is ForwardNotice.CopyGone -> R.string.channel_closed
        is ForwardNotice.OriginalGone -> R.string.task_from_message_gone
        is ForwardNotice.OriginalFailed -> R.string.forward_original_failed
    }
    MadeNotice(shown, stringResource(text), onOpen = (viewModel::openCopy).takeIf { shown is ForwardNotice.Forwarded }, onClose = viewModel::forgetNotice)
    return true
}

data class ForwardActions(
    val onSearch: (String) -> Unit = {},
    val onPick: (String) -> Unit = {},
    val onNote: (String) -> Unit = {},
    val onSubmit: () -> Unit = {},
    val onCheck: () -> Unit = {},
    val onReadLists: () -> Unit = {},
)

/** One channel or conversation and an optional note (UL-608). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ForwardSheet(state: ForwardState, names: Map<String, String>, actions: ForwardActions, onDismiss: () -> Unit) {
    // While the request is out the sheet cannot be closed: it ends within 30 seconds.
    val locked by rememberUpdatedState(state.sending)
    // Never half open: the note and the button are at the end of it.
    val sheet = rememberBottomSheetState(SheetValue.Hidden, enabledValues = setOf(SheetValue.Hidden, SheetValue.Expanded), confirmValueChange = { !(locked && it == SheetValue.Hidden) })
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheet,
        sheetGesturesEnabled = !locked,
        properties = ModalBottomSheetProperties(shouldDismissOnBackPress = !locked, shouldDismissOnClickOutside = !locked),
    ) {
        Column(Modifier.fillMaxWidth().imePadding().padding(bottom = 16.dp)) { ForwardForm(state, names, actions) }
    }
}

@Composable
private fun ColumnScope.ForwardForm(state: ForwardState, names: Map<String, String>, actions: ForwardActions) {
    val list = rememberLazyListState()
    // The words are above the targets, which may be scrolled away from them.
    LaunchedEffect(state.failure, state.hidden) { if (state.failure != null || state.hidden != null) list.animateScrollToItem(0) }
    // The list takes what is left, so the note and the button stay on screen over a keyboard.
    LazyColumn(Modifier.fillMaxWidth().weight(1f, fill = false), state = list) {
        item(key = "message") { Message(state, names, actions.onCheck) }
        item(key = "search") {
            OutlinedTextField(
                value = state.query,
                onValueChange = actions.onSearch,
                label = { Text(stringResource(R.string.forward_choose)) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp),
            )
        }
        targets(state, actions)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp).padding(top = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            value = state.note,
            onValueChange = actions.onNote,
            enabled = !state.sending,
            label = { Text(stringResource(R.string.forward_note)) },
            placeholder = { Text(stringResource(R.string.forward_note_placeholder)) },
            supportingText = if (state.note.length > ForwardViewModel.NOTE_MAX - COUNTER_FROM) {
                {
                    val counter = "${state.note.length} / ${ForwardViewModel.NOTE_MAX}"
                    Text(if (state.noteTooLong) "$counter. ${stringResource(R.string.forward_note_too_long, ForwardViewModel.NOTE_MAX)}" else counter)
                }
            } else {
                null
            },
            isError = state.noteTooLong,
            maxLines = 4,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences),
            modifier = Modifier.fillMaxWidth(),
        )
        Button(onClick = actions.onSubmit, enabled = state.canSubmit, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (state.sending) R.string.feed_sending else R.string.forward_submit))
        }
    }
}

/** What is forwarded, or why it does not show, and how the last try ended. */
@Composable
private fun Message(state: ForwardState, names: Map<String, String>, onCheck: () -> Unit) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            stringResource(R.string.forward_title),
            style = MaterialTheme.typography.titleLarge,
            modifier = Modifier.padding(vertical = 8.dp).semantics { heading() },
        )
        if (state.hidden != null) {
            Text(
                stringResource(hiddenText(state.hidden)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            if (state.canCheck && state.hidden != ForwardHidden.MESSAGE) {
                TextButton(onClick = onCheck, enabled = !state.checking && !state.sending) { Text(stringResource(R.string.action_retry)) }
            }
        } else if (!state.preview.isNullOrBlank()) {
            val unknown = stringResource(R.string.feed_unknown_author)
            val text = remember(state.preview, names, unknown) { plainText(state.preview, MentionNames(names, null, unknown)) }
            Quote { Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 4, overflow = TextOverflow.Ellipsis) }
        }
        state.failure?.let { Words("${stringResource(R.string.forward_failed)}. ${stringResource(failureText(it))}") }
        if (state.otherMayExist) Words(stringResource(R.string.forward_other_may_exist))
        if (state.cut) Words(stringResource(R.string.task_create_text_cut))
        if (!state.keptInFull) Words(stringResource(R.string.task_create_text_not_kept))
        if (state.targets?.hidesPublic == true) {
            Text(stringResource(R.string.forward_public_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun Words(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.error,
        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
    )
}

private fun LazyListScope.targets(state: ForwardState, actions: ForwardActions) {
    val shown = state.shown
    if (shown.isEmpty()) {
        item(key = "none") {
            Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp)) {
                val text = when {
                    state.listsFailed -> R.string.forward_lists_failed
                    state.targets == null -> R.string.forward_loading
                    else -> R.string.forward_nothing_found
                }
                // The targets may have gone with it (UL-1122).
                Text(stringResource(text), color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = if (state.listsFailed) Modifier.semantics { liveRegion = LiveRegionMode.Polite } else Modifier)
                if (state.listsFailed) TextButton(onClick = actions.onReadLists) { Text(stringResource(R.string.action_retry)) }
            }
        }
    }
    for (project in state.projects) {
        section("project:${project.key}", project.targets, state, actions.onPick) {
            if (project.sharesName) stringResource(R.string.forward_project_with_key, project.name, project.key) else project.name
        }
    }
    section("direct", shown.filter { it.kind == ConversationKind.DIRECT }, state, actions.onPick) { stringResource(R.string.chats_section_direct) }
    section("groups", shown.filter { it.kind == ConversationKind.GROUP }, state, actions.onPick) { stringResource(R.string.forward_groups) }
}

private fun LazyListScope.section(key: String, rows: List<ForwardTarget>, state: ForwardState, onPick: (String) -> Unit, title: @Composable () -> String) {
    if (rows.isEmpty()) return
    item(key = key) {
        Text(
            title(),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
        )
    }
    items(rows, key = { it.id }) { target ->
        val isPicked = target.id == state.picked?.id
        ListItem(
            headlineContent = { Text(target.label.ifEmpty { stringResource(R.string.forward_group) }, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            leadingContent = { TargetIcon(target) },
            trailingContent = { RadioButton(selected = isPicked, onClick = null, enabled = !state.sending) },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.selectable(selected = isPicked, enabled = !state.sending, role = Role.RadioButton) { onPick(target.id) },
        )
    }
}

@Composable
private fun TargetIcon(target: ForwardTarget) {
    when {
        // The section says what these are.
        target.kind == ConversationKind.DIRECT -> Icon(painterResource(R.drawable.ic_nav_profile), contentDescription = null)
        target.kind == ConversationKind.GROUP -> Icon(painterResource(R.drawable.ic_group), contentDescription = null)
        target.isPrivate -> Icon(painterResource(R.drawable.ic_lock), contentDescription = stringResource(R.string.chats_private))
        else -> {
            val label = stringResource(R.string.forward_public_channel)
            Text("#", style = MaterialTheme.typography.titleMedium, modifier = Modifier.clearAndSetSemantics { contentDescription = label })
        }
    }
}

/** The message that a forwarded one quotes. Where it is from is not said, as on the web: the reader may not know that channel. */
@Composable
internal fun ForwardedCard(original: ForwardedOriginal, mentions: MentionNames, onOpen: (() -> Unit)?) {
    Quote {
        Text(
            stringResource(R.string.forward_mark, time(original.createdAt)),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (original.body.isNotBlank()) Markdown(original.body, mentions = mentions)
        if (onOpen != null) TextButton(onClick = onOpen) { Text(stringResource(R.string.forward_open_original)) }
    }
}

@Composable
private fun Quote(content: @Composable () -> Unit) {
    val line = MaterialTheme.colorScheme.outlineVariant
    // Drawn, and no box beside the text: a code block or a table in it has no size of its own to ask for.
    Column(
        Modifier.fillMaxWidth()
            .drawBehind {
                val x = if (layoutDirection == LayoutDirection.Ltr) 0f else size.width - 3.dp.toPx()
                drawRect(line, topLeft = Offset(x, 0f), size = size.copy(width = 3.dp.toPx()))
            }
            .padding(start = 13.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) { content() }
}

@StringRes
private fun hiddenText(hidden: ForwardHidden): Int = when (hidden) {
    ForwardHidden.CHANNEL -> R.string.channel_closed
    ForwardHidden.MESSAGE -> R.string.task_from_message_gone
    ForwardHidden.UNCONFIRMED -> R.string.forward_unconfirmed
}

@StringRes
private fun failureText(failure: ForwardFailure): Int = when (failure) {
    ForwardFailure.OFFLINE -> R.string.error_offline
    ForwardFailure.UNCLEAR -> R.string.forward_unclear
    ForwardFailure.UNCLEAR_TARGET_GONE -> R.string.forward_unclear_gone
    ForwardFailure.UNCLEAR_TARGET_ARCHIVED -> R.string.forward_unclear_archived
    ForwardFailure.UNCLEAR_TARGET_CLOSED -> R.string.forward_unclear_closed
    ForwardFailure.UNCLEAR_SOURCE_GONE -> R.string.forward_unclear_source
    ForwardFailure.SEND_FORBIDDEN -> R.string.forward_send_forbidden
    ForwardFailure.FORWARD_FORBIDDEN -> R.string.forward_forbidden
    ForwardFailure.TARGET_GONE -> R.string.forward_target_gone
    ForwardFailure.TOO_MANY_DOUBTS -> R.string.forward_too_many_doubts
    ForwardFailure.RATE_LIMITED -> R.string.forward_rate_limited
    ForwardFailure.FAILED -> R.string.error_unavailable
}

/** The counter shows in the last characters before the limit, as the composer's does. */
private const val COUNTER_FROM = 200
