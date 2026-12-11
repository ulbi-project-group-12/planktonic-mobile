package app.mobile.ui.realtime

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.realtime.ConnectionState

/** The live connection's state while it is not plainly connected (UL-518). */
@Composable
fun ConnectionBanner(state: ConnectionState, modifier: Modifier = Modifier) {
    AnimatedVisibility(visible = state != ConnectionState.CONNECTED, modifier = modifier) {
        val offline = state == ConnectionState.OFFLINE
        Surface(
            color = if (offline) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.secondaryContainer,
            contentColor = if (offline) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                stringResource(
                    when (state) {
                        ConnectionState.CONNECTING -> R.string.connection_connecting
                        ConnectionState.SYNCING -> R.string.connection_syncing
                        ConnectionState.RECONNECTING -> R.string.connection_reconnecting
                        ConnectionState.OFFLINE, ConnectionState.CONNECTED -> R.string.connection_offline
                    },
                ),
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier
                    .padding(horizontal = 16.dp, vertical = 6.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
    }
}
