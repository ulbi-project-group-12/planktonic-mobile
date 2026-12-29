package app.mobile.tasks

import app.mobile.api.apis.TasksApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.TaskCreateRequest
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.leaving
import app.mobile.data.CreateAttempt
import app.mobile.di.ApplicationScope
import app.mobile.di.SingleShot
import app.mobile.json.Nullable
import java.io.IOException
import java.time.OffsetDateTime
import java.util.UUID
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
import kotlinx.coroutines.flow.update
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
    val column: TaskColumn,
    val authorId: String,
    val authorName: String,
    val assignee: TaskPerson?,
    val priority: String,
    val dueAt: OffsetDateTime?,
    val createdAt: OffsetDateTime,
    val version: Int,
) {
    val statusKind: TaskStatusKind get() = column.statusKind
    val priorityKind: TaskPriorityKind get() = TaskPriorityKind.of(priority)

    /** The deadline is an instant: no calendar day and no time zone. A finished task is never overdue. */
    fun isOverdue(now: OffsetDateTime): Boolean = dueAt != null && statusKind != TaskStatusKind.DONE && dueAt.isBefore(now)
}

fun TaskItem(task: TaskList200ResponseInner) = TaskItem(
    id = task.id.toString(),
    key = task.key,
    number = task.number,
    title = task.title,
    description = task.description,
    column = TaskColumn(task.column.id.toString(), task.column.name, task.column.category),
    authorId = task.author.id.toString(),
    authorName = task.author.name,
    assignee = task.assignee?.let { TaskPerson(it.id.toString(), it.name) },
    priority = task.priority,
    dueAt = task.dueAt,
    createdAt = task.createdAt,
    version = task.version,
)

/** The message a task was made from, as far as the reader may see it. */
data class TaskSource(
    /** Both ids are null when the reader cannot read the channel; an older server sends them also then. */
    val channelId: String?,
    val messageId: String?,
    val readable: Boolean,
    val deleted: Boolean,
    val authorName: String?,
    val preview: String?,
) {
    /** The channel to open. Null when the reader cannot read it. */
    val openChannelId: String? get() = channelId.takeIf { readable }
}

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
            else -> if (error.neverLeft()) OFFLINE else UNAVAILABLE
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
    /** What the card's pickers offer, by project. */
    val columns: Map<String, TaskChoices<TaskColumn>> = emptyMap(),
    val people: Map<String, TaskChoices<TaskPerson>> = emptyMap(),
    /** The saves that run or failed, and what is typed, by task key (UL-637, UL-1048). */
    val edits: Map<String, Map<TaskField, TaskEdit>> = emptyMap(),
    val drafts: Map<String, Map<TaskField, TaskDraft>> = emptyMap(),
    /** Whose tasks these are: an edit goes back to the place it was seen in, never to the one open by then. */
    val place: Place? = null,
) {
    /** The head of a card, with the values that are being saved. */
    fun item(route: TaskRoute): TaskItem? = server(route)?.let(::overlaid)

    /** The rows of a list, with the values that are being saved. */
    fun rows(projectKey: String): List<TaskItem>? = lists[projectKey]?.items?.let { if (edits.isEmpty()) it else it.map(::overlaid) }

    private fun overlaid(task: TaskItem): TaskItem =
        edits[task.key]?.values.orEmpty().filter { it.isSaving && !it.refused }.fold(task) { shown, edit -> shown.with(edit.value) }

    /** Something the reader typed in this task is only here. */
    fun hasUnsavedText(taskKey: String): Boolean = drafts[taskKey]?.values.orEmpty().any { it.isChanged }

    /** Something of the reader's is only here: typed and not saved, or refused. */
    fun hasUnsaved(taskKey: String): Boolean = hasUnsavedText(taskKey) || edits[taskKey]?.values.orEmpty().any { it.trouble != null }

    /** As the server sent it: the newer of what the card's own read and the project's list brought. */
    fun server(route: TaskRoute): TaskItem? {
        val card = cards[route.taskKey]
        // A list may still name a task that its own read did not find.
        if (card?.failure == TaskFailure.TASK_GONE) return null
        val row = lists[route.projectKey]?.items?.firstOrNull { it.key == route.taskKey }
        val own = card?.item ?: return row
        return if (row != null && row.version > own.version) row else own
    }
}

/** What was lost of a project so far, to tell later whether an answer is older than a loss. */
class TaskLosses internal constructor(internal val epoch: Int, internal val count: Int)

/** One workspace in one sign-in. */
data class Place(val signIn: Int, val slug: String)

private sealed interface TaskRead {
    data class ListRead(val projectKey: String) : TaskRead
    data class CardRead(val route: TaskRoute) : TaskRead
    data class ColumnsRead(val projectKey: String) : TaskRead
    data class PeopleRead(val projectKey: String) : TaskRead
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
    @param:SingleShot private val singleShotApi: SessionApi<TasksApi>,
    private val signIns: SignIns,
    @param:ApplicationScope private val scope: CoroutineScope,
    /** Every answer about a task is told to the plaques under messages (UL-643), with the moment its request went out. */
    val plaques: TaskPlaques = TaskPlaques(),
    private val attempts: TaskAttempts = TaskAttempts(),
) : SignOutHook {
    private val placesLock = Any()
    private val places = mutableMapOf<Place, WorkspaceTaskStore>()

    /** What is not saved outlives the stores: each visit to a workspace makes a new one. */
    private val unsaved = mutableMapOf<Place, UnsavedTasks>()
    private val texts = MutableStateFlow<Map<Place, List<UnsavedText>>>(emptyMap())

    /** The typed texts that the server does not have, by workspace, for the saved state of the screen. */
    val unsavedTexts: StateFlow<Map<Place, List<UnsavedText>>> = texts.asStateFlow()

    /** Tells the texts of a former process from those that are still here. */
    val process: String = UUID.randomUUID().toString()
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

    /** What the reader changes in the tasks of [place]; null once its sign-in is over. */
    fun unsaved(place: Place): UnsavedTasks? = synchronized(placesLock) { if (place.signIn == signIns.current) unsavedLocked(place) else null }

    /** The new task of one form, until it is known what became of it (UL-1063). It outlives the form and the stores. */
    fun attempt(signIn: Int, slug: String, form: String): CreateAttempt<NewTaskContent> = attempts.of(Place(signIn, slug) to form)

    /** Texts that a former process of the same sign-in had not saved. A sign-out comes before it or wipes them. */
    fun restoreTexts(signIn: Int, saved: List<UnsavedText>) = synchronized(placesLock) {
        if (signIn == signIns.current) saved.forEach { unsavedLocked(Place(signIn, it.slug)).restore(it) }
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

    /** What the pickers of a card offer. */
    fun readChoices(slug: String, projectKey: String) {
        val signIn = signIns.current ?: return
        store(signIn, slug).run {
            readColumns(projectKey)
            readPeople(projectKey)
        }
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
        store(signIn, slug).projectAdded(projectKey.uppercase())
    }

    /** `project:removed`: out of the project, its tasks show again only if the server hands them out. */
    fun projectRemoved(slug: String, projectKey: String) {
        val signIn = signIns.current ?: return
        store(signIn, slug).askAnew(projectKey.uppercase())
    }

    /** The moment a request for the list of projects goes out, for [keepProjects]. */
    fun asking(): Long = plaques.asking()

    /** A read of the projects that went out at [askedAt] succeeded and these are all of them. */
    fun keepProjects(slug: String, projectKeys: Set<String>, askedAt: Long? = null) {
        val signIn = signIns.current ?: return
        plaques.listed(slug, projectKeys.map { it.uppercase() }.toSet(), askedAt ?: asking())
        store(signIn, slug).keepProjects(projectKeys.map { it.uppercase() }.toSet())
    }

    /** The reader lost these channels (ids in any case), by an event or by a list that lacks them. */
    fun channelsLost(channelIds: Collection<String>, slug: String? = null) {
        plaques.refuse(channelIds)
        val signIn = signIns.current ?: return
        val lost = channelIds.map { it.lowercase() }.toSet()
        synchronized(placesLock) {
            places.values.filter { it.place.signIn == signIn && (slug == null || it.place.slug == slug) }
        }.forEach { it.channelsLost(lost) }
    }

    /** A list of the workspace [slug] has these channels. */
    fun channelsListed(slug: String, channelIds: Collection<String>) = plaques.place(slug, channelIds)

    /** Whether this exact sign-in and workspace still has its store; a retired one is never made again. */
    fun isLive(signIn: Int, slug: String): Boolean = synchronized(placesLock) {
        places[Place(signIn, slug)]?.isLive == true
    }

    /**
     * A task the server has just made or found, put into the list of the [store] that was there when it was asked for, and
     * only if neither it nor its project was lost [since]. A later visit to the workspace has another store.
     */
    suspend fun add(store: WorkspaceTaskStore, item: TaskItem, projectKey: String, since: TaskLosses): Boolean =
        signIns.boundOr(false, store.place.signIn) { write { store.add(item, projectKey.uppercase(), since) } }

    /**
     * One create POST through the single-shot client: it is never repeated by the network stack. With the [key] of an earlier
     * one it is the same request, and the server answers with the task it has made. [mayLeave] is asked last
     * of all, in one step with the moment the answer is judged by; a no is a [NotSentException]. The message [source]
     * gets its plaque in one step with the answer, wherever the reader is by then.
     */
    suspend fun create(
        signIn: Int,
        slug: String,
        content: NewTaskContent,
        key: UUID,
        source: MessageRef? = null,
        mayLeave: suspend () -> Boolean = { true },
    ): TaskItem = signIns.bound(signIn) {
        var askedAt = 0L
        val answer = leaving({ write { mayLeave().also { if (it) askedAt = asking() } } }) {
            singleShotApi {
                val message = source?.let { UUID.fromString(it.messageId) }
                taskCreate(slug, content.projectKey, TaskCreateRequest(title = content.title, clientRequestId = Nullable(key), description = content.details, sourceMessageId = message))
            }
        }
        val item = TaskItem(answer)
        write { if (source != null) plaques.made(slug, source, item, askedAt) else plaques.learn(slug, listOf(item), askedAt) }
        item
    }

    /** Asks the store itself; used by tests and by the sheet. */
    fun store(signIn: Int, slug: String): WorkspaceTaskStore = synchronized(placesLock) {
        places.getOrPut(Place(signIn, slug)) { newStore(Place(signIn, slug)) }
    }

    private fun newStore(place: Place) = WorkspaceTaskStore(place, tasksApi, signIns, scope, unsavedLocked(place), plaques) { reloads.trySend(Unit) }

    /** Its requests are never repeated by the network stack: "never left" has to mean it. */
    private fun unsavedLocked(place: Place) = unsaved.getOrPut(place) {
        UnsavedTasks(place, singleShotApi, signIns, scope, plaques) { kept ->
            texts.update { if (kept.isEmpty()) it - place else it + (place to kept) }
        }
    }

    override suspend fun onSignOut() {
        synchronized(placesLock) {
            places.values.forEach { it.retire() }
            places.clear()
            unsaved.values.forEach { it.end() }
            unsaved.clear()
            texts.value = emptyMap()
        }
        attempts.clear()
    }
}

/** The mutable runtime behind one immutable [WorkspaceTasks] snapshot flow. */
class WorkspaceTaskStore internal constructor(
    internal val place: Place,
    private val tasksApi: SessionApi<TasksApi>,
    private val signIns: SignIns,
    private val scope: CoroutineScope,
    private val unsaved: UnsavedTasks,
    private val plaques: TaskPlaques,
    private val projectsReload: () -> Unit,
) {
    /** Shared with what is not saved, and so with the other stores of this workspace. */
    private val lock = unsaved.lock
    private val mutableState = MutableStateFlow(WorkspaceTasks(place = place))
    val state: StateFlow<WorkspaceTasks> = mutableState.asStateFlow()

    private val shown = mutableSetOf<TaskRoute>()
    private val epochs = mutableMapOf<String, Int>()
    private val reading = mutableMapOf<TaskRead, Job>()
    private val wanted = mutableSetOf<TaskRead>()
    private val channelLosses = mutableMapOf<String, Int>()

    /** The tasks the server refused by themselves, and when: a list asked before says nothing about them. */
    private val taskLosses = mutableMapOf<String, Int>()
    private var lossCount = 0

    /** The number of the last read of a card that was refused, in the order of asking. */
    private val cardRefusals = mutableMapOf<String, Int>()
    private var cardAsks = 0

    /** How often the reader was let into each project. */
    private val returns = mutableMapOf<String, Int>()
    private var retired = false

    init {
        synchronized(lock) {
            unsaved.enterLocked(this)
            showUnsavedLocked()
        }
    }

    val workspaceSlug: String get() = place.slug

    /** For tests. */
    val isReading: Boolean get() = synchronized(lock) { reading.isNotEmpty() }

    fun retire() = synchronized(lock) {
        retired = true
        unsaved.leaveLocked(this)
        mutableState.value = WorkspaceTasks()
        shown.clear()
    }

    val isLive: Boolean get() = synchronized(lock) { !retired }

    fun epoch(projectKey: String): Int = synchronized(lock) { epochs[projectKey] ?: 0 }

    fun losses(projectKey: String): TaskLosses = synchronized(lock) { TaskLosses(epochs[projectKey] ?: 0, lossCount) }

    /** How many reads of cards were asked so far. */
    fun cardsAsked(): Int = synchronized(lock) { cardAsks }

    /** Whether a read of this card that was asked after the first [asked] ones was refused. */
    fun isCardRefused(route: TaskRoute, asked: Int): Boolean = synchronized(lock) { (cardRefusals[route.taskKey] ?: 0) > asked }

    fun returns(projectKey: String): Int = synchronized(lock) { returns[projectKey] ?: 0 }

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

    /** Reads a task that the server has just named: a refusal from before that says nothing. */
    fun readNamed(route: TaskRoute): Job? {
        synchronized(lock) {
            val cards = mutableState.value.cards
            if (!retired && cards[route.taskKey]?.failure?.isLoss == true) mutableState.value = mutableState.value.copy(cards = cards - route.taskKey)
        }
        return readCard(route)
    }

    fun readColumns(projectKey: String): Job? {
        synchronized(lock) { if (!retired) mutableState.update { it.copy(columns = it.columns + (projectKey to TaskChoices(it.columns[projectKey]?.items))) } }
        return start(TaskRead.ColumnsRead(projectKey))
    }

    fun readPeople(projectKey: String): Job? {
        synchronized(lock) { if (!retired) mutableState.update { it.copy(people = it.people + (projectKey to TaskChoices(it.people[projectKey]?.items))) } }
        return start(TaskRead.PeopleRead(projectKey))
    }

    // For what is not saved, under [lock]

    internal fun showUnsavedLocked() {
        mutableState.value = mutableState.value.copy(edits = unsaved.edits, drafts = unsaved.drafts)
    }

    internal fun server(route: TaskRoute): TaskItem? = mutableState.value.server(route)

    /** The newest copy of a task, for its card and its row. What is not shown is not brought back. */
    internal fun putLocked(item: TaskItem, projectKey: String) {
        var value = mutableState.value
        if (value.server(TaskRoute(projectKey, item.key)) == null) return
        value.cards[item.key]?.let { value = value.copy(cards = value.cards + (item.key to it.copy(item = item))) }
        value.lists[projectKey]?.items?.let { rows ->
            val index = rows.indexOfFirst { it.id == item.id }
            if (index >= 0) {
                val changed = rows.toMutableList().also { it[index] = item }
                value = value.copy(lists = value.lists + (projectKey to ProjectTasks(changed, value.lists[projectKey]?.failure)))
            }
        }
        mutableState.value = value
        value.server(TaskRoute(projectKey, item.key))?.let(unsaved::settleLocked)
    }

    /** The answer to a save said that the task, or its project, is not there for the reader. */
    internal fun lostLocked(route: TaskRoute, failure: TaskFailure) {
        if (failure == TaskFailure.TASK_GONE) return taskGoneLocked(route)
        dropLocked(route.projectKey, failure)
        projectsReload()
    }

    /** This Android shell shows a card in one place; replacing the route is enough. */
    fun show(route: TaskRoute?) = synchronized(lock) {
        shown.clear()
        if (route != null) shown += route
    }

    fun hide(route: TaskRoute): Unit = synchronized(lock) {
        shown.remove(route)
        unsaved.closeUntouchedLocked(route.taskKey)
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

    fun projectAdded(projectKey: String) {
        synchronized(lock) { returns[projectKey] = (returns[projectKey] ?: 0) + 1 }
        readProject(projectKey)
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
            // Kept from an earlier visit to the workspace, and not read since.
            unsaved.edits.keys.forEach { result += it.substringBefore('-') }
            reading.keys.forEach { read ->
                result += when (read) {
                    is TaskRead.ListRead -> read.projectKey
                    is TaskRead.CardRead -> read.route.projectKey
                    is TaskRead.ColumnsRead -> read.projectKey
                    is TaskRead.PeopleRead -> read.projectKey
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
            is TaskRead.ColumnsRead -> performChoices(
                read.projectKey,
                { slug -> boardColumnList(slug, read.projectKey).map { TaskColumn(it.id.toString(), it.name, it.category) } },
                { state, change -> state.copy(columns = state.columns + (read.projectKey to change(state.columns[read.projectKey] ?: TaskChoices()))) },
            )
            is TaskRead.PeopleRead -> performChoices(
                read.projectKey,
                { slug -> taskListAssignees(slug, read.projectKey).map { TaskPerson(it.id.toString(), it.name) } },
                { state, change -> state.copy(people = state.people + (read.projectKey to change(state.people[read.projectKey] ?: TaskChoices()))) },
            )
        }
    }

    private suspend fun <T> performChoices(
        projectKey: String,
        ask: suspend TasksApi.(String) -> List<T>,
        put: (WorkspaceTasks, (TaskChoices<T>) -> TaskChoices<T>) -> WorkspaceTasks,
    ) {
        if (!isLive) return
        val epoch = epoch(projectKey)
        try {
            val change: (TaskChoices<T>) -> TaskChoices<T> = try {
                val items = signIns.bound(place.signIn) { tasksApi { ask(place.slug) } };
                { TaskChoices(items) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (over: SignInChangedException) {
                throw over
            } catch (error: Exception) {
                val failure = TaskFailure.of(error);
                // Whether the task itself may be shown is for its own read to say.
                { TaskChoices(if (failure.isLoss) null else it.items, failure) }
            }
            signIns.bound(place.signIn) {
                write { synchronized(lock) { if (isSameLocked(projectKey, epoch)) mutableState.value = put(mutableState.value, change) } }
            }
        } catch (_: SignInChangedException) {
        }
    }

    private suspend fun performList(projectKey: String) {
        if (!isLive) return
        val (epoch, losses) = synchronized(lock) { (epochs[projectKey] ?: 0) to lossCount }
        val askedAt = plaques.asking()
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
                            plaques.learn(place.slug, answer.map(::TaskItem), askedAt)
                            val (gone, there) = answer.map(::TaskItem).partition { (taskLosses[it.key] ?: 0) > losses }
                            // The answer says which tasks there are; what is known newer than it stays as it is.
                            val items = there.map(unsaved::newestLocked)
                            // Only a list asked after the refusal can say that such a task is back.
                            if (gone.isNotEmpty()) wanted += TaskRead.ListRead(projectKey)
                            mutableState.value = mutableState.value.copy(
                                lists = mutableState.value.lists + (projectKey to ProjectTasks(items = items)),
                            )
                            items.forEach { if (it.key in unsaved.edits || it.key in unsaved.drafts) unsaved.settleLocked(it) }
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
        val (losses, ask) = synchronized(lock) { lossCount to ++cardAsks }
        val askedAt = plaques.asking()
        try {
            val answer = signIns.bound(place.signIn) {
                tasksApi { taskGetByKey(place.slug, route.projectKey, route.taskKey) }
            }
            if (answer.key != route.taskKey) throw IOException("Another task was answered")
            signIns.bound(place.signIn) {
                write {
                    val reread = synchronized(lock) {
                        if (!isSameLocked(route.projectKey, epoch)) {
                            false
                        } else if ((taskLosses[route.taskKey] ?: 0) > losses) {
                            // A save was told meanwhile that the task is gone: only a read asked later can say that it is back.
                            true
                        } else {
                            plaques.learn(place.slug, listOf(TaskItem(answer)), askedAt)
                            // It can be older than the answer to a save that went out after it was asked.
                            val item = unsaved.newestLocked(TaskItem(answer))
                            val source = answer.sourceMessage?.let {
                                TaskSource(
                                    channelId = it.channelId?.toString(),
                                    messageId = it.messageId?.toString(),
                                    readable = it.channelReadable,
                                    deleted = it.deleted,
                                    authorName = it.authorName,
                                    preview = it.preview,
                                )
                            }
                            val lostAfter = source?.channelId?.let { (channelLosses[it.lowercase()] ?: 0) > losses } == true
                            val card = TaskCardState(item = item, source = if (lostAfter) null else source)
                            mutableState.value = mutableState.value.copy(cards = mutableState.value.cards + (route.taskKey to card))
                            putLocked(item, route.projectKey)
                            if (route in shown) readMissingChoicesLocked(route.projectKey)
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
                            val failure = TaskFailure.of(error)
                            if (failure.isLoss) cardRefusals[route.taskKey] = ask
                            if (isSameLocked(route.projectKey, epoch)) {
                                val value = mutableState.value
                                when {
                                    failure == TaskFailure.TASK_GONE -> {
                                        taskGoneLocked(route)
                                        unsaved.refuseLocked { it == route.taskKey }
                                    }
                                    failure.isLoss -> {
                                        dropLocked(route.projectKey, failure, value.copy(cards = value.cards + (route.taskKey to TaskCardState())))
                                        if (failure == TaskFailure.PROJECT_GONE) projectsReload()
                                    }
                                    value.cards[route.taskKey]?.failure?.isLoss != true -> {
                                        val card = value.cards[route.taskKey] ?: TaskCardState()
                                        mutableState.value = value.copy(cards = value.cards + (route.taskKey to card.copy(failure = failure)))
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (_: SignInChangedException) {
            }
        }
    }

    private fun taskGoneLocked(route: TaskRoute) {
        lossCount += 1
        taskLosses[route.taskKey] = lossCount
        plaques.lose(place.slug, route.taskKey)
        val value = mutableState.value
        val list = value.lists[route.projectKey]
        mutableState.value = value.copy(
            lists = if (list?.items == null) value.lists else value.lists + (route.projectKey to list.copy(items = list.items.filterNot { it.key == route.taskKey })),
            cards = value.cards + (route.taskKey to TaskCardState(failure = TaskFailure.TASK_GONE)),
        )
    }

    /** They went with a lost project, or their read failed. */
    private fun readMissingChoicesLocked(projectKey: String) {
        if (mutableState.value.columns[projectKey].let { it == null || it.failure != null }) readColumns(projectKey)
        if (mutableState.value.people[projectKey].let { it == null || it.failure != null }) readPeople(projectKey)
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
        plaques.lose(place.slug, projectKey)
        var value = current.copy(columns = current.columns - projectKey, people = current.people - projectKey)
        if (value.lists.containsKey(projectKey)) {
            value = value.copy(lists = value.lists + (projectKey to ProjectTasks(failure = failure)))
        }
        value.cards.keys.filter { it.startsWith("$projectKey-") }.forEach { key ->
            value = value.copy(cards = value.cards + (key to TaskCardState(failure = failure)))
        }
        mutableState.value = value
        unsaved.refuseLocked { it.startsWith("$projectKey-") }
    }

    /** A task the server has just made, put into its list, which is by number. The answer to a repeat can be of one that is here. */
    fun add(made: TaskItem, projectKey: String, since: TaskLosses): Boolean {
        val reread = synchronized(lock) {
            if (!isSameLocked(projectKey, since.epoch) || (taskLosses[made.key] ?: 0) > since.count) return false
            // It can be edited before any read of it, and a read can have been faster than this answer.
            val item = unsaved.newestLocked(made)
            var value = mutableState.value.let { it.copy(cards = it.cards + (item.key to TaskCardState(item = item, source = it.cards[item.key]?.source))) }
            val rows = value.lists[projectKey]?.items
            if (rows != null) {
                val others = rows.filterNot { it.id == item.id }
                val index = others.indexOfFirst { it.number > item.number }.let { if (it < 0) others.size else it }
                val changed = others.toMutableList().apply { add(index, item) }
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
