package app.mobile.ui.feed

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.chats.HERE_PICK_ID
import app.mobile.chats.MentionCandidate
import app.mobile.chats.MentionPeople
import app.mobile.chats.filterMentionCandidates
import app.mobile.chats.withMentionLabels

/** The field, or the list itself for a hardware keyboard, has the focus. */
@Stable
internal class ComposerFocus {
    var onField by mutableStateOf(false)
    var onList by mutableStateOf(false)
    val list = FocusRequester()
}

/**
 * The open field, the draft's or the edit's, and the `@` list over it (UL-596). [edit] is a copy of the view model's
 * edit that never lags behind the keyboard; null while the field has the draft.
 */
@Stable
internal class ComposerField(private val composer: ComposerState, edit: ComposerText?, val focus: ComposerFocus) {
    private var edit by mutableStateOf(edit)
    var people by mutableStateOf<MentionPeople?>(null)
    var archived by mutableStateOf(false)

    /** The `@` whose list was closed: it stays closed until another one is typed. */
    var closedAt by mutableStateOf<Int?>(null)

    val text: ComposerText get() = edit ?: composer.draft

    val triggerStart: Int? by derivedStateOf { if (archived || !(focus.onField || focus.onList)) null else text.trigger?.start }

    /** Empty when there is nothing to offer: then there is no list. */
    val suggestions: List<MentionCandidate> by derivedStateOf {
        val start = triggerStart
        val people = people
        if (people == null || start == null || start == closedAt) {
            emptyList()
        } else {
            filterMentionCandidates(withMentionLabels(people.people, text.picks), text.trigger?.query.orEmpty(), people.offersHere)
        }
    }

    fun set(next: ComposerText) {
        if (edit != null) edit = next else composer.set(next)
    }

    fun close() {
        closedAt = triggerStart
    }
}

/** The arrow keys and Tab of a hardware keyboard go from the field to the open list. */
internal fun Modifier.leadsToList(field: ComposerField): Modifier = onPreviewKeyEvent { event ->
    val leads = event.key == Key.DirectionUp || event.key == Key.DirectionDown || event.key == Key.Tab
    if (!leads || field.suggestions.isEmpty()) return@onPreviewKeyEvent false
    if (event.type == KeyEventType.KeyDown) field.focus.list.requestFocus()
    true
}

/** A touch here closes the list and is still the touch of whatever is under it. */
internal fun Modifier.closesOnTouch(open: Boolean, close: () -> Unit): Modifier = if (!open) {
    this
} else {
    pointerInput(close) {
        awaitEachGesture {
            awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            close()
        }
    }
}

/**
 * Whom an `@` can mention, over the end of the feed. No popup: that would take the window's focus, and with it the
 * keyboard and the reading of what is on screen.
 */
@Composable
internal fun MentionSuggestions(field: ComposerField, onPick: (MentionCandidate) -> Unit, modifier: Modifier = Modifier) {
    val suggestions = field.suggestions
    if (suggestions.isEmpty()) return
    BackHandler(onBack = field::close)
    // Said once, when the list opens, and not with every letter.
    val opened = remember { suggestions.size }
    val announcement = stringResource(R.string.mention_list_opened, opened)
    Box(modifier.padding(horizontal = 8.dp)) {
        Box(
            Modifier.size(1.dp).semantics {
                liveRegion = LiveRegionMode.Polite
                contentDescription = announcement
            },
        )
        Surface(
            color = MaterialTheme.colorScheme.surface,
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 3.dp,
            shadowElevation = 6.dp,
            modifier = Modifier.fillMaxWidth().focusRequester(field.focus.list).focusGroup().onFocusChanged { field.focus.onList = it.hasFocus },
        ) {
            // About five rows; the rest scrolls.
            Column(Modifier.heightIn(max = 264.dp).verticalScroll(rememberScrollState())) {
                suggestions.forEach { person ->
                    Row(
                        Modifier.fillMaxWidth().clickable(role = Role.Button) { onPick(person) }.heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (person.userId == HERE_PICK_ID) {
                            Column {
                                Text("@$HERE_PICK_ID", style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    stringResource(R.string.mention_here_hint),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        } else {
                            Text(person.label, style = MaterialTheme.typography.bodyLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        }
    }
}
