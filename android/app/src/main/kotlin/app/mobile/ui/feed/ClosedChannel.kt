package app.mobile.ui.feed

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.chats.ChannelClosure
import app.mobile.chats.LostText

/** In place of all that is in a channel which is not open to the reader (UL-1055). [keepsText]: something of theirs is written and hidden. */
@Composable
internal fun ClosedChannel(closure: ChannelClosure, isTrying: Boolean, keepsText: Boolean, onRetry: () -> Unit, modifier: Modifier = Modifier, lost: List<LostText> = emptyList(), onCloseLost: (keys: List<String>) -> Unit = {}) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        val words = listOfNotNull(stringResource(R.string.channel_closed), stringResource(R.string.channel_closed_kept).takeIf { keepsText })
        Text(
            words.joinToString("\n\n"),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        LostTextsNotice(lost, onCloseLost)
        // A removal is certain: there is nothing to try.
        if (closure == ChannelClosure.REFUSED) TextButton(onClick = onRetry, enabled = !isTrying) { Text(stringResource(R.string.action_retry)) }
    }
}
