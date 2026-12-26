package app.mobile.ui.tasks

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.ConversationRepository
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.Realtime
import app.mobile.tasks.NewTaskController
import app.mobile.tasks.NewTaskState
import app.mobile.tasks.Project
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.WorkspaceTasks
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** What the Tasks tab shows. `projects` is null until the first project-list answer. */
data class TasksUiState(
    val projects: List<Project>? = null,
    val selectedProject: String? = null,
    val tasks: WorkspaceTasks = WorkspaceTasks(),
    val projectsFailed: Boolean = false,
)

@Serializable
private data class SavedNewTask(
    val owner: String,
    val slug: String,
    val projectKey: String,
    val title: String,
    val details: String,
    val submitting: Boolean,
    val open: Boolean,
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
    private val savedState: SavedStateHandle,
) : ViewModel() {
    val connection: StateFlow<ConnectionState> = realtime.state

    companion object {
        const val SAVED_NEW_TASK = "tasks.newTask"
    }

    private val signIn: StateFlow<Int?> = signIns.changes
        .stateIn(viewModelScope, SharingStarted.Eagerly, signIns.current)

    private val slug: StateFlow<String?> = workspaces.current
        .map { it?.slug }
        .distinctUntilChanged()
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private data class Place(val signIn: Int, val slug: String)
    private data class PlacedProjects(val place: Place?, val rows: List<Project>?, val failed: Boolean)
    private data class PlacedTasks(val place: Place?, val tasks: WorkspaceTasks)
    private data class NewTaskKey(val owner: String?, val signIn: Int, val slug: String, val projectKey: String)

    private val place: StateFlow<Place?> = combine(signIn, slug) { account, workspace ->
        if (account == null || workspace == null) null else Place(account, workspace)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Non-null once the sign-in and workspace of the card on screen are known. */
    val placeKey: StateFlow<String?> = place
        .map { it?.let { current -> "${current.signIn}/${current.slug}" } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The workspace-local choices of this sign-in, in memory. */
    private val pickedProjects = mutableMapOf<Place, String>()
    private val pickChanges = MutableStateFlow(0)

    private val projectRows: StateFlow<PlacedProjects> = place
        .flatMapLatest { current ->
            if (current == null) {
                flowOf(PlacedProjects(null, null, false))
            } else {
                combine(projects.observe(current.signIn, current.slug), projects.observeFailure(current.signIn, current.slug)) { rows, failed ->
                    PlacedProjects(current, rows, failed)
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlacedProjects(null, null, false))

    private val taskState: StateFlow<PlacedTasks> = place
        .flatMapLatest { current ->
            if (current == null) {
                flowOf(PlacedTasks(null, WorkspaceTasks()))
            } else {
                tasks.state(current.signIn, current.slug).map { PlacedTasks(current, it) }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), PlacedTasks(null, WorkspaceTasks()))

    val ui: StateFlow<TasksUiState> = combine(place, projectRows, taskState, pickChanges) { current, placedRows, placedTasks, _ ->
        val rows = placedRows.takeIf { it.place == current }?.rows
        val failed = placedRows.takeIf { it.place == current }?.failed == true
        val shownRows = rows ?: if (failed) emptyList() else null
        val picked = current?.let { pickedProjects[it] }?.takeIf { key -> rows?.any { it.key == key } == true }
        TasksUiState(
            projects = shownRows,
            selectedProject = picked ?: rows?.firstOrNull()?.key,
            tasks = placedTasks.takeIf { it.place == current }?.tasks ?: WorkspaceTasks(),
            projectsFailed = failed,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TasksUiState())

    private val openedTaskState = MutableStateFlow<TaskRoute?>(null)

    /** A task to open, once: the shell opens it, then calls [consumeOpenedTask]. */
    val openedTask: StateFlow<TaskRoute?> = openedTaskState.asStateFlow()

    private val newTaskState = MutableStateFlow<NewTaskState?>(null)
    val newTask: StateFlow<NewTaskState?> = newTaskState.asStateFlow()
    private var newTaskController: NewTaskController? = null
    private var newTaskKey: NewTaskKey? = null
    private var newTaskJob: Job? = null

    init {
        // A workspace switch retires the old place at once: a late answer of it writes nothing.
        viewModelScope.launch {
            place.collectLatest { current ->
                closeSheetWhenItsPlaceIsGone(current)
                if (current != null) {
                    tasks.activate(current.signIn, current.slug)
                    restoreNewTask(current)
                }
            }
        }
        // Read the project of the picker whenever the place or the effective choice changes.
        viewModelScope.launch {
            combine(place.filterNotNull(), projectRows, taskState, pickChanges) { current, placedRows, placedTasks, _ ->
                val rows = placedRows.takeIf { it.place == current }?.rows
                if (rows == null || placedTasks.place != current) {
                    null
                } else {
                    val picked = pickedProjects[current]?.takeIf { key -> rows.any { it.key == key } }
                    current to (picked ?: rows.firstOrNull()?.key)
                }
            }
                .filterNotNull()
                .distinctUntilChanged()
                .collectLatest { (current, project) ->
                    if (project != null) tasks.readList(current.slug, project)
                }
        }
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                pickedProjects.clear()
                openedTaskState.value = null
                closeNewTask(clearSaved = true)
            }
        }
    }

    fun pickProject(projectKey: String) {
        val current = place.value ?: return
        pickedProjects[current] = projectKey.uppercase()
        pickChanges.value += 1
    }

    /** Pull to refresh: the project list comes through the conversation refresh; tasks are read directly. */
    fun refresh() {
        val current = place.value ?: return
        val project = ui.value.selectedProject
        viewModelScope.launch {
            try {
                conversations.refresh(current.slug)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The task list's own failure is the one the screen shows; the project rows stay as they are.
            }
        }
        if (project != null) tasks.readList(current.slug, project)
    }

    /** The one way to a task (UL-635): the shell switches to Tasks and puts its key on that back stack. */
    fun openTask(projectKey: String, taskKey: String) {
        val project = projectKey.uppercase()
        // The list under the card is the task's own project, also when the route came from outside the tab.
        place.value?.let {
            pickedProjects[it] = project
            pickChanges.value += 1
        }
        openedTaskState.value = TaskRoute.of(project, taskKey)
    }

    fun consumeOpenedTask() {
        openedTaskState.value = null
    }

    /** A card appeared on screen, or went away: realtime reads the shown one. */
    fun showCard(route: TaskRoute?) {
        val current = place.value ?: return
        tasks.show(current.slug, route)
        if (route != null) tasks.readCard(current.slug, route)
    }

    fun hideCard(route: TaskRoute) {
        val current = place.value ?: return
        tasks.hide(current.slug, route)
    }

    fun startNewTask() {
        val current = place.value ?: return
        val project = ui.value.selectedProject ?: return
        // Without the list a task made by this press cannot be told from an older one.
        if (ui.value.tasks.lists[project]?.items == null) return
        val restored = savedNewTask()?.takeIf {
            it.owner == signIns.currentId && it.slug == current.slug && it.projectKey == project
        }?.let(::restoredState)
        openNewTask(current, project, restored ?: NewTaskState())
    }

    fun updateNewTaskTitle(value: String) = newTaskController?.updateTitle(value)

    fun updateNewTaskDetails(value: String) = newTaskController?.updateDetails(value)

    fun submitNewTask() {
        val controller = newTaskController ?: return
        viewModelScope.launch {
            if (controller.submit { route -> openTask(route.projectKey, route.taskKey) } && newTaskController === controller) {
                closeNewTask(clearSaved = true)
            }
        }
    }

    fun dismissNewTask() {
        closeNewTask(clearSaved = true)
    }

    private fun openNewTask(current: Place, project: String, initial: NewTaskState) {
        closeNewTask(clearSaved = false)
        val controller = NewTaskController(
            tasks,
            current.signIn,
            current.slug,
            project,
            initialState = initial,
            currentUserId = { signIns.user.value },
        )
        newTaskKey = NewTaskKey(signIns.currentId, current.signIn, current.slug, project)
        newTaskController = controller
        newTaskState.value = controller.state.value
        writeSavedNewTask(open = true)
        newTaskJob = viewModelScope.launch {
            controller.state.collect {
                if (newTaskController === controller) {
                    newTaskState.value = it
                    writeSavedNewTask(open = true)
                }
            }
        }
    }

    private fun closeSheetWhenItsPlaceIsGone(current: Place?) {
        val key = newTaskKey ?: return
        val same = current != null && key.signIn == current.signIn && key.slug == current.slug && key.owner == signIns.currentId
        if (!same) {
            writeSavedNewTask(open = false)
            closeNewTask(clearSaved = false)
        }
    }

    private fun restoreNewTask(current: Place) {
        if (newTaskController != null) return
        val saved = savedNewTask() ?: return
        if (saved.owner != signIns.currentId) {
            savedState.remove<String>(SAVED_NEW_TASK)
            return
        }
        if (!saved.open || saved.slug != current.slug) return
        openNewTask(current, saved.projectKey, restoredState(saved))
    }

    private fun restoredState(saved: SavedNewTask) = NewTaskState(
        title = saved.title,
        details = saved.details,
        submitting = false,
        failure = if (saved.submitting) app.mobile.tasks.NewTaskFailure.MAY_HAVE_BEEN_CREATED else null,
    )

    private fun savedNewTask(): SavedNewTask? = savedState.get<String>(SAVED_NEW_TASK)?.let {
        try {
            Json.decodeFromString(SavedNewTask.serializer(), it)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun writeSavedNewTask(open: Boolean) {
        val key = newTaskKey ?: return
        val owner = key.owner ?: return
        val state = newTaskController?.state?.value ?: return
        savedState[SAVED_NEW_TASK] = Json.encodeToString(
            SavedNewTask.serializer(),
            SavedNewTask(owner, key.slug, key.projectKey, state.title, state.details, state.submitting, open),
        )
    }

    private fun closeNewTask(clearSaved: Boolean) {
        newTaskJob?.cancel()
        newTaskJob = null
        newTaskController?.close()
        newTaskController = null
        newTaskKey = null
        newTaskState.value = null
        if (clearSaved) savedState.remove<String>(SAVED_NEW_TASK)
    }
}
