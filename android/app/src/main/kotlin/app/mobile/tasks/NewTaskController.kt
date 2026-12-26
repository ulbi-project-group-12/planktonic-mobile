package app.mobile.tasks

import app.mobile.auth.NotSentException
import app.mobile.auth.SignInChangedException
import java.net.ConnectException
import java.net.UnknownHostException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

data class NewTaskState(
    val title: String = "",
    val details: String = "",
    val submitting: Boolean = false,
    val failure: NewTaskFailure? = null,
)

/**
 * The "New task" sheet of one project (UL-635). The POST has no idempotency key, so it is sent once
 * per press. Without a clear answer the list is read once and searched for the task; when it is not
 * there the sheet says that it may exist. Text typed meanwhile is never overwritten or thrown away.
 */
class NewTaskController(
    private val tasks: TaskRepository,
    private val signIn: Int,
    private val slug: String,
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

    private val mutableState = MutableStateFlow(initialState)
    val state: StateFlow<NewTaskState> = mutableState.asStateFlow()

    @Volatile
    private var closed = false

    /** An earlier press has no say once there is a later one. */
    private var presses = 0

    fun updateTitle(value: String) = mutableState.update { it.copy(title = value, failure = null) }

    fun updateDetails(value: String) = mutableState.update { it.copy(details = value, failure = null) }

    /** The sheet went away: a late answer opens nothing. */
    fun close() {
        closed = true
    }

    /**
     * True when the sheet has nothing left to do: the task exists, was opened, and the form holds
     * nothing else. Suspends through the one POST and, only after an unclear outcome, the one search read.
     */
    suspend fun submit(open: (TaskRoute) -> Unit): Boolean {
        if (!tasks.isLive(signIn, slug) || mutableState.value.submitting) return false
        val title = mutableState.value.title.trim()
        val details = mutableState.value.details.trim()
        val local = when {
            title.isEmpty() -> NewTaskFailure.TITLE_REQUIRED
            title.length > TITLE_MAX -> NewTaskFailure.TITLE_TOO_LONG
            details.length > DESCRIPTION_MAX -> NewTaskFailure.DESCRIPTION_TOO_LONG
            else -> null
        }
        if (local != null) {
            mutableState.update { it.copy(failure = local) }
            return false
        }
        mutableState.update { it.copy(failure = null) }
        // Without the list a task made by this press cannot be told from an older one.
        val list = tasks.current(signIn, slug).lists[projectKey]
        val rows = list?.items
        if (rows == null) {
            val failure = if (list?.failure == TaskFailure.FORBIDDEN) NewTaskFailure.FORBIDDEN else NewTaskFailure.REFUSED
            mutableState.update { it.copy(failure = failure) }
            return false
        }
        val highest = rows.maxOfOrNull { it.number } ?: 0
        val epoch = tasks.epoch(signIn, slug, projectKey)
        presses += 1
        val press = presses
        mutableState.update { it.copy(submitting = true) }
        try {
            var made: TaskItem? = null
            var unclear = false
            try {
                val answer = withTimeoutOrNull(deadlineMs) {
                    tasks.create(signIn, slug, projectKey, title, details)
                }
                if (answer == null) unclear = true else made = answer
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
                    if (status == 404) tasks.readList(slug, projectKey)
                    return false
                }
                if (error is NotSentException || error is UnknownHostException || error is ConnectException) {
                    mutableState.update { it.copy(failure = NewTaskFailure.OFFLINE) }
                    return false
                }
                unclear = true
            }

            if (unclear) {
                // The POST is over: the list's read holds nobody, and the form can be typed in.
                mutableState.update { it.copy(failure = NewTaskFailure.MAY_HAVE_BEEN_CREATED, submitting = false) }
                tasks.readList(slug, projectKey)?.join()
                if (!tasks.isLive(signIn, slug) || press != presses) return false
                val me = currentUserId()?.lowercase()
                made = tasks.current(signIn, slug).lists[projectKey]?.items?.firstOrNull {
                    it.number > highest && it.authorId.lowercase() == me && it.title == title && it.description == details
                } ?: return false
            }

            val created = made ?: return false
            if (!tasks.isLive(signIn, slug)) return false
            // The project was lost meanwhile: nothing of it is stored or opened, and the sheet
            // keeps what was typed instead of closing as though the task were on screen.
            if (tasks.epoch(signIn, slug, projectKey) != epoch) {
                mutableState.update { it.copy(failure = NewTaskFailure.MAY_HAVE_BEEN_CREATED) }
                return false
            }
            if (!unclear && !tasks.add(signIn, slug, created, projectKey, epoch)) {
                mutableState.update { it.copy(failure = NewTaskFailure.MAY_HAVE_BEEN_CREATED) }
                return false
            }
            if (!holdsOnly(title, details)) return false
            if (!closed) open(TaskRoute(projectKey, created.key))
            return true
        } finally {
            if (press == presses) mutableState.update { it.copy(submitting = false) }
        }
    }

    /** What was typed since the sent values is not in the task: the sheet stays with it. */
    private fun holdsOnly(sentTitle: String, sentDetails: String): Boolean {
        val current = mutableState.value
        if (closed || (current.title.trim() == sentTitle && current.details.trim() == sentDetails)) return true
        mutableState.update { it.copy(failure = NewTaskFailure.MAY_HAVE_BEEN_CREATED) }
        return false
    }
}
