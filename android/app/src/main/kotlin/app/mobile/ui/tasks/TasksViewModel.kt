package app.mobile.ui.tasks

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.ConversationRepository
import app.mobile.data.Clock
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.Realtime
import app.mobile.tasks.NewTaskController
import app.mobile.tasks.NewTaskState
import app.mobile.tasks.Place
import app.mobile.tasks.Project
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.UnsavedTasks
import app.mobile.tasks.WorkspaceTasks
import app.mobile.ui.feed.SavedTexts
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.Instant
import java.time.OffsetDateTime
import java.time.ZoneOffset
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** What the Tasks tab shows. `projects` is null until the first project-list answer. */
data class TasksUiState(
    val projects: List<Project>? = null,
    val selectedProject: String? = null,
    val tasks: WorkspaceTasks = WorkspaceTasks(),
    val projectsFailed: Boolean = false,
)

/**
 * The Tasks tab of the current workspace (UL-635). Project keys are remembered per sign-in and
 * workspace in memory; a remembered one counts only while the current project list has it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class TasksViewModel @Inject constructor(
    private val workspaces: WorkspaceRepository,
    private val conversations: ConversationRepository,
    private val projects: ProjectRepository,
    private val tasks: TaskRepository,
    private val signIns: SignIns,
    realtime: Realtime,
    savedState: SavedStateHandle,
    savedTexts: SavedTexts = SavedTexts(),
    clock: Clock = Clock(System::currentTimeMillis),
) : ViewModel() {
    val connection: StateFlow<ConnectionState> = realtime.state

    /**
     * The time that deadlines are compared with: one clock for the list and the card, each minute on the minute, and at
     * once when a screen comes back. It stands still while no screen looks at it.
     */
    val now: StateFlow<OffsetDateTime> = flow {
        while (true) {
            val at = clock.now()
            emit(at)
            delay(MINUTE_MS - at % MINUTE_MS)
        }
    }.map(::instant).stateIn(viewModelScope, SharingStarted.WhileSubscribed(), instant(clock.now()))

    private fun instant(at: Long) = Instant.ofEpochMilli(at).atOffset(ZoneOffset.UTC)

    private val signIn: StateFlow<Int?> = signIns.changes
        .stateIn(viewModelScope, SharingStarted.Eagerly, signIns.current)

    private val slug: StateFlow<String?> = workspaces.current
        .map { it?.slug }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The workspace on screen. [turn] tells one stay in it from the next: leaving it threw its tasks away. */
    private data class Stay(val signIn: Int, val slug: String, val turn: Int)

    /** All of one place, so nothing of the last one is ever shown or acted on in the next. */
    private data class Shown(
        val place: Stay? = null,
        val rows: List<Project>? = null,
        val projectsFailed: Boolean = false,
        val tasks: WorkspaceTasks = WorkspaceTasks(),
    )

    private var turns = 0

    /** Whoever learns of a place finds its store made: a late answer of the old one writes nothing. */
    private val place: StateFlow<Stay?> = combine(signIn, slug) { account, workspace ->
        if (account == null || workspace == null) null else account to workspace
    }.distinctUntilChanged().map { current ->
        current?.let { (account, workspace) ->
            tasks.activate(account, workspace)
            Stay(account, workspace, ++turns)
        }
    }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Non-null once the sign-in and workspace of the card on screen are known. */
    val placeKey: StateFlow<String?> = place
        .map { it?.let { current -> "${current.signIn}/${current.slug}/${current.turn}" } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The choices of this sign-in by workspace, in memory. */
    private val pickedProjects = mutableMapOf<String, String>()
    private val pickChanges = MutableStateFlow(0)

    private val shown: StateFlow<Shown> = place
        .flatMapLatest { current ->
            if (current == null) {
                flowOf(Shown())
            } else {
                combine(
                    projects.observe(current.signIn, current.slug),
                    projects.observeFailure(current.signIn, current.slug),
                    tasks.state(current.signIn, current.slug),
                ) { rows, failed, state -> Shown(current, rows, failed, state) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.Eagerly, Shown())

    val ui: StateFlow<TasksUiState> = combine(shown, pickChanges) { current, _ ->
        TasksUiState(
            projects = current.rows ?: if (current.projectsFailed) emptyList() else null,
            selectedProject = selectedIn(current),
            tasks = current.tasks,
            projectsFailed = current.projectsFailed,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, TasksUiState())

    private fun selectedIn(current: Shown): String? {
        val rows = current.rows ?: return null
        return pickedProjects[current.place?.slug]?.takeIf { key -> rows.any { it.key == key } } ?: rows.firstOrNull()?.key
    }

    private val openedTaskState = MutableStateFlow<TaskRoute?>(null)

    /** A task to open, once: the shell opens it, then calls [consumeOpenedTask]. */
    val openedTask: StateFlow<TaskRoute?> = openedTaskState.asStateFlow()

    private val newTaskState = MutableStateFlow<NewTaskState?>(null)
    val newTask: StateFlow<NewTaskState?> = newTaskState.asStateFlow()

    private class Sheet(val key: NewTaskKey, val signIn: Int, val controller: NewTaskController, var following: Job? = null)

    private var sheet: Sheet? = null
    private val textRoom = TaskTextRoom(savedTexts)
    private val drafts = NewTaskDrafts(savedState, textRoom) { key, fits ->
        if (sheet?.key == key) newTaskState.update { it?.copy(keptInFull = fits) }
    }
    private val editTexts = TaskEditTexts(savedState, textRoom, tasks.process)

    /** The typed titles and descriptions that would not come back in full after the process ends. */
    val editsNotKept: StateFlow<Set<TaskEditTexts.Key>> = editTexts.notKept

    /** Sheets that went away while their request was out, until its answer or another sheet for the same project. */
    private val unanswered = mutableMapOf<NewTaskKey, Sheet>()

    init {
        // The saved state may outlive the sign-in that wrote it.
        drafts.keepOnly(signIns.currentId)
        editTexts.former(signIns.currentId).let { former -> signIns.current?.let { tasks.restoreTexts(it, former) } }
        viewModelScope.launch {
            combine(tasks.unsavedTexts, signIns.changes) { texts, _ -> texts }.collect { texts ->
                // The id is asked first: a sign-in that begins in between has typed nothing yet.
                val owner = signIns.currentId
                editTexts.keep(owner, texts.filterKeys { it.signIn == signIns.current }.values.flatten())
            }
        }
        viewModelScope.launch {
            place.collect { current ->
                val open = sheet
                if (open != null && (current == null || open.signIn != current.signIn || open.key.slug != current.slug)) parkNewTask()
                if (current != null) restoreNewTask(current)
            }
        }
        // Read the project of the picker whenever the place or the effective choice changes.
        viewModelScope.launch {
            combine(shown, pickChanges) { current, _ -> current.place?.let { it to selectedIn(current) } }
                .distinctUntilChanged()
                .collect { wanted ->
                    val (current, project) = wanted ?: return@collect
                    if (project != null) tasks.readList(current.slug, project)
                }
        }
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                pickedProjects.clear()
                openedTaskState.value = null
                unanswered.clear()
                closeSheet()
                drafts.keepOnly(signIns.currentId)
            }
        }
    }

    override fun onCleared() = drafts.release()

    fun pickProject(projectKey: String) {
        val current = place.value ?: return
        pick(current, projectKey.uppercase())
    }

    private fun pick(current: Stay, project: String) {
        pickedProjects[current.slug] = project
        pickChanges.value += 1
    }

    /** Pull to refresh: the project list comes through the conversation refresh; tasks are read directly. */
    fun refresh() {
        val current = place.value ?: return
        val project = shown.value.takeIf { it.place == current }?.let(::selectedIn)
        viewModelScope.launch {
            try {
                conversations.refresh(current.slug)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The project list's own failure is kept with it, and the task list has its own.
            }
        }
        if (project != null) tasks.readList(current.slug, project)
    }

    /** The one way to a task (UL-635): the shell switches to Tasks and puts its key on that back stack. */
    fun openTask(projectKey: String, taskKey: String) {
        val project = projectKey.uppercase()
        // The list under the card is the task's own project, also when the route came from outside the tab.
        place.value?.let { pick(it, project) }
        openedTaskState.value = TaskRoute.of(project, taskKey)
    }

    fun consumeOpenedTask() {
        openedTaskState.value = null
    }

    /** A card appeared on screen, or went away: realtime reads the shown one. */
    fun showCard(route: TaskRoute?) {
        val current = place.value ?: return
        // The first card of the process may be a restored one: the picker's choice is not saved, and the list beside
        // or under the card is that of its project. In a later place an old card can be on screen for a moment.
        if (route != null && current.turn == 1 && current.slug !in pickedProjects) pick(current, route.projectKey)
        tasks.show(current.slug, route)
        if (route != null) {
            tasks.readCard(current.slug, route)
            tasks.readChoices(current.slug, route.projectKey)
        }
    }

    /** What the reader changes in the tasks of [place], the one the card on screen came from (UL-637). */
    fun unsaved(place: Place?): UnsavedTasks? = place?.let(tasks::unsaved)

    fun readChoices(route: TaskRoute) {
        place.value?.let { tasks.readChoices(it.slug, route.projectKey) }
    }

    fun hideCard(route: TaskRoute) {
        val current = place.value ?: return
        tasks.hide(current.slug, route)
    }

    fun startNewTask() {
        if (sheet != null) return
        val current = place.value ?: return
        val now = shown.value.takeIf { it.place == current } ?: return
        val project = selectedIn(now) ?: return
        // Without the list a task made by this press cannot be told from an older one.
        if (now.tasks.lists[project]?.items == null) return
        val owner = signIns.currentId ?: return
        openSheet(current, NewTaskKey(owner, current.slug, project))
    }

    fun updateNewTaskTitle(value: String) = sheet?.controller?.updateTitle(value)

    fun updateNewTaskDetails(value: String) = sheet?.controller?.updateDetails(value)

    fun submitNewTask() {
        val pressed = sheet ?: return
        viewModelScope.launch {
            val done = pressed.controller.submit { route -> openTask(route.projectKey, route.taskKey) }
            if (sheet === pressed) {
                if (done) discardNewTask(pressed)
            } else if (unanswered[pressed.key] === pressed) {
                // The answer came after the sheet went away: its text is a task now, or it is known better what became of it.
                unanswered.remove(pressed.key)
                if (done) drafts.remove(pressed.key) else drafts.put(pressed.key, pressed.controller.state.value, open = false)
            }
        }
    }

    /** The user puts the text away for good, except while a request is out: what becomes of it is not known yet. */
    fun dismissNewTask() {
        val open = sheet ?: return
        if (open.controller.state.value.submitting) parkNewTask() else discardNewTask(open)
    }

    private fun openSheet(current: Stay, key: NewTaskKey) {
        unanswered.remove(key)
        val controller = NewTaskController(
            tasks,
            current.signIn,
            current.slug,
            key.projectKey,
            initialState = drafts.find(key) ?: NewTaskState(),
            currentUserId = { signIns.user.value },
        )
        val opened = Sheet(key, current.signIn, controller)
        sheet = opened
        follow(opened, controller.state.value)
        opened.following = viewModelScope.launch {
            controller.state.collect { follow(opened, it) }
        }
    }

    /** What the sheet shows is what is saved. */
    private fun follow(opened: Sheet, state: NewTaskState) {
        if (sheet === opened) newTaskState.value = state.copy(keptInFull = drafts.put(opened.key, state, open = true))
    }

    /** The sheet goes, its text stays for the next one of its project. */
    private fun parkNewTask() {
        val open = sheet ?: return
        val state = open.controller.state.value
        closeSheet()
        drafts.put(open.key, state, open = false)
        if (state.submitting) unanswered[open.key] = open
    }

    private fun discardNewTask(open: Sheet) {
        closeSheet()
        drafts.remove(open.key)
    }

    private fun closeSheet() {
        sheet?.following?.cancel()
        sheet?.controller?.close()
        sheet = null
        newTaskState.value = null
    }

    /** After the process ended the sheet comes back with its project, whose list a press needs; it sends nothing itself. */
    private fun restoreNewTask(current: Stay) {
        if (sheet != null) return
        val key = signIns.currentId?.let { drafts.openIn(it, current.slug) } ?: return
        pick(current, key.projectKey)
        openSheet(current, key)
    }

    private companion object {
        const val MINUTE_MS = 60_000L
    }
}
