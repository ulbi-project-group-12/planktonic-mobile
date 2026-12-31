package app.mobile.tasks

import app.mobile.auth.NotSentException
import app.mobile.auth.SINGLE_SHOT_TIMEOUT_MS
import app.mobile.auth.SignInChangedException
import app.mobile.chats.peekCode
import app.mobile.data.CreateAttempt
import app.mobile.data.CreateAttempts
import app.mobile.data.CreateFailure
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException

/** What a task is made of, as it is sent. The message of a task from one is not in it: each message has its own attempt. */
data class NewTaskContent(val projectKey: String, val title: String, val details: String)

/**
 * The tasks being created (UL-1063): as on the web one [CreateAttempt] for each project's list and each message, whatever
 * project is picked for it. Kept here and not in a view model: a closed app window or another workspace does not end the doubt.
 */
@Singleton
class TaskAttempts(now: () -> Long) : CreateAttempts<Pair<Place, String>, NewTaskContent>(now) {
    @Inject
    constructor() : this(::monotonicMs)
}

/**
 * What is known of the tasks asked for earlier in this form. An api from before the key ignores it, and nothing in its
 * answers says so: the words for a lost answer promise no more than "should" and "may".
 */
sealed interface NewTaskNotice {
    /** No clear answer to the request for what the form holds. */
    data object MayExist : NewTaskNotice

    /** The same for something else: if that exists, this one is not made yet. */
    data object EarlierMayExist : NewTaskNotice

    /** The task was made of something else. */
    data class EarlierExists(val taskKey: String) : NewTaskNotice

    /** The task was made of what the form holds. */
    data class SameExists(val taskKey: String) : NewTaskNotice

    /** A task was made, and the reader cannot read it now. */
    data object EarlierHidden : NewTaskNotice
}

enum class NewTaskFailure {
    PROJECT_REQUIRED,

    /** The message was deleted, or cannot be read: no task is made from it. */
    SOURCE_GONE,
    TITLE_REQUIRED,
    TITLE_TOO_LONG,
    DESCRIPTION_TOO_LONG,
    FORBIDDEN,
    PROJECT_GONE,

    /** The whole workspace. */
    WORKSPACE_GONE,

    /** The project was lost and is back since the press: nothing left, and another press sends it. */
    NOT_SENT,
    REFUSED,
    OFFLINE,

    /** The earlier task could not be read now. */
    NOT_OPENED,
    NOT_OPENED_OFFLINE;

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
 * sent yet. [finding]: the earlier task is asked for. [isTaken]: a request of another form for the same is out.
 * [notice]: what is known of the tasks asked for earlier. [hasDoubt]: it is not known what became of some of them, and the
 * next press repeats their key. [mayExist]: the same of a request of a former process, whose key is lost: another press can
 * make a second task, and neither an edit nor a later answer takes that back. [cut]: the end of the text was lost with the
 * last process. [keptInFull]: false while the text is too long to survive the next one. [projectKey]: null while none is
 * picked for a task from a message. [seeksProject]: neither the reader nor the lookup of the channel's project has said
 * which. [source] is null for a task from no message.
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
    val notice: NewTaskNotice? = null,
    val hasDoubt: Boolean = false,
    val finding: Boolean = false,
    val isTaken: Boolean = false,
    val projectKey: String? = null,
    val seeksProject: Boolean = false,
    val source: TaskSourceState? = null,
) {
    /** Of a task from a message: it is made from what the reader has seen, so nothing changes while it is made. */
    val isLocked: Boolean get() = source != null && (submitting || waiting)
    val isCreating: Boolean get() = submitting || waiting || isTaken
    val isBusy: Boolean get() = isCreating || finding
    val isSourceGone: Boolean get() = source != null && source != TaskSourceState.HERE && source != TaskSourceState.UNKNOWN

    /** The texts quote the message: they show only while the reader is known to be in its channel. */
    val isHidden: Boolean get() = source == TaskSourceState.UNKNOWN || source == TaskSourceState.LOST

    /**
     * Nothing is made from a message that is gone. But the server looks for the task before it looks at the message: while one
     * may exist, a repeat finds it all the same. Not with a text that nobody sees.
     */
    val isBlocked: Boolean get() = isSourceGone && (isHidden || !hasDoubt)

    val canSubmit: Boolean get() = !isBusy && !isBlocked && source != TaskSourceState.UNKNOWN

    /** The task that [notice] says exists. */
    val earlierKey: String?
        get() = when (notice) {
            is NewTaskNotice.EarlierExists -> notice.taskKey
            is NewTaskNotice.SameExists -> notice.taskKey
            else -> null
        }

    /** As it would be sent. */
    val content: NewTaskContent get() = NewTaskContent(projectKey.orEmpty().uppercase(), title.trimmedByApi(), details.trimmedByApi())

    internal fun edited() = copy(failure = null, cut = false)
}

/**
 * The "New task" sheet of one project (UL-635). A press sends one request, and nothing is sent without one. A task is
 * created once also after a lost answer (UL-1063): [CreateAttempt] keeps the key of the request until it is known what was
 * made, and the server then answers a repeat with the task it has made. Text typed meanwhile is never overwritten or thrown
 * away, so the form is always compared with what was sent.
 *
 * With a [source] the task is made from that message (UL-643): the project is picked in the sheet, and the reader stays
 * with the messages, where the plaque says that the task is there.
 */
class NewTaskController(
    private val tasks: TaskRepository,
    private val signIn: Int,
    slug: String,
    projectKey: String?,
    private val deadlineMs: Long = SINGLE_SHOT_TIMEOUT_MS,
    initialState: NewTaskState = NewTaskState(),
    private val source: MessageRef? = null,
    /** Looked up as the request leaves; null when it is not known better than [noteSource] said. */
    private val sourceNow: suspend () -> TaskSourceState? = { null },
    /** Whether the reader sees the form now: what it says of an answer counts as told only then. */
    private val isOnScreen: () -> Boolean = { true },
    /** Whether the app is not in the background as well: a notice that comes up there may never be seen. */
    private val isSeen: () -> Boolean = { true },
) {
    companion object {
        /** `TASK_TITLE_MAX_LENGTH` and `TASK_DESCRIPTION_MAX_LENGTH` in packages/contracts; both count UTF-16 units. */
        const val TITLE_MAX = 80
        const val DESCRIPTION_MAX = 1000

        /** The name of the attempt. */
        fun formOf(projectKey: String?, source: MessageRef?): String =
            if (source == null) "project:${projectKey.orEmpty().uppercase()}" else "message:${source.messageId.lowercase()}"
    }

    /** That of the visit to the workspace that opened the sheet: a later visit has another one. */
    private val store = tasks.store(signIn, slug)
    private val attempt = tasks.attempt(signIn, slug, formOf(projectKey, source))

    /** This stay of the form on screen. */
    private val opening = attempt.open()

    private val mutableState = MutableStateFlow(
        initialState.copy(
            projectKey = if (source == null) projectKey else initialState.projectKey ?: projectKey,
            source = source?.let { initialState.source ?: TaskSourceState.UNKNOWN },
        ).told(),
    )
    val state: StateFlow<NewTaskState> = mutableState.asStateFlow()

    @Volatile
    private var closed = false

    /** The POST of this form that is out. */
    private var sending: CreateAttempt.Sending<NewTaskContent>? = null

    private fun change(change: (NewTaskState) -> NewTaskState) = mutableState.update { change(it).told() }

    /** With what is known of the tasks asked for earlier, compared with what the form holds now. */
    private fun NewTaskState.told(): NewTaskState {
        val known = attempt.state.value
        val earlier = known.earlier(opening, content)
        val notice = when {
            earlier != null -> earlier.id.let {
                if (it == null) NewTaskNotice.EarlierHidden else if (earlier.content == content) NewTaskNotice.SameExists(it) else NewTaskNotice.EarlierExists(it)
            }
            known.isSending || known.unanswered.isEmpty() -> null
            known.unanswered.all { it == content } -> NewTaskNotice.MayExist
            else -> NewTaskNotice.EarlierMayExist
        }
        return copy(notice = notice, hasDoubt = known.unanswered.isNotEmpty(), isTaken = known.isSending && !submitting)
    }

    /** Another form of the same can be on screen for a moment, while one activity replaces another. */
    suspend fun followAttempt() {
        attempt.state.collect { change { it } }
    }

    fun updateTitle(value: String) = change { it.edited().copy(title = value) }

    fun updateDetails(value: String) = change { it.edited().copy(details = value) }

    /** Another project for a task from a message; null when the one picked is not there any more. */
    fun pick(projectKey: String?) = change {
        if (source == null || it.isLocked || (it.projectKey == projectKey && !it.seeksProject)) it
        else it.copy(projectKey = projectKey, seeksProject = false, failure = it.failure?.takeUnless { failure -> failure.isOfProject })
    }

    /** What became of the message. */
    fun noteSource(now: TaskSourceState) = change {
        if (source == null || it.source == now) it
        else it.copy(source = now, failure = it.failure?.takeUnless { failure -> now == TaskSourceState.HERE && failure == NewTaskFailure.SOURCE_GONE })
    }

    /** By the last word, which the sheet may not have followed yet. */
    private fun isSourceGone(): Boolean =
        source != null && (mutableState.value.isSourceGone || tasks.plaques.isDeleted(source.messageId) || tasks.plaques.isRefused(source.channelId))

    /** A text that nobody sees is never sent. Nor is anything made from a message that is gone, but a repeat may find what was. */
    private fun isBarred(isRepeat: Boolean): Boolean =
        source != null && (mutableState.value.isHidden || tasks.plaques.isRefused(source.channelId) || (!isRepeat && isSourceGone()))

    /**
     * Asked in one step with the request's departure, and once more after a wait for a new token: see [isBarred], and
     * nothing is made in a project that was lost, by itself or with its workspace, also when the reader has left it (UL-1095).
     */
    private suspend fun mayLeave(projectKey: String, since: TaskLosses, isRepeat: Boolean): Boolean {
        if (source != null) sourceNow()?.let(::noteSource)
        return !isBarred(isRepeat) && store.block(projectKey) == null && store.epoch(projectKey) == since.epoch
    }

    private fun lossFailure(loss: TaskFailure?): NewTaskFailure? = when (loss) {
        TaskFailure.FORBIDDEN -> NewTaskFailure.FORBIDDEN
        TaskFailure.PROJECT_GONE -> NewTaskFailure.PROJECT_GONE
        TaskFailure.WORKSPACE_GONE -> NewTaskFailure.WORKSPACE_GONE
        else -> null
    }

    private val isShown: Boolean get() = !closed && isOnScreen()

    /**
     * The sheet went away: a late answer opens nothing, and a press that still waits for the list sends nothing. Whatever the
     * answer to a request that is out will be, nobody is told: the task may exist, and the next press finds it.
     */
    fun close() {
        closed = true
        sending?.let { attempt.failed(CreateFailure.Lost, it) }
    }

    /**
     * True when the sheet has nothing left to do: the task exists, and the form holds nothing else. [open] shows it, and calls
     * the function it is given once the task is on screen: something may keep it from there, and until then it is in doubt.
     */
    suspend fun submit(open: (TaskRoute, onScreen: () -> Unit) -> Unit): Boolean {
        val pressed = mutableState.value
        if (!isShown || pressed.isBusy || pressed.source == TaskSourceState.UNKNOWN) return false
        // The second tap of a double one, on a button that has only just changed its meaning.
        if (!attempt.mayBegin(pressed.content, opening)) return false
        if (!isValid()) return false
        change { it.copy(failure = null) }
        val projectKey = pressed.projectKey ?: return false
        if (store.state.value.lists[projectKey]?.items == null && !hasAwaitedList(projectKey)) return false
        // The form stayed open for typing while the list was waited for.
        if (!isValid()) return false
        val content = mutableState.value.content
        val isRepeat = attempt.state.value.unanswered.isNotEmpty()
        val since = store.losses(projectKey)
        val sending = attempt.begin(content, opening) ?: return false
        this.sending = sending
        change { it.copy(submitting = true) }
        try {
            val made = try {
                withTimeoutOrNull(deadlineMs) {
                    tasks.create(signIn, store.workspaceSlug, content, sending.key, source) { mayLeave(projectKey, since, isRepeat) }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SignInChangedException) {
                return false
            } catch (error: Exception) {
                val failure = CreateFailure.of(error, keyUsed = "task.client_request_id_reused", naming = "taskKey")
                if (failure == CreateFailure.Lost) {
                    notAnswered(projectKey)
                } else {
                    if (isShown && (failure !is CreateFailure.KeyUsed || isSeen())) attempt.failed(failure, sending)
                    if (failure == CreateFailure.Refused) refused(error, projectKey, isRepeat)
                }
                return false
            }
            if (made == null) {
                notAnswered(projectKey)
                return false
            }
            // The workspace was left, or the project or the task lost meanwhile: nothing of it is stored or opened. What the
            // server says of it now is for the next press.
            if (!tasks.add(store, made, projectKey, since) || !isShown) return false
            // What was typed since is not in the task: the sheet stays with it, and says which task there is.
            val stays = mutableState.value.content != content
            attempt.made(made.key, sending, isShown = stays && isSeen(), keeper = opening)
            if (stays) return false
            open(TaskRoute(projectKey, made.key)) { attempt.shown(made.key, sending) }
            return true
        } finally {
            // Whatever was not told is in doubt; for anything else this changes nothing.
            attempt.failed(CreateFailure.Lost, sending)
            this.sending = null
            change { it.copy(submitting = false) }
        }
    }

    /** The task may be there. Nobody waits for the list or the plaque that show it. */
    private fun notAnswered(projectKey: String) {
        source?.let { tasks.plaques.doubt(it.channelId) }
        store.readList(projectKey)
    }

    /** This request made nothing. */
    private fun refused(error: Exception, projectKey: String, isRepeat: Boolean) {
        val answer = error as? HttpException
        val status = answer?.code()
        val isOfSource = source != null && answer?.peekCode() == "task.source_message_forbidden"
        // What became of the message is for its channel to say.
        if (isOfSource) tasks.plaques.doubt(source.channelId)
        val failure = when {
            error is NotSentException -> if (isBarred(isRepeat)) NewTaskFailure.SOURCE_GONE else lossFailure(store.block(projectKey)) ?: NewTaskFailure.NOT_SENT
            isOfSource -> NewTaskFailure.SOURCE_GONE
            status == null -> NewTaskFailure.OFFLINE
            // The project is closed by it, and read again: see [TaskRepository.projectRefused].
            else -> lossFailure(projectLossOf(error)) ?: NewTaskFailure.REFUSED
        }
        change { it.copy(failure = failure) }
    }

    /**
     * The button of a notice that a task exists already. True when [open] was called: the sheet has nothing left to do. A task
     * that is here opens at once. Any other is asked for itself: only its refusal says that the reader cannot read it.
     */
    suspend fun openEarlier(open: (TaskRoute) -> Unit): Boolean {
        val id = mutableState.value.takeUnless { it.isBusy }?.earlierKey
        if (!isShown || id == null) return false
        val route = TaskRoute.of(id.substringBeforeLast('-'), id)
        change { it.copy(finding = true, failure = null) }
        try {
            if (store.state.value.server(route) == null) {
                val returns = store.returns(route.projectKey)
                val asked = store.cardsAsked()
                store.begin(route.projectKey)
                withTimeoutOrNull(deadlineMs) { store.readNamed(route)?.join() }
                if (!isShown) return false
                if (store.state.value.server(route) == null) {
                    val refusal = store.state.value.cards[route.taskKey]?.failure
                    // The answer to a read from before the press says nothing. Let into the project since: the refusal may be the older news.
                    if (refusal?.isLoss == true && store.isCardRefused(route, asked) && store.returns(route.projectKey) == returns) attempt.earlierIsGone(id)
                    else change { it.copy(failure = if (store.cardFailure(route, asked) == TaskFailure.OFFLINE) NewTaskFailure.NOT_OPENED_OFFLINE else NewTaskFailure.NOT_OPENED) }
                    return false
                }
            }
            open(route)
            return true
        } finally {
            change { it.copy(finding = false) }
        }
    }

    private fun isValid(): Boolean {
        val state = mutableState.value
        val content = state.content
        val failure = when {
            isBarred(isRepeat = state.hasDoubt) -> NewTaskFailure.SOURCE_GONE
            state.projectKey == null -> NewTaskFailure.PROJECT_REQUIRED
            content.title.isEmpty() -> NewTaskFailure.TITLE_REQUIRED
            content.title.length > TITLE_MAX -> NewTaskFailure.TITLE_TOO_LONG
            content.details.length > DESCRIPTION_MAX -> NewTaskFailure.DESCRIPTION_TOO_LONG
            else -> return true
        }
        change { it.copy(failure = failure) }
        return false
    }

    /**
     * A sheet restored after the process ended, or whose project was just lost, has no list yet: the press waits for
     * it instead of being refused: a project that was lost takes no task. Only the list itself lets it: what other answers say of
     * the project is not enough. False when nothing may be sent; the state says why.
     */
    private suspend fun hasAwaitedList(projectKey: String): Boolean {
        change { it.copy(waiting = true) }
        try {
            val refused = store.state.value.lists[projectKey]?.failure?.isLoss == true
            store.begin(projectKey)
            val read = store.readList(projectKey)
            val list = withTimeoutOrNull(deadlineMs) {
                if (refused) read?.join()
                store.state.map { it.lists[projectKey] }.first { it == null || it.items != null || it.failure != null }
            }
            if (!isShown) return false
            if (list?.items != null) return true
            val failure = lossFailure(list?.failure) ?: if (list?.failure == TaskFailure.OFFLINE) NewTaskFailure.OFFLINE else NewTaskFailure.REFUSED
            change { it.copy(failure = failure) }
            return false
        } finally {
            change { it.copy(waiting = false) }
        }
    }
}
