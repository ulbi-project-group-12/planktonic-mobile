package app.mobile.ui.feed

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.ui.markdown.MarkdownFormat

/** The buttons of the web's `composer-toolbar.tsx`, in its order (UL-612). */
@Composable
internal fun FormattingBar(onFormat: (MarkdownFormat) -> Unit, modifier: Modifier = Modifier) {
    val label = stringResource(R.string.format_bar)
    Row(
        modifier.fillMaxWidth().padding(horizontal = 8.dp).semantics {
            isTraversalGroup = true
            contentDescription = label
        },
    ) {
        MarkdownFormat.entries.forEach { format ->
            // The field keeps the focus, and with it the keyboard and the selection.
            IconButton(onClick = { onFormat(format) }, modifier = Modifier.focusProperties { canFocus = false }) {
                Icon(painterResource(format.icon), contentDescription = stringResource(format.label))
            }
        }
    }
}

private val MarkdownFormat.icon: Int
    get() = when (this) {
        MarkdownFormat.BOLD -> R.drawable.ic_format_bold
        MarkdownFormat.LIST -> R.drawable.ic_format_list
        MarkdownFormat.LINK -> R.drawable.ic_format_link
        MarkdownFormat.CODE -> R.drawable.ic_format_code
    }

private val MarkdownFormat.label: Int
    get() = when (this) {
        MarkdownFormat.BOLD -> R.string.format_bold
        MarkdownFormat.LIST -> R.string.format_list
        MarkdownFormat.LINK -> R.string.format_link
        MarkdownFormat.CODE -> R.string.format_code
    }

/** The web's keys, for a hardware keyboard, which cannot reach the buttons. */
internal fun Modifier.formatsOnKeys(onFormat: (MarkdownFormat) -> Unit): Modifier = onPreviewKeyEvent { event ->
    val format = when {
        !event.isCtrlPressed -> null
        event.isShiftPressed -> MarkdownFormat.LIST.takeIf { event.key == Key.Eight }
        event.key == Key.B -> MarkdownFormat.BOLD
        event.key == Key.K -> MarkdownFormat.LINK
        event.key == Key.E -> MarkdownFormat.CODE
        else -> null
    } ?: return@onPreviewKeyEvent false
    if (event.type == KeyEventType.KeyDown) onFormat(format)
    true
}
