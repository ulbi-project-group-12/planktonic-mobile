package app.mobile.ui.main

import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.ExtendedFloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.material3.adaptive.layout.calculatePaneScaffoldDirective
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteItem
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffold
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteScaffoldDefaults
import androidx.compose.material3.adaptive.navigationsuite.NavigationSuiteType
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.key
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberNavBackStack
import app.mobile.R
import app.mobile.chats.ChannelOpening
import app.mobile.ui.chats.ChannelKey
import app.mobile.ui.chats.ChannelListKey
import app.mobile.ui.chats.ChatsListDetail
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.LocalOnlinePeople
import app.mobile.ui.chats.OnlinePeople
import app.mobile.ui.chats.NotificationsKey
import app.mobile.ui.chats.ThreadKey
import app.mobile.ui.chats.ProjectScreens
import app.mobile.ui.chats.closeChannel
import app.mobile.ui.chats.keepProjectsOf
import app.mobile.ui.chats.openMembers
import app.mobile.ui.chats.openNewProject
import app.mobile.ui.chats.openChannel
import app.mobile.ui.chats.openThread
import app.mobile.ui.chats.removeChannel
import app.mobile.ui.feed.LocalComposerDrafts
import app.mobile.ui.feed.LocalOpenRequests
import app.mobile.ui.feed.OpenRequest
import app.mobile.ui.feed.rememberComposerDrafts
import app.mobile.ui.feed.rememberOpenRequests
import app.mobile.tasks.TaskRoute
import app.mobile.ui.tasks.TaskListKey
import app.mobile.ui.tasks.TasksSection
import app.mobile.ui.tasks.openTask
import kotlinx.coroutines.flow.withIndex

/** The four top-level destinations (UL-536). */
enum class Destination(@StringRes val label: Int, @DrawableRes val icon: Int) {
    CHATS(R.string.nav_chats, R.drawable.ic_nav_chats),
    TASKS(R.string.nav_tasks, R.drawable.ic_nav_tasks),
    SEARCH(R.string.nav_search, R.drawable.ic_nav_search),
    PROFILE(R.string.nav_profile, R.drawable.ic_nav_profile),
}

/** What the Tasks tab has of the shell: which of its lists is on screen (UL-661), and the way to a conversation, by the user's wish. */
class TasksShell(val section: TasksSection, val onSection: (TasksSection) -> Unit, val open: (OpenRequest) -> Unit)

/**
 * The signed-in shell: a bottom bar on a phone, a navigation rail from 600dp (tablet, unfolded
 * foldable, a wide window), picked by [NavigationSuiteScaffoldDefaults.navigationSuiteType] from the
 * window, never from the device type. "New message" sits in the primary action slot of both.
 *
 * The selected tab and the chats back stack are saved state, so they survive rotation, folding and
 * resizing. The chats back stack lives here rather than inside the chats tab so that it also survives
 * switching tabs.
 *
 * [onNewMessage] starts a conversation (UL-516); once it exists, [openedChannel] names it and the
 * shell opens it if [takeOpened] says that it is still to be opened. [departed] names the conversations the user left
 * (UL-625): the shell closes them, and no other, then calls [onDepartedClosed]. [onLeave] is told of every change of the
 * tab or of what is open in the chats, whoever made it, and [onPlace] of the conversation that is open from then on, the first
 * one too. Its isWish is true for a change that the user made: neither [openedChannel] nor [departed] is one, or an older
 * notification would count as newer than what the user asked for since (UL-619). [profile] is given the way to open a
 * conversation, also at one of its messages (UL-606), and so are the tasks: that is the user's wish, and [onOpen] is told first.
 * [onPick] is told first of one that the user opens from the list.
 */
@OptIn(ExperimentalMaterial3AdaptiveApi::class)
@Composable
fun MainScaffold(
    chats: ChatsUi,
    profile: @Composable (open: (OpenRequest) -> Unit) -> Unit,
    adaptiveInfo: WindowAdaptiveInfo = currentWindowAdaptiveInfo(),
    initialDestination: Destination = Destination.CHATS,
    workspaceSwitcher: (@Composable () -> Unit)? = null,
    online: OnlinePeople? = null,
    onNewMessage: () -> Unit = {},
    openedChannel: ChannelOpening? = null,
    takeOpened: (ChannelOpening) -> Boolean = { true },
    departed: Set<String> = emptySet(),
    onDepartedClosed: (Set<String>) -> Unit = {},
    conversation: (@Composable (channelId: String, onOpenThread: (rootId: String) -> Unit) -> Unit)? = null,
    notice: @Composable () -> Unit = {},
    channelInfo: (@Composable (channelId: String, title: String?, onBack: () -> Unit) -> Unit)? = null,
    workspaceSlug: String? = null,
    tasks: (@Composable (backStack: NavBackStack<NavKey>, adaptiveInfo: WindowAdaptiveInfo, shell: TasksShell) -> Unit)? = null,
    openedTask: TaskRoute? = null,
    takeOpenedTask: (TaskRoute) -> Boolean = { true },
    onLeave: () -> Unit = {},
    onPlace: (channelId: String?, isWish: Boolean) -> Unit = { _, _ -> },
    onOpen: () -> Unit = {},
    onPick: () -> Unit = {},
    thread: (@Composable (channelId: String, rootId: String, beside: Boolean, onClose: () -> Unit) -> Unit)? = null,
    pins: (@Composable (channelId: String) -> Unit)? = null,
    notifications: (@Composable (onBack: () -> Unit) -> Unit)? = null,
    unreadNotifications: Int? = null,
    /** The screens of projects, in the chats tab (UL-631). [onPickProject] chooses the one whose tasks the Tasks tab shows. */
    projects: ProjectScreens? = null,
    onPickProject: (projectKey: String) -> Unit = {},
    /** "New project" was asked for, in any tab; the shell opens the form if [takeNewProject] says so. */
    newProject: Boolean = false,
    takeNewProject: () -> Boolean = { true },
    /** The same of "Members" (UL-627). */
    members: Boolean = false,
    takeMembers: () -> Boolean = { true },
    /** The "Search" tab (UL-679), with the way to a message. */
    search: (@Composable (open: (OpenRequest) -> Unit) -> Unit)? = null,
) {
    var destination by rememberSaveable { mutableStateOf(initialDestination) }
    val chatsBackStack = rememberNavBackStack(ChannelListKey)
    // A workspace switch returns this tab to its root: keys of the old workspace are not asked in the new one.
    val tasksBackStack = key(workspaceSlug) { rememberNavBackStack(TaskListKey) }
    // Of the sign-in, as all saved state here: the next one starts with "My work".
    var tasksSection by rememberSaveable { mutableStateOf(TasksSection.MY_WORK) }
    // Above the tabs: "About channel" asks what the composer under it holds (UL-939).
    val drafts = rememberComposerDrafts()
    val requests = rememberOpenRequests()
    val open: (OpenRequest) -> Unit = { request ->
        destination = Destination.CHATS
        // First: the feed takes it when it opens.
        requests.ask(request)
        chatsBackStack.openChannel(request.channelId)
        request.threadRootId?.let { chatsBackStack.openThread(request.channelId, it) }
    }
    val openForUser: (OpenRequest) -> Unit = { request ->
        onOpen()
        open(request)
    }
    val leave by rememberUpdatedState(onLeave)
    val tellPlace by rememberUpdatedState(onPlace)
    val place = { destination to chatsBackStack.toList() }
    // Where the shell went by itself, until the next change.
    val ownPlace = remember { arrayOfNulls<Any>(1) }
    LaunchedEffect(chatsBackStack) {
        snapshotFlow(place).withIndex().collect { (index, now) ->
            // Not the first of them, which a rotation or a new process restores.
            if (index > 0) leave()
            val (tab, stack) = now
            val open = stack.filterIsInstance<ChannelKey>().lastOrNull()?.id
            tellPlace(open.takeIf { tab == Destination.CHATS }, index > 0 && now != ownPlace[0])
            ownPlace[0] = null
        }
    }
    DisposableEffect(Unit) { onDispose { tellPlace(null, false) } }
    LaunchedEffect(openedChannel) {
        val opening = openedChannel ?: return@LaunchedEffect
        if (!takeOpened(opening)) return@LaunchedEffect
        open(OpenRequest(opening.channelId, opening.seq, opening.threadRootId))
        ownPlace[0] = place()
    }
    LaunchedEffect(departed) {
        if (departed.isEmpty()) return@LaunchedEffect
        departed.forEach(chatsBackStack::removeChannel)
        ownPlace[0] = place()
        onDepartedClosed(departed)
    }
    LaunchedEffect(workspaceSlug) {
        // By the switch, which told of itself.
        if (workspaceSlug != null && chatsBackStack.keepProjectsOf(workspaceSlug)) ownPlace[0] = place()
    }
    LaunchedEffect(newProject) {
        if (!newProject || workspaceSlug == null || !takeNewProject()) return@LaunchedEffect
        destination = Destination.CHATS
        chatsBackStack.openNewProject(workspaceSlug)
    }
    LaunchedEffect(members) {
        if (!members || workspaceSlug == null || !takeMembers()) return@LaunchedEffect
        destination = Destination.CHATS
        chatsBackStack.openMembers(workspaceSlug)
    }
    val openProjectTasks: (String) -> Unit = { projectKey ->
        onPickProject(projectKey)
        destination = Destination.TASKS
        tasksSection = TasksSection.PROJECTS
        // Its list, and not a task that was open there.
        while (tasksBackStack.size > 1) tasksBackStack.removeAt(tasksBackStack.lastIndex)
    }
    LaunchedEffect(openedTask) {
        val route = openedTask ?: return@LaunchedEffect
        if (!takeOpenedTask(route)) return@LaunchedEffect
        destination = Destination.TASKS
        // The way back leads to the list of its project.
        tasksSection = TasksSection.PROJECTS
        tasksBackStack.openTask(route.projectKey, route.taskKey)
    }
    val suiteType: NavigationSuiteType = NavigationSuiteScaffoldDefaults.navigationSuiteType(adaptiveInfo)
    val floats = suiteType in BOTTOM_BARS
    val twoPane = calculatePaneScaffoldDirective(adaptiveInfo).maxHorizontalPartitions > 1
    NavigationSuiteScaffold(
        navigationItems = {
            Destination.entries.forEach { item ->
                NavigationSuiteItem(
                    selected = item == destination,
                    onClick = { destination = item },
                    icon = { Icon(painterResource(item.icon), contentDescription = null) },
                    label = { Text(stringResource(item.label)) },
                    navigationSuiteType = suiteType,
                )
            }
        },
        navigationSuiteType = suiteType,
        // Above a bottom bar the button floats, and would cover the Send button of a conversation or a thread. Beside one it
        // stands over the list; with one pane it goes, and with a thread, which takes the place of the list.
        primaryActionContentHorizontalAlignment = if (floats && twoPane) Alignment.Start else Alignment.End,
        primaryActionContent = primaryAction@{
            // Nor over the notifications, which take the place of the list too (UL-671).
            val isOverComposer = if (twoPane) chatsBackStack.any { it is ThreadKey || it is NotificationsKey } else chatsBackStack.size > 1
            if (destination == Destination.CHATS && floats && isOverComposer) return@primaryAction
            // A collapsed rail is narrower than the label: the button shows its icon, which then names it.
            val narrow = suiteType == NavigationSuiteType.NavigationRail ||
                suiteType == NavigationSuiteType.WideNavigationRailCollapsed
            ExtendedFloatingActionButton(
                onClick = {
                    // The list behind the people picker, so the new conversation opens from it.
                    destination = Destination.CHATS
                    chatsBackStack.closeChannel()
                    onNewMessage()
                },
                icon = {
                    Icon(
                        painterResource(R.drawable.ic_new_message),
                        contentDescription = if (narrow) stringResource(R.string.new_message) else null,
                    )
                },
                text = { Text(stringResource(R.string.new_message)) },
                expanded = !narrow,
            )
        },
    ) {
        CompositionLocalProvider(LocalComposerDrafts provides drafts, LocalOpenRequests provides requests, LocalOnlinePeople provides online) {
            when (destination) {
                Destination.CHATS -> if (workspaceSwitcher != null) {
                    ChatsListDetail(chatsBackStack, chats, adaptiveInfo, title = workspaceSwitcher, conversation = conversation, notice = notice, info = channelInfo, thread = thread, pins = pins, onPick = onPick, notifications = notifications, unreadNotifications = unreadNotifications, projects = projects, onProjectTasks = openProjectTasks)
                } else {
                    ChatsListDetail(chatsBackStack, chats, adaptiveInfo, conversation = conversation, notice = notice, info = channelInfo, thread = thread, pins = pins, onPick = onPick, notifications = notifications, unreadNotifications = unreadNotifications, projects = projects, onProjectTasks = openProjectTasks)
                }
                Destination.TASKS -> if (tasks != null) {
                    tasks(tasksBackStack, adaptiveInfo, TasksShell(tasksSection, { tasksSection = it }, openForUser))
                } else {
                    ComingSoon(Destination.TASKS)
                }
                Destination.SEARCH -> if (search != null) search(openForUser) else ComingSoon(Destination.SEARCH)
                Destination.PROFILE -> profile(openForUser)
            }
        }
    }
}

private val BOTTOM_BARS = setOf(NavigationSuiteType.NavigationBar, NavigationSuiteType.ShortNavigationBarCompact, NavigationSuiteType.ShortNavigationBarMedium)

@Composable
private fun ComingSoon(destination: Destination) {
    Column(
        Modifier.fillMaxSize().safeDrawingPadding().padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(stringResource(destination.label), style = MaterialTheme.typography.headlineSmall)
        Text(
            stringResource(R.string.coming_soon),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
    }
}
