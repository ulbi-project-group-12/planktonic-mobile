package app.mobile.ui.chats

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.State
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtMost
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.R
import app.mobile.chats.ConversationRepository
import app.mobile.chats.PresenceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject

@HiltViewModel
class PresenceViewModel @Inject constructor(presence: PresenceRepository, conversations: ConversationRepository) : ViewModel() {
    val online = presence.online
    val peers = conversations.peers
}

/**
 * Who is known to be online (UL-598). No answer says "offline": the person is, or it is not known. Read only in the
 * dots, so that somebody who comes or goes recomposes those and no list or feed.
 */
@Stable
class OnlinePeople(private val online: State<Set<String>?>, private val peers: State<Map<String, String>>) {
    fun isOnline(userId: String): Boolean = online.value?.contains(userId.lowercase()) == true

    /** The same of the other person in a direct message; never of a group, as on the web. */
    fun isPeerOnline(channelId: String): Boolean = peers.value[channelId]?.let(::isOnline) == true
}

/** Null where nothing is known of anybody, as in previews. */
val LocalOnlinePeople = staticCompositionLocalOf<OnlinePeople?> { null }

@Composable
fun rememberOnlinePeople(viewModel: PresenceViewModel): OnlinePeople {
    val online = viewModel.online.collectAsStateWithLifecycle()
    val peers = viewModel.peers.collectAsStateWithLifecycle()
    return remember(online, peers) { OnlinePeople(online, peers) }
}

/** [icon] of a person, with the dot on its corner while [isOnline]. */
@Composable
internal fun WithOnlineDot(isOnline: (OnlinePeople) -> Boolean, icon: @Composable () -> Unit) {
    Box {
        icon()
        OnlineDot(isOnline, Modifier.align(Alignment.BottomEnd))
    }
}

/** The title of a direct message. The dot has its place also while there is none, so the name does not change with it. */
@Composable
internal fun NameWithOnlineDot(name: String, isOnline: (OnlinePeople) -> Boolean) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
        Box(Modifier.size(dotSize())) { OnlineDot(isOnline) }
    }
}

@Composable
private fun OnlineDot(isOnline: (OnlinePeople) -> Boolean, modifier: Modifier = Modifier) {
    val people = LocalOnlinePeople.current ?: return
    val asked by rememberUpdatedState(isOnline)
    val shown by remember(people) { derivedStateOf { asked(people) } }
    if (!shown) return
    val label = stringResource(R.string.chats_online)
    val surface = MaterialTheme.colorScheme.surface
    Box(
        modifier
            .size(dotSize())
            .semantics { contentDescription = label }
            // A ring, so that it stands apart from the icon under it.
            .background(surface, CircleShape)
            .padding(1.dp)
            .background(if (surface.luminance() < 0.5f) OnlineOnDark else OnlineOnLight, CircleShape),
    )
}

/** Grows with the text, up to about half of the icon it lies on. */
@Composable
private fun dotSize(): Dp = with(LocalDensity.current) { 10.sp.toDp() }.coerceAtMost(14.dp)

// The web's --success of each theme: over 6:1 on the surface.
private val OnlineOnLight = Color(0xFF1E7048)
private val OnlineOnDark = Color(0xFF35B578)
