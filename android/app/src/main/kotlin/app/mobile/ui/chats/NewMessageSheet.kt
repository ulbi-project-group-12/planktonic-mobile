package app.mobile.ui.chats

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.mobile.R
import app.mobile.chats.OpenResult

/**
 * "New message" (UL-516): the workspace's people; picking one opens the direct message with them
 * (`POST /workspaces/:slug/direct-messages` finds the existing one or creates it).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NewMessageSheet(state: NewMessageState, onPick: (String) -> Unit, onRetry: () -> Unit, onDismiss: () -> Unit) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.fillMaxWidth().padding(bottom = 24.dp)) {
            Text(
                stringResource(R.string.new_message),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp).semantics { heading() },
            )
            when (state) {
                NewMessageState.Loading -> Centered { CircularProgressIndicator() }
                NewMessageState.Failed -> Centered {
                    Text(stringResource(R.string.error_offline), color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
                }
                is NewMessageState.Ready -> {
                    state.failed?.let { failure ->
                        Text(
                            stringResource(openErrorText(failure)),
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp),
                        )
                    }
                    if (state.members.isEmpty()) {
                        Centered { Text(stringResource(R.string.new_message_nobody), color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    } else {
                        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 480.dp)) {
                            items(state.members, key = { it.userId }) { member ->
                                ListItem(
                                    headlineContent = { Text(member.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                    leadingContent = { Icon(painterResource(R.drawable.ic_nav_profile), contentDescription = null) },
                                    modifier = Modifier.clickable(enabled = !state.opening) { onPick(member.userId) },
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

private fun openErrorText(result: OpenResult): Int = when (result) {
    OpenResult.Forbidden -> R.string.new_message_forbidden
    OpenResult.Offline -> R.string.error_offline
    else -> R.string.error_unavailable
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) { content() }
}
