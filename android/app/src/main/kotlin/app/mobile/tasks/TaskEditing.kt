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

enum class TaskDraftProblem { TITLE_REQUIRED, TITLE_TOO_LONG, DESCRIPTION_TOO_LONG }

/** The title or the description while it is typed (UL-1048). It outlives the card's screen, a refusal and the process. */
data class TaskDraft(
    val field: TaskField,
    val text: String,
    /** What the reader saw when the editor opened. */
    val base: TaskBase,
    /** Told after a try to save, not while the first words are typed. */
    val problem: TaskDraftProblem? = null,
    /** It was put here after a refusal or by a new process, and not typed in since: a read can show that it was saved. */
    val isPutBack: Boolean = false,
    /** The end of the text was lost with the last process. */
    val cut: Boolean = false,
) {
    private val isSame: Boolean get() = text.trimmedByApi() == base.value.typed.orEmpty().trimmedByApi()

    /** What Save sends; the base itself, spaces and all, when nothing was changed. */
    val value: TaskFieldValue get() = if (isSame) base.value else TaskFieldValue.typed(this.field, text.trimmedByApi())

    /** Whether closing the editor would lose something. */
    val isChanged: Boolean get() = cut || !isSame

    internal fun check(): TaskDraftProblem? {
        val length = text.trimmedByApi().length
        return when {
            field == TaskField.DESCRIPTION -> TaskDraftProblem.DESCRIPTION_TOO_LONG.takeIf { length > NewTaskController.DESCRIPTION_MAX }
            length == 0 -> TaskDraftProblem.TITLE_REQUIRED
            else -> TaskDraftProblem.TITLE_TOO_LONG.takeIf { length > NewTaskController.TITLE_MAX }
        }
    }
}

/** `trim()` of the contracts, which is JavaScript's: it takes a byte order mark too, and leaves four control characters. */
internal fun String.trimmedByApi(): String = trim { (it.isWhitespace() && it !in '\u001C'..'\u001F') || it == '\uFEFF' }

/** What a picker of the card offers, by project. Null items until a read succeeded. */
data class TaskChoices<T>(val items: List<T>? = null, val failure: TaskFailure? = null)

/** A typed text that the server does not have, or not for certain. */
data class UnsavedText(
    val slug: String,
    val taskKey: String,
    val field: TaskField,
    val text: String,
    val base: TaskBase,
    val cut: Boolean = false,
)

internal typealias Edits = Map<String, Map<TaskField, TaskEdit>>
internal typealias Drafts = Map<String, Map<TaskField, TaskDraft>>

private fun <V> Map<String, Map<TaskField, V>>.put(taskKey: String, field: TaskField, value: V?): Map<String, Map<TaskField, V>> {
    val fields = get(taskKey).orEmpty().let { if (value == null) it - field else it + (field to value) }
    return if (fields.isEmpty()) this - taskKey else this + (taskKey to fields)
}

/** What an answer, or an event, says of the reader's place in a workspace and its projects, for whoever shows something of them beside the tasks (UL-631). */
internal sealed interface ProjectWord {
    data class WorkspaceRefused(val askedAt: Long) : ProjectWord
    data class Lost(val projectKey: String, val askedAt: Long) : ProjectWord

    /** All projects that the reader sees, with those they are not in. */
    data class Listed(val projectKeys: Set<String>, val askedAt: Long) : ProjectWord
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
    private val plaques: TaskPlaques,
    private val onAccess: () -> Unit,
    private val closeWorkspace: suspend (askedAt: Long) -> Unit,
    private val onWord: (ProjectWord) -> Unit,
    private val onTexts: (List<UnsavedText>) -> Unit,
) {
    internal val lock = Any()
    internal var edits: Edits = emptyMap()
        private set
    internal var drafts: Drafts = emptyMap()
        private set
    private val sightings = mutableMapOf<String, TaskSightings>()

    /** Whether the reader is let in, by all answers of the sign-in: also of a workspace that is not on screen. */
    internal val access = TaskAccess { plaques.asking() }

    /** When the newest list of the projects was asked for that was taken in. */
    private var listedAt = 0L

    /** The one that shows the workspace now; null while another workspace is open. */
    private var store: WorkspaceTaskStore? = null
    private var lastId = 0L

    // For the store, under [lock]

    internal fun enterLocked(entered: WorkspaceTaskStore) {
        store = entered
    }

    /** The card may not have said that it closed. */
    internal fun leaveLocked(left: WorkspaceTaskStore) {
        if (store !== left) return
        store = null
        drafts.keys.forEach(::closeUntouchedLocked)
    }

    /** [task], or the newer copy that another answer brought, perhaps to a store that is gone. */
    internal fun newestLocked(task: TaskItem): TaskItem {
        val seen = sightingsLocked(task.key)
        seen.note(task)
        return seen.newest ?: task
    }

    /** An editor in which nothing was typed closes with its card. */
    internal fun closeUntouchedLocked(taskKey: String) = changeLocked {
        drafts[taskKey]?.forEach { (field, draft) -> if (!draft.isChanged) drafts = drafts.put(taskKey, field, null) }
    }

    /** The server has [task]: what was kept because it was not known to be saved can turn out to be. */
    internal fun settleLocked(task: TaskItem) = changeLocked {
        val seen = sightingsLocked(task.key)
        edits[task.key]?.forEach { (field, edit) ->
            if (edit.isSaving) return@forEach
            val left = if (task.value(field).isSame(edit.value)) null else edit.copy(mayBeSaved = seen.mayHave(edit.value))
            edits = edits.put(task.key, field, left)
        }
        drafts[task.key]?.forEach { (field, draft) ->
            if (draft.isPutBack && !draft.cut && task.value(field).isSame(draft.value)) drafts = drafts.put(task.key, field, null)
        }
    }

    /**
     * The server took these tasks from the reader, and what was picked goes with them. What was typed is the reader's own:
     * it waits as a draft, unseen until the task can be read again. A save that is out keeps its field locked.
     */
    internal fun refuseLocked(kept: TaskEdit? = null, isTaken: (String) -> Boolean) = changeLocked {
        for (key in drafts.keys.filter(isTaken)) closeUntouchedLocked(key)
        for ((key, saves) in edits.filterKeys(isTaken)) {
            for ((field, edit) in saves) {
                if (edit.id == kept?.id) continue
                if (!edit.refused) keepTextLocked(key, edit)
                edits = edits.put(key, field, if (edit.isSaving) edit.copy(refused = true) else null)
            }
        }
    }

    // What was refused, by whatever request, under [lock]

    /** See [TaskRepository.workspaceRefused]. */
    internal fun workspaceRefusedLocked(askedAt: Long, by: TaskRead? = null): TaskAccess.Heard {
        val heard = access.refuseWorkspace(askedAt)
        onWord(ProjectWord.WorkspaceRefused(askedAt))
        plaques.loseAll(place.slug)
        refuseLocked { true }
        store?.workspaceHeardLocked(heard, by)
        return heard
    }

    /**
     * See [TaskRepository.projectRefused]. [by]: the read that was refused. [isSaid]: the reader is told why at once, else
     * only when the reads that follow do not let them in. [kept]: a value whose save was refused stays with its reason.
     * [plaquesKnow]: they were told of the list that lacks the project, and a page asked for later than it knows better.
     */
    internal fun projectRefusedLocked(
        projectKey: String,
        loss: TaskFailure,
        askedAt: Long,
        by: TaskRead? = null,
        isSaid: Boolean = true,
        listsFollow: Boolean = false,
        kept: TaskEdit? = null,
        plaquesKnow: Boolean = false,
    ): TaskAccess.Heard {
        val heard = access.refuse(projectKey, loss, askedAt)
        // Only members read tasks, and a workspace admin sees the project without them.
        if (loss == TaskFailure.PROJECT_GONE) onWord(ProjectWord.Lost(projectKey, askedAt))
        if (heard != TaskAccess.Heard.OUTDATED) {
            if (!plaquesKnow) plaques.lose(place.slug, projectKey)
            refuseLocked(kept) { it.startsWith("$projectKey-") }
        }
        inside -= projectKey
        outside += projectKey
        onAccess()
        store?.projectHeardLocked(projectKey, heard, loss, by, isSaid, listsFollow)
        return heard
    }

    /** See [TaskRepository.projectRemoved]. The event names no reason, so the reads of now say it. */
    internal fun projectRemovedLocked(projectKey: String) {
        store?.begin(projectKey)
        projectRefusedLocked(projectKey, TaskFailure.PROJECT_GONE, plaques.asking(), isSaid = false, listsFollow = true)
    }

    /** An answer about the tasks of the project that was asked for at [askedAt]: the reader is in it, and in the workspace. */
    internal fun admitLocked(projectKey: String, askedAt: Long) {
        val isWorkspaceBack = access.admitWorkspace(askedAt)
        val isBack = access.admit(projectKey, askedAt)
        if (isWorkspaceBack) plaques.regain(place.slug)
        if (isWorkspaceBack || isBack) store?.openedLocked(if (isWorkspaceBack) null else setOf(projectKey))
        enterLocked(setOf(projectKey))
    }

    /** "My work" (UL-661), asked for at [askedAt], has tasks of these projects: the server names only those the reader is in. */
    internal fun admitMineLocked(projectKeys: Set<String>, askedAt: Long) {
        val isWorkspaceBack = access.admitWorkspace(askedAt)
        val opened = projectKeys.filterTo(mutableSetOf()) { access.admit(it, askedAt) }
        if (isWorkspaceBack) plaques.regain(place.slug)
        if (isWorkspaceBack || opened.isNotEmpty()) store?.openedLocked(if (isWorkspaceBack) null else opened, by = TaskRead.MineRead)
        enterLocked(projectKeys)
    }

    /** The projects that an answer let the reader into since they were last lost, and those that were lost and have not let them in since. */
    private val inside = mutableSetOf<String>()
    private val outside = mutableSetOf<String>()

    /** See [TaskRepository.returnsOf]. */
    internal var returns = 0L
        private set

    /** An answer let the reader into [projectKeys]. With [isNews] a project that nobody knew of counts as one that came back. */
    private fun enterLocked(projectKeys: Set<String>, isNews: Boolean = false) {
        val entered = projectKeys.filter { it !in inside && access.block(it) == null }
        inside += entered
        if (entered.none { isNews || it in outside }) return
        outside -= entered.toSet()
        returns += 1
        onAccess()
    }

    /** The projects the reader is in, by the last list of them, which was heard at [listHeardAt]. */
    private var joinedOfList = emptySet<String>()
    private var listHeardAt = 0L

    /** When the last list that lacked a project was heard, of those that the newest one has. */
    private val missedAt = mutableMapOf<String, Long>()

    /**
     * See [TaskRepository.lostAt]. A list that lacks a project closes only what is known here ([listedLocked]): an answer that was on its way then and
     * names the project for the first time says no more than one from before a refusal.
     */
    internal fun lostAtLocked(projectKey: String?): Long = maxOf(access.lostAt(projectKey), if (projectKey in joinedOfList) missedAt[projectKey] ?: 0 else listHeardAt)

    /** See [TaskRepository.keepProjects]. */
    internal fun listedLocked(listed: Set<String>, joined: Set<String>, askedAt: Long) {
        if (askedAt < listedAt) return
        listedAt = askedAt
        // One that is back: what was asked for before it was missed says nothing of it all the same.
        for (projectKey in joined - joinedOfList) missedAt[projectKey] = listHeardAt
        val isFirst = listHeardAt == 0L
        joinedOfList = joined
        listHeardAt = plaques.asking()
        val isWorkspaceBack = access.admitWorkspace(askedAt)
        if (isWorkspaceBack) plaques.regain(place.slug)
        // Kept from an earlier visit to the workspace, and not read since, too.
        val held = store?.heldLocked().orEmpty() + (edits.keys + drafts.keys).map { it.substringBefore('-') }
        for (projectKey in held + access.open() - joined) {
            val loss = if (projectKey in listed) TaskFailure.FORBIDDEN else TaskFailure.PROJECT_GONE
            projectRefusedLocked(projectKey, loss, askedAt, isSaid = false, listsFollow = true, plaquesKnow = projectKey !in listed && projectKey !in held)
        }
        val opened = joined.filterTo(mutableSetOf()) { access.admit(it, askedAt) }
        store?.openedLocked(if (isWorkspaceBack) null else opened, listed = joined)
        enterLocked(joined, isNews = !isFirst)
        onAccess()
        // Last: what the list lacks was told one by one.
        onWord(ProjectWord.Listed(listed, askedAt))
    }

    /** A draft that is there already began with this text, or is newer. */
    private fun keepTextLocked(taskKey: String, edit: TaskEdit) {
        val text = edit.value.typed ?: return
        if (drafts[taskKey]?.get(edit.value.field) != null) return
        drafts = drafts.put(taskKey, edit.value.field, TaskDraft(edit.value.field, text, edit.save.base, isPutBack = true))
    }

    private fun sightingsLocked(taskKey: String) = sightings.getOrPut(taskKey, ::TaskSightings)

    /** Every change of what is kept goes through here: the screen and the saved state follow it. */
    private fun changeLocked(change: () -> Unit) {
        val before = edits to drafts
        change()
        if (before == edits to drafts) return
        store?.showUnsavedLocked()
        onTexts(textsLocked())
    }

    private fun textsLocked(): List<UnsavedText> = (edits.keys + drafts.keys).flatMap { key ->
        listOf(TaskField.TITLE, TaskField.DESCRIPTION).mapNotNull { field ->
            val edit = edits[key]?.get(field)
            // The text of a refused save is in its draft, unless the reader dropped it there.
            val draft = drafts[key]?.get(field)?.takeIf { it.isChanged }
                ?: edit?.takeIf { !it.refused }?.let { TaskDraft(field, it.value.typed.orEmpty(), it.save.base) }
                ?: return@mapNotNull null
            UnsavedText(place.slug, key, field, draft.text, draft.base, draft.cut)
        }
    }

    // For the screen

    /** The sign-in is over. */
    internal fun end() = synchronized(lock) {
        store = null
        edits = emptyMap()
        drafts = emptyMap()
        sightings.clear()
    }

    /** A text of the former process. Nothing is sent by itself. */
    internal fun restore(saved: UnsavedText) = synchronized(lock) {
        changeLocked {
            drafts = drafts.put(saved.taskKey, saved.field, TaskDraft(saved.field, saved.text, saved.base.copy(isRestored = true), isPutBack = true, cut = saved.cut))
        }
    }

    /**
     * Saves [value] over what the reader saw, [base]. When it is what they saw nothing is sent, and what failed before is
     * settled by it. False when it was not taken: the field has a save out, or the store on screen does not have the task,
     * as after a refusal that the card has not followed yet.
     */
    fun save(route: TaskRoute, value: TaskFieldValue, base: TaskBase): Boolean = synchronized(lock) {
        if (store?.server(route) == null || editLocked(route, value.field)?.isSaving == true) return false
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

    /**
     * Opens the editor of the title or the description, on the kept text after a failure. The failure itself stays until
     * something is saved, so Cancel brings it back.
     */
    fun beginTyping(route: TaskRoute, field: TaskField, seen: TaskBase): Unit = synchronized(lock) {
        val edit = editLocked(route, field)
        val text = (edit?.value ?: seen.value).typed
        if (store == null || edit?.isSaving == true || text == null || drafts[route.taskKey]?.get(field) != null) return
        changeLocked { drafts = drafts.put(route.taskKey, field, TaskDraft(field, text, seen)) }
    }

    fun type(route: TaskRoute, field: TaskField, text: String): Unit = synchronized(lock) {
        val draft = drafts[route.taskKey]?.get(field) ?: return
        changeLocked { drafts = drafts.put(route.taskKey, field, draft.copy(text = text, problem = null, isPutBack = false, cut = false)) }
    }

    fun cancelTyping(route: TaskRoute, field: TaskField) = synchronized(lock) {
        changeLocked { drafts = drafts.put(route.taskKey, field, null) }
    }

    /** Saves the typed text. One that cannot be saved stays in its editor. */
    fun saveTyped(route: TaskRoute, field: TaskField): Unit = synchronized(lock) {
        val draft = drafts[route.taskKey]?.get(field) ?: return
        val problem = draft.check()
        changeLocked {
            when {
                problem != null -> drafts = drafts.put(route.taskKey, field, draft.copy(problem = problem))
                save(route, draft.value, draft.base) -> drafts = drafts.put(route.taskKey, field, null)
            }
        }
    }

    // Saving

    private fun editLocked(route: TaskRoute, field: TaskField) = edits[route.taskKey]?.get(field)

    private fun beginLocked(route: TaskRoute, save: TaskFieldSave, former: TaskEdit?) {
        store?.begin(route.projectKey)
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
                var askedAt = 0L
                val answer = signIns.bound(place.signIn) {
                    try {
                        val task = leaving({ synchronized(lock) { mayLeaveLocked(route, field, isRepeat).also { if (it) askedAt = plaques.asking() } } }) {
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
                isRepeat = signIns.bound(place.signIn) { write {
                        // First: the body of the answer can be read once.
                        val isWorkspaceGone = answer.exceptionOrNull()?.namesNoWorkspace() == true
                        synchronized(lock) { takeLocked(route, field, save, answer, askedAt) }.also { if (isWorkspaceGone) closeWorkspace(askedAt) }
                    }
                }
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
    private fun takeLocked(route: TaskRoute, field: TaskField, sent: TaskFieldSave, answer: Result<TaskItem>, askedAt: Long): Boolean {
        val error = answer.exceptionOrNull()
        val refusal = error?.let(::TaskRefusal)
        plaques.learn(place.slug, listOfNotNull(answer.getOrNull(), refusal?.current?.takeIf { it.key == route.taskKey }), askedAt)
        val edit = editLocked(route, field) ?: return false
        val loss = refusal?.loss
        val seen = sightingsLocked(route.taskKey)
        if (refusal == null || refusal.mayHaveLanded) seen.mayHaveStored(SentValue(sent.value, sent.version))
        if (edit.refused) {
            // Asked before the task was taken away: whatever it says only frees the field. What the reader sees, and what
            // they picked after the task came back, is from later reads.
            dropLocked(route, edit)
            // But the reader is out of the project all the same, as of when this was heard.
            if (loss == null || loss == TaskFailure.TASK_GONE) store?.readProject(route.projectKey) else projectRefusedLocked(route.projectKey, loss, askedAt)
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
            loss == TaskFailure.TASK_GONE -> endLostLocked(route, edit)
            loss == TaskFailure.PROJECT_GONE -> {
                // It goes also when the reader was let in since: the server did not take it. What was typed stays.
                changeLocked { keepTextLocked(route.taskKey, edit) }
                dropLocked(route, edit)
                projectRefusedLocked(route.projectKey, loss, askedAt)
            }
            loss == TaskFailure.FORBIDDEN -> {
                val kept = edit.copy(isSaving = false, trouble = TaskTrouble.Failed(refusal.failure), mayBeSaved = seen.mayHave(edit.value))
                changeLocked { edits = edits.put(route.taskKey, field, kept) }
                projectRefusedLocked(route.projectKey, loss, askedAt, kept = kept)
            }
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
        store?.readShownMine()
    }

    /** The server does not have the task for the reader. A read made since can know better: both are asked again. */
    private fun endLostLocked(route: TaskRoute, edit: TaskEdit) {
        // Also while another workspace is open.
        plaques.lose(place.slug, route.taskKey)
        store?.taskLostLocked(route)
        refuseLocked { it == route.taskKey }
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
