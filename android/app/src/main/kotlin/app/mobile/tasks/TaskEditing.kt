package app.mobile.tasks

import app.mobile.api.apis.TasksApi
import app.mobile.auth.NotSentException
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.leaving
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

sealed interface TaskTrouble {
    /** Somebody else changed the field: the card shows theirs. */
    data object Conflict : TaskTrouble

    /** The card shows what the server had. */
    data class Failed(val failure: TaskSaveFailure) : TaskTrouble
}

/** The save of one field, for the card to show next to it. */
data class TaskEdit(
    val save: TaskFieldSave,
    internal val id: Long = 0,
    /**
     * The value is on the card and its answer is awaited. One save of a field at a time: a second one would start from
     * a card that shows an unsaved value.
     */
    val isSaving: Boolean = true,
    /** Why the value is kept and not on the card. While a retry is out, what it is a retry of. */
    val trouble: TaskTrouble? = null,
    /** Some try of this value had no answer, and nothing read since says that it was not stored. */
    val mayBeSaved: Boolean = false,
    /** The server took the task from the reader since: the answer changes nothing. */
    val refused: Boolean = false,
) {
    val value: TaskFieldValue get() = save.value
    val canRetry: Boolean
        get() = when (trouble) {
            TaskTrouble.Conflict -> true
            is TaskTrouble.Failed -> trouble.failure.canRetry
            null -> false
        }
}

/** What a picker of the card offers, by project. Null items until a read succeeded. */
data class TaskChoices<T>(val items: List<T>? = null, val failure: TaskFailure? = null)

internal typealias Edits = Map<String, Map<TaskField, TaskEdit>>

private fun Edits.put(taskKey: String, field: TaskField, value: TaskEdit?): Edits {
    val fields = get(taskKey).orEmpty().let { if (value == null) it - field else it + (field to value) }
    return if (fields.isEmpty()) this - taskKey else this + (taskKey to fields)
}

/**
 * What the reader changed in the tasks of one workspace and the server does not have, or not yet (UL-637). It belongs to
 * the sign-in, not to the store: each visit to the workspace makes a new store, and all of them share this and its
 * [lock]. So a field has one save at a time also after a switch there and back, and the answer ends the save wherever
 * the reader is. Nothing of it shows until the store on screen has read the task.
 *
 * Every save follows the web's rule ([TaskFieldSave]). A value being saved is never written into the server's copy: it
 * is laid over it for display, so a rollback only drops it.
 */
class UnsavedTasks internal constructor(
    internal val place: Place,
    private val api: SessionApi<TasksApi>,
    private val signIns: SignIns,
    private val scope: CoroutineScope,
) {
    internal val lock = Any()
    internal var edits: Edits = emptyMap()
        private set
    private val sightings = mutableMapOf<String, TaskSightings>()

    /** The one that shows the workspace now; null while another workspace is open. */
    private var store: WorkspaceTaskStore? = null
    private var lastId = 0L

    // For the store, under [lock]

    internal fun enterLocked(entered: WorkspaceTaskStore) {
        store = entered
    }

    internal fun leaveLocked(left: WorkspaceTaskStore) {
        if (store === left) store = null
    }

    /** [task], or the newer copy that another answer brought, perhaps to a store that is gone. */
    internal fun newestLocked(task: TaskItem): TaskItem {
        val seen = sightingsLocked(task.key)
        seen.note(task)
        return seen.newest ?: task
    }

    /** The server has [task]: what was kept because it was not known to be saved can turn out to be. */
    internal fun settleLocked(task: TaskItem) = changeLocked {
        val seen = sightingsLocked(task.key)
        edits[task.key]?.forEach { (field, edit) ->
            if (edit.isSaving) return@forEach
            val left = if (task.value(field).isSame(edit.value)) null else edit.copy(mayBeSaved = seen.mayHave(edit.value))
            edits = edits.put(task.key, field, left)
        }
    }

    /** The server took these tasks from the reader, and what was picked goes with them. A save that is out keeps its field locked. */
    internal fun refuseLocked(isTaken: (String) -> Boolean) = changeLocked {
        for ((key, saves) in edits.filterKeys(isTaken)) {
            for ((field, edit) in saves) edits = edits.put(key, field, if (edit.isSaving) edit.copy(refused = true) else null)
        }
    }

    private fun sightingsLocked(taskKey: String) = sightings.getOrPut(taskKey, ::TaskSightings)

    /** Every change of what is kept goes through here: the screen follows it. */
    private fun changeLocked(change: () -> Unit) {
        val before = edits
        change()
        if (before != edits) store?.showUnsavedLocked()
    }

    // For the screen

    /** The sign-in is over. */
    internal fun end() = synchronized(lock) {
        store = null
        edits = emptyMap()
        sightings.clear()
    }

    /**
     * Saves [value] over what the reader saw, [base]. When it is what they saw nothing is sent, and what failed before is
     * settled by it. False when it was not taken: the field has a save out, or the workspace is not on screen any more.
     */
    fun save(route: TaskRoute, value: TaskFieldValue, base: TaskBase): Boolean = synchronized(lock) {
        if (store == null || editLocked(route, value.field)?.isSaving == true) return false
        if (value.isSame(base.value)) changeLocked { edits = edits.put(route.taskKey, value.field, null) } else beginLocked(route, TaskFieldSave(value, base), null)
        true
    }

    /**
     * After a conflict saves mine over what is shown now, [seen]. After a failure sends the same again from the same
     * base, so that a change made meanwhile shows as a conflict.
     */
    fun retry(route: TaskRoute, field: TaskField, seen: TaskBase): Unit = synchronized(lock) {
        val edit = editLocked(route, field)
        if (store == null || edit == null || edit.isSaving || !edit.canRetry) return
        beginLocked(route, TaskFieldSave(edit.value, if (edit.trouble == TaskTrouble.Conflict) seen else edit.save.base), edit)
    }

    /** Forgets the kept value. */
    fun dismiss(route: TaskRoute, field: TaskField) = synchronized(lock) {
        if (editLocked(route, field)?.isSaving == false) changeLocked { edits = edits.put(route.taskKey, field, null) }
    }

    // Saving

    private fun editLocked(route: TaskRoute, field: TaskField) = edits[route.taskKey]?.get(field)

    private fun beginLocked(route: TaskRoute, save: TaskFieldSave, former: TaskEdit?) {
        val edit = TaskEdit(save, ++lastId, trouble = former?.trouble, mayBeSaved = former?.mayBeSaved == true)
        changeLocked { edits = edits.put(route.taskKey, save.value.field, edit) }
        scope.launch { send(route, save.value.field, edit.id) }
    }

    /** Sends until the server has the last word. Nothing is sent, and no answer is taken, under another sign-in. */
    private suspend fun send(route: TaskRoute, field: TaskField, id: Long) {
        var isRepeat = false
        try {
            do {
                val save = synchronized(lock) { editLocked(route, field)?.takeIf { it.id == id }?.save } ?: return
                val answer = signIns.bound(place.signIn) {
                    try {
                        val task = leaving({ synchronized(lock) { mayLeaveLocked(route, field, isRepeat) } }) {
                            TaskItem(api { taskUpdate(place.slug, route.projectKey, route.taskKey, save.value.request(save.version)) })
                        }
                        if (task.key == route.taskKey) Result.success(task) else throw IOException("Another task was answered")
                    } catch (over: SignInChangedException) {
                        throw over
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        Result.failure(error)
                    }
                }
                isRepeat = signIns.bound(place.signIn) { write { synchronized(lock) { takeLocked(route, field, save, answer) } } }
            } while (isRepeat)
        } catch (_: SignInChangedException) {
        }
    }

    /**
     * Asked last of all, when the request has its connection. What the reader picked goes with a task that was taken away.
     * A repeat after a conflict is not the reader's own act: it does not go out behind their back.
     */
    private fun mayLeaveLocked(route: TaskRoute, field: TaskField, isRepeat: Boolean): Boolean =
        editLocked(route, field)?.refused == false && (!isRepeat || store != null)

    /** Takes in the answer to [sent]; true when the same value has to go out at a newer version. */
    private fun takeLocked(route: TaskRoute, field: TaskField, sent: TaskFieldSave, answer: Result<TaskItem>): Boolean {
        val edit = editLocked(route, field) ?: return false
        val seen = sightingsLocked(route.taskKey)
        val error = answer.exceptionOrNull()
        val refusal = error?.let(::TaskRefusal)
        if (refusal == null || refusal.mayHaveLanded) seen.mayHaveStored(SentValue(sent.value, sent.version))
        if (edit.refused) {
            // Asked before the task was taken away: whatever it says only frees the field. What the reader sees, and what
            // they picked after the task came back, is from later reads.
            dropLocked(route, edit)
            store?.readProject(route.projectKey)
            return false
        }
        val theirs = refusal?.current?.takeIf { it.key == route.taskKey }
        when {
            theirs != null -> when (val verdict = sent.refusedBy(theirs, seen)) {
                TaskFieldSave.Verdict.Saved -> endSavedLocked(route, edit, theirs)
                is TaskFieldSave.Verdict.Again -> {
                    changeLocked { edits = edits.put(route.taskKey, field, edit.copy(save = verdict.save)) }
                    return true
                }
                TaskFieldSave.Verdict.TooOften -> endFailedLocked(route, edit, TaskTrouble.Failed(TaskSaveFailure.TASK_CHANGED), theirs)
                TaskFieldSave.Verdict.Conflict -> endFailedLocked(route, edit, TaskTrouble.Conflict, theirs)
            }
            refusal == null -> endSavedLocked(route, edit, answer.getOrThrow())
            refusal.loss != null -> endLostLocked(route, edit, refusal.loss)
            // Only a repeat was held back: its workspace was left.
            error is NotSentException -> endFailedLocked(route, edit, TaskTrouble.Failed(TaskSaveFailure.TASK_CHANGED), null)
            else -> endFailedLocked(route, edit, TaskTrouble.Failed(refusal.failure), null)
        }
        return false
    }

    private fun dropLocked(route: TaskRoute, edit: TaskEdit) = changeLocked { edits = edits.put(route.taskKey, edit.value.field, null) }

    private fun endSavedLocked(route: TaskRoute, edit: TaskEdit, task: TaskItem) {
        // First the server's copy: the old value would flash between the two. A store that has not read the task yet
        // finds the newest copy here once it has.
        store?.putLocked(newestLocked(task), route.projectKey)
        dropLocked(route, edit)
        store?.readCard(route)
    }

    /** The server does not have the task for the reader. A read made since can know better: both are asked again. */
    private fun endLostLocked(route: TaskRoute, edit: TaskEdit, loss: TaskFailure) {
        store?.lostLocked(route, loss)
        refuseLocked { if (loss == TaskFailure.TASK_GONE) it == route.taskKey else it.startsWith("${route.projectKey}-") }
        dropLocked(route, edit)
        store?.readProject(route.projectKey)
    }

    /** The value goes off the card and is kept with [trouble], also while another workspace is shown. */
    private fun endFailedLocked(route: TaskRoute, edit: TaskEdit, trouble: TaskTrouble, task: TaskItem?) {
        if (task != null) store?.putLocked(newestLocked(task), route.projectKey)
        changeLocked {
            val kept = edit.copy(isSaving = false, trouble = trouble, mayBeSaved = sightingsLocked(route.taskKey).mayHave(edit.value))
            edits = edits.put(route.taskKey, edit.value.field, kept)
        }
        store?.server(route)?.let(::settleLocked)
        when (trouble) {
            // Nothing was changed: the reconnect reads the card, and a read would only add to too many requests.
            TaskTrouble.Failed(TaskSaveFailure.OFFLINE), TaskTrouble.Failed(TaskSaveFailure.TOO_MANY) -> return
            TaskTrouble.Failed(TaskSaveFailure.NOT_A_MEMBER) -> store?.readPeople(route.projectKey)
            TaskTrouble.Failed(TaskSaveFailure.NO_SUCH_COLUMN) -> store?.readColumns(route.projectKey)
            else -> Unit
        }
        // The answer can be older than the card in what has no version (files, checklist), and a lost answer tells nothing.
        store?.readCard(route)
    }
}
