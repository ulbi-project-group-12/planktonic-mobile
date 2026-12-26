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

/** What the Tasks tab shows. `projects` is null until the first project-list answer. */
data class TasksUiState(
    val projects: List<Project>? = null,
    val selectedProject: String? = null,
    val tasks: WorkspaceTasks = WorkspaceTasks(),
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

    private val place: StateFlow<Place?> = combine(signIn, slug) { account, workspace ->
        if (account == null || workspace == null) null else Place(account, workspace)
    }.distinctUntilChanged().stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** The workspace-local choices of this sign-in, in memory. */
    private val pickedProjects = mutableMapOf<Place, String>()
    private val pickChanges = MutableStateFlow(0)

    private val projectRows: StateFlow<List<Project>?> = place
        .flatMapLatest { current -> current?.let { projects.observe(it.signIn, it.slug) } ?: flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val taskState: StateFlow<WorkspaceTasks> = place
        .flatMapLatest { current -> current?.let { tasks.state(it.signIn, it.slug) } ?: flowOf(WorkspaceTasks()) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), WorkspaceTasks())

    val ui: StateFlow<TasksUiState> = combine(projectRows, taskState, pickChanges) { rows, state, _ ->
        val current = place.value
        val picked = current?.let { pickedProjects[it] }?.takeIf { key -> rows?.any { it.key == key } == true }
        TasksUiState(
            projects = rows,
            selectedProject = picked ?: rows?.firstOrNull()?.key,
            tasks = state,
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), TasksUiState())

    private val openedTaskState = MutableStateFlow<TaskRoute?>(null)

    /** A task to open, once: the shell opens it, then calls [consumeOpenedTask]. */
    val openedTask: StateFlow<TaskRoute?> = openedTaskState.asStateFlow()

    private val newTaskState = MutableStateFlow<NewTaskState?>(null)
    val newTask: StateFlow<NewTaskState?> = newTaskState.asStateFlow()
    private var newTaskController: NewTaskController? = null
    private var newTaskJob: Job? = null

    init {
        // A workspace switch retires the old place at once: a late answer of it writes nothing.
        viewModelScope.launch {
            place.filterNotNull().collectLatest { tasks.activate(it.signIn, it.slug) }
        }
        // Read the project of the picker whenever the place or the effective choice changes.
        viewModelScope.launch {
            combine(place.filterNotNull(), ui) { current, state -> current to state.selectedProject }
                .distinctUntilChanged()
                .collectLatest { (current, project) ->
                    if (project != null) tasks.readList(current.slug, project)
                }
        }
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                pickedProjects.clear()
                openedTaskState.value = null
                closeNewTask()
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
        closeNewTask()
        val controller = NewTaskController(tasks, current.signIn, current.slug, project, currentUserId = { signIns.user.value })
        newTaskController = controller
        newTaskJob = viewModelScope.launch { controller.state.collect { newTaskState.value = it } }
    }

    fun updateNewTaskTitle(value: String) = newTaskController?.updateTitle(value)

    fun updateNewTaskDetails(value: String) = newTaskController?.updateDetails(value)

    fun submitNewTask() {
        val controller = newTaskController ?: return
        viewModelScope.launch {
            if (controller.submit { route -> openTask(route.projectKey, route.taskKey) }) closeNewTask()
        }
    }

    fun dismissNewTask() {
        newTaskController?.close()
        closeNewTask()
    }

    private fun closeNewTask() {
        newTaskJob?.cancel()
        newTaskJob = null
        newTaskController = null
        newTaskState.value = null
    }
}
