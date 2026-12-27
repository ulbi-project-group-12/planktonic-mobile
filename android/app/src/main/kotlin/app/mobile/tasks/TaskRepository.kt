package app.mobile.tasks

import app.mobile.api.apis.TasksApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.TaskCreateRequest
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.auth.NotSentException
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.di.ApplicationScope
import app.mobile.di.SingleShot
import java.io.IOException
import java.net.ConnectException
import java.net.UnknownHostException
import java.time.OffsetDateTime
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException

/** One task by its keys. Every way to a task goes through the shell's one `openTask`. */
data class TaskRoute(val projectKey: String, val taskKey: String) {
    init {
        require(projectKey == projectKey.uppercase() && taskKey == taskKey.uppercase())
    }

    companion object {
        fun of(projectKey: String, taskKey: String) = TaskRoute(projectKey.uppercase(), taskKey.uppercase())
    }
}

/** What a column's category says. A value added after this version is [UNKNOWN]. */
enum class TaskStatusKind(val seededName: String?) {
    TODO("To do"),
    IN_PROGRESS("In progress"),
    REVIEW("Review"),
    DONE("Done"),
    UNKNOWN(null);

    companion object {
        fun of(category: String) = entries.firstOrNull { it.name == category } ?: UNKNOWN
    }
}

enum class TaskPriorityKind {
    LOW, MEDIUM, HIGH, URGENT, UNKNOWN;

    companion object {
        fun of(priority: String) = entries.firstOrNull { it.name == priority } ?: UNKNOWN
    }
}

/** What a row and the head of a card show: what every answer about a task carries. */
data class TaskItem(
    val id: String,
    val key: String,
    val number: Int,
    val title: String,
    val description: String,
    val columnName: String,
    val category: String,
    val authorId: String,
    val authorName: String,
    val assigneeName: String?,
    val priority: String,
    val dueAt: OffsetDateTime?,
    val createdAt: OffsetDateTime,
    val version: Int,
) {
    val statusKind: TaskStatusKind get() = TaskStatusKind.of(category)
    val priorityKind: TaskPriorityKind get() = TaskPriorityKind.of(priority)

    /** A base column is shown under its category's translated name, any other as it was named. */
    val hasBaseName: Boolean get() = columnName == statusKind.seededName

    /** The deadline is an instant: no calendar day and no time zone. A finished task is never overdue. */
    fun isOverdue(now: OffsetDateTime): Boolean = dueAt != null && statusKind != TaskStatusKind.DONE && dueAt.isBefore(now)
}

fun TaskItem(task: TaskList200ResponseInner) = TaskItem(
    id = task.id.toString(),
    key = task.key,
    number = task.number,
    title = task.title,
    description = task.description,
    columnName = task.column.name,
    category = task.column.category,
    authorId = task.author.id.toString(),
    authorName = task.author.name,
    assigneeName = task.assignee?.name,
    priority = task.priority,
    dueAt = task.dueAt,
    createdAt = task.createdAt,
    version = task.version,
)

/** The message a task was made from, as far as the reader may see it. */
data class TaskSource(
    val channelId: String,
    val messageId: String,
    val readable: Boolean,
    val deleted: Boolean,
    val authorName: String?,
    val preview: String?,
)

enum class TaskFailure {
    FORBIDDEN,
    PROJECT_GONE,
    TASK_GONE,
    OFFLINE,
    UNAVAILABLE;

    /** The server took it from the reader: nothing of it is shown until a read succeeds. */
    val isLoss: Boolean get() = this == FORBIDDEN || this == PROJECT_GONE || this == TASK_GONE

    companion object {
        fun of(error: Throwable): TaskFailure = when (error) {
            is HttpException -> when {
                error.code() == 403 -> FORBIDDEN
                error.code() == 404 && errorCode(error.response()?.errorBody()?.string()) == "task.not_found" -> TASK_GONE
                error.code() == 404 -> PROJECT_GONE
                else -> UNAVAILABLE
            }
            is UnknownHostException, is ConnectException, is NotSentException -> OFFLINE
            is IOException -> UNAVAILABLE
            else -> UNAVAILABLE
        }

        fun errorCode(body: String?): String? = body?.let {
            try {
                (Serializer.kotlinxSerializationJson.parseToJsonElement(it) as? JsonObject)
                    ?.get("code")?.jsonPrimitive?.contentOrNull
            } catch (_: IllegalArgumentException) {
                null
            }
        }
    }
}

/** The task list of one project: null items until a read succeeded, and again once it is lost. */
data class ProjectTasks(val items: List<TaskItem>? = null, val failure: TaskFailure? = null)

/** One card. Only a read of the task itself tells [source]: a list answer says nothing about it. */
data class TaskCardState(val item: TaskItem? = null, val source: TaskSource? = null, val failure: TaskFailure? = null)

/** Everything the task screens of one sign-in and workspace know. */
data class WorkspaceTasks(
    val lists: Map<String, ProjectTasks> = emptyMap(),
    val cards: Map<String, TaskCardState> = emptyMap(),
) {
    /** The head of a card: the newer of what its own read and the project's list brought. */
    fun item(route: TaskRoute): TaskItem? {
        val card = cards[route.taskKey]
        // A list may still name a task that its own read did not find.
        if (card?.failure == TaskFailure.TASK_GONE) return null
        val row = lists[route.projectKey]?.items?.firstOrNull { it.key == route.taskKey }
        val own = card?.item ?: return row
        return if (row != null && row.version > own.version) row else own
    }
}

/** Where a project-list reload is wanted because a project was found gone. */
internal data class Place(val signIn: Int, val slug: String)

private sealed interface TaskRead {
    data class ListRead(val projectKey: String) : TaskRead
    data class CardRead(val route: TaskRoute) : TaskRead
}

/**
 * The tasks of one sign-in and workspace, in memory only (UL-635): a list for each project that was
 * opened and a card for each task. Reads of one list or card never overlap: one is out and at most
 * one more waits. An answer is stored only while the sign-in is the one it was asked in and its
 * project was not lost since. Workspace switches retire the whole place through [activate].
 */
@Singleton
class TaskRepository @Inject constructor(
    private val tasksApi: SessionApi<TasksApi>,
    @param:SingleShot private val createApi: SessionApi<TasksApi>,
    private val signIns: SignIns,
    @param:ApplicationScope private val scope: CoroutineScope,
) : SignOutHook {
    private val placesLock = Any()
    private val places = mutableMapOf<Place, WorkspaceTaskStore>()
    private val reloads = Channel<Unit>(Channel.CONFLATED)

    /** A project was found gone: the conversation/project list is read again by RealtimeSync. */
    val projectListReloads = reloads.receiveAsFlow()

    /** The state of one sign-in and workspace; empty until the tab or a test opened it. */
    fun state(signIn: Int, slug: String): StateFlow<WorkspaceTasks> = store(signIn, slug).state

    /** The state once, for actions that never observe it. */
    fun current(signIn: Int, slug: String): WorkspaceTasks = store(signIn, slug).state.value

    /** Which sign-in and workspace the screens show now; stores of other workspaces of it go. */
    fun activate(signIn: Int, slug: String) {
        synchronized(placesLock) {
            places.values.filter { it.place.signIn == signIn && it.place.slug != slug }.forEach { it.retire() }
            val place = Place(signIn, slug)
            if (places[place]?.isLive != true) places[place] = newStore(place)
        }
    }

    /** Reads a project's list. The job ends when an answer that began after this call is in. */
    fun readList(slug: String, projectKey: String): Job? {
        val signIn = signIns.current ?: return null
        return store(signIn, slug).readList(projectKey)
    }

    /** Reads one card. */
    fun readCard(slug: String, route: TaskRoute): Job? {
        val signIn = signIns.current ?: return null
        return store(signIn, slug).readCard(route)
    }

    /** A card is on screen (or no longer, null): events and reconnects read the shown ones. */
    fun show(slug: String, route: TaskRoute?) {
        val signIn = signIns.current ?: return
        store(signIn, slug).show(route)
    }

    /** This card went away; a newer one shown meanwhile stays shown. */
    fun hide(slug: String, route: TaskRoute) {
        val signIn = signIns.current ?: return
        store(signIn, slug).hide(route)
    }

    /** After a reconnect: what was missed is unknown. */
    fun refresh(slug: String) {
        val signIn = signIns.current ?: return
        store(signIn, slug).refresh()
    }

    /** `task:updated` of the current workspace: a hint to read again, never awaited by the caller. */
    fun taskUpdated(slug: String, projectKey: String, taskKey: String) {
        val signIn = signIns.current ?: return
        store(signIn, slug).taskUpdated(projectKey.uppercase(), taskKey.uppercase())
    }

    /** `project:added`: read what is here of it; nothing appears just because the event came. */
    fun projectAdded(slug: String, projectKey: String) {
        val signIn = signIns.current ?: return
        store(signIn, slug).readProject(projectKey.uppercase())
    }

    /** `project:removed`: out of the project, its tasks show again only if the server hands them out. */
    fun projectRemoved(slug: String, projectKey: String) {
        val signIn = signIns.current ?: return
        store(signIn, slug).askAnew(projectKey.uppercase())
    }

    /** A read of the projects succeeded and these are all of them. */
    fun keepProjects(slug: String, projectKeys: Set<String>) {
        val signIn = signIns.current ?: return
        store(signIn, slug).keepProjects(projectKeys.map { it.uppercase() }.toSet())
    }

    /** The reader lost these channels (ids in any case), by an event or by a list that lacks them. */
    fun channelsLost(channelIds: Collection<String>, slug: String? = null) {
        val signIn = signIns.current ?: return
        val lost = channelIds.map { it.lowercase() }.toSet()
        synchronized(placesLock) {
            places.values.filter { it.place.signIn == signIn && (slug == null || it.place.slug == slug) }
        }.forEach { it.channelsLost(lost) }
    }

    /** Whether this exact sign-in and workspace still has its store; a retired one is never made again. */
    fun isLive(signIn: Int, slug: String): Boolean = synchronized(placesLock) {
        places[Place(signIn, slug)]?.isLive == true
    }

    /**
     * A task the server has just made, put into the list of the [store] that was there when it was asked for, and only
     * while [epoch] is still the project's. A later visit to the workspace has another store.
     */
    suspend fun add(store: WorkspaceTaskStore, item: TaskItem, projectKey: String, epoch: Int): Boolean =
        signIns.boundOr(false, store.place.signIn) { write { store.add(item, projectKey.uppercase(), epoch) } }

    /** One create POST through the single-shot client: it is never repeated by the network stack. */
    suspend fun create(signIn: Int, slug: String, projectKey: String, title: String, description: String): TaskItem =
        signIns.bound(signIn) {
            val answer = createApi {
                taskCreate(slug, projectKey.uppercase(), TaskCreateRequest(title = title, description = description))
            }
            TaskItem(answer)
        }

    /** Asks the store itself; used by tests and by the sheet. */
    fun store(signIn: Int, slug: String): WorkspaceTaskStore = synchronized(placesLock) {
        places.getOrPut(Place(signIn, slug)) { newStore(Place(signIn, slug)) }
    }

    private fun newStore(place: Place) = WorkspaceTaskStore(place, tasksApi, signIns, scope) { reloads.trySend(Unit) }

    override suspend fun onSignOut() {
        synchronized(placesLock) {
            places.values.forEach { it.retire() }
            places.clear()
        }
    }
}

/** The mutable runtime behind one immutable [WorkspaceTasks] snapshot flow. */
class WorkspaceTaskStore internal constructor(
    internal val place: Place,
    private val tasksApi: SessionApi<TasksApi>,
    private val signIns: SignIns,
    private val scope: CoroutineScope,
    private val projectsReload: () -> Unit,
) {
    private val lock = Any()
    private val mutableState = MutableStateFlow(WorkspaceTasks())
    val state: StateFlow<WorkspaceTasks> = mutableState.asStateFlow()

    private val shown = mutableSetOf<TaskRoute>()
    private val epochs = mutableMapOf<String, Int>()
    private val reading = mutableMapOf<TaskRead, Job>()
    private val wanted = mutableSetOf<TaskRead>()
    private val channelLosses = mutableMapOf<String, Int>()

    /** The tasks the server refused by themselves, and when: a list asked before says nothing about them. */
    private val taskLosses = mutableMapOf<String, Int>()
    private var lossCount = 0
    private var retired = false

    val workspaceSlug: String get() = place.slug

    /** For tests. */
    val isReading: Boolean get() = synchronized(lock) { reading.isNotEmpty() }

    fun retire() = synchronized(lock) {
        retired = true
        mutableState.value = WorkspaceTasks()
        shown.clear()
    }

    val isLive: Boolean get() = synchronized(lock) { !retired }

    fun epoch(projectKey: String): Int = synchronized(lock) { epochs[projectKey] ?: 0 }

    private fun isSameLocked(projectKey: String, epoch: Int): Boolean = !retired && (epochs[projectKey] ?: 0) == epoch

    fun readList(projectKey: String): Job? {
        val key = projectKey.uppercase()
        synchronized(lock) {
            if (!retired) {
                val list = mutableState.value.lists[key] ?: ProjectTasks()
                if (list.items == null && list.failure?.isLoss == false) {
                    mutableState.value = mutableState.value.copy(
                        lists = mutableState.value.lists + (key to list.copy(failure = null)),
                    )
                } else if (key !in mutableState.value.lists) {
                    mutableState.value = mutableState.value.copy(lists = mutableState.value.lists + (key to list))
                }
            }
        }
        return start(TaskRead.ListRead(key))
    }

    fun readCard(route: TaskRoute): Job? {
        synchronized(lock) {
            if (!retired) {
                val card = mutableState.value.cards[route.taskKey] ?: TaskCardState()
                if (card.failure?.isLoss == false) {
                    mutableState.value = mutableState.value.copy(
                        cards = mutableState.value.cards + (route.taskKey to card.copy(failure = null)),
                    )
                } else if (route.taskKey !in mutableState.value.cards) {
                    mutableState.value = mutableState.value.copy(cards = mutableState.value.cards + (route.taskKey to card))
                }
            }
        }
        return start(TaskRead.CardRead(route))
    }

    /** This Android shell shows a card in one place; replacing the route is enough. */
    fun show(route: TaskRoute?) = synchronized(lock) {
        shown.clear()
        if (route != null) shown += route
    }

    fun hide(route: TaskRoute) = synchronized(lock) {
        shown.remove(route)
    }

    private fun shownRoutes(): Set<TaskRoute> = synchronized(lock) { shown.toSet() }

    fun refresh() {
        val keys = synchronized(lock) { mutableState.value.lists.keys.toSet() }
        keys.forEach(::readList)
        shownRoutes().forEach(::readCard)
    }

    fun taskUpdated(projectKey: String, taskKey: String) {
        if (state.value.lists.containsKey(projectKey)) readList(projectKey)
        shownRoutes().filter { it.taskKey == taskKey }.forEach(::readCard)
    }

    fun readProject(projectKey: String) {
        if (state.value.lists.containsKey(projectKey)) readList(projectKey)
        shownRoutes().filter { it.projectKey == projectKey }.forEach(::readCard)
    }

    fun askAnew(projectKey: String) {
        drop(projectKey, failure = null)
        readProject(projectKey)
    }

    fun channelsLost(channels: Set<String>) {
        if (channels.isEmpty()) return
        val rereads = synchronized(lock) {
            lossCount += 1
            channels.forEach { channelLosses[it] = lossCount }
            var value = mutableState.value
            val affected = value.cards.filter { (_, card) ->
                card.source?.channelId?.lowercase() in channels
            }
            affected.forEach { (key, card) ->
                value = value.copy(cards = value.cards + (key to card.copy(source = null)))
            }
            mutableState.value = value
            shown.filter { route -> affected.containsKey(route.taskKey) }.toSet()
        }
        rereads.forEach(::readCard)
    }

    fun keepProjects(listed: Set<String>) {
        val held = synchronized(lock) {
            val result = mutableSetOf<String>()
            mutableState.value.lists.filterValues { it.items != null }.keys.forEach(result::add)
            mutableState.value.cards.forEach { (key, card) ->
                if (card.item != null) result += key.substringBefore('-')
            }
            reading.keys.forEach { read ->
                when (read) {
                    is TaskRead.ListRead -> result += read.projectKey
                    is TaskRead.CardRead -> result += read.route.projectKey
                }
            }
            result.toSet()
        }
        held.subtract(listed).forEach(::askAnew)
    }

    private fun start(read: TaskRead): Job? {
        var job: Job? = null
        val created = synchronized(lock) {
            if (retired) return null
            reading[read]?.let {
                wanted += read
                return it
            }
            val launched = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    do {
                        synchronized(lock) { wanted.remove(read) }
                        perform(read)
                        // In one step: whoever comes before it gets this job and one more read, whoever comes after a new job.
                        val isDone = synchronized(lock) { (read !in wanted).also { if (it) reading.remove(read) } }
                    } while (!isDone)
                } finally {
                    // Only a job that was cancelled is still there.
                    val restart = synchronized(lock) {
                        val isLeft = reading[read] === job
                        if (isLeft) reading.remove(read)
                        isLeft && read in wanted && !retired
                    }
                    if (restart) start(read)
                }
            }
            job = launched
            reading[read] = launched
            launched
        }
        created.start()
        return created
    }

    private suspend fun perform(read: TaskRead) {
        when (read) {
            is TaskRead.ListRead -> performList(read.projectKey)
            is TaskRead.CardRead -> performCard(read.route)
        }
    }

    private suspend fun performList(projectKey: String) {
        if (!isLive) return
        val (epoch, losses) = synchronized(lock) { (epochs[projectKey] ?: 0) to lossCount }
        try {
            val answer = signIns.bound(place.signIn) {
                tasksApi { taskList(place.slug, projectKey) }
            }
            val stored = signIns.bound(place.signIn) {
                write {
                    val same = synchronized(lock) {
                        if (!isSameLocked(projectKey, epoch)) {
                            false
                        } else {
                            val known = (mutableState.value.lists[projectKey]?.items.orEmpty()).associateBy { it.id }
                            val (gone, there) = answer.map(::TaskItem).partition { (taskLosses[it.key] ?: 0) > losses }
                            val items = there.map { item -> known[item.id]?.takeIf { it.version > item.version } ?: item }
                            // Only a list asked after the refusal can say that such a task is back.
                            if (gone.isNotEmpty()) wanted += TaskRead.ListRead(projectKey)
                            mutableState.value = mutableState.value.copy(
                                lists = mutableState.value.lists + (projectKey to ProjectTasks(items = items)),
                            )
                            true
                        }
                    }
                    if (same) forgetRefusals(projectKey)
                    same
                }
            }
            if (!stored) askAgain(projectKey)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SignInChangedException) {
        } catch (error: Exception) {
            try {
                val stored = signIns.bound(place.signIn) {
                    write {
                        synchronized(lock) {
                            if (!isSameLocked(projectKey, epoch)) {
                                false
                            } else {
                                val failure = TaskFailure.of(error)
                                if (failure.isLoss) {
                                    dropLocked(projectKey, failure)
                                    if (failure == TaskFailure.PROJECT_GONE) projectsReload()
                                } else if (mutableState.value.lists[projectKey]?.failure?.isLoss != true) {
                                    val list = mutableState.value.lists[projectKey] ?: ProjectTasks()
                                    mutableState.value = mutableState.value.copy(
                                        lists = mutableState.value.lists + (projectKey to list.copy(failure = failure)),
                                    )
                                }
                                true
                            }
                        }
                    }
                }
                if (!stored) askAgain(projectKey)
            } catch (_: SignInChangedException) {
            }
        }
    }

    private fun askAgain(projectKey: String) {
        if (isLive && state.value.lists.containsKey(projectKey)) {
            synchronized(lock) { wanted += TaskRead.ListRead(projectKey) }
        }
    }

    /** The project can be read: what its cards were refused before says nothing now. */
    private fun forgetRefusals(projectKey: String) {
        val routes = synchronized(lock) {
            var value = mutableState.value
            val forgotten = value.cards.filter { (key, card) ->
                key.startsWith("$projectKey-") && (card.failure == TaskFailure.FORBIDDEN || card.failure == TaskFailure.PROJECT_GONE)
            }
            forgotten.keys.forEach { key ->
                value = value.copy(cards = value.cards + (key to TaskCardState()))
            }
            mutableState.value = value
            shown.filter { it.taskKey in forgotten.keys }.toSet()
        }
        routes.forEach(::readCard)
    }

    private suspend fun performCard(route: TaskRoute) {
        if (!isLive) return
        val epoch = epoch(route.projectKey)
        val losses = synchronized(lock) { lossCount }
        try {
            val answer = signIns.bound(place.signIn) {
                tasksApi { taskGetByKey(place.slug, route.projectKey, route.taskKey) }
            }
            signIns.bound(place.signIn) {
                write {
                    val reread = synchronized(lock) {
                        if (!isSameLocked(route.projectKey, epoch)) {
                            false
                        } else {
                            val item = TaskItem(answer)
                            val source = answer.sourceMessage?.let {
                                TaskSource(
                                    channelId = it.channelId.toString(),
                                    messageId = it.messageId.toString(),
                                    readable = it.channelReadable,
                                    deleted = it.deleted,
                                    authorName = it.authorName,
                                    preview = it.preview,
                                )
                            }
                            val lostAfter = source?.let { (channelLosses[it.channelId.lowercase()] ?: 0) > losses } == true
                            val card = TaskCardState(item = item, source = if (lostAfter) null else source)
                            var value = mutableState.value.copy(cards = mutableState.value.cards + (route.taskKey to card))
                            val rows = value.lists[route.projectKey]?.items
                            if (rows != null) {
                                val index = rows.indexOfFirst { it.id == item.id }
                                if (index >= 0 && rows[index].version <= item.version) {
                                    val changed = rows.toMutableList()
                                    changed[index] = item
                                    value = value.copy(lists = value.lists + (route.projectKey to ProjectTasks(changed, value.lists[route.projectKey]?.failure)))
                                }
                            }
                            mutableState.value = value
                            lostAfter
                        }
                    }
                    if (reread) synchronized(lock) { wanted += TaskRead.CardRead(route) }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SignInChangedException) {
        } catch (error: Exception) {
            try {
                signIns.bound(place.signIn) {
                    write {
                        synchronized(lock) {
                            if (isSameLocked(route.projectKey, epoch)) {
                                val failure = TaskFailure.of(error)
                                var value = mutableState.value
                                when {
                                    failure == TaskFailure.TASK_GONE -> {
                                        lossCount += 1
                                        taskLosses[route.taskKey] = lossCount
                                        value = value.copy(cards = value.cards + (route.taskKey to TaskCardState(failure = failure)))
                                        value.lists[route.projectKey]?.items?.let { rows ->
                                            value = value.copy(
                                                lists = value.lists + (route.projectKey to ProjectTasks(
                                                    rows.filterNot { it.key == route.taskKey },
                                                    value.lists[route.projectKey]?.failure,
                                                )),
                                            )
                                        }
                                    }
                                    failure.isLoss -> {
                                        epochs[route.projectKey] = (epochs[route.projectKey] ?: 0) + 1
                                        if (value.lists.containsKey(route.projectKey)) {
                                            value = value.copy(lists = value.lists + (route.projectKey to ProjectTasks(failure = failure)))
                                        }
                                        value.cards.keys.filter { it.startsWith("${route.projectKey}-") }.forEach { key ->
                                            value = value.copy(cards = value.cards + (key to TaskCardState(failure = failure)))
                                        }
                                        value = value.copy(cards = value.cards + (route.taskKey to TaskCardState(failure = failure)))
                                        if (failure == TaskFailure.PROJECT_GONE) projectsReload()
                                    }
                                    value.cards[route.taskKey]?.failure?.isLoss != true -> {
                                        val card = value.cards[route.taskKey] ?: TaskCardState()
                                        value = value.copy(cards = value.cards + (route.taskKey to card.copy(failure = failure)))
                                    }
                                }
                                mutableState.value = value
                            }
                        }
                    }
                }
            } catch (_: SignInChangedException) {
            }
        }
    }

    /** Everything kept of a project goes; [failure] says why, null while it is asked again. */
    private fun drop(projectKey: String, failure: TaskFailure?) {
        synchronized(lock) {
            val value = mutableState.value
            dropLocked(projectKey, failure, value)
        }
        if (failure == TaskFailure.PROJECT_GONE) projectsReload()
    }

    /** Under [lock]. [current] is the snapshot being modified, or the live one. */
    private fun dropLocked(projectKey: String, failure: TaskFailure?, current: WorkspaceTasks = mutableState.value) {
        epochs[projectKey] = (epochs[projectKey] ?: 0) + 1
        var value = current
        if (value.lists.containsKey(projectKey)) {
            value = value.copy(lists = value.lists + (projectKey to ProjectTasks(failure = failure)))
        }
        value.cards.keys.filter { it.startsWith("$projectKey-") }.forEach { key ->
            value = value.copy(cards = value.cards + (key to TaskCardState(failure = failure)))
        }
        mutableState.value = value
    }

    /** A task the server has just made, put into its list, which is by number. */
    fun add(item: TaskItem, projectKey: String, epoch: Int): Boolean {
        val reread = synchronized(lock) {
            if (!isSameLocked(projectKey, epoch)) return false
            var value = mutableState.value.copy(cards = mutableState.value.cards + (item.key to TaskCardState(item = item)))
            val rows = value.lists[projectKey]?.items
            if (rows != null && rows.none { it.id == item.id }) {
                val index = rows.indexOfFirst { it.number > item.number }.let { if (it < 0) rows.size else it }
                val changed = rows.toMutableList().apply { add(index, item) }
                value = value.copy(lists = value.lists + (projectKey to ProjectTasks(changed, value.lists[projectKey]?.failure)))
            }
            mutableState.value = value
            reading.containsKey(TaskRead.ListRead(projectKey))
        }
        // A read that is out may have been asked before the task existed.
        if (reread) readList(projectKey)
        return true
    }
}
