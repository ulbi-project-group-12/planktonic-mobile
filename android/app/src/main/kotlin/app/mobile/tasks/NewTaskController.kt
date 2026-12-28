package app.mobile.tasks

import app.mobile.auth.NotSentException
import app.mobile.auth.SignInChangedException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException

enum class NewTaskFailure {
    PROJECT_REQUIRED,

    /** The message was deleted, or cannot be read: no task is made from it. */
    SOURCE_GONE,
    TITLE_REQUIRED,
    TITLE_TOO_LONG,
    DESCRIPTION_TOO_LONG,
    FORBIDDEN,
    PROJECT_GONE,
    REFUSED,
    OFFLINE,
    MAY_HAVE_BEEN_CREATED;

    /** Another project may take the task. */
    val isOfProject: Boolean get() = this == PROJECT_REQUIRED || this == FORBIDDEN || this == PROJECT_GONE
}

/** What is known of the message a task is to be made from (UL-643). */
enum class TaskSourceState {
    /** Nobody has said yet. */
    UNKNOWN,
    HERE,

    /** Deleted. */
    GONE,

    /** Nothing is made in an archived channel; it may be active again. */
    ARCHIVED,

    /** The reader lost its channel: the texts quote it, so they are not shown until it is back. */
    LOST,
}

/**
 * [submitting]: the one POST is out. [waiting]: Create was pressed before the project's list was here; nothing was
 * sent yet. [mayExist]: an earlier press may have made this task; a later refusal or an edit does not take that
 * back. [cut]: the end of the text was lost with the last process. [keptInFull]: false while the text is too long
 * to survive the next one. [lookalike]: the key of the one new task of the reader with the sent text, which may be the
 * task of an unclear press. [projectKey]: null while none is picked for a task from a message. [seeksProject]: neither
 * the reader nor the lookup of the channel's project has said which. [source] is null for a
 * task from no message.
 */
data class NewTaskState(
    val title: String = "",
    val details: String = "",
    val submitting: Boolean = false,
    val failure: NewTaskFailure? = null,
    val waiting: Boolean = false,
    val mayExist: Boolean = false,
    val cut: Boolean = false,
    val keptInFull: Boolean = true,
    val lookalike: String? = null,
    val projectKey: String? = null,
    val seeksProject: Boolean = false,
    val source: TaskSourceState? = null,
) {
    /** Of a task from a message: it is made from what the reader has seen, so nothing changes while it is made. */
    val isLocked: Boolean get() = source != null && (submitting || waiting)
    val isSourceGone: Boolean get() = source != null && source != TaskSourceState.HERE && source != TaskSourceState.UNKNOWN

    /** The texts quote the message: they show only while the reader is known to be in its channel. */
    val isHidden: Boolean get() = source == TaskSourceState.UNKNOWN || source == TaskSourceState.LOST

    internal fun edited() = copy(failure = standingDoubt(), cut = false, lookalike = null)

    /** What is left to say when nothing else is. */
    internal fun standingDoubt() = if (mayExist) NewTaskFailure.MAY_HAVE_BEEN_CREATED else null

    internal fun doubtful() = copy(failure = NewTaskFailure.MAY_HAVE_BEEN_CREATED, mayExist = true)
}

/**
 * The "New task" sheet of one project (UL-635). The POST has no idempotency key, so it is sent once
 * per press. Without a clear answer the sheet says that the task may exist, and keeps its text: the list is read
 * once and searched for a task that looks like it, but nothing there says which request made a task (the reader may
 * have made the same one elsewhere), so it is only named. Text typed meanwhile is never overwritten or thrown away.
 *
 * With a [source] the task is made from that message (UL-643): the project is picked in the sheet, and the reader stays
 * with the messages, where the plaque says that the task is there.
 */
class NewTaskController(
    private val tasks: TaskRepository,
    private val signIn: Int,
    slug: String,
    projectKey: String?,
    private val deadlineMs: Long = 30_000L,
    initialState: NewTaskState = NewTaskState(),
    private val source: MessageRef? = null,
    /** Looked up as the request leaves; null when it is not known better than [noteSource] said. */
    private val sourceNow: suspend () -> TaskSourceState? = { null },
    private val currentUserId: () -> String?,
) {
    companion object {
        /** `TASK_TITLE_MAX_LENGTH` and `TASK_DESCRIPTION_MAX_LENGTH` in packages/contracts; both count UTF-16 units. */
        const val TITLE_MAX = 80
        const val DESCRIPTION_MAX = 1000
    }

    /** That of the visit to the workspace that opened the sheet: a later visit has another one. */
    private val store = tasks.store(signIn, slug)

    private val mutableState = MutableStateFlow(
        initialState.copy(
            projectKey = if (source == null) projectKey else initialState.projectKey ?: projectKey,
            source = source?.let { initialState.source ?: TaskSourceState.UNKNOWN },
        ),
    )
    val state: StateFlow<NewTaskState> = mutableState.asStateFlow()

    @Volatile
    private var closed = false

    /** An earlier press has no say once there is a later one. */
    private var presses = 0

    fun updateTitle(value: String) = mutableState.update { it.edited().copy(title = value) }

    fun updateDetails(value: String) = mutableState.update { it.edited().copy(details = value) }

    /** Another project for a task from a message; null when the one picked is not there any more. */
    fun pick(projectKey: String?) = mutableState.update {
        if (source == null || it.isLocked || (it.projectKey == projectKey && !it.seeksProject)) it
        else it.copy(projectKey = projectKey, seeksProject = false, failure = if (it.failure?.isOfProject == true) it.standingDoubt() else it.failure, lookalike = null)
    }

    /** What became of the message. */
    fun noteSource(now: TaskSourceState) = mutableState.update {
        if (source == null || it.source == now) it
        else it.copy(source = now, failure = if (now == TaskSourceState.HERE && it.failure == NewTaskFailure.SOURCE_GONE) it.standingDoubt() else it.failure)
    }

    /** By the last word, which the sheet may not have followed yet. */
    private fun isSourceGone(): Boolean =
        source != null && (mutableState.value.isSourceGone || tasks.plaques.isDeleted(source.messageId) || tasks.plaques.isRefused(source.channelId))

    /**
     * Asked in one step with the request's departure, and once more after a wait for a new token: a task is made neither
     * from a message that is gone nor in a project that was lost. That of no message leaves as it always did.
     */
    private suspend fun mayLeave(projectKey: String, epoch: Int): Boolean {
        if (source == null) return true
        sourceNow()?.let(::noteSource)
        return !isSourceGone() && store.epoch(projectKey) == epoch
    }

    /** The sheet went away: a late answer opens nothing, and a press that still waits for the list sends nothing. */
    fun close() {
        closed = true
    }

    /**
     * True when the sheet has nothing left to do: the task exists, [open] was told of it, and the form holds
     * nothing else. Suspends through the one POST and, only after an unclear outcome, the one read of the list.
     */
    suspend fun submit(open: (TaskRoute) -> Unit): Boolean {
        if (!store.isLive || mutableState.value.submitting || mutableState.value.waiting || mutableState.value.source == TaskSourceState.UNKNOWN) return false
        if (!isValid()) return false
        mutableState.update { it.copy(failure = it.standingDoubt(), lookalike = null) }
        // Without the list a task made by this press cannot be told from an older one.
        val projectKey = mutableState.value.projectKey ?: return false
        val rows = store.state.value.lists[projectKey]?.items ?: awaitedRows(projectKey) ?: return false
        // The form stayed open for typing while the list was waited for.
        if (!isValid()) return false
        val title = mutableState.value.title.trim()
        val details = mutableState.value.details.trim()
        val highest = rows.maxOfOrNull { it.number } ?: 0
        val epoch = store.epoch(projectKey)
        presses += 1
        val press = presses
        mutableState.update { it.copy(submitting = true) }
        try {
            val made = try {
                withTimeoutOrNull(deadlineMs) {
                    tasks.create(signIn, store.workspaceSlug, projectKey, title, details, source) { mayLeave(projectKey, epoch) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SignInChangedException) {
                return false
            } catch (_: NotSentException) {
                mutableState.update { it.copy(failure = if (isSourceGone()) NewTaskFailure.SOURCE_GONE else NewTaskFailure.PROJECT_GONE) }
                return false
            } catch (error: Exception) {
                val status = (error as? HttpException)?.code()
                if (status != null && status != 408 && status in 400..499) {
                    val code = TaskFailure.errorCode(error.response()?.errorBody()?.string())
                    val isOfSource = source != null && code == "task.source_message_forbidden"
                    // What became of the message is for its channel to say.
                    if (isOfSource) tasks.plaques.doubt(source.channelId)
                    val failure = when (if (isOfSource) null else status) {
                        null -> NewTaskFailure.SOURCE_GONE
                        403 -> NewTaskFailure.FORBIDDEN
                        404 -> NewTaskFailure.PROJECT_GONE
                        else -> NewTaskFailure.REFUSED
                    }
                    mutableState.update { it.copy(failure = failure) }
                    if (status == 404 && !isOfSource) store.readList(projectKey)
                    return false
                }
                if (error.neverLeft()) {
                    mutableState.update { it.copy(failure = NewTaskFailure.OFFLINE) }
                    return false
                }
                null
            }

            if (made == null) {
                // The POST is over: the list's read holds nobody, and the form can be typed in.
                mutableState.update { it.doubtful().copy(submitting = false) }
                // The plaque tells more than the list, should its event be lost as well.
                source?.let { tasks.plaques.doubt(it.channelId) }
                store.readList(projectKey)?.join()
                val me = currentUserId()?.lowercase()
                val found = store.state.value.lists[projectKey]?.items.orEmpty().filter {
                    it.number > highest && it.authorId.lowercase() == me && it.title == title && it.description == details
                }
                if (press == presses && holds(title, details)) mutableState.update { it.copy(lookalike = found.singleOrNull()?.key) }
                return false
            }

            val isHere = tasks.add(store, made, projectKey, epoch)
            // The workspace was left or the project lost meanwhile: nothing of it is stored or opened, and the
            // sheet keeps what was typed instead of closing as though the task were on screen. One from a message closes:
            // its plaque is what tells of the task, once the reader is back.
            if (!isHere && source == null) {
                mutableState.update { it.doubtful() }
                return false
            }
            // What was typed since is not in the task: the sheet stays with it.
            if (!holds(title, details)) {
                mutableState.update { it.doubtful() }
                return false
            }
            if (if (source == null) !closed else isHere) open(TaskRoute(projectKey, made.key))
            return true
        } finally {
            if (press == presses) mutableState.update { it.copy(submitting = false) }
        }
    }

    /** Whether the form still holds what was sent, and nothing else. */
    private fun holds(sentTitle: String, sentDetails: String): Boolean =
        mutableState.value.let { it.title.trim() == sentTitle && it.details.trim() == sentDetails }

    private fun isValid(): Boolean {
        val title = mutableState.value.title.trim()
        val failure = when {
            isSourceGone() -> NewTaskFailure.SOURCE_GONE
            mutableState.value.projectKey == null -> NewTaskFailure.PROJECT_REQUIRED
            title.isEmpty() -> NewTaskFailure.TITLE_REQUIRED
            title.length > TITLE_MAX -> NewTaskFailure.TITLE_TOO_LONG
            mutableState.value.details.trim().length > DESCRIPTION_MAX -> NewTaskFailure.DESCRIPTION_TOO_LONG
            else -> return true
        }
        mutableState.update { it.copy(failure = failure) }
        return false
    }

    /**
     * A sheet restored after the process ended, or whose project was just lost, has no list yet: the press waits for
     * it instead of being refused. Null when nothing may be sent; the state says why.
     */
    private suspend fun awaitedRows(projectKey: String): List<TaskItem>? {
        mutableState.update { it.copy(waiting = true) }
        try {
            val refused = store.state.value.lists[projectKey]?.failure?.isLoss == true
            val read = store.readList(projectKey)
            val list = withTimeoutOrNull(deadlineMs) {
                if (refused) read?.join()
                store.state.map { it.lists[projectKey] }.first { it == null || it.items != null || it.failure != null }
            }
            if (closed || !store.isLive) return null
            list?.items?.let { return it }
            val failure = when (list?.failure) {
                TaskFailure.FORBIDDEN -> NewTaskFailure.FORBIDDEN
                TaskFailure.PROJECT_GONE -> NewTaskFailure.PROJECT_GONE
                TaskFailure.OFFLINE -> NewTaskFailure.OFFLINE
                else -> NewTaskFailure.REFUSED
            }
            mutableState.update { it.copy(failure = failure) }
            return null
        } finally {
            mutableState.update { it.copy(waiting = false) }
        }
    }
}
