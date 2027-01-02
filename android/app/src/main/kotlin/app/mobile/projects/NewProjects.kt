package app.mobile.projects

import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.models.ProjectCreateRequest
import app.mobile.auth.SINGLE_SHOT_TIMEOUT_MS
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.di.ApplicationScope
import app.mobile.di.SingleShot
import app.mobile.realtime.RealtimeSync
import app.mobile.tasks.Place
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.hearingWorkspace
import app.mobile.tasks.namesNoWorkspace
import app.mobile.tasks.trimmedByApi
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable

enum class NewProjectField { NAME, KEY, DESCRIPTION }

enum class NewProjectFailure { OFFLINE, UNKNOWN, RATE_LIMITED, REFUSED, /** An earlier request may have made a project, and it could not be asked for. */ UNCHECKED }

/**
 * A request whose answer was lost: a project [key] may have been made, under one of the [names] sent. [wasThere]: the list had that key before the
 * first of them, so that one is somebody else's.
 */
@Serializable
data class ProjectDoubt(val key: String, val names: List<String>, val wasThere: Boolean)

data class FoundProject(val key: String, val name: String)

/** What is typed in "New project". The key follows the name until the person touches it, also to clear it. */
data class NewProjectForm(
    val name: String = "",
    val key: String = "",
    val isKeyTouched: Boolean = false,
    val description: String = "",
    val doubt: ProjectDoubt? = null,
    /** The fields whose end was lost with the last process, until they are typed in. */
    val cut: Set<NewProjectField> = emptySet(),
) {
    val isCut: Boolean get() = cut.isNotEmpty()
    val isEmpty: Boolean get() = name.isBlank() && key.isBlank() && description.isBlank() && doubt == null
}

data class NewProjectState(
    val form: NewProjectForm = NewProjectForm(),
    val isSending: Boolean = false,
    val isResting: Boolean = false,
    val problems: Map<NewProjectField, ProjectTextProblem> = emptyMap(),
    val failure: NewProjectFailure? = null,
    /** What the lost request seems to have made. */
    val found: FoundProject? = null,
    /** The server's word, null while it is not known. */
    val canCreate: Boolean? = null,
    val isWorkspaceGone: Boolean = false,
    /** The key of the project that was made: the screen, if it is still there, opens it. */
    val created: String? = null,
) {
    val isLocked: Boolean get() = isSending || created != null
    val canSubmit: Boolean get() = canCreate != false && !isWorkspaceGone && !isLocked && !isResting
}

/**
 * "New project" (UL-631), one form for each workspace of the sign-in. The route has no idempotency key, so a request goes once per press. A key is one
 * in the workspace: the same request again cannot make a second project, and one with another key can. After a lost answer the project of that key is asked
 * for. What has the name that was sent, and was not in the list before, is offered; and another key goes out only when it is known what became of the first.
 */
@Singleton
class NewProjects @Inject constructor(
    private val api: SessionApi<WorkspaceApi>,
    @param:SingleShot private val singleShotApi: SessionApi<WorkspaceApi>,
    private val signIns: SignIns,
    @param:ApplicationScope private val scope: CoroutineScope,
    private val tasks: TaskRepository,
    private val projects: ProjectRepository,
    private val pages: ProjectPages,
) : SignOutHook {
    private val lock = Any()

    private class Kept(val place: Place) {
        val state = MutableStateFlow(NewProjectState())
        var isReadingRight = false
        var isRightWanted = false

        /** Waits to read the right again after a failure. */
        var rightRetry: Job? = null
        var rightPause = RealtimeSync.FIRST_SETTLE_PAUSE_MS

        /** When the server last refused a creation: an older "may create" is over. */
        var refusedAt = 0L
    }

    private val kept = mutableMapOf<Place, Kept>()
    private val formsState = MutableStateFlow<Map<Place, NewProjectForm>>(emptyMap())

    /** What is typed, by workspace, for the saved state of the screen. */
    val forms: StateFlow<Map<Place, NewProjectForm>> = formsState.asStateFlow()

    init {
        pages.onWorkspace = ::hearWorkspace
        pages.onLost = ::hearLost
    }

    /** Under the lock of the pages, which is never taken under the one here. */
    private fun hearWorkspace(place: Place, isRefused: Boolean) {
        synchronized(lock) {
            val one = keptOf(place)
            // Nothing of the workspace is named. What is typed stays.
            one.state.update { if (isRefused) it.copy(canCreate = null, isWorkspaceGone = true, found = null, created = null) else it.copy(isWorkspaceGone = false) }
        }
        if (!isRefused) readRight(place)
    }

    /** Under the lock of the pages. Nothing of a refused project is named; what is sent next asks for it again. */
    private fun hearLost(place: Place, projectKey: String): Unit = synchronized(lock) {
        kept[place]?.state?.update { if (it.found?.key == projectKey) it.copy(found = null) else it }
    }

    private fun keptOf(place: Place) = kept.getOrPut(place) { Kept(place) }

    private fun isCurrent(one: Kept) = kept[one.place] === one && signIns.current == one.place.signIn

    fun state(place: Place): StateFlow<NewProjectState> = synchronized(lock) { keptOf(place).state.asStateFlow() }

    // The right

    /** Whether the person may create a project, by the server's own word. A failed read changes nothing, and is repeated while a screen looks at the workspace. */
    fun readRight(place: Place): Unit = synchronized(lock) {
        if (signIns.current != place.signIn) return
        val one = keptOf(place)
        one.rightRetry?.cancel()
        one.rightRetry = null
        if (one.isReadingRight) {
            one.isRightWanted = true
            return
        }
        one.isReadingRight = true
        scope.launch {
            var failure: ProjectRefusal? = null
            try {
                signIns.boundOr(Unit, place.signIn) {
                    val askedAt = tasks.asking()
                    val may = hearingWorkspace(tasks, place.slug) { api { workspaceGetBySlug(place.slug) } }.canCreateProject
                    write {
                        val isNews = pages.isNews(place, askedAt)
                        synchronized(lock) {
                            if (isNews && isCurrent(one) && askedAt > one.refusedAt) one.state.update { it.copy(canCreate = may) }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                // A refusal is told to all, and comes back through the pages.
                failure = ProjectRefusal(error)
            } finally {
                val isWanted = synchronized(lock) {
                    one.isReadingRight = false
                    if (failure == null) one.rightPause = RealtimeSync.FIRST_SETTLE_PAUSE_MS
                    val isWanted = one.isRightWanted.also { one.isRightWanted = false } && isCurrent(one)
                    if (!isWanted) failure?.let { retryRightLocked(one, it) }
                    isWanted
                }
                if (isWanted) readRight(place)
            }
        }
    }

    /** Not without a connection: the next connect reads it. Nor for a workspace that no screen looks at: it is read when one does. */
    private fun retryRightLocked(one: Kept, failure: ProjectRefusal) {
        if (!isCurrent(one) || (!failure.mayHaveLanded && failure.waitMs == null)) return
        val pause = maxOf(one.rightPause, failure.waitMs ?: 0)
        one.rightPause = minOf(one.rightPause * 2, RealtimeSync.LONGEST_SETTLE_PAUSE_MS)
        one.rightRetry = scope.launch {
            delay(pause)
            if (one.state.subscriptionCount.value > 0) readRight(one.place)
        }
    }

    // The form

    /** The form opens, with what was typed before. A project that was made while it was away is not opened now. */
    fun start(place: Place): Unit = synchronized(lock) { keptOf(place).state.update { it.copy(created = null) } }

    fun typeName(place: Place, text: String) = edit(place, NewProjectField.NAME) { form ->
        form.copy(name = text, key = if (form.isKeyTouched) form.key else ProjectKeys.suggest(text))
    }

    fun typeKey(place: Place, text: String) = edit(place, NewProjectField.KEY) { it.copy(key = text.uppercase(), isKeyTouched = true) }

    fun typeDescription(place: Place, text: String) = edit(place, NewProjectField.DESCRIPTION) { it.copy(description = text) }

    private fun edit(place: Place, field: NewProjectField, change: (NewProjectForm) -> NewProjectForm): Unit = synchronized(lock) {
        val one = kept[place] ?: return
        val former = one.state.value
        if (former.isLocked) return
        val form = change(former.form).let { it.copy(cut = it.cut - field) }
        // What was said of a key is about that one.
        val problems = former.problems - field - listOfNotNull(NewProjectField.KEY.takeIf { form.key != former.form.key }).toSet()
        show(one) { it.copy(form = form, problems = problems, failure = null) }
    }

    /** "Cancel": the text goes. Not while a request is out. */
    fun drop(place: Place): Unit = synchronized(lock) {
        val one = kept[place] ?: return
        if (!one.state.value.isSending) show(one) { NewProjectState(canCreate = it.canCreate, isWorkspaceGone = it.isWorkspaceGone, isResting = it.isResting) }
    }

    /** The screen opened [NewProjectState.created], or the person opens [NewProjectState.found]. */
    fun opened(place: Place) = drop(place)

    fun submit(place: Place): Unit = synchronized(lock) {
        val one = kept[place] ?: return
        val state = one.state.value
        if (!state.canSubmit || !isCurrent(one)) return
        val form = state.form
        val problems = buildMap {
            problemOf(ProjectField.NAME, form.name)?.let { put(NewProjectField.NAME, it) }
            if (!ProjectKeys.isValid(form.key.trimmedByApi())) put(NewProjectField.KEY, ProjectTextProblem.KEY_PATTERN)
            problemOf(ProjectField.DESCRIPTION, form.description)?.let { put(NewProjectField.DESCRIPTION, it) }
        }
        show(one) { it.copy(isSending = problems.isEmpty(), problems = problems, failure = null) }
        if (problems.isNotEmpty()) return
        scope.launch {
            signIns.boundOr(Unit, place.signIn) { send(one, form, isFoundSeen = state.found != null) }
        }
    }

    private suspend fun SignedIn.send(one: Kept, form: NewProjectForm, isFoundSeen: Boolean) {
        val place = one.place
        val (name, key, description) = listOf(form.name, form.key, form.description).map { it.trimmedByApi() }
        val former = form.doubt
        if (former != null && former.key != key && !isFoundSeen) {
            // Another key can make a second project.
            val isTold = looked(one, former) { sight ->
                when (sight) {
                    is Sight.Ours -> { state -> state.copy(found = sight.project) }
                    Sight.Unclear -> { state -> state.copy(failure = NewProjectFailure.UNCHECKED) }
                    Sight.Gone -> { state -> state }
                    Sight.NotOurs, Sight.Nothing -> null
                }
            }
            if (isTold) return
        }
        val doubt = former?.takeIf { it.key == key }?.let { it.copy(names = (it.names - name + name).takeLast(NAMES_MAX)) }
            ?: ProjectDoubt(key, listOf(name), wasThere = projects.current(place.signIn, place.slug)?.any { it.key == key } == true)
        // Before it goes out: the process may end with the request.
        write { synchronized(lock) { if (isCurrent(one)) show(one) { it.copy(form = it.form.copy(doubt = doubt), found = null) } } }
        val askedAt = tasks.asking()
        val answer = try {
            withTimeoutOrNull(SINGLE_SHOT_TIMEOUT_MS) { Result.success(singleShotApi { projectCreate(place.slug, ProjectCreateRequest(key = key, name = name, description = description)) }.key) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: Exception) {
            Result.failure(error)
        }
        val made = answer?.getOrNull()
        val refusal = answer?.exceptionOrNull()?.let(::ProjectRefusal)
        // Refused since, or still: the answer is as good as lost.
        if (made != null && answered(one, isDue = { pages.isNews(place, askedAt, made) }) { it.copy(form = NewProjectForm(), created = made) }) return pages.reload(place.slug)
        if (made != null || refusal == null || refusal.mayHaveLanded) {
            looked(one, doubt) { sight ->
                when (sight) {
                    is Sight.Ours -> { state -> state.copy(found = sight.project) }
                    // Somebody else has the key, so nothing was made of this.
                    Sight.NotOurs -> { state -> state.copy(form = state.form.copy(doubt = null), problems = mapOf(NewProjectField.KEY to ProjectTextProblem.KEY_TAKEN)) }
                    Sight.Nothing, Sight.Unclear -> { state -> state.copy(failure = NewProjectFailure.UNKNOWN) }
                    Sight.Gone -> { state -> state }
                }
            }
            return pages.reload(place.slug)
        }
        if (refusal.isWorkspaceGone) {
            // It comes back through the pages, as every refusal of a workspace.
            write { tasks.closeWorkspace(place.slug, askedAt) }
            answered(one) { it.copy(form = it.form.copy(doubt = former?.takeIf { it.key == key })) }
            return
        }
        // Nobody else can have made it under this key after a lost request of ours: it is asked who has it.
        if (refusal.isKeyTaken && former?.key == key) {
            looked(one, doubt) { sight ->
                when (sight) {
                    is Sight.Ours -> { state -> state.copy(found = sight.project) }
                    Sight.Gone -> { state -> state }
                    else -> { state -> state.copy(form = state.form.copy(doubt = doubt.takeIf { sight == Sight.Unclear }), problems = mapOf(NewProjectField.KEY to ProjectTextProblem.KEY_TAKEN)) }
                }
            }
            return
        }
        val isForbidden = refusal.isOfPlace
        answered(one) { state ->
            if (isForbidden) one.refusedAt = tasks.asking()
            val problems = when {
                refusal.isKeyTaken -> mapOf(NewProjectField.KEY to ProjectTextProblem.KEY_TAKEN)
                else -> NewProjectField.entries.filter { it.name.lowercase() in refusal.paths }.associateWith { ProjectTextProblem.REFUSED }
            }
            state.copy(
                // This request made nothing. One before it may have.
                form = state.form.copy(doubt = former?.takeIf { it.key == key }),
                problems = problems,
                canCreate = if (isForbidden) false else state.canCreate,
                isResting = refusal.waitMs != null,
                failure = when {
                    problems.isNotEmpty() || isForbidden -> null
                    refusal.neverLeft -> NewProjectFailure.OFFLINE
                    refusal.waitMs != null -> NewProjectFailure.RATE_LIMITED
                    else -> NewProjectFailure.REFUSED
                },
            )
        }
        if (isForbidden) readRight(place)
        refusal.waitMs?.let { wait ->
            scope.launch {
                delay(wait)
                synchronized(lock) { if (isCurrent(one)) one.state.update { it.copy(isResting = false) } }
            }
        }
    }

    /** What came of it, unless [isDue] says no: in one step, since every refusal is heard in a write too. Returns that word. */
    private suspend fun SignedIn.answered(one: Kept, isDue: () -> Boolean = { true }, change: (NewProjectState) -> NewProjectState): Boolean = write {
        isDue().also { if (it) synchronized(lock) { if (isCurrent(one)) show(one) { state -> change(state).copy(isSending = false) } } }
    }

    private sealed interface Sight {
        data class Ours(val project: FoundProject) : Sight
        data object NotOurs : Sight
        data object Nothing : Sight
        data object Unclear : Sight

        /** The reader is not in the workspace, and all have heard it. */
        data object Gone : Sight
    }

    /**
     * What became of the lost requests of [doubt]; whoever creates a project can read it. What was asked before a refusal of the workspace or of that
     * project says nothing. [change] tells what the form shows of it, and nothing with null: then the result is false.
     */
    private suspend fun SignedIn.looked(one: Kept, doubt: ProjectDoubt, change: (Sight) -> ((NewProjectState) -> NewProjectState)?): Boolean {
        val place = one.place
        val askedAt = tasks.asking()
        val seen = try {
            val project = hearingWorkspace(tasks, place.slug, { it.namesNoWorkspace() }) { api { projectGetByKey(place.slug, doubt.key) } }
            if (!doubt.wasThere && project.name in doubt.names) Sight.Ours(FoundProject(project.key, project.name)) else Sight.NotOurs
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: Exception) {
            val refusal = ProjectRefusal(error)
            when {
                refusal.isWorkspaceGone -> Sight.Gone
                refusal.isOfPlace && refusal.code == "project.not_found" -> Sight.Nothing
                else -> Sight.Unclear
            }
        }
        var shown: ((NewProjectState) -> NewProjectState)? = null
        return answered(one, isDue = {
            shown = change(if (seen == Sight.Gone || pages.isNews(place, askedAt, doubt.key)) seen else Sight.Unclear)
            shown != null
        }) { state -> shown?.invoke(state) ?: state }
    }

    /** What a former process had typed, unless there is something newer. */
    fun restore(place: Place, form: NewProjectForm): Unit = synchronized(lock) {
        if (signIns.current != place.signIn) return
        val one = keptOf(place)
        if (one.state.value.form.isEmpty && !one.state.value.isLocked) show(one) { it.copy(form = form) }
    }

    private fun show(one: Kept, change: (NewProjectState) -> NewProjectState) {
        one.state.update(change)
        val form = one.state.value.form
        formsState.update { if (form.isEmpty) it - one.place else it + (one.place to form) }
    }

    override suspend fun onSignOut(): Unit = synchronized(lock) {
        kept.values.forEach {
            it.rightRetry?.cancel()
            it.state.value = NewProjectState()
        }
        kept.clear()
        formsState.value = emptyMap()
    }

    private companion object {
        const val NAMES_MAX = 10
    }
}
