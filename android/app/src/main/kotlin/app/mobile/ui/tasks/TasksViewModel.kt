package app.mobile.ui.tasks

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SignIns
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MentionListState
import app.mobile.chats.MentionRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.Realtime
import app.mobile.tasks.MessageRef
import app.mobile.tasks.NewTaskController
import app.mobile.tasks.NewTaskNotice
import app.mobile.tasks.NewTaskState
import app.mobile.tasks.Place
import app.mobile.tasks.Project
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskSourceState
import app.mobile.tasks.UnsavedTasks
import app.mobile.tasks.WorkspaceTasks
import app.mobile.tasks.taskDraftFromMessage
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
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** What the Tasks tab shows. `projects` is null until the first project-list answer, and while the workspace is refused. */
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
    private val messages: MessageRepository? = null,
    private val mentioned: MentionRepository? = null,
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
        val isRefused = current.tasks.isRefused
        TasksUiState(
            projects = if (isRefused) null else current.rows ?: if (current.projectsFailed) emptyList() else null,
            selectedProject = if (isRefused) null else selectedIn(current),
            tasks = current.tasks,
            projectsFailed = current.projectsFailed,
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, TasksUiState())

    /** [isHidden]: the projects are not known, or hidden since a connect, which reads the tasks itself: the choice from before goes on (UL-1122). */
    private data class Chosen(val stay: Stay, val project: String?, val isHidden: Boolean)

    private fun selectedIn(current: Shown): String? {
        val rows = current.rows ?: return null
        return pickedProjects[current.place?.slug]?.takeIf { key -> rows.any { it.key == key } } ?: rows.firstOrNull()?.key
    }

    private val openedTaskState = MutableStateFlow<TaskRoute?>(null)

    /** Where [openedTask] was asked for, whether it still is, and what to do once the shell shows it. */
    private class Opened(val stay: Stay?, val isWanted: () -> Boolean, val onScreen: () -> Unit)

    private var opened: Opened? = null

    /** A task to open, once: the shell opens it if [takeOpenedTask] says so. */
    val openedTask: StateFlow<TaskRoute?> = openedTaskState.asStateFlow()

    private val newTaskState = MutableStateFlow<NewTaskState?>(null)
    val newTask: StateFlow<NewTaskState?> = newTaskState.asStateFlow()

    /** The projects that take a task from the reader (UL-643), as on the web; null while not known, see [taskProjectsFailed]. */
    val taskProjects: StateFlow<List<Project>?> = shown.map { it.takers() }.stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Their list was read in vain, and there is none from before. */
    val taskProjectsFailed: StateFlow<Boolean> = shown.map { !it.tasks.isRefused && it.rows == null && it.projectsFailed }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** The workspace is refused: its projects are not named (UL-1095). */
    val taskProjectsRefused: StateFlow<Boolean> = shown.map { it.tasks.isRefused }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private fun Shown.takers(): List<Project>? = if (tasks.isRefused) null else rows?.filter { it.canCreateChannel }

    private val madeTaskState = MutableStateFlow<TaskRoute?>(null)

    /** The task that was just made from a message, to be told of where the reader is: in its own workspace, and only while it can be read. */
    val madeTask: StateFlow<TaskRoute?> = madeTaskState.asStateFlow()
    private var telling: Job? = null
    private var madeTaskOnScreen: (() -> Unit)? = null

    private class Sheet(val key: NewTaskKey, val stay: Stay, val controller: NewTaskController, var following: List<Job> = emptyList()) {
        val signIn: Int get() = stay.signIn
    }

    private var sheet: Sheet? = null

    /** A sheet on its way. */
    private class Opening(val key: NewTaskKey, val jobs: MutableList<Job> = mutableListOf())

    private var opening: Opening? = null
    private val textRoom = TaskTextRoom(savedTexts)
    private val drafts = NewTaskDrafts(savedState, textRoom, tasks.process) { key, fits ->
        if (sheet?.key == key) newTaskState.update { it?.copy(keptInFull = fits) }
    }
    private val editTexts = TaskEditTexts(savedState, textRoom, tasks.process)

    /** The typed titles and descriptions that would not come back in full after the process ends. */
    val editsNotKept: StateFlow<Set<TaskEditTexts.Key>> = editTexts.notKept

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
                giveUpOpening()
                val open = sheet
                if (open != null && open.stay != current) parkNewTask()
                if (opened?.stay != current) dropOpenedTask()
                if (current != null) restoreNewTask(current)
            }
        }
        viewModelScope.launch { shown.collect { sheet?.let(::keepPick) } }
        // Read the project of the picker whenever the place or the effective choice changes.
        viewModelScope.launch {
            combine(shown, pickChanges) { current, _ -> current.place?.let { Chosen(it, selectedIn(current), isHidden = current.rows == null && !current.tasks.isRefused) } }
                .distinctUntilChanged { old, new -> old == new || (new?.isHidden == true && new.stay == old?.stay) }
                .collect { wanted ->
                    val (current, project) = wanted ?: return@collect
                    if (project != null) tasks.readList(current.slug, project)
                }
        }
        viewModelScope.launch {
            signIns.changes.drop(1).collect {
                pickedProjects.clear()
                dropOpenedTask()
                forgetMadeTask()
                closeSheet()
                drafts.keepOnly(signIns.currentId)
            }
        }
    }

    override fun onCleared() = drafts.release()

    fun pickProject(projectKey: String) {
        giveUpOpening()
        val current = place.value ?: return
        pick(current, projectKey.uppercase())
    }

    private fun pick(current: Stay, project: String) {
        pickedProjects[current.slug] = project
        pickChanges.value += 1
    }

    /** The reader's mentions in the place on screen (UL-661); null while nothing is known of them. Their tasks are in [ui]. */
    val mentions: StateFlow<MentionListState?> = combine(mentioned?.list ?: flowOf(null), place) { state, current -> state?.takeIf { it.slug == current?.slug } }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    /** Screens that show "My work": during a change of the layout the next one may come before the last one goes. */
    private var myWorkScreens = 0
    private var showingMyWork: Job? = null

    /** "My work" came on screen; it follows the place until [hideMyWork]. */
    fun showMyWork() {
        if (++myWorkScreens > 1) return
        showingMyWork = viewModelScope.launch {
            place.collect { current ->
                if (current == null) return@collect
                tasks.showMine(current.slug, true)
                mentioned?.openList(current.slug)
            }
        }
    }

    fun hideMyWork() {
        if (--myWorkScreens > 0) return
        showingMyWork?.cancel()
        showingMyWork = null
        place.value?.let { tasks.showMine(it.slug, false) }
        mentioned?.closeList()
    }

    /** Both halves. A list of the chats opens what is closed there, and is asked for only then. */
    fun refreshMyWork() {
        val current = place.value ?: return
        tasks.readMine(current.slug)
        mentioned?.openList(current.slug)
        if (ui.value.tasks.isRefused || mentions.value?.isClosed == true) refreshChats(current)
    }

    fun reloadMyTasks() {
        place.value?.let { tasks.readMine(it.slug) }
    }

    fun reloadMentions() {
        val current = place.value ?: return
        mentioned?.openList(current.slug)
        if (mentions.value?.isClosed == true) refreshChats(current)
    }

    fun loadOlderMentions() {
        mentioned?.loadOlder()
    }

    private fun refreshChats(current: Stay) = viewModelScope.launch {
        try {
            conversations.refresh(current.slug)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The project list's own failure is kept with it, and the task list has its own.
        }
    }

    /** Pull to refresh: the project list comes through the conversation refresh; tasks are read directly. */
    fun refresh() {
        val current = place.value ?: return
        val project = shown.value.takeIf { it.place == current }?.let(::selectedIn)
        refreshChats(current)
        if (project != null) tasks.readList(current.slug, project)
    }

    /** The one way to a task (UL-635): the shell switches to Tasks and puts its key on that back stack. */
    fun openTask(projectKey: String, taskKey: String) = openTask(projectKey, taskKey) {}

    /** [onScreen]: the shell shows it. Never called when something comes before that. */
    private fun openTask(projectKey: String, taskKey: String, isWanted: () -> Boolean = { true }, onScreen: () -> Unit) {
        giveUpOpening()
        val project = projectKey.uppercase()
        // The list under the card is the task's own project, also when the route came from outside the tab.
        place.value?.let { pick(it, project) }
        opened = Opened(place.value, isWanted, onScreen)
        openedTaskState.value = TaskRoute.of(project, taskKey)
    }

    /** The same in the workspace [slug], which was put on screen for it (UL-671): the place follows a moment later. False when it did not, or the wish [isWanted] no more. */
    suspend fun openTask(slug: String, route: TaskRoute, isWanted: () -> Boolean): Boolean {
        withTimeoutOrNull(PLACE_TIMEOUT_MS) { place.first { it?.slug == slug } } ?: return false
        if (!isWanted()) return false
        openTask(route.projectKey, route.taskKey, isWanted) {}
        return true
    }

    /** The back stack on screen is that of the workspace [slug]: a task of another one waits for its own. */
    fun isOpenedIn(slug: String?): Boolean = opened?.stay.let { it == null || it.slug == slug }

    /** The shell opens [route] now if this is true. Much may have come after it was asked for. */
    fun takeOpenedTask(route: TaskRoute): Boolean {
        val taken = opened?.takeIf { openedTaskState.value == route } ?: return false
        dropOpenedTask()
        if (!taken.isWanted()) return false
        if (taken.stay?.isOnScreen == true) taken.onScreen()
        return true
    }

    private fun dropOpenedTask() {
        opened = null
        openedTaskState.value = null
    }

    /** At a switch the place follows the workspace a moment later. */
    private val Stay.isOnScreen: Boolean get() = place.value == this && this@TasksViewModel.slug.value == slug && signIns.current == signIn

    private var hadCard = false

    /** A card appeared on screen, or went away: realtime reads the shown one. [isOverProject]: the list beside or under it is that of "Projects". */
    fun showCard(route: TaskRoute?, isOverProject: Boolean = true) {
        val current = place.value ?: return
        // The first card of the process may be a restored one: the picker's choice is not saved, and the list beside
        // or under the card is that of its project. In a later place an old card can be on screen for a moment.
        if (route != null && isOverProject && !hadCard && current.turn == 1 && current.slug !in pickedProjects) pick(current, route.projectKey)
        if (route != null) hadCard = true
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
        giveUpOpening()
        if (sheet != null) return
        val current = place.value ?: return
        val now = shown.value.takeIf { it.place == current } ?: return
        val project = selectedIn(now) ?: return
        if (now.tasks.lists[project]?.items == null) return
        val owner = signIns.currentId ?: return
        openSheet(current, NewTaskKey(owner, current.slug, project))
    }

    /** "Create task" on a message (UL-643): what was typed for it before, or its own words. */
    fun startTaskFromMessage(channelId: String, messageId: String, body: String) {
        val current = place.value ?: return
        val owner = signIns.currentId ?: return
        val source = MessageRef(channelId.lowercase(), messageId.lowercase())
        if (sheet != null) return
        val (title, details) = taskDraftFromMessage(body)
        open(current, NewTaskKey(owner, current.slug, projectKey = "", source), source, NewTaskState(title, details, seeksProject = true))
    }

    private suspend fun projectOf(channelId: String): String? = try {
        conversations.projectOf(channelId)
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        // Room failed: the reader picks one.
        null
    }

    /**
     * The one way to a sheet of a message, by a press or after the process ended. Its text quotes the message, so it opens
     * once Room said whether the reader is in the channel, and is told of that by the same read from then on. A sheet that
     * Room keeps waiting opens without the text. [giveUpOpening] ends that.
     */
    private fun open(current: Stay, key: NewTaskKey, source: MessageRef, fresh: NewTaskState = NewTaskState()) {
        giveUpOpening()
        val waiting = Opening(key)
        opening = waiting
        val state = MutableStateFlow(TaskSourceState.UNKNOWN)
        waiting.jobs += viewModelScope.launch { sourceState(source).retryWhen { _, _ -> delay(ROOM_PAUSE_MS); true }.collect { state.value = it } }
        val seeksProject = (kept(current, key) ?: fresh).seeksProject
        val project = viewModelScope.async { if (seeksProject) projectOf(source.channelId) else null }
        waiting.jobs += project
        waiting.jobs += viewModelScope.launch {
            withTimeoutOrNull(OPENING_MS) {
                project.await()
                state.first { it != TaskSourceState.UNKNOWN }
            }
            // The sign-in may have ended a moment ago: nobody would erase what is kept from now on.
            if (signIns.currentId != key.owner) return@launch
            opening = null
            val opened = openSheet(current, key, fresh, state)
            opened.following += waiting.jobs
            val found = project.await()
            if (opened.controller.state.value.seeksProject) opened.controller.pick(found)
        }
    }

    /** The reader did something else: no sheet comes over that. Its text waits for its message. */
    private fun giveUpOpening() {
        val given = opening ?: return
        opening = null
        given.jobs.forEach(Job::cancel)
        drafts.park(given.key)
    }

    /** The reader goes to another tab or screen: a sheet on its way does not come over it. One that is there stays. */
    fun leaveMessages() = giveUpOpening()

    /** The project of a task from a message. */
    fun pickNewTaskProject(projectKey: String) = sheet?.controller?.pick(projectKey)

    /** A project that takes no tasks from the reader, or not any more, is not picked. */
    private fun keepPick(open: Sheet) {
        val picked = open.controller.state.value.projectKey
        if (open.key.source == null || picked == null) return
        val projects = shown.value.takeIf { it.place == open.stay }?.takers() ?: return
        if (projects.none { it.key == picked }) open.controller.pick(null)
    }

    private fun sourceState(source: MessageRef): Flow<TaskSourceState> = combine(
        conversations.observeListed(source.channelId),
        messages?.observeMessage(source.messageId) ?: flowOf(null),
        tasks.plaques.changes,
    ) { listed, row, _ ->
        when {
            listed == null || tasks.plaques.isRefused(source.channelId) -> TaskSourceState.LOST
            row?.deleted == true || tasks.plaques.isDeleted(source.messageId) -> TaskSourceState.GONE
            listed.archived -> TaskSourceState.ARCHIVED
            else -> TaskSourceState.HERE
        }
    }

    private fun tellOfMadeTask(stay: Stay, route: TaskRoute, onScreen: () -> Unit) {
        forgetMadeTask()
        madeTaskOnScreen = { if (stay.isOnScreen) onScreen() }
        telling = viewModelScope.launch {
            // The workspace's tasks are forgotten when it is left, and with the sign-in.
            tasks.state(stay.signIn, stay.slug).map { it.cards[route.taskKey]?.item != null }.takeWhile { it }.collect { madeTaskState.value = route }
            madeTaskState.value = null
            // It went before anybody saw it, or after.
            madeTaskOnScreen = null
        }
    }

    /** The word of [madeTask] is on screen: the app may have been in the background when it came. */
    fun madeTaskShown() {
        madeTaskOnScreen?.invoke()
        madeTaskOnScreen = null
    }

    /** It was read, or is not to be told any more. */
    fun forgetMadeTask() {
        telling?.cancel()
        madeTaskOnScreen = null
        madeTaskState.value = null
    }

    fun openMadeTask() {
        val route = madeTaskState.value ?: return
        madeTaskShown()
        forgetMadeTask()
        openTask(route.projectKey, route.taskKey)
    }

    fun updateNewTaskTitle(value: String) = sheet?.controller?.updateTitle(value)

    fun updateNewTaskDetails(value: String) = sheet?.controller?.updateDetails(value)

    fun submitNewTask() {
        val pressed = sheet ?: return
        viewModelScope.launch {
            val isDone = pressed.controller.submit { route, onScreen ->
                val made = pressed.controller.state.value
                val seen = {
                    onScreen()
                    forgetMade(pressed, made)
                }
                if (pressed.key.source == null) openTask(route.projectKey, route.taskKey, onScreen = seen) else tellOfMadeTask(pressed.stay, route, seen)
            }
            if (!isDone || sheet !== pressed) return@launch
            closeSheet()
            drafts.made(pressed.key, pressed.controller.state.value)
        }
    }

    /** The task made of [made] is on screen. A sheet that is open by now follows that itself, and a newer request has its own doubt. */
    private fun forgetMade(pressed: Sheet, made: NewTaskState) {
        if (sheet?.key == pressed.key) return
        if (attempt(pressed.stay, pressed.key).state.value.unanswered.isEmpty()) drafts.shown(pressed.key, made)
    }

    private fun attempt(stay: Stay, key: NewTaskKey) = tasks.attempt(stay.signIn, stay.slug, NewTaskController.formOf(key.projectKey, key.source))

    /** "Open WEB-7": the task that was made earlier. What the form holds beside it is in no task, and waits for the next sheet. */
    fun openEarlierTask() {
        val pressed = sheet ?: return
        viewModelScope.launch {
            val isDone = pressed.controller.openEarlier { openTask(it.projectKey, it.taskKey) }
            if (!isDone || sheet !== pressed) return@launch
            if (pressed.controller.state.value.notice is NewTaskNotice.SameExists) discardNewTask(pressed) else parkNewTask()
        }
    }

    /**
     * The user puts the text away for good, except while a request is out: what becomes of it is not known yet. Nor a
     * text that is hidden: nobody throws away what they do not see. What was sent without a clear answer comes back, see [kept].
     */
    fun dismissNewTask() {
        giveUpOpening()
        val open = sheet ?: return
        val state = open.controller.state.value
        if (state.submitting || state.isHidden) parkNewTask() else discardNewTask(open)
    }

    /**
     * What a sheet of [key] starts with: the text that was typed, or else the one that was sent last and may be in a task, so
     * that a press asks for that very task.
     */
    private fun kept(current: Stay, key: NewTaskKey): NewTaskState? = drafts.find(key)
        ?: attempt(current, key).state.value.unanswered.lastOrNull()
            ?.let { NewTaskState(it.title, it.details, projectKey = it.projectKey) }

    /** [fresh] is what a sheet without a kept text starts with, [sourceState] what is known of its message. */
    private fun openSheet(current: Stay, key: NewTaskKey, fresh: NewTaskState = NewTaskState(), sourceState: StateFlow<TaskSourceState>? = null): Sheet {
        lateinit var opened: Sheet
        val controller = NewTaskController(
            tasks,
            current.signIn,
            current.slug,
            key.projectKey.takeIf { key.source == null },
            initialState = (kept(current, key) ?: fresh).copy(source = sourceState?.value),
            source = key.source,
            // When Room fails the press goes by what is known without it, and the server says the rest.
            sourceNow = { key.source?.let { this.sourceState(it).catch { }.firstOrNull() } },
            isOnScreen = { sheet === opened && current.isOnScreen },
            // The screen collects it only while it is started.
            isSeen = { newTaskState.subscriptionCount.value > 0 },
        )
        opened = Sheet(key, current, controller)
        sheet = opened
        follow(opened, controller.state.value)
        opened.following = listOfNotNull(
            viewModelScope.launch { controller.state.collect { follow(opened, it) } },
            viewModelScope.launch { controller.followAttempt() },
            sourceState?.let { viewModelScope.launch { it.collect(controller::noteSource) } },
            key.source?.let { source -> viewModelScope.launch { askForChannel(source.channelId) } },
        )
        return opened
    }

    /**
     * A channel that was lost and is listed again counts as lost until a page of its history is read, and its feed may not
     * be open: it is asked for here, once each time it comes back and once on each new connection.
     */
    private suspend fun askForChannel(channelId: String) {
        combine(tasks.plaques.changes, connection) { _, state ->
            state == ConnectionState.CONNECTED && tasks.plaques.isListedAgain(channelId)
        }.distinctUntilChanged().filter { it }.collect {
            try {
                messages?.refreshLatest(channelId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // The sheet stays as it is, with its text.
            }
        }
    }

    /** What the sheet shows is what is saved. */
    private fun follow(opened: Sheet, state: NewTaskState) {
        if (sheet === opened) newTaskState.value = state.copy(keptInFull = drafts.put(opened.key, state, open = true))
        // It may have gone while the choice was locked.
        if (!state.isLocked) keepPick(opened)
    }

    /** The sheet goes, its text stays for the next one of its project. */
    private fun parkNewTask() {
        val open = sheet ?: return
        closeSheet()
        drafts.put(open.key, open.controller.state.value, open = false)
    }

    private fun discardNewTask(open: Sheet) {
        closeSheet()
        drafts.remove(open.key)
    }

    private fun closeSheet() {
        sheet?.following?.forEach(Job::cancel)
        sheet?.controller?.close()
        sheet = null
        newTaskState.value = null
    }

    /** After the process ended the sheet comes back with its project, whose list a press needs; it sends nothing itself. */
    private fun restoreNewTask(current: Stay) {
        if (sheet != null) return
        val key = signIns.currentId?.let { drafts.openIn(it, current.slug) } ?: return
        if (key.source == null) {
            pick(current, key.projectKey)
            openSheet(current, key)
        } else {
            open(current, key, key.source)
        }
    }

    private companion object {
        const val MINUTE_MS = 60_000L
        const val ROOM_PAUSE_MS = 1_000L

        /** A press that shows nothing for longer seems to be lost. */
        const val OPENING_MS = 500L
        const val PLACE_TIMEOUT_MS = 5_000L
    }
}
