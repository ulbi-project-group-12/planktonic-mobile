package app.mobile.projects

import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.models.ProjectUpdateRequest
import app.mobile.api.models.ProjectUpdateRequestExpected
import app.mobile.auth.SINGLE_SHOT_TIMEOUT_MS
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.auth.leaving
import app.mobile.chats.ConversationRepository
import app.mobile.di.ApplicationScope
import app.mobile.di.SingleShot
import app.mobile.realtime.UnconfirmedRows
import app.mobile.tasks.Place
import app.mobile.tasks.ProjectWord
import app.mobile.tasks.TaskAccess
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskRepository
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** One project of one workspace in one sign-in. */
data class ProjectPlace(val place: Place, val key: String)

/** A project as its own read tells it. */
data class ProjectDetails(val key: String, val texts: ProjectTexts, val canEdit: Boolean, val canReadTasks: Boolean)

/** Why there are no [ProjectPage.details] and none are on their way. */
enum class ProjectPageFailure { FAILED, NOT_FOUND, WORKSPACE_GONE }

enum class ProjectSaveFailure { OFFLINE, UNKNOWN, RATE_LIMITED, REFUSED }

/** What the person changes in a project and the server does not have, or not for certain. It outlives the screen. */
data class ProjectEdit(
    val drafts: Map<ProjectField, ProjectDraft> = emptyMap(),
    /** The texts that are out now. */
    val sending: Map<ProjectField, String> = emptyMap(),
    val problems: Map<ProjectField, ProjectTextProblem> = emptyMap(),
    val failure: ProjectSaveFailure? = null,
    /** The open question, as it was when it was asked: a yes is a yes to the text that was read. */
    val conflicts: List<ProjectConflict> = emptyList(),
    /** Saved, or nothing was changed: the screen is over. */
    val isDone: Boolean = false,
    /** The time of a 429 runs. */
    val isResting: Boolean = false,
) {
    val isSaving: Boolean get() = sending.isNotEmpty()

    /** Typed texts change no more: what is typed by then would be lost. */
    val isLocked: Boolean get() = isSaving || isDone
}

/** What the screens of a project show. Without [details] and [failure] they are waited for. */
data class ProjectPage(
    val details: ProjectDetails? = null,
    val failure: ProjectPageFailure? = null,
    val edit: ProjectEdit = ProjectEdit(),
) {
    fun textOf(field: ProjectField): String? = edit.drafts[field]?.text ?: details?.texts?.get(field)

    val canSave: Boolean get() = details?.canEdit == true && !edit.isLocked && !edit.isResting && edit.conflicts.isEmpty()
}

/**
 * The overview of a project and its edit (UL-631), in memory only, for one sign-in.
 *
 * Reads: one is out at a time. An answer counts when it was asked for after the last refusal of the project was heard ([TaskAccess]), and after the
 * last connect and the last save. What is refused, by whatever request, hides the page at once. After a connect the page stays for
 * [UnconfirmedRows.PAGE_LIMIT_MS] at most, and goes when the read fails. Without a connection a failed read hides nothing, as on the web's pages.
 *
 * Saves: only the changed texts go, with the stored texts that the person has seen ([ProjectDraft.known]). What is typed stays until it is saved or dropped.
 */
@Singleton
class ProjectPages @Inject constructor(
    private val api: SessionApi<WorkspaceApi>,
    /** Never repeated by the network stack: "never left" has to mean it. */
    @param:SingleShot private val singleShotApi: SessionApi<WorkspaceApi>,
    private val signIns: SignIns,
    @param:ApplicationScope private val scope: CoroutineScope,
    private val tasks: TaskRepository,
    private val conversations: ConversationRepository,
) : SignOutHook {
    private val lock = Any()

    private inner class Kept(val at: ProjectPlace) {
        val state = MutableStateFlow(ProjectPage())

        /** Screens that show it: during a transition the next one comes before the last one goes. */
        var screens = 0
        var reading: Job? = null

        /** One more read after the one that is out, or after the [rest]. */
        var isWanted = false
        var rest: Job? = null

        /** When the page's own newest refusal was asked for: it comes back as a word of the tasks. */
        var refusedByOwn = 0L

        val doubt = UnconfirmedRows(UnconfirmedRows.PAGE_LIMIT_MS) { isDue -> synchronized(lock) { if (isDue()) state.update { it.copy(details = null) } } }

        val access: TaskAccess get() = accessOf(at.place)
        val isOpen: Boolean get() = access.block(at.key) == null
        /** Whether an answer to what was asked at [askedAt] is newer than every refusal of the project and its workspace. */
        fun isNews(askedAt: Long): Boolean = askedAt > maxOf(access.lostAt(at.key), workspaceRefusedAt[at.place] ?: 0)
        val isCurrent: Boolean get() = kept[at] === this && signIns.current == at.place.signIn
    }

    private val kept = mutableMapOf<ProjectPlace, Kept>()

    /** Beside that of the tasks: a workspace admin sees projects whose tasks are closed to them. */
    private val accesses = mutableMapOf<Place, TaskAccess>()

    /** When the last refusal of the workspace was heard. */
    private val workspaceRefusedAt = mutableMapOf<Place, Long>()
    private val editsState = MutableStateFlow<Map<ProjectPlace, ProjectEdit>>(emptyMap())

    /** What is typed, by project, for the saved state of the screen. */
    val edits: StateFlow<Map<ProjectPlace, ProjectEdit>> = editsState.asStateFlow()

    /** The workspace was refused, or is back. */
    internal var onWorkspace: (Place, isRefused: Boolean) -> Unit = { _, _ -> }

    /** A project was refused, by whatever request. */
    internal var onLost: (Place, projectKey: String) -> Unit = { _, _ -> }

    init {
        tasks.onWord = ::hear
    }

    private fun accessOf(place: Place) = accesses.getOrPut(place) { TaskAccess(tasks::asking) }

    private fun keptOf(at: ProjectPlace) = kept.getOrPut(at) { Kept(at).also { if (!it.isOpen) it.state.value = ProjectPage(failure = failureOf(it)) } }

    private fun failureOf(one: Kept) = if (one.access.isRefused) ProjectPageFailure.WORKSPACE_GONE else ProjectPageFailure.NOT_FOUND

    fun page(at: ProjectPlace): StateFlow<ProjectPage> = synchronized(lock) { keptOf(at).state.asStateFlow() }

    // The screens

    /** A screen of the project came; it is read, whatever is here. */
    fun show(at: ProjectPlace): Unit = synchronized(lock) {
        if (signIns.current != at.place.signIn) return
        val one = keptOf(at)
        one.screens += 1
        if (one.reading == null) readLocked(one)
    }

    fun hide(at: ProjectPlace): Unit = synchronized(lock) {
        val one = kept[at] ?: return
        one.screens = maxOf(0, one.screens - 1)
    }

    /** "Try again", also during the wait of a 429. */
    fun retry(at: ProjectPlace): Unit = synchronized(lock) {
        val one = kept[at] ?: return
        one.rest?.cancel()
        one.rest = null
        // A workspace comes back with its list only.
        if (one.access.isRefused) return reload(at.place.slug)
        if (one.reading == null) readLocked(one)
    }

    // What others tell

    /** A connect, before any other read: what was missed is unknown, and the pages on screen are read again. */
    fun connected(): Unit = synchronized(lock) {
        for (one in kept.values.toList()) {
            val goes = one.doubt.connected(scope, hasRows = one.state.value.details != null, isShown = one.screens > 0)
            if (goes) one.state.update { it.copy(details = null) }
            // Also one that failed, and instead of a read from before the connect.
            readLocked(one, isNew = true)
        }
    }

    /** An event says that the reader's rights changed: in the project, or with null in the whole workspace. */
    fun changed(slug: String, projectKey: String? = null): Unit = synchronized(lock) {
        for (one in kept.values.toList()) if (one.at.place.slug == slug && (projectKey == null || one.at.key == projectKey)) readLocked(one, isNew = true)
    }

    /** See [ProjectWord]. Under the lock of the tasks. */
    private fun hear(place: Place, word: ProjectWord): Unit = synchronized(lock) {
        val access = accessOf(place)
        val here = kept.values.filter { it.at.place == place }
        when (word) {
            is ProjectWord.WorkspaceRefused -> {
                access.refuseWorkspace(word.askedAt)
                workspaceRefusedAt[place] = tasks.asking()
                here.forEach(::closeLocked)
                onWorkspace(place, true)
            }
            is ProjectWord.Lost -> {
                val one = here.firstOrNull { it.at.key == word.projectKey }
                if (one == null || one.refusedByOwn != word.askedAt) lostLocked(access, one, word.projectKey, word.askedAt)
                onLost(place, word.projectKey)
            }
            is ProjectWord.Listed -> {
                val isBack = access.admitWorkspace(word.askedAt)
                if (isBack) onWorkspace(place, false)
                for (one in here) {
                    val isListed = one.at.key in word.projectKeys
                    if (!isListed && access.block(one.at.key) == null) lostLocked(access, one, one.at.key, word.askedAt)
                    // The list names it again: only its own read can say so.
                    else if (isBack || (isListed && !one.isOpen)) readLocked(one)
                }
            }
        }
    }

    /** Refused to somebody else's request, or by an event: the page goes, and its own read says what is so. */
    private fun lostLocked(access: TaskAccess, one: Kept?, key: String, askedAt: Long) {
        val heard = access.refuse(key, TaskFailure.PROJECT_GONE, askedAt)
        if (one == null) return
        if (heard != TaskAccess.Heard.OUTDATED) closeLocked(one)
        if (heard != TaskAccess.Heard.STILL_CLOSED) readLocked(one, isNew = true)
    }

    /** Nothing of the project shows. What is typed waits, unseen. */
    private fun closeLocked(one: Kept) {
        one.doubt.settle()
        one.state.update { it.copy(details = null, failure = failureOf(one), edit = it.edit.copy(conflicts = emptyList())) }
    }

    // Reading

    /** [isNew]: what is out says nothing any more. */
    private fun readLocked(one: Kept, isNew: Boolean = false) {
        if (one.screens == 0 || !one.isCurrent || one.access.isRefused) {
            // Nobody waits for it, and a later screen asks anew.
            if (isNew) endReadLocked(one)
            return
        }
        if (one.rest?.isActive == true) {
            if (isNew) endReadLocked(one)
            one.isWanted = true
            return
        }
        if (one.reading != null && !isNew) {
            one.isWanted = true
            return
        }
        endReadLocked(one)
        if (one.state.value.details == null) one.state.update { it.copy(failure = null) }
        val askedAt = tasks.asking()
        val job = scope.launch(start = CoroutineStart.LAZY) { read(one, askedAt, coroutineContext.job) }
        one.reading = job
        job.start()
    }

    private fun endReadLocked(one: Kept) {
        one.reading?.cancel()
        one.reading = null
        one.isWanted = false
    }

    private suspend fun read(one: Kept, askedAt: Long, job: Job) = signIns.boundOr(Unit, one.at.place.signIn) {
        val answer = try {
            val project = api { projectGetByKey(one.at.place.slug, one.at.key) }
            Result.success(ProjectDetails(project.key, ProjectTexts(project.name, project.description), project.canEditProject, project.canReadTasks))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: Exception) {
            Result.failure(error)
        }
        val refusal = answer.exceptionOrNull()?.let(::ProjectRefusal)
        write {
            val isNews = synchronized(lock) {
                // A refusal counts also when another read has taken its place.
                if (refusal?.isOfPlace == true && one.isCurrent) return@synchronized refusedLocked(one, askedAt, refusal, job)
                if (one.reading !== job) return@synchronized false
                val isWanted = one.isWanted
                one.reading = null
                one.isWanted = false
                if (refusal == null) takeLocked(one, askedAt, answer.getOrThrow()) else failedLocked(one, refusal)
                if (isWanted) readLocked(one)
                false
            }
            // Outside of the lock: the tasks have their own, which comes first.
            if (isNews) tell(one.at, refusal?.isWorkspaceGone == true, askedAt)
        }
    }

    private fun takeLocked(one: Kept, askedAt: Long, details: ProjectDetails) {
        // Refused since it was asked for, by whomever: it can be the older word.
        if (!one.isNews(askedAt)) return readLocked(one)
        one.access.admit(one.at.key, askedAt)
        if (!one.isOpen) return
        one.doubt.settle()
        one.state.update { it.copy(details = details, failure = null) }
    }

    private fun failedLocked(one: Kept, refusal: ProjectRefusal) {
        refusal.waitMs?.let { wait ->
            one.rest = scope.launch {
                delay(wait)
                synchronized(lock) {
                    if (one.rest !== coroutineContext.job) return@synchronized
                    one.rest = null
                    if (one.isWanted) readLocked(one)
                }
            }
        }
        if (one.doubt.failed(isLive = true)) one.state.update { it.copy(details = null) }
        if (one.state.value.details == null) one.state.update { it.copy(failure = if (one.isOpen) ProjectPageFailure.FAILED else failureOf(one)) }
    }

    /** True when that is news for the others. */
    private fun refusedLocked(one: Kept, askedAt: Long, refusal: ProjectRefusal, job: Job?): Boolean {
        if (one.reading === job) endReadLocked(one)
        if (refusal.isWorkspaceGone) return true
        one.refusedByOwn = askedAt
        val isNews = one.isNews(askedAt)
        val heard = one.access.refuse(one.at.key, TaskFailure.PROJECT_GONE, askedAt)
        if (heard == TaskAccess.Heard.OUTDATED) {
            readLocked(one)
            return false
        }
        closeLocked(one)
        // Asked before a refusal of the workspace, which may have let the reader in again since.
        if (!isNews) readLocked(one)
        return heard == TaskAccess.Heard.CLOSED
    }

    private suspend fun tell(at: ProjectPlace, isWorkspaceGone: Boolean, askedAt: Long) {
        if (isWorkspaceGone) tasks.closeWorkspace(at.place.slug, askedAt) else tasks.projectRefused(at.place.slug, at.key, TaskFailure.PROJECT_GONE, askedAt)
    }

    // Editing

    /** The editor opens: with what was typed before, and not as the one that ended. */
    fun startEdit(at: ProjectPlace): Unit = synchronized(lock) { editLocked(keptOf(at)) { if (it.isDone) ProjectEdit(isResting = it.isResting) else it.copy(problems = emptyMap(), failure = null) } }

    fun type(at: ProjectPlace, field: ProjectField, text: String): Unit = synchronized(lock) {
        val one = kept[at] ?: return
        val page = one.state.value
        if (page.edit.isLocked || page.edit.conflicts.isNotEmpty()) return
        val known = page.edit.drafts[field]?.known ?: listOf(page.details?.texts?.get(field) ?: return)
        // What a failed save said belongs to the texts that were sent.
        editLocked(one) { it.copy(drafts = it.drafts + (field to ProjectDraft(text, known)), problems = it.problems - field, failure = null) }
    }

    /** "Cancel": what was typed goes. Not while it is being saved. */
    fun drop(at: ProjectPlace): Unit = synchronized(lock) {
        val one = kept[at] ?: return
        if (!one.state.value.edit.isSaving) editLocked(one) { ProjectEdit(isResting = it.isResting) }
    }

    fun save(at: ProjectPlace): Unit = synchronized(lock) { saveLocked(kept[at] ?: return) }

    /** "Save mine": a yes to the text that was shown. The server may have a newer one, and asks again. */
    fun keepMine(at: ProjectPlace): Unit = synchronized(lock) {
        val one = kept[at] ?: return
        val page = one.state.value
        if (page.edit.conflicts.isEmpty() || page.details == null) return
        editLocked(one) { edit ->
            val agreed = edit.conflicts.mapNotNull { conflict -> edit.drafts[conflict.field]?.let { conflict.field to it.copy(text = conflict.mine).withKnown(conflict.theirs) } }
            edit.copy(drafts = edit.drafts + agreed, conflicts = emptyList())
        }
        saveLocked(one)
    }

    /** "Keep theirs": those fields follow the stored text again. Nothing is saved. */
    fun keepTheirs(at: ProjectPlace): Unit = synchronized(lock) {
        val one = kept[at] ?: return
        if (one.state.value.details == null) return
        editLocked(one) { edit -> edit.copy(drafts = edit.drafts - edit.conflicts.map { it.field }.toSet(), conflicts = emptyList()) }
    }

    /** The question is closed without an answer: nothing is decided. */
    fun closeQuestion(at: ProjectPlace): Unit = synchronized(lock) { editLocked(kept[at] ?: return) { it.copy(conflicts = emptyList()) } }

    private fun saveLocked(one: Kept) {
        val page = one.state.value
        if (!page.canSave || !one.isCurrent || !one.isOpen) return
        val problems = ProjectField.entries.mapNotNull { field -> page.edit.drafts[field]?.let { problemOf(field, it.text) }?.let { field to it } }.toMap()
        if (problems.isNotEmpty()) return editLocked(one) { it.copy(problems = problems, failure = null) }
        val changed = page.edit.drafts.filterValues { it.isChanged }
        if (changed.isEmpty()) return editLocked(one) { ProjectEdit(isDone = true) }
        editLocked(one) { it.copy(sending = changed.mapValues { (_, draft) -> draft.sent }, problems = emptyMap(), failure = null) }
        val losses = one.access.losses(one.at.key)
        scope.launch { send(one, changed, losses) }
    }

    private suspend fun send(one: Kept, changed: Map<ProjectField, ProjectDraft>, losses: Int) = signIns.boundOr(Unit, one.at.place.signIn) {
        fun <T> of(field: ProjectField, read: (ProjectDraft) -> T): T? = changed[field]?.let(read)
        val request = ProjectUpdateRequest(
            name = of(ProjectField.NAME) { it.sent },
            description = of(ProjectField.DESCRIPTION) { it.sent },
            expected = ProjectUpdateRequestExpected(name = of(ProjectField.NAME) { it.known }, description = of(ProjectField.DESCRIPTION) { it.known }),
        )
        var askedAt = 0L
        // Not for a project that was refused since the press, also after a wait for a token.
        val mayLeave: suspend () -> Boolean = {
            synchronized(lock) { (one.isOpen && one.access.losses(one.at.key) == losses).also { if (it) askedAt = tasks.asking() } }
        }
        val answer = try {
            withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) {
                leaving(mayLeave) { singleShotApi { projectUpdate(one.at.place.slug, one.at.key, request) } }.let { Result.success(ProjectTexts(it.name, it.description)) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: Exception) {
            Result.failure(error)
        }
        val refusal = answer?.exceptionOrNull()?.let(::ProjectRefusal)
        write {
            val isNews = synchronized(lock) { if (one.isCurrent) answeredLocked(one, changed, askedAt, answer?.getOrNull(), refusal) else false }
            if (isNews) tell(one.at, refusal?.isWorkspaceGone == true, askedAt)
        }
        // The chats and the tasks name the project.
        if (answer?.isSuccess == true) reload(one.at.place.slug)
    }

    /** [saved] and [refusal] are null without an answer. True when the refusal is news for the others. */
    private fun answeredLocked(one: Kept, changed: Map<ProjectField, ProjectDraft>, askedAt: Long, saved: ProjectTexts?, refusal: ProjectRefusal?): Boolean {
        editLocked(one) { it.copy(sending = emptyMap()) }
        // An answer that is older than a refusal says nothing of what the project has now.
        val isNewest = one.isOpen && one.isNews(askedAt)
        fun remember(texts: ProjectTexts) {
            if (isNewest) one.state.update { page -> page.copy(details = page.details?.copy(texts = texts)) }
        }
        if (saved != null) {
            editLocked(one) { ProjectEdit(isDone = true, isResting = it.isResting) }
            remember(saved)
            readLocked(one, isNew = true)
            return false
        }
        if (refusal?.isWorkspaceGone == true) return true
        if (refusal != null && refusal.isOfPlace && refusal.status == 404) {
            one.refusedByOwn = askedAt
            val heard = one.access.refuse(one.at.key, TaskFailure.PROJECT_GONE, askedAt)
            if (heard != TaskAccess.Heard.OUTDATED) closeLocked(one)
            if (heard != TaskAccess.Heard.STILL_CLOSED) readLocked(one, isNew = true)
            return heard == TaskAccess.Heard.CLOSED
        }
        if (refusal != null && refusal.isOfPlace) {
            // The right is gone, and not the project.
            one.state.update { it.copy(details = it.details?.copy(canEdit = false)) }
            readLocked(one, isNew = true)
            return false
        }
        val stored = refusal?.stored
        val conflicts = if (stored != null && isNewest) conflictsOf(changed, stored) else emptyList()
        if (stored != null && conflicts.isNotEmpty()) {
            editLocked(one) { it.copy(conflicts = conflicts) }
            remember(stored)
            readLocked(one, isNew = true)
            return false
        }
        val mayBeSaved = refusal == null || refusal.mayHaveLanded
        if (mayBeSaved) editLocked(one) { edit -> edit.copy(drafts = edit.drafts + changed.mapValues { (_, draft) -> draft.withKnown(draft.sent) }) }
        if (mayBeSaved || stored != null) readLocked(one, isNew = true)
        val problems = ProjectField.entries.filter { it.name.lowercase() in refusal?.paths.orEmpty() && it in changed }.associateWith { ProjectTextProblem.REFUSED }
        val failure = when {
            problems.isNotEmpty() -> null
            refusal == null || mayBeSaved -> ProjectSaveFailure.UNKNOWN
            refusal.wasHeld -> ProjectSaveFailure.REFUSED
            refusal.neverLeft -> ProjectSaveFailure.OFFLINE
            refusal.waitMs != null -> ProjectSaveFailure.RATE_LIMITED
            else -> ProjectSaveFailure.REFUSED
        }
        editLocked(one) { it.copy(problems = problems, failure = failure, isResting = refusal?.waitMs != null) }
        refusal?.waitMs?.let { wait ->
            scope.launch {
                delay(wait)
                synchronized(lock) { if (one.isCurrent) editLocked(one) { it.copy(isResting = false) } }
            }
        }
        return false
    }

    /** What a former process had typed, unless there is something newer. Nothing is sent by itself. */
    fun restore(at: ProjectPlace, drafts: Map<ProjectField, ProjectDraft>): Unit = synchronized(lock) {
        if (signIns.current != at.place.signIn) return
        val one = keptOf(at)
        if (one.state.value.edit == ProjectEdit()) editLocked(one) { it.copy(drafts = drafts) }
    }

    private fun editLocked(one: Kept, change: (ProjectEdit) -> ProjectEdit) {
        one.state.update { it.copy(edit = change(it.edit)) }
        val edit = one.state.value.edit
        editsState.update { if (edit.drafts.isEmpty()) it - one.at else it + (one.at to edit) }
    }

    /** Whether an answer to what was asked at [askedAt] is newer than the last refusal of the workspace, and of its project [projectKey]. */
    internal fun isNews(place: Place, askedAt: Long, projectKey: String? = null): Boolean = synchronized(lock) {
        val access = accessOf(place)
        !access.isRefused && askedAt > maxOf(workspaceRefusedAt[place] ?: 0, projectKey?.let(access::lostAt) ?: 0)
    }

    /** The list of the projects, which the chats and the tasks show. */
    internal fun reload(slug: String) {
        scope.launch {
            try {
                conversations.refresh(slug)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The next read of the list makes up for it.
            }
        }
    }

    override suspend fun onSignOut(): Unit = synchronized(lock) {
        for (one in kept.values) {
            endReadLocked(one)
            one.rest?.cancel()
            one.doubt.settle()
            one.state.value = ProjectPage()
        }
        kept.clear()
        accesses.clear()
        workspaceRefusedAt.clear()
        editsState.value = emptyMap()
    }
}
