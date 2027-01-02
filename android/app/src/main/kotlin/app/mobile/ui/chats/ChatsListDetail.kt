package app.mobile.ui.chats

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Badge
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.navigation3.ListDetailSceneStrategy
import androidx.compose.material3.adaptive.navigation3.rememberListDetailSceneStrategy
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.ui.NavDisplay
import app.mobile.R
import app.mobile.chats.LostText
import app.mobile.ui.feed.LostTextsNotice
import app.mobile.data.local.ConversationKind
import app.mobile.realtime.ConnectionState
import app.mobile.ui.realtime.ConnectionBanner
import kotlinx.serialization.Serializable

/** One row of the conversation list (UL-516). The counters are null until the first list with them. */
data class ChannelRow(
    val id: String,
    val name: String,
    val preview: String? = null,
    val kind: ConversationKind = ConversationKind.CHANNEL,
    val isPrivate: Boolean = false,
    val active: Boolean = true,
    val unread: Int? = null,
    val mentions: Int? = null,
    val archived: Boolean = false,
    /** Not open to the reader (UL-1055): nothing of it is told, its name neither. */
    val isClosed: Boolean = false,
)

sealed interface SectionTitle {
    data class Project(val name: String) : SectionTitle

    /** Direct messages and group conversations. */
    data object Direct : SectionTitle
}

/** A block of the list under a sticky header: one project's channels, or the direct messages. */
data class ChannelSection(
    val key: String,
    val title: SectionTitle,
    val rows: List<ChannelRow>,
    /** The key of the project, where the user may create a channel in it (UL-619). */
    val newChannelIn: String? = null,
    /** Its channels were read: without rows it has none. */
    val isRead: Boolean = false,
) {
    /** The project whose overview the header opens (UL-631). */
    val projectKey: String? get() = if (title is SectionTitle.Project) key.substringAfter("project:", "").ifEmpty { null } else null
}

/** What the chats tab shows and how it asks for fresh data. */
data class ChatsUi(
    val sections: List<ChannelSection>,
    val refreshing: Boolean = false,
    val syncFailed: Boolean = false,
    val onRefresh: () -> Unit = {},
    val connection: ConnectionState = ConnectionState.CONNECTED,
    /** Archived channels (UL-834): not in the list, but an open one is named by its row. */
    val archived: List<ChannelRow> = emptyList(),
    val onNewChannel: (projectKey: String) -> Unit = {},
    /** Sent into channels that are lost (UL-1055). */
    val lost: List<LostText> = emptyList(),
    val onCloseLost: (keys: List<String>) -> Unit = {},
    /** The closed channels, listed or not, by id in lower case. */
    val closed: Set<String> = emptySet(),
    /** The server refuses the workspace (UL-1100): there are no [sections] then. */
    val isRefused: Boolean = false,
    /** The list waits for a good read since a connect (UL-1122): that there are no [sections] says nothing. */
    val isHidden: Boolean = false,
) {
    val rows: List<ChannelRow> get() = sections.flatMap { it.rows }

    /** The row that names an open conversation, listed or archived (UL-834). */
    fun rowOf(id: String): ChannelRow? = rows.firstOrNull { it.id == id } ?: archived.firstOrNull { it.id == id }
}

/** The chats tab's back stack: the list, and at most one open conversation on top. */
@Serializable
data object ChannelListKey : NavKey

@Serializable
data class ChannelKey(val id: String) : NavKey

/** "About channel" (UL-625), on top of its conversation. */
@Serializable
data class ChannelInfoKey(val id: String) : NavKey

/** The thread of a message (UL-600), over its conversation or, with room for two panes, beside it. */
@Serializable
data class ThreadKey(val channelId: String, val rootId: String) : NavKey

/** The notification centre (UL-671), in the place of the list and under the open conversation: back from that leads to it. */
@Serializable
data object NotificationsKey : NavKey

/** The overview of a project (UL-631), its edit on top of it, and the form for a new one. Each is of a workspace: the stack outlives a switch. */
@Serializable
data class ProjectKey(val slug: String, val key: String) : NavKey

@Serializable
data class ProjectEditKey(val slug: String, val key: String) : NavKey

@Serializable
data class NewProjectKey(val slug: String) : NavKey

/** The people of a workspace (UL-627). */
@Serializable
data class WorkspaceMembersKey(val slug: String) : NavKey

/** The screens of the workspace [slug] that stand in the place of a conversation: its projects (UL-631) and its people (UL-627). */
class ProjectScreens(
    val slug: String?,
    val overview: @Composable (projectKey: String, onBack: (() -> Unit)?, onEdit: () -> Unit, onTasks: () -> Unit) -> Unit,
    val edit: @Composable (projectKey: String, onBack: () -> Unit) -> Unit,
    val new: @Composable (onBack: () -> Unit, onOpen: (projectKey: String) -> Unit) -> Unit,
    val members: @Composable (onBack: (() -> Unit)?) -> Unit = {},
)

private val NavKey.projectSlug: String?
    get() = when (this) {
        is ProjectKey -> slug
        is ProjectEditKey -> slug
        is NewProjectKey -> slug
        is WorkspaceMembersKey -> slug
        else -> null
    }

/** In the place of a conversation. */
fun NavBackStack<NavKey>.openProject(slug: String, key: String) {
    if (lastOrNull() == ProjectKey(slug, key)) return
    closeChannel()
    add(ProjectKey(slug, key))
}

fun NavBackStack<NavKey>.openNewProject(slug: String) {
    if (lastOrNull() == NewProjectKey(slug)) return
    closeChannel()
    add(NewProjectKey(slug))
}

fun NavBackStack<NavKey>.openMembers(slug: String) {
    if (lastOrNull() == WorkspaceMembersKey(slug)) return
    closeChannel()
    add(WorkspaceMembersKey(slug))
}

/** The [ProjectScreens] of any other workspace than [slug] go. True when there were some. */
fun NavBackStack<NavKey>.keepProjectsOf(slug: String): Boolean = removeAll { it.projectSlug.let { of -> of != null && of != slug } }

private fun NavBackStack<NavKey>.openNotifications() {
    if (NotificationsKey !in this) add(1, NotificationsKey)
}

/** Opens [id], replacing the conversation that was open: list → one detail, never a pile of them. */
fun NavBackStack<NavKey>.openChannel(id: String) {
    closeChannel()
    add(ChannelKey(id))
}

/** Back to the bare list, e.g. before starting a new message. */
fun NavBackStack<NavKey>.closeChannel() {
    removeAll { it is ChannelKey || it is ChannelInfoKey || it is ThreadKey || it.projectSlug != null }
}

/** Closes [id] and what is on top of it, and nothing else. */
fun NavBackStack<NavKey>.removeChannel(id: String) {
    remove(ChannelInfoKey(id))
    removeAll { it is ThreadKey && it.channelId == id }
    remove(ChannelKey(id))
}

/** One thread at a time. Nothing when its conversation was left meanwhile, or for a second tap. */
fun NavBackStack<NavKey>.openThread(channelId: String, rootId: String) {
    val key = ThreadKey(channelId, rootId)
    if (lastOrNull() == key || ChannelKey(channelId) !in this) return
    removeAll { it is ThreadKey || it is ChannelInfoKey }
    add(key)
}

/** On top of its conversation, in place of a thread beside it. */
private fun NavBackStack<NavKey>.openInfo(channelId: String) {
    // A second tap during the transition must not stack the screen twice.
    if (lastOrNull() is ChannelInfoKey) return
    removeAll { it is ThreadKey }
    add(ChannelInfoKey(channelId))
}

/**
 * Chats as list-detail (UL-536) with Navigation 3: one pane on a phone (the list, then the
 * conversation on top of it), both side by side when the window has room for two panes. The back
 * stack is the caller's, saved with rememberNavBackStack, so the open conversation survives rotation,
 * folding and window resizing; only the presentation changes.
 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun ChatsListDetail(
    backStack: NavBackStack<NavKey>,
    chats: ChatsUi,
    adaptiveInfo: WindowAdaptiveInfo,
    title: @Composable () -> Unit = { Text(stringResource(R.string.nav_chats)) },
    conversation: (@Composable (channelId: String, onOpenThread: (rootId: String) -> Unit) -> Unit)? = null,
    notice: @Composable () -> Unit = {},
    info: (@Composable (channelId: String, title: String?, onBack: () -> Unit) -> Unit)? = null,
    thread: (@Composable (channelId: String, rootId: String, beside: Boolean, onClose: () -> Unit) -> Unit)? = null,
    /** The pinned messages of a conversation, in its title bar (UL-604). */
    pins: (@Composable (channelId: String) -> Unit)? = null,
    onPick: () -> Unit = {},
    notifications: (@Composable (onBack: () -> Unit) -> Unit)? = null,
    unreadNotifications: Int? = null,
    projects: ProjectScreens? = null,
    onProjectTasks: (projectKey: String) -> Unit = {},
) {
    val directive = calculatePaneScaffoldDirective(adaptiveInfo)
    // Two panes: the list stays visible, so the conversation has no back arrow.
    val twoPane = directive.maxHorizontalPartitions > 1
    val strategy = rememberListDetailSceneStrategy<NavKey>(directive = directive)
    val selectedId = (backStack.lastOrNull { it is ChannelKey } as? ChannelKey)?.id
    NavDisplay(
        backStack = backStack,
        onBack = { backStack.removeLastOrNull() },
        sceneStrategies = listOf(strategy),
        entryProvider = entryProvider {
            entry<ChannelListKey>(metadata = ListDetailSceneStrategy.listPane(detailPlaceholder = { NoChannelSelected() })) {
                val open = { id: String ->
                    onPick()
                    backStack.openChannel(id)
                }
                ChannelListPane(chats, selectedId, onOpen = open, title = title, notice = notice, onNotifications = notifications?.let { { backStack.openNotifications() } }, unreadNotifications = unreadNotifications, onProject = projects?.slug?.let { slug -> { backStack.openProject(slug, it) } })
            }
            entry<NotificationsKey>(metadata = ListDetailSceneStrategy.listPane(detailPlaceholder = { NoChannelSelected() })) { key ->
                notifications?.invoke { backStack.remove(key) }
            }
            entry<ChannelKey>(metadata = ListDetailSceneStrategy.detailPane()) { key ->
                ChannelPane(
                    channel = chats.rowOf(key.id),
                    // A conversation just created is open before the list has it (UL-625).
                    loading = chats.refreshing,
                    showBack = !twoPane,
                    onBack = { backStack.removeLastOrNull() },
                    content = conversation?.let { feed -> @Composable { feed(key.id) { rootId -> backStack.openThread(key.id, rootId) } } },
                    // Not for a direct message (UL-625, UL-621).
                    onInfo = info?.let { { backStack.openInfo(key.id) } },
                    pins = pins?.let { { it(key.id) } },
                )
            }
            entry<ChannelInfoKey>(metadata = ListDetailSceneStrategy.detailPane()) { key ->
                info?.invoke(
                    key.id,
                    chats.rowOf(key.id)?.name,
                    // Only this screen: another one may be open by now.
                    { backStack.remove(key) },
                )
            }
            // One of another workspace is on its way out.
            entry<ProjectKey>(metadata = ListDetailSceneStrategy.detailPane()) { key ->
                if (key.slug == projects?.slug) projects.overview(
                    key.key,
                    if (twoPane) null else ({ backStack.remove(key) }),
                    { ProjectEditKey(key.slug, key.key).let { if (backStack.lastOrNull() == key) backStack.add(it) } },
                    { onProjectTasks(key.key) },
                )
            }
            entry<ProjectEditKey>(metadata = ListDetailSceneStrategy.detailPane()) { key ->
                if (key.slug == projects?.slug) projects.edit(key.key) { backStack.remove(key) }
            }
            entry<NewProjectKey>(metadata = ListDetailSceneStrategy.detailPane()) { key ->
                if (key.slug == projects?.slug) projects.new({ backStack.remove(key) }, { backStack.openProject(key.slug, it) })
            }
            entry<WorkspaceMembersKey>(metadata = ListDetailSceneStrategy.detailPane()) { key ->
                if (key.slug == projects?.slug) projects.members(if (twoPane) null else ({ backStack.remove(key) }))
            }
            // The scene keeps the last panes there is room for: beside the conversation the list goes.
            entry<ThreadKey>(metadata = ListDetailSceneStrategy.extraPane()) { key ->
                thread?.invoke(key.channelId, key.rootId, twoPane) { backStack.remove(key) }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun ChannelListPane(
    chats: ChatsUi,
    selectedId: String?,
    onOpen: (String) -> Unit,
    title: @Composable () -> Unit = { Text(stringResource(R.string.nav_chats)) },
    notice: @Composable () -> Unit = {},
    onNotifications: (() -> Unit)? = null,
    unreadNotifications: Int? = null,
    onProject: ((projectKey: String) -> Unit)? = null,
) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        // The title slot holds the workspace switcher (UL-515).
        TopAppBar(
            title = title,
            actions = {
                if (onNotifications != null) NotificationsBell(unreadNotifications, onNotifications)
            },
        )
        ConnectionBanner(chats.connection)
        notice()
        // The closed channel beside the list tells its own.
        val told = selectedId?.takeIf { it.lowercase() in chats.closed }
        LostTextsNotice(chats.lost.filterNot { it.channelId.equals(told, ignoreCase = true) }, chats.onCloseLost, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), isInList = true)
        PullToRefreshBox(isRefreshing = chats.refreshing, onRefresh = chats.onRefresh, modifier = Modifier.fillMaxSize()) {
            // Always a list, even when empty, so that a pull works on every state.
            LazyColumn(Modifier.fillMaxSize()) {
                if (chats.isRefused) {
                    item(key = "refused") { WorkspaceGone(chats.onRefresh) }
                    return@LazyColumn
                }
                if (chats.syncFailed) {
                    item(key = "sync-failed") {
                        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
                            Text(
                                stringResource(R.string.chats_sync_failed),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.error,
                                // The rows may have gone with it (UL-1122).
                                modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            )
                            if (chats.isHidden) TextButton(onClick = chats.onRefresh, enabled = !chats.refreshing) { Text(stringResource(R.string.action_retry)) }
                        }
                    }
                }
                // Not the indicator of a pull, which would take no other pull.
                if (chats.isHidden && !chats.syncFailed && !chats.refreshing) {
                    item(key = "awaited") { Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) { CircularProgressIndicator() } }
                }
                // Nothing is known of a hidden list, and below such an item its failure would come above the screen.
                if (chats.sections.isEmpty() && !chats.isHidden) {
                    item(key = "empty") {
                        Box(Modifier.fillParentMaxSize()) {
                            if (!chats.refreshing) Message(stringResource(R.string.chats_empty))
                        }
                    }
                }
                chats.sections.forEach { section ->
                    stickyHeader(key = "header:${section.key}") {
                        SectionHeader(section.title, onNewChannel = section.newChannelIn?.let { { chats.onNewChannel(it) } }, onOpen = section.projectKey?.let { key -> onProject?.let { { it(key) } } })
                    }
                    // Not while the list is on its way or could not be read, whoever read it: then nobody knows.
                    if (section.rows.isEmpty() && section.isRead && !chats.refreshing && !chats.syncFailed) {
                        item(key = "${section.key}:none") {
                            Text(
                                stringResource(R.string.chats_no_channels),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        }
                    }
                    items(section.rows, key = { "${section.key}:${it.id}" }) { channel ->
                        ChannelListItem(channel, selected = channel.id == selectedId, onOpen = onOpen)
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}

/** In place of all that a refused workspace has (UL-1100). */
@Composable
internal fun WorkspaceGone(onRetry: () -> Unit) {
    Column(
        Modifier.fillMaxWidth().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(R.string.task_workspace_not_found),
            textAlign = TextAlign.Center,
            // The list can go while it is read, by an answer to something else.
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Text(stringResource(R.string.task_workspace_not_found_hint), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant)
        TextButton(onClick = onRetry) { Text(stringResource(R.string.action_retry)) }
    }
}

@Composable
private fun SectionHeader(title: SectionTitle, onNewChannel: (() -> Unit)? = null, onOpen: (() -> Unit)? = null) {
    val name = when (title) {
        is SectionTitle.Project -> title.name
        SectionTitle.Direct -> stringResource(R.string.chats_section_direct)
    }
    Surface(color = MaterialTheme.colorScheme.surface, modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                name,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
                    .then(if (onOpen == null) Modifier else Modifier.heightIn(min = 48.dp).clickable(onClickLabel = stringResource(R.string.project_open), onClick = onOpen))
                    .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp).semantics { heading() },
            )
            if (onNewChannel != null) {
                IconButton(onClick = onNewChannel, modifier = Modifier.padding(end = 4.dp).size(48.dp)) {
                    Icon(painterResource(R.drawable.ic_add), contentDescription = stringResource(R.string.new_channel_in, name))
                }
            }
        }
    }
}

/** The way into the notification centre with the number of the unread ones (UL-1005), of all workspaces, as the server said last. TalkBack is told when it grows, as on the web. */
@Composable
internal fun NotificationsBell(unread: Int?, onOpen: () -> Unit) {
    val count = unread ?: 0
    // Not the first one that is known.
    var known by remember { mutableStateOf(unread) }
    var hasGrown by remember { mutableStateOf(false) }
    if (unread != known) {
        hasGrown = (unread ?: 0) > (known ?: Int.MAX_VALUE)
        known = unread
    }
    val label = if (count > 0) pluralStringResource(R.plurals.notifications_title_unread, count, count) else stringResource(R.string.notifications_title)
    // The number has its own room: an icon button would cut "99+" off, and with large text all of it.
    Row(
        Modifier.clip(CircleShape).clickable(role = Role.Button, onClick = onOpen)
            .semantics(mergeDescendants = true) {
                contentDescription = label
                if (hasGrown) liveRegion = LiveRegionMode.Polite
            }
            .heightIn(min = 48.dp).padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy((-10).dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_notifications), contentDescription = null)
        if (count > 0) Badge(Modifier.padding(bottom = 16.dp).clearAndSetSemantics {}) { Text(if (count > MOST_COUNTED) "$MOST_COUNTED+" else "$count") }
    }
}

/** `OVERFLOW_CAP` of the web's badge. */
private const val MOST_COUNTED = 99

@Composable
private fun ChannelListItem(channel: ChannelRow, selected: Boolean, onOpen: (String) -> Unit) {
    val unread = channel.unread?.takeIf { it > 0 }
    val mentions = channel.mentions?.takeIf { it > 0 }
    val unreadLabel = unread?.let { pluralStringResource(R.plurals.chats_unread, it, it) }
    val mentionLabel = mentions?.let { pluralStringResource(R.plurals.chats_unread_mentions, it, it) }
    val supporting = if (channel.active) channel.preview else stringResource(R.string.chats_deactivated)
    val badges: (@Composable () -> Unit)? = if (unread == null && mentions == null) {
        null
    } else {
        {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                mentions?.let { count ->
                    Badge(
                        Modifier.clearAndSetSemantics { contentDescription = mentionLabel.orEmpty() },
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    ) {
                        Text("@$count")
                    }
                }
                unread?.let { count ->
                    Badge(Modifier.clearAndSetSemantics { contentDescription = unreadLabel.orEmpty() }) {
                        Text(count.toString())
                    }
                }
            }
        }
    }
    ListItem(
        headlineContent = { Text(if (channel.isClosed) stringResource(R.string.channel_closed_name) else channel.name, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        supportingContent = supporting?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
        leadingContent = { WithOnlineDot({ !channel.isClosed && it.isPeerOnline(channel.id) }) { ChannelIcon(channel) } },
        trailingContent = badges,
        colors = if (selected) {
            ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
        } else {
            ListItemDefaults.colors()
        },
        modifier = Modifier.semantics { this.selected = selected }.clickable { onOpen(channel.id) },
    )
}

@Composable
private fun ChannelIcon(channel: ChannelRow) {
    val tint = MaterialTheme.colorScheme.onSurfaceVariant
    when {
        channel.kind == ConversationKind.DIRECT -> Icon(painterResource(R.drawable.ic_nav_profile), contentDescription = null, tint = tint)
        channel.kind == ConversationKind.GROUP -> Icon(painterResource(R.drawable.ic_group), contentDescription = null, tint = tint)
        channel.isPrivate -> Icon(painterResource(R.drawable.ic_lock), contentDescription = stringResource(R.string.chats_private), tint = tint)
        else -> Text("#", style = MaterialTheme.typography.titleMedium, color = tint, modifier = Modifier.width(24.dp), textAlign = TextAlign.Center)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChannelPane(
    channel: ChannelRow?,
    showBack: Boolean,
    onBack: () -> Unit,
    content: (@Composable () -> Unit)? = null,
    onInfo: (() -> Unit)? = null,
    loading: Boolean = false,
    pins: (@Composable () -> Unit)? = null,
) {
    Column(Modifier.fillMaxSize().safeDrawingPadding()) {
        TopAppBar(
            title = {
                // One node for a screen reader: an archived channel's name and its mark.
                Column(Modifier.semantics(mergeDescendants = true) {}) {
                    val name = when {
                        channel == null -> if (loading) "" else stringResource(R.string.chats_not_found)
                        channel.isClosed -> stringResource(R.string.channel_closed_name)
                        else -> channel.name
                    }
                    if (channel?.kind == ConversationKind.DIRECT) {
                        NameWithOnlineDot(name) { !channel.isClosed && it.isPeerOnline(channel.id) }
                    } else {
                        Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    if (channel?.archived == true) {
                        Text(stringResource(R.string.chats_archived), style = MaterialTheme.typography.labelMedium, maxLines = 1)
                    }
                }
            },
            navigationIcon = {
                if (showBack) {
                    IconButton(onClick = onBack) {
                        Icon(painterResource(R.drawable.ic_arrow_back), contentDescription = stringResource(R.string.action_back))
                    }
                }
            },
            actions = {
                if (channel != null && !channel.isClosed) pins?.invoke()
                if (onInfo != null && channel != null && channel.kind != ConversationKind.DIRECT) {
                    IconButton(onClick = onInfo) {
                        Icon(painterResource(R.drawable.ic_info), contentDescription = stringResource(R.string.channel_info))
                    }
                }
            },
        )
        // The feed and the composer (UL-517); a placeholder where none is given (previews, tests).
        if (content != null) content() else Message(stringResource(R.string.chats_feed_placeholder))
    }
}

@Composable
fun NoChannelSelected() {
    Box(Modifier.fillMaxSize().safeDrawingPadding()) { Message(stringResource(R.string.chats_select)) }
}

@Composable
private fun Message(text: String) {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
            modifier = Modifier.fillMaxWidth(),
        )
    }
}
