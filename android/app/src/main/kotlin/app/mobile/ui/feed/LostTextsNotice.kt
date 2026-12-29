package app.mobile.ui.feed

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.chats.LostText

/** What the user has just sent went with the channel (UL-1055): that it did, and the last chance to take the text. [isInList]: outside the channel. */
@Composable
internal fun LostTextsNotice(texts: List<LostText>, onClose: (keys: List<String>) -> Unit, modifier: Modifier = Modifier, isInList: Boolean = false) {
    if (texts.isEmpty()) return
    val context = LocalContext.current
    var told by remember(texts) { mutableStateOf<Int?>(null) }
    val (unclear, unsent) = texts.partition { it.mayBeSent }
    val messages = unsent.count { !it.isEdit }
    val maybe = unclear.count { !it.isEdit }
    val typed = texts.map { it.text }.filter { it.isNotBlank() }
    Card(modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(
                listOfNotNull(
                    stringResource(R.string.lost_texts_where).takeIf { isInList },
                    if (messages > 0) pluralStringResource(R.plurals.lost_texts_messages, messages, messages) else null,
                    if (maybe > 0) pluralStringResource(R.plurals.lost_texts_messages_maybe, maybe, maybe) else null,
                    stringResource(if (unclear.any { it.hasFiles }) R.string.lost_texts_files_maybe else R.string.lost_texts_files).takeIf { texts.any { it.hasFiles } },
                    stringResource(R.string.lost_texts_edit).takeIf { unsent.any { it.isEdit } },
                    stringResource(R.string.lost_texts_edit_maybe).takeIf { unclear.any { it.isEdit } },
                ).joinToString(" "),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
            )
            FlowRow {
                if (typed.isNotEmpty()) {
                    TextButton(onClick = { told = if (copyTyped(context, typed.joinToString("\n\n"))) R.string.lost_texts_copied else R.string.lost_texts_not_copied }) {
                        Text(stringResource(R.string.lost_texts_copy))
                    }
                }
                TextButton(onClick = { onClose(texts.map { it.key }) }) { Text(stringResource(R.string.action_close)) }
            }
            told?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite }) }
        }
    }
}

private fun copyTyped(context: Context, text: String): Boolean = try {
    val clipboard = context.getSystemService(ClipboardManager::class.java)
    clipboard?.setPrimaryClip(ClipData.newPlainText(null, text))
    clipboard != null
} catch (_: RuntimeException) {
    // Some devices refuse it by policy.
    false
}
