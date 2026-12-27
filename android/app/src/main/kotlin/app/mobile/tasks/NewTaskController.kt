package app.mobile.tasks

import app.mobile.auth.NotSentException
import app.mobile.auth.SignInChangedException
import java.net.ConnectException
import java.net.UnknownHostException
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
    TITLE_REQUIRED,
    TITLE_TOO_LONG,
    DESCRIPTION_TOO_LONG,
    FORBIDDEN,
    PROJECT_GONE,
    REFUSED,
    OFFLINE,
    MAY_HAVE_BEEN_CREATED,
}

/**
 * [submitting]: the one POST is out. [waiting]: Create was pressed before the project's list was here; nothing was
 * sent yet. [mayExist]: an earlier press may have made this task; a later refusal or an edit does not take that
 * back. [cut]: the end of the text was lost with the last process. [keptInFull]: false while the text is too long
 * to survive the next one. [lookalike]: the key of the one new task of the reader with the sent text, which may be the
 * task of an unclear press.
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
) {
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
 */
class NewTaskController(
    private val tasks: TaskRepository,
    private val signIn: Int,
    slug: String,
    val projectKey: String,
    private val deadlineMs: Long = 30_000L,
    initialState: NewTaskState = NewTaskState(),
    private val currentUserId: () -> String?,
) {
    companion object {
        /** `TASK_TITLE_MAX_LENGTH` and `TASK_DESCRIPTION_MAX_LENGTH` in packages/contracts; both count UTF-16 units. */
        const val TITLE_MAX = 80
        const val DESCRIPTION_MAX = 1000
    }

    /** That of the visit to the workspace that opened the sheet: a later visit has another one. */
    private val store = tasks.store(signIn, slug)

    private val mutableState = MutableStateFlow(initialState)
    val state: StateFlow<NewTaskState> = mutableState.asStateFlow()

    @Volatile
    private var closed = false

    /** An earlier press has no say once there is a later one. */
    private var presses = 0

    fun updateTitle(value: String) = mutableState.update { it.edited().copy(title = value) }

    fun updateDetails(value: String) = mutableState.update { it.edited().copy(details = value) }

    /** The sheet went away: a late answer opens nothing, and a press that still waits for the list sends nothing. */
    fun close() {
        closed = true
    }

    /**
     * True when the sheet has nothing left to do: the task exists, was opened, and the form holds
     * nothing else. Suspends through the one POST and, only after an unclear outcome, the one read of the list.
     */
    suspend fun submit(open: (TaskRoute) -> Unit): Boolean {
        if (!store.isLive || mutableState.value.submitting || mutableState.value.waiting) return false
        if (!isValid()) return false
        mutableState.update { it.copy(failure = it.standingDoubt(), lookalike = null) }
        // Without the list a task made by this press cannot be told from an older one.
        val rows = store.state.value.lists[projectKey]?.items ?: awaitedRows() ?: return false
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
                    tasks.create(signIn, store.workspaceSlug, projectKey, title, details)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SignInChangedException) {
                return false
            } catch (error: Exception) {
                val status = (error as? HttpException)?.code()
                if (status != null && status != 408 && status in 400..499) {
                    val failure = when (status) {
                        403 -> NewTaskFailure.FORBIDDEN
                        404 -> NewTaskFailure.PROJECT_GONE
                        else -> NewTaskFailure.REFUSED
                    }
                    mutableState.update { it.copy(failure = failure) }
                    if (status == 404) store.readList(projectKey)
                    return false
                }
                if (error is NotSentException || error is UnknownHostException || error is ConnectException) {
                    mutableState.update { it.copy(failure = NewTaskFailure.OFFLINE) }
                    return false
                }
                null
            }

            if (made == null) {
                // The POST is over: the list's read holds nobody, and the form can be typed in.
                mutableState.update { it.doubtful().copy(submitting = false) }
                store.readList(projectKey)?.join()
                val me = currentUserId()?.lowercase()
                val found = store.state.value.lists[projectKey]?.items.orEmpty().filter {
                    it.number > highest && it.authorId.lowercase() == me && it.title == title && it.description == details
                }
                if (press == presses && holds(title, details)) mutableState.update { it.copy(lookalike = found.singleOrNull()?.key) }
                return false
            }

            // The workspace was left or the project lost meanwhile: nothing of it is stored or opened, and the
            // sheet keeps what was typed instead of closing as though the task were on screen.
            if (!tasks.add(store, made, projectKey, epoch)) {
                mutableState.update { it.doubtful() }
                return false
            }
            // What was typed since is not in the task: the sheet stays with it.
            if (!holds(title, details)) {
                mutableState.update { it.doubtful() }
                return false
            }
            if (!closed) open(TaskRoute(projectKey, made.key))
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
    private suspend fun awaitedRows(): List<TaskItem>? {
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
