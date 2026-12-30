package app.mobile.ui.feed

import android.content.res.Resources
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.chats.Typist
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow

/** Who types in the channel on screen. Read only in the line, so that somebody who begins or stops recomposes no feed. */
@Stable
class TypingOnScreen(
    internal val typists: StateFlow<List<Typist>>,
    /** Whom of the second list TalkBack is to name after the first, see `TypingRepository.toSpeak`. */
    internal val toSpeak: (old: List<Typist>, now: List<Typist>) -> List<Typist> = { _, _ -> emptyList() },
)

/** Compose does not say what kind of input it was, so, as on the web in that case, a longer text counts. */
internal fun isTyping(old: String, new: String): Boolean = new.length > old.length && new.isNotBlank()

/** Two names in full, then how many more, as on the web. */
internal fun typingText(resources: Resources, names: List<String>): String? = when (names.size) {
    0 -> null
    1 -> resources.getString(R.string.typing_one, names[0])
    2 -> resources.getString(R.string.typing_two, names[0], names[1])
    else -> resources.getQuantityString(R.plurals.typing_many, names.size - 2, names[0], names[1], names.size - 2)
}

/** What TalkBack is told while the line is [line]. */
private class Said(val line: List<Typist>, val words: String)

/**
 * "Ann is typing…" over the field of a channel (UL-987). It is as high as one line of its text, whoever types and also when
 * nobody does, so the feed does not move; words that do not fit get smaller, then are cut. [speaks]: nothing covers the feed.
 */
@Composable
internal fun TypingLine(typing: TypingOnScreen, speaks: Boolean, modifier: Modifier = Modifier) {
    val typists by typing.typists.collectAsStateWithLifecycle()
    val resources = LocalResources.current
    val currentSpeaks by rememberUpdatedState(speaks)
    var before by remember(typing) { mutableStateOf(typists) }
    var said by remember(typing) { mutableStateOf<Said?>(null) }
    LaunchedEffect(typing, typists) {
        val old = before
        before = typists
        val words = if (currentSpeaks) typingText(resources, typing.toSpeak(old, typists).map { it.name }) else null
        said = words?.let { Said(typists, it) } ?: return@LaunchedEffect
        delay(SAID_MS)
        said = null
    }
    val text = typingText(resources, typists.map { it.name })
    val news = said?.takeIf { it.line == typists }
    Box(
        modifier.fillMaxWidth().padding(horizontal = 16.dp).clearAndSetSemantics {
            // One node that stays: only for a moment is it a live region, with the new names alone. Whoever goes is no news.
            if (text != null) contentDescription = news?.words ?: text
            if (news != null) liveRegion = LiveRegionMode.Polite
        },
    ) {
        val style = MaterialTheme.typography.bodySmall
        // Its height, and nothing to see.
        Text(" ", style = style, maxLines = 1)
        if (text != null) {
            Text(
                text,
                style = style,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                autoSize = TextAutoSize.StepBased(minFontSize = style.fontSize * SMALLEST, maxFontSize = style.fontSize),
                modifier = Modifier.matchParentSize(),
            )
        }
    }
}

/** Of the size of the text, before it is cut. */
private const val SMALLEST = 0.5f

/** Long enough for TalkBack to read the node; it speaks the words when it is done with what it is saying. */
private const val SAID_MS = 1_000L
