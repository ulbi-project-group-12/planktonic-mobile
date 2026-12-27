package app.mobile.ui.chats

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import app.mobile.R
import app.mobile.chats.AcceptResult

/** An opened invitation to a private channel (UL-621), over the signed-in screens. */
@Composable
fun ChannelInviteHost(viewModel: ChannelInviteViewModel = viewModel()) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val switchesTo by viewModel.switchesTo.collectAsStateWithLifecycle()
    state?.let { shown -> ChannelInviteDialog(shown, onAccept = { viewModel.accept(shown) }, onDismiss = { viewModel.dismiss(shown) }, switchesTo = switchesTo) }
}

/** No name of the channel: the server gives none before the invitation is accepted. */
@Composable
fun ChannelInviteDialog(state: ChannelInviteState, onAccept: () -> Unit, onDismiss: () -> Unit, switchesTo: WorkspaceSwitch? = null) {
    val isOver = !state.canAccept && !state.busy
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.channel_invite_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    stringResource(
                        when {
                            state.busy -> R.string.channel_invite_accepting
                            else -> textOf(state.result)
                        },
                    ),
                    color = if (state.result == null || state.result == AcceptResult.JOINED) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.error,
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                )
                // Before the press, not after it. Nothing is said when pressing can open nothing.
                if (switchesTo != null && !isOver) {
                    Text(switchesTo.name?.let { stringResource(R.string.channel_invite_switches, it) } ?: stringResource(R.string.channel_invite_switches_unknown))
                }
            }
        },
        confirmButton = {
            if (isOver) {
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) }
            } else {
                TextButton(onClick = onAccept, enabled = state.canAccept) {
                    Text(stringResource(if (state.result == AcceptResult.JOINED) R.string.channel_invite_open else R.string.channel_invite_accept))
                }
            }
        },
        dismissButton = if (isOver) {
            null
        } else {
            { TextButton(onClick = onDismiss, enabled = !state.busy) { Text(stringResource(R.string.invite_decline)) } }
        },
    )
}

private fun textOf(result: AcceptResult?): Int = when (result) {
    null, AcceptResult.OPENED, AcceptResult.SIGN_IN_ENDED -> R.string.channel_invite_body
    AcceptResult.JOINED -> R.string.channel_invite_joined
    AcceptResult.EXPIRED -> R.string.channel_invite_expired
    AcceptResult.UNAVAILABLE -> R.string.channel_invite_unavailable
    AcceptResult.FAILED -> R.string.channel_invite_failed
    AcceptResult.UNCLEAR -> R.string.channel_invite_unclear
}
