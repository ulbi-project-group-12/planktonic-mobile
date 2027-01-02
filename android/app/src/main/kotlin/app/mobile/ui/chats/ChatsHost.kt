package app.mobile.ui.chats

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.mobile.chats.ChannelOpening
import app.mobile.realtime.ListTrust

/**
 * The chats tab wired to [ChatsViewModel]: the shell gets the list and the "New message" action,
 * the sheet opens over it. The list refreshes each time the app comes back to the foreground.
 */
@Composable
fun rememberChatsHost(viewModel: ChatsViewModel, channels: NewChannelViewModel? = null): ChatsHost {
    val list by viewModel.list.collectAsStateWithLifecycle()
    val refreshing by viewModel.refreshing.collectAsStateWithLifecycle()
    val syncFailed by viewModel.syncFailed.collectAsStateWithLifecycle()
    val opened by viewModel.opened.collectAsStateWithLifecycle()
    val departed by viewModel.departed.collectAsStateWithLifecycle()
    val lost by viewModel.lost.collectAsStateWithLifecycle()
    val closed by viewModel.closed.collectAsStateWithLifecycle()
    val connection by viewModel.connection.collectAsStateWithLifecycle()
    // ON_START after the first one: the first load already runs with the workspace.
    var started by remember { mutableStateOf(false) }
    LifecycleStartEffect(viewModel) {
        if (started) viewModel.refresh() else started = true
        onStopOrDispose { }
    }
    return ChatsHost(
        chats = ChatsUi(
            sections = emptyList(),
            refreshing = refreshing,
            syncFailed = syncFailed,
            onRefresh = viewModel::refresh,
            connection = connection,
            onNewChannel = { channels?.start(it) },
            lost = lost.orEmpty(),
            closed = closed,
            onCloseLost = viewModel::closeLost,
        ).showing(list),
        opened = opened,
        takeOpened = viewModel::take,
        onPlace = viewModel::show,
        onOpen = viewModel::go,
        onPick = { viewModel.pick(list?.slug) },
        onNewMessage = viewModel::startNewMessage,
        departed = departed,
        onDepartedClosed = viewModel::consumeDeparted,
    )
}

/** [list] on screen, null until it is stored: of a hidden one (UL-1122) whether it is still awaited, or could not be read. */
internal fun ChatsUi.showing(list: ChatsList?): ChatsUi = copy(
    sections = list?.sections.orEmpty(),
    archived = list?.archived.orEmpty(),
    refreshing = refreshing || list == null,
    syncFailed = syncFailed || list?.trust == ListTrust.FAILED,
    isHidden = list?.trust?.let { it != ListTrust.SHOWN } == true,
    isRefused = list?.isRefused == true,
)

/** What [rememberChatsHost] gives the shell. */
data class ChatsHost(
    val chats: ChatsUi,
    val opened: ChannelOpening?,
    val takeOpened: (ChannelOpening) -> Boolean,
    val onPlace: (channelId: String?, isWish: Boolean) -> Unit,
    /** The user opens a conversation from another tab. */
    val onOpen: () -> Unit,
    /** The user opens a conversation from the list. */
    val onPick: () -> Unit,
    val onNewMessage: () -> Unit,
    val departed: Set<String>,
    val onDepartedClosed: (Set<String>) -> Unit,
)

/** The "New message" sheet while it is open. */
@Composable
fun NewMessageHost(viewModel: ChatsViewModel) {
    val state by viewModel.newMessage.collectAsStateWithLifecycle()
    state?.let { current ->
        NewMessageSheet(
            state = current,
            onToggle = viewModel::togglePerson,
            onSearch = viewModel::searchPeople,
            onSubmit = viewModel::submitNewMessage,
            onRetry = viewModel::retryNewMessage,
            onDismiss = viewModel::dismissNewMessage,
            onOpenEarlier = viewModel::openEarlierGroup,
        )
    }
}
