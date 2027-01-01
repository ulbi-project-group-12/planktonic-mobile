package app.mobile.ui.notifications

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SINGLE_SHOT_TIMEOUT_MS
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.chats.Forwards
import app.mobile.chats.FoundMessage
import app.mobile.data.local.ForwardedOriginal
import app.mobile.notifications.NotificationCenter
import app.mobile.notifications.NotificationListState
import app.mobile.notifications.NotificationRow
import app.mobile.notifications.NotificationTarget
import app.mobile.push.PendingPushOpen
import app.mobile.push.PushTarget
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskSight
import app.mobile.workspace.WorkspaceRepository
import app.mobile.workspace.enter
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Puts a task of the workspace [slug] on screen, if the wish [isWanted] still. */
typealias OpenTask = suspend (slug: String, route: TaskRoute, isWanted: () -> Boolean) -> Boolean

/** What became of the notification that was tapped last, by the id of its row. */
data class NotificationOpening(val id: String, val hasFailed: Boolean = false)

/** The notification centre on screen (UL-671), and the way from a row to what it is about. What the centre knows is the [NotificationCenter]'s. */
@HiltViewModel
class NotificationsViewModel @Inject constructor(
    private val center: NotificationCenter,
    private val forwards: Forwards,
    private val tasks: TaskRepository,
    private val workspaces: WorkspaceRepository,
    private val pushOpen: PendingPushOpen,
    private val signIns: SignIns,
) : ViewModel() {
    val list: StateFlow<NotificationListState> = center.list

    /** For the bell, see [NotificationCenter.unread]. */
    val unread: StateFlow<Int?> = center.unread

    private val slug: StateFlow<String?> = workspaces.current.map { it?.slug }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    private val openings = pushOpen.openings

    private val openingState = MutableStateFlow<NotificationOpening?>(null)
    val opening: StateFlow<NotificationOpening?> = openingState.asStateFlow()
    private var looking: Job? = null

    /** The place of the last tap in the order of the user's wishes, see [app.mobile.chats.ChannelOpenings.ask]. */
    private var wish = 0

    init {
        // This model outlives the sign-in.
        viewModelScope.launch { signIns.changes.drop(1).collect { forget() } }
        // Also without the live connection, whose every start asks for it.
        viewModelScope.launch { signIns.changes.collect { center.openCount() } }
    }

    fun show() {
        // It stays when the screen is only made anew, and is over once the user was elsewhere.
        if (!openings.isNewest(wish)) forget()
        center.open()
    }

    fun hide() = center.close()

    fun reload() = center.open()

    fun loadOlder() = center.loadOlder()

    fun markRead(row: NotificationRow) = center.markRead(row.id)

    fun readAll() = center.readAll()

    fun retryRead() = center.retryRead()

    private fun forget() {
        looking?.cancel()
        openingState.value = null
    }

    /**
     * The server says first whether the reader may still see it, and where it is. One is looked up at a time: a second tap on the same row does nothing, and
     * another row takes its place. An answer that comes after the user went elsewhere opens and says nothing.
     *
     * It is read from the tap on, whatever becomes of the opening, as on the web; the opening does not wait for that.
     */
    fun open(row: NotificationRow, openTask: OpenTask) {
        center.markRead(row.id)
        val target = row.target ?: return
        val signIn = signIns.current ?: return
        val isOut = looking?.isActive == true && openings.isNewest(wish)
        if (isOut && openingState.value?.id == row.id) return
        forget()
        val asked = openings.ask()
        wish = asked
        openingState.value = NotificationOpening(row.id)
        looking = viewModelScope.launch {
            val isWanted = { signIns.current == signIn && openings.isNewest(asked) }
            val isDone = when (target) {
                is NotificationTarget.Message -> openMessage(row, target, signIn, asked, isWanted)
                is NotificationTarget.Task -> openTask(row, target, signIn, asked, isWanted, openTask)
            }
            // Opened, lost, or not wanted any more.
            openingState.value = if (isDone || !isWanted()) null else NotificationOpening(row.id, hasFailed = true)
        }
    }

    /** False when it can be tried again. */
    private suspend fun openMessage(row: NotificationRow, target: NotificationTarget.Message, signIn: Int, asked: Int, isWanted: () -> Boolean): Boolean {
        val answer = withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) { forwards.find(signIn, ForwardedOriginal(target.messageId, target.channelId, body = "", createdAt = 0)) }
        if (signIns.current != signIn) return true
        val found = (answer as? FoundMessage.Here)?.row
        // Whoever went elsewhere meanwhile finds the row so later. The message that began a thread may be deleted, and the thread is there.
        if (answer == FoundMessage.Gone || (found?.deleted == true && !target.isThread)) {
            center.lose(row)
            return true
        }
        // The centre has heard it as any refusal of a channel, and has turned all rows of that.
        if (answer == FoundMessage.Refused) return true
        val seq = found?.seq ?: return false
        val workspaceId = stored(target.slug) ?: return false
        if (!isWanted()) return true
        val opening = pushOpen.set(PushTarget(workspaceId, target.channelId, seq.takeUnless { target.isThread }, target.messageId.takeIf { target.isThread }), asked)
        return try {
            withTimeoutOrNull(OPEN_TIMEOUT_MS) { opening.isOpen.await() } == true
        } finally {
            pushOpen.withdraw(opening)
        }
    }

    private suspend fun openTask(row: NotificationRow, target: NotificationTarget.Task, signIn: Int, asked: Int, isWanted: () -> Boolean, open: OpenTask): Boolean {
        val route = TaskRoute.of(target.projectKey, target.taskKey)
        val sight = withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) { tasks.find(signIn, target.slug, route) }
        if (signIns.current != signIn) return true
        if (sight == TaskSight.GONE) {
            center.lose(row)
            return true
        }
        if (sight != TaskSight.OPEN || stored(target.slug) == null) return false
        if (!isWanted()) return true
        return try {
            workspaces.enter(target.slug, slug, isWanted) { openings.isAdopted(target.slug, asked) } && open(target.slug, route, isWanted)
        } catch (_: SignInChangedException) {
            true
        }
    }

    /** The server's id of the workspace, which is among those of the device then. */
    private suspend fun stored(slug: String): String? = try {
        // Joined since the list was stored.
        workspaces.idOf(slug) ?: workspaces.find(slug)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }

    private companion object {
        /** Longer than the chats wait for a switch. */
        const val OPEN_TIMEOUT_MS = 10_000L
    }
}
