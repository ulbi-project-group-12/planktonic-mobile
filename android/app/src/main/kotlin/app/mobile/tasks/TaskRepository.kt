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
import app.mobile.chats.peekCode
import app.mobile.data.CreateAttempt
import app.mobile.di.ApplicationScope
import app.mobile.di.SingleShot
import app.mobile.files.UploadApiException
import app.mobile.realtime.UnconfirmedRows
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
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
    fun isOverdue(now: OffsetDateTime): Boolean = isOverdue(dueAt, column, now)
}

internal fun isOverdue(dueAt: OffsetDateTime?, column: TaskColumn, now: OffsetDateTime): Boolean =
    dueAt != null && column.statusKind != TaskStatusKind.DONE && dueAt.isBefore(now)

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

    /** The whole workspace, refused to any request (UL-1095). */
    WORKSPACE_GONE,
    OFFLINE,
    UNAVAILABLE;

    /** The server took it from the reader: nothing of it is shown until a read succeeds. */
    val isLoss: Boolean get() = this == FORBIDDEN || this == PROJECT_GONE || this == TASK_GONE || this == WORKSPACE_GONE

    companion object {
        fun of(error: Throwable): TaskFailure = when (error) {
            is HttpException -> when {
                // Of the account: it says nothing of the project.
                error.isOfAccount() -> UNAVAILABLE
                // Of something before the api, which says nothing at all.
                isBareRefusal(error.code(), error.peekCode()) -> UNAVAILABLE
                error.code() == 403 -> FORBIDDEN
                error.code() == 404 && error.peekCode() == "task.not_found" -> TASK_GONE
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
    /** The workspace was refused, to whatever request: nothing of it shows (UL-1095). */
    val isRefused: Boolean = false,
    /** The projects that were refused by themselves, and why. */
    val closed: Map<String, TaskFailure> = emptyMap(),
    /** "My work" (UL-661); null until it was on screen. */
    val mine: MyTasks? = null,
) {
    /** Why nothing of a project shows, and nothing is sent there. Null: the reader is in it, for all that is known. */
    fun block(projectKey: String): TaskFailure? = if (isRefused) TaskFailure.WORKSPACE_GONE else closed[projectKey]

    /** The head of a card, with the values that are being saved. */
    fun item(route: TaskRoute): TaskItem? = server(route)?.let(::overlaid)

    /** The rows of a list, with the values that are being saved. */
    fun rows(projectKey: String): List<TaskItem>? = lists[projectKey]?.items?.let { if (edits.isEmpty()) it else it.map(::overlaid) }

    private fun overlaid(task: TaskItem): TaskItem =
        edits[task.key]?.values.orEmpty().filter { it.isSaving && !it.refused }.fold(task) { shown, edit -> shown.with(edit.value) }

    /** Something the reader typed in this task is only here. */
    fun hasUnsavedText(taskKey: String): Boolean =
        drafts[taskKey]?.values.orEmpty().any { it.isChanged } || edits[taskKey]?.values.orEmpty().any { it.trouble != null && it.value.typed != null }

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

/** What the server says to whoever wants to open a task. */
enum class TaskSight { OPEN, GONE, UNCLEAR }

/** One workspace in one sign-in. */
data class Place(val signIn: Int, val slug: String)

internal sealed interface TaskRead {
    val projectKey: String

    data class ListRead(override val projectKey: String) : TaskRead
    data class CardRead(val route: TaskRoute) : TaskRead {
        override val projectKey: String get() = route.projectKey
    }

    data class ColumnsRead(override val projectKey: String) : TaskRead
    data class PeopleRead(override val projectKey: String) : TaskRead

    /** The reader's tasks of all projects (UL-661): of the workspace, not of a project. */
    data object MineRead : TaskRead {
        override val projectKey: String get() = WorkspaceTaskStore.WORKSPACE
    }
}

/**
 * The tasks of one sign-in and workspace, in memory only (UL-635): a list for each project that was
 * opened and a card for each task. Reads of one list or card never overlap: one is out and at most
 * one more waits; a connect gives one that is out another job. An answer is stored only while the sign-in is the one it was asked in and its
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
        return store(signIn, slug).run {
            begin(projectKey.uppercase())
            readList(projectKey)
        }
    }

    /** Reads one card. */
    fun readCard(slug: String, route: TaskRoute): Job? {
        val signIn = signIns.current ?: return null
        return store(signIn, slug).run {
            begin(route.projectKey)
            readCard(route)
        }
    }

    /** What the pickers of a card offer. */
    fun readChoices(slug: String, projectKey: String) {
        val signIn = signIns.current ?: return
        store(signIn, slug).run {
            begin(projectKey)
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

    /** "My work" of the workspace came on screen, and is read, or left it: events and reconnects read what is shown. */
    fun showMine(slug: String, isShown: Boolean) {
        val signIn = signIns.current ?: return
        store(signIn, slug).showMine(isShown)
    }

    /** Reads the reader's tasks of all projects, because they ask for them. */
    fun readMine(slug: String): Job? = signIns.current?.let { store(it, slug).readMine() }

    private val accessState = MutableStateFlow(0L)

    /** Grows when [lostAt] or [returnsOf] may say something else, whoever heard it. */
    val accessChanges: StateFlow<Long> = accessState.asStateFlow()

    /** How often a project that was lost, or that an earlier list lacked, let the reader in again: what was read before then may miss something of it. */
    fun returnsOf(slug: String): Long = access(slug)?.let { kept -> synchronized(kept.lock) { kept.returns } } ?: 0

    /**
     * What was asked for up to this moment, by [asking], says nothing of the project any more. With null, of a project nobody can name: any that was
     * refused may be it, and any that the last list of them lacks.
     */
    fun lostAt(slug: String, projectKey: String?): Long = access(slug)?.let { kept -> synchronized(kept.lock) { kept.lostAtLocked(projectKey?.uppercase()) } } ?: 0

    private var isConnected = true

    /** A connect, before its reads: the rows of the lists go by [UnconfirmedRows]. */
    fun connected(): Unit = synchronized(placesLock) {
        isConnected = true
        places.values.forEach { it.connected() }
    }

    fun disconnected(): Unit = synchronized(placesLock) {
        isConnected = false
        places.values.forEach { it.disconnected() }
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

    /**
     * `project:removed`, the newest word there is: out of the project, its tasks show again only if the server hands them
     * out. Also of a workspace that is not on screen: something may still wait to be sent there.
     */
    fun projectRemoved(slug: String, projectKey: String) {
        val kept = access(slug) ?: return
        synchronized(kept.lock) { kept.projectRemovedLocked(projectKey.uppercase()) }
    }

    /** The moment a request goes out, for whatever its answer may say of the reader's place. */
    fun asking(): Long = plaques.asking()

    /**
     * A read of the projects that went out at [askedAt] succeeded and these are all of them. [joined]: those the reader is
     * in. Only members read tasks, so another one is as good as gone, also if a workspace admin sees it.
     */
    fun keepProjects(slug: String, projectKeys: Set<String>, askedAt: Long? = null, joined: Set<String> = projectKeys) {
        val listed = projectKeys.map { it.uppercase() }.toSet()
        val asked = askedAt ?: asking()
        val kept = access(slug) ?: return
        plaques.listed(slug, listed, asked)
        synchronized(kept.lock) { kept.listedLocked(listed, joined.map { it.uppercase() }.toSet(), asked) }
    }

    /** Under the lock of the tasks of that place, which whoever hears it must not take again. */
    internal var onWord: (Place, ProjectWord) -> Unit = { _, _ -> }

    /** The chats of a refused workspace close too (UL-1100). In the write that has heard it. */
    internal var onWorkspaceRefused: suspend (slug: String) -> Unit = {}

    /**
     * The server refused the workspace to a request that went out at [askedAt], whatever it was for (UL-1095). The one place
     * where such a word goes: whoever hears it calls this in a write, see [hearingWorkspace].
     */
    suspend fun closeWorkspace(slug: String, askedAt: Long) = closeWorkspace(slug, askedAt, null)

    /** [by]: the read of the tasks that was refused, which is not asked again by itself. */
    private suspend fun closeWorkspace(slug: String, askedAt: Long, by: TaskRead?) {
        if (workspaceRefused(slug, askedAt, by)) onWorkspaceRefused(slug)
    }

    /** The part of the tasks. It closes whenever it was asked for (UL-1100). False without a sign-in. */
    fun workspaceRefused(slug: String, askedAt: Long): Boolean = workspaceRefused(slug, askedAt, null)

    private fun workspaceRefused(slug: String, askedAt: Long, by: TaskRead?): Boolean {
        val kept = access(slug) ?: return false
        synchronized(kept.lock) { kept.workspaceRefusedLocked(askedAt, by) }
        return true
    }

    /** The same for one project, see [projectLossOf]. [listsFollow]: the list of projects is being read, or will be, by the caller. */
    fun projectRefused(slug: String, projectKey: String, loss: TaskFailure, askedAt: Long, listsFollow: Boolean = false) {
        val kept = access(slug) ?: return
        synchronized(kept.lock) { kept.projectRefusedLocked(projectKey.uppercase(), loss, askedAt, listsFollow = listsFollow) }
    }

    /**
     * Whether the reader may open the task, also in a workspace that is not on screen (UL-671). Nothing of the answer is kept; what a refusal says of the
     * project or the workspace closes them, as that of any read does, and a task that is gone is told to [plaques].
     */
    suspend fun find(signIn: Int, slug: String, route: TaskRoute): TaskSight = signIns.boundOr(TaskSight.UNCLEAR, signIn) {
        val askedAt = asking()
        try {
            tasksApi { taskGetByKey(slug, route.projectKey, route.taskKey) }
            TaskSight.OPEN
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: Exception) {
            val loss = projectLossOf(error)
            if (loss != null) withContext(NonCancellable) {
                write { if (error.namesNoWorkspace()) closeWorkspace(slug, askedAt) else projectRefused(slug, route.projectKey, loss, askedAt) }
            }
            val isGone = TaskFailure.of(error) == TaskFailure.TASK_GONE
            // Whatever names it hears that.
            if (isGone) withContext(NonCancellable) { write { plaques.lose(slug, route.taskKey) } }
            if (loss != null || isGone) TaskSight.GONE else TaskSight.UNCLEAR
        }
    }

    /** What is known of a workspace that is not on screen, too. */
    private fun access(slug: String): UnsavedTasks? = signIns.current?.let { unsaved(Place(it, slug)) }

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
        val answer = try {
            leaving({ write { mayLeave().also { if (it) askedAt = asking() } } }) {
                singleShotApi {
                    val message = source?.let { UUID.fromString(it.messageId) }
                    taskCreate(slug, content.projectKey, TaskCreateRequest(title = content.title, clientRequestId = Nullable(key), description = content.details, sourceMessageId = message))
                }
            }
        } catch (error: HttpException) {
            if (error.namesNoWorkspace()) write { closeWorkspace(slug, askedAt) }
            else projectLossOf(error)?.let { write { projectRefused(slug, content.projectKey, it, askedAt) } }
            throw error
        }
        val item = TaskItem(answer)
        write { if (source != null) plaques.made(slug, source, item, askedAt) else plaques.learn(slug, listOf(item), askedAt) }
        item
    }

    /** Asks the store itself; used by tests and by the sheet. */
    fun store(signIn: Int, slug: String): WorkspaceTaskStore = synchronized(placesLock) {
        places.getOrPut(Place(signIn, slug)) { newStore(Place(signIn, slug)) }
    }

    private fun newStore(place: Place) = WorkspaceTaskStore(place, tasksApi, signIns, scope, unsavedLocked(place), plaques, { askedAt, by -> closeWorkspace(place.slug, askedAt, by) }) { reloads.trySend(Unit) }
        .also { if (!isConnected) it.disconnected() }

    /** Its requests are never repeated by the network stack: "never left" has to mean it. */
    private fun unsavedLocked(place: Place) = unsaved.getOrPut(place) {
        UnsavedTasks(place, singleShotApi, signIns, scope, plaques, onAccess = { accessState.update { it + 1 } }, closeWorkspace = { closeWorkspace(place.slug, it) }, onWord = { onWord(place, it) }) { kept ->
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
    private val closeWorkspace: suspend (askedAt: Long, by: TaskRead) -> Unit,
    private val projectsReload: () -> Unit,
) {
    /** Shared with what is not saved, and so with the other stores of this workspace. */
    private val lock = unsaved.lock
    private val mutableState = MutableStateFlow(WorkspaceTasks(place = place))
    val state: StateFlow<WorkspaceTasks> = mutableState.asStateFlow()

    private val shown = mutableSetOf<TaskRoute>()
    private var isMineShown = false
    private val access get() = unsaved.access

    /** How often reads of a project, or of the [WORKSPACE], started by themselves after a refusal, until [begin] or [renewLocked]. */
    private val rounds = mutableMapOf<String, Int>()

    /** The projects that are closed, and one of the store's own reads was refused meanwhile. */
    private val refusedReads = mutableSetOf<String>()

    /** Found gone, and the lists were asked for it: not once more, until [begin]. They can go on naming it. */
    private val askedLists = mutableSetOf<String>()

    /** Pickers that were refused though the project was read again: they wait for [begin], or they and the card could ask in turns without end. */
    private val refusedChoices = mutableSetOf<TaskRead>()
    private val reading = mutableMapOf<TaskRead, Reading>()
    private val wanted = mutableSetOf<TaskRead>()

    /** How long the server wants to be left alone by a read that it has just refused (429). */
    private val waits = mutableMapOf<TaskRead, Long>()

    /** Reads that are wanted once that time is over. One that is pressed for goes out at once in their place. */
    private val rests = mutableMapOf<TaskRead, Job>()

    /** The [epoch] in which the request of each read went out: the answer counts in no other. [ANSWERED] once it was taken in. */
    private val askedIn = mutableMapOf<TaskRead, Int>()
    private val channelLosses = mutableMapOf<String, Int>()

    /** The tasks the server refused by themselves, and when: a list asked before says nothing about them. */
    private val taskLosses = mutableMapOf<String, Int>()
    private var lossCount = 0

    /** The number of the last read of a card that was refused, in the order of asking. */
    private val cardRefusals = mutableMapOf<String, Int>()
    private var cardAsks = 0

    /** What the last failed read of a card ended with, whatever its screen says, and its number in the order of asking. */
    private val cardFailures = mutableMapOf<String, Pair<Int, TaskFailure>>()

    /** How often the reader was let into each project. */
    private val returns = mutableMapOf<String, Int>()
    private var retired = false
    private var isConnected = true

    /** When the last connect was: a list asked for before it says nothing, and the read that follows does. */
    private var connectedAt = 0L

    /** Of "My work" and of each project's list. An open card has no part in it. */
    private val unconfirmed = mutableMapOf<TaskRead, UnconfirmedRows>()

    init {
        synchronized(lock) {
            unsaved.enterLocked(this)
            showUnsavedLocked()
            showAccessLocked()
        }
    }

    val workspaceSlug: String get() = place.slug

    /** For tests. */
    val isReading: Boolean get() = synchronized(lock) { reading.isNotEmpty() }

    fun retire() = synchronized(lock) {
        retired = true
        unconfirmed.values.forEach { it.settle() }
        unsaved.leaveLocked(this)
        mutableState.value = WorkspaceTasks()
        shown.clear()
        isMineShown = false
    }

    val isLive: Boolean get() = synchronized(lock) { !retired }

    fun epoch(projectKey: String): Int = synchronized(lock) { access.losses(projectKey) }

    fun losses(projectKey: String): TaskLosses = synchronized(lock) { TaskLosses(access.losses(projectKey), lossCount) }

    /** Why nothing may be sent to the project now, also in a workspace that was left. */
    fun block(projectKey: String): TaskFailure? = synchronized(lock) { access.block(projectKey) }

    /** The reader, an event or a new connection asks: what is refused from now on is read again by itself once more. */
    fun begin(projectKey: String? = null): Unit = synchronized(lock) {
        if (projectKey == null) {
            rounds.clear()
            askedLists.clear()
            refusedChoices.clear()
        } else {
            for (scope in listOf(projectKey, MINE, WORKSPACE)) {
                rounds -= scope
                askedLists -= scope
            }
            refusedChoices.removeAll { it.projectKey == projectKey }
        }
    }

    /** How many reads of cards were asked so far. */
    fun cardsAsked(): Int = synchronized(lock) { cardAsks }

    /** Whether a read of this card that was asked after the first [asked] ones was refused. */
    fun isCardRefused(route: TaskRoute, asked: Int): Boolean = synchronized(lock) { (cardRefusals[route.taskKey] ?: 0) > asked }

    /** How a read of this card that was asked after the first [asked] ones failed. */
    fun cardFailure(route: TaskRoute, asked: Int): TaskFailure? = synchronized(lock) { cardFailures[route.taskKey]?.takeIf { it.first > asked }?.second }

    fun returns(projectKey: String): Int = synchronized(lock) { returns[projectKey] ?: 0 }

    private fun isSameLocked(projectKey: String, epoch: Int): Boolean = !retired && access.losses(projectKey) == epoch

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

    // "My work" (UL-661)

    fun showMine(isShown: Boolean) {
        synchronized(lock) { isMineShown = isShown && !retired }
        if (isShown) readMine()
    }

    /** The reader asks. */
    fun readMine(): Job? {
        begin(WORKSPACE)
        return synchronized(lock) { startMineLocked() }
    }

    /** Something happened that may have changed it. */
    internal fun readShownMine(): Unit = synchronized(lock) { if (isMineShown) startMineLocked() }

    private fun startMineLocked(): Job? {
        val job = start(TaskRead.MineRead) ?: return null
        mineLocked { it.copy(loading = true, failure = it.failure.takeIf { _ -> it.items != null }) }
        return job
    }

    private fun mineLocked(change: (MyTasks) -> MyTasks) {
        if (!retired) mutableState.value = mutableState.value.run { copy(mine = change(mine ?: MyTasks())) }
    }

    /** By itself, so not without end. The reader is told when it does not go out: rows may be missing. */
    private fun rereadMineLocked() {
        if (!isMineShown) return
        if (mayReadLocked(MINE)) startMineLocked() else mineLocked { if (it.loading) it else it.copy(failure = TaskFailure.UNAVAILABLE) }
    }

    /** The rows that [isLost] names go. Whether nothing is left, the next read says. */
    private fun cutMineLocked(rereads: Boolean = true, isLost: (MyTask) -> Boolean) {
        val items = mutableState.value.mine?.items ?: return
        val left = items.filterNot(isLost)
        if (left.size == items.size) return
        mineLocked { it.copy(items = if (rereads) left.ifEmpty { null } else left) }
        if (rereads) rereadMineLocked()
    }

    private suspend fun performMine() {
        if (!isLive) return
        val losses = synchronized(lock) { lossCount }
        val (epoch, askedAt) = leave(TaskRead.MineRead)
        try {
            val answer = signIns.bound(place.signIn) { tasksApi { taskListMine(place.slug) } }.map(::MyTask)
            signIns.bound(place.signIn) {
                write {
                    synchronized(lock) {
                        // Lost since: the read that follows the workspace's return tells.
                        if (!isSameLocked(WORKSPACE, epoch) || askedAt < connectedAt) return@synchronized
                        // The same for one project or task: only a read asked for later can have it.
                        val items = answer.filter { askedAt > unsaved.lostAtLocked(it.projectKey) && (taskLosses[it.key] ?: 0) <= losses }
                        unconfirmedOf(TaskRead.MineRead).settle()
                        mineLocked { it.copy(items = items.takeUnless { items.isEmpty() && answer.isNotEmpty() }, failure = null) }
                        askedIn[TaskRead.MineRead] = ANSWERED
                        unsaved.admitMineLocked(items.mapTo(mutableSetOf()) { it.projectKey }, askedAt)
                        if (items.size < answer.size) rereadMineLocked()
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SignInChangedException) {
        } catch (error: Exception) {
            try {
                signIns.bound(place.signIn) {
                    write {
                        val isRefusal = error is HttpException && error.refusesWorkspace()
                        synchronized(lock) {
                            noteLimitLocked(TaskRead.MineRead, error)
                            askedIn[TaskRead.MineRead] = ANSWERED
                            if (!isRefusal && isSameLocked(WORKSPACE, epoch)) {
                                failedLocked(TaskRead.MineRead, askedAt)
                                mineLocked { it.copy(failure = TaskFailure.of(error)) }
                            }
                        }
                        if (isRefusal) closeWorkspace(askedAt, TaskRead.MineRead)
                    }
                }
            } catch (_: SignInChangedException) {
            }
        }
    }

    // What was refused, under [lock]

    private fun showAccessLocked() {
        mutableState.value = mutableState.value.copy(isRefused = access.isRefused, closed = access.closed())
    }

    /** What is open of the project. */
    private fun openReadsLocked(projectKey: String): List<TaskRead> =
        listOfNotNull(TaskRead.ListRead(projectKey).takeIf { projectKey in mutableState.value.lists }) + shown.filter { it.projectKey == projectKey }.map(TaskRead::CardRead)

    private fun openProjectsLocked(): Set<String> = mutableState.value.lists.keys + shown.map { it.projectKey }

    /**
     * The project was refused to the read [by], or to some other request. [isSaid]: the reader is told why at once; without
     * it only when the reads of now do not let them in.
     */
    internal fun projectHeardLocked(projectKey: String, heard: TaskAccess.Heard, loss: TaskFailure, by: TaskRead?, isSaid: Boolean, listsFollow: Boolean) {
        val list = TaskRead.ListRead(projectKey)
        val open = openReadsLocked(projectKey)
        val hadRows = mutableState.value.lists[projectKey]?.items != null
        val isAgain = (rounds[projectKey] ?: 0) > 0
        val reads = when {
            // The reads that follow the workspace's return tell.
            access.isRefused -> emptyList()
            heard == TaskAccess.Heard.OUTDATED -> open
            by == list -> emptyList()
            // What is on its way was asked before this refusal, and says nothing any more.
            heard == TaskAccess.Heard.STILL_CLOSED -> open.filter { it in reading }
            // The rows went by the word of another read: their own tells.
            by is TaskRead.CardRead -> open.filter { it == list && (hadRows || it in reading) }
            isAgain -> open.filter { it == list }.ifEmpty { open }
            else -> open
        }
        val asks = reads.isNotEmpty() && mayReadLocked(projectKey)
        // Also when nothing closes: which of the two is so, a new read says, and until then its tasks do not show here.
        cutMineLocked { it.projectKey == projectKey }
        if (heard != TaskAccess.Heard.OUTDATED) {
            if (by != null) refusedReads += projectKey
            if (isAgain && (by is TaskRead.ColumnsRead || by is TaskRead.PeopleRead)) refusedChoices += by
            dropLocked(projectKey, access.block(projectKey).takeIf { isSaid || !asks })
        }
        if (asks) reads.forEach(::start)
        if (loss == TaskFailure.PROJECT_GONE && heard != TaskAccess.Heard.OUTDATED) {
            if (listsFollow) askedLists += projectKey else reloadListsLocked(projectKey)
        }
    }

    /** [by]: the read that was refused. It would only be refused again; the lists of the chats tell of the return, and then it is read. */
    internal fun workspaceHeardLocked(heard: TaskAccess.Heard, by: TaskRead? = null) {
        val open = openProjectsLocked().flatMap(::openReadsLocked) - setOfNotNull(by)
        val reads = if (heard == TaskAccess.Heard.STILL_CLOSED) open.filter { it in reading } else open
        val value = mutableState.value
        mutableState.value = value.copy(
            lists = value.lists.mapValues { ProjectTasks(failure = TaskFailure.WORKSPACE_GONE) },
            cards = value.cards.mapValues { TaskCardState(failure = TaskFailure.WORKSPACE_GONE) },
            columns = emptyMap(),
            people = emptyMap(),
            mine = value.mine?.let { MyTasks(loading = it.loading) },
        )
        showAccessLocked()
        if (reads.isNotEmpty() && mayReadLocked(WORKSPACE)) reads.forEach(::start)
        // Nothing is open here: some read has to tell all the same.
        if (open.isEmpty() && heard == TaskAccess.Heard.CLOSED) reloadListsLocked(WORKSPACE)
    }

    /** Reads that nobody asked for do not go on without end, whatever the server answers. */
    private fun mayReadLocked(scope: String): Boolean {
        val used = rounds[scope] ?: 0
        if (used >= MAX_ROUNDS) return false
        rounds[scope] = used + 1
        return true
    }

    /**
     * The access is back, so the next refusal has its reads again. Not when a read of this store was refused in between:
     * the return starts such reads, and they and it could go on in turns without end.
     */
    private fun renewLocked(projectKey: String) {
        if (!refusedReads.remove(projectKey)) rounds -= projectKey
    }

    private fun reloadListsLocked(scope: String) {
        if (askedLists.add(scope)) projectsReload()
    }

    /** The reader is let into [opened], or with null into the workspace. [listed]: the projects of a list that said so. [by]: the read that did. */
    internal fun openedLocked(opened: Set<String>?, listed: Set<String> = emptySet(), by: TaskRead? = null) {
        showAccessLocked()
        // What is missing in "My work" since the refusal.
        if (by != TaskRead.MineRead && opened?.isEmpty() != true && !isAnsweringLocked(TaskRead.MineRead)) rereadMineLocked()
        if (opened == null) rounds -= WORKSPACE
        for (projectKey in openProjectsLocked() + mutableState.value.cards.keys.map { it.substringBefore('-') }) {
            if (access.block(projectKey) != null) continue
            val isBack = opened == null || projectKey in opened
            if (isBack) {
                renewLocked(projectKey)
                forgetRefusalsLocked(projectKey)
            }
            // Also what is empty because its own read failed.
            if (isBack || projectKey in listed) readMissingLocked(projectKey)
        }
        // Of those that stay closed by themselves the reason is their own again.
        if (opened == null) mutableState.value.run {
            mutableState.value = copy(
                lists = lists.mapValues { (key, list) -> if (list.failure == TaskFailure.WORKSPACE_GONE) list.copy(failure = access.block(key)) else list },
                cards = cards.mapValues { (key, card) -> if (card.failure == TaskFailure.WORKSPACE_GONE) card.copy(failure = access.block(key.substringBefore('-'))) else card },
            )
        }
    }

    /** The project can be read: what was refused before says nothing now. */
    private fun forgetRefusalsLocked(projectKey: String) {
        fun isOver(failure: TaskFailure?) = failure?.isLoss == true && failure != TaskFailure.TASK_GONE
        val value = mutableState.value
        mutableState.value = value.copy(
            lists = value.lists.mapValues { (key, list) -> if (key == projectKey && isOver(list.failure)) ProjectTasks() else list },
            cards = value.cards.mapValues { (key, card) -> if (key.startsWith("$projectKey-") && isOver(card.failure)) TaskCardState() else card },
        )
    }

    /** The read is out, its answer is still to come, and the project was not lost since it was asked. */
    private fun isAnsweringLocked(read: TaskRead) =
        read in reading && (askedIn[read] ?: access.losses(read.projectKey)) == access.losses(read.projectKey)

    /** What is open of the project and has nothing to show. A read that is out answers for itself. */
    private fun readMissingLocked(projectKey: String) {
        val value = mutableState.value
        if (value.lists[projectKey]?.items == null && projectKey in value.lists && !isAnsweringLocked(TaskRead.ListRead(projectKey))) readList(projectKey)
        for (route in shown.filter { it.projectKey == projectKey }) {
            val card = value.cards[route.taskKey]
            if (card?.item == null && card?.failure != TaskFailure.TASK_GONE && !isAnsweringLocked(TaskRead.CardRead(route))) readCard(route)
        }
    }

    /** The projects of which something is kept or asked: the event of a removal may have been missed. */
    internal fun heldLocked(): Set<String> = mutableState.value.run {
        lists.filterValues { it.items != null }.keys + cards.filterValues { it.item != null }.keys.map { it.substringBefore('-') } +
            columns.filterValues { it.items != null }.keys + people.filterValues { it.items != null }.keys + (reading.keys - TaskRead.MineRead).map { it.projectKey }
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

    /** The answer to a save said that the task is not there for the reader. */
    internal fun taskLostLocked(route: TaskRoute) = taskGoneLocked(route)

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

    private fun unconfirmedOf(read: TaskRead) = unconfirmed.getOrPut(read) { UnconfirmedRows { isDue -> synchronized(lock) { if (isDue()) dropRowsLocked(read) } } }

    fun connected(): Unit = synchronized(lock) {
        if (retired) return
        isConnected = true
        connectedAt = plaques.asking()
        // Their answers are from before it, and may never come.
        reading.filterKeys { it is TaskRead.ListRead || it == TaskRead.MineRead }.forEach { (read, out) ->
            val former = out.job
            launchLocked(read, out)
            former.cancel()
        }
        val value = mutableState.value
        value.lists.forEach { (key, list) ->
            val read = TaskRead.ListRead(key)
            if (unconfirmedOf(read).connected(scope, hasRows = list.items != null, isShown = true)) dropRowsLocked(read)
        }
        if (unconfirmedOf(TaskRead.MineRead).connected(scope, hasRows = value.mine?.items != null, isMineShown)) dropRowsLocked(TaskRead.MineRead)
    }

    fun disconnected(): Unit = synchronized(lock) { isConnected = false }

    /** The rows of one list go. A card that is open and was known by its row only keeps what it shows. */
    private fun dropRowsLocked(read: TaskRead) {
        if (read == TaskRead.MineRead) return mineLocked { it.copy(items = null) }
        val value = mutableState.value
        val list = value.lists[read.projectKey] ?: return
        val open = shown.filter { it.projectKey == read.projectKey }.mapNotNull { route -> value.server(route)?.let { route.taskKey to (value.cards[route.taskKey] ?: TaskCardState()).copy(item = it) } }
        mutableState.value = value.copy(lists = value.lists + (read.projectKey to list.copy(items = null)), cards = value.cards + open)
    }

    /** The read of a list that went out at [askedAt] failed, which was no refusal. */
    private fun failedLocked(read: TaskRead, askedAt: Long) {
        if (askedAt > connectedAt && unconfirmedOf(read).failed(isConnected)) dropRowsLocked(read)
    }

    fun refresh() {
        begin()
        val keys = synchronized(lock) { mutableState.value.lists.keys.toSet() }
        keys.forEach(::readList)
        shownRoutes().forEach(::readCard)
        readShownMine()
    }

    fun taskUpdated(projectKey: String, taskKey: String) {
        begin(projectKey)
        if (state.value.lists.containsKey(projectKey)) readList(projectKey)
        shownRoutes().filter { it.taskKey == taskKey }.forEach(::readCard)
        readShownMine()
    }

    fun projectAdded(projectKey: String) {
        begin(projectKey)
        synchronized(lock) { returns[projectKey] = (returns[projectKey] ?: 0) + 1 }
        readProject(projectKey)
        readShownMine()
    }

    fun readProject(projectKey: String) {
        if (state.value.lists.containsKey(projectKey)) readList(projectKey)
        shownRoutes().filter { it.projectKey == projectKey }.forEach(::readCard)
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

    /**
     * A read that is out. [job] makes it, and a connect gives it another: before a job takes what is [wanted] or ends the read, it looks
     * under the same [lock] whether the read is still its own. [ended] is for whoever waits: it ends with the read, whichever job made it.
     */
    private class Reading {
        lateinit var job: Job
        val ended = Job()
    }

    /** The job ends when an answer that began after this call is in. */
    private fun start(read: TaskRead): Job? = synchronized(lock) {
        if (retired) return null
        reading[read]?.let {
            wanted += read
            return it.ended
        }
        rests.remove(read)?.cancel()
        val out = Reading()
        reading[read] = out
        launchLocked(read, out)
        out.ended
    }

    private fun isOwnLocked(read: TaskRead, job: Job) = reading[read]?.job === job

    /** Gives [out] its job. One that it had owns nothing from here on. */
    private fun launchLocked(read: TaskRead, out: Reading) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val self = coroutineContext.job
            while (true) {
                synchronized(lock) {
                    if (!isOwnLocked(read, self)) return@launch
                    wanted.remove(read)
                    askedIn.remove(read)
                    waits.remove(read)
                }
                perform(read)
                // In one step: whoever comes before it gets this read and one more request, whoever comes after a new read.
                synchronized(lock) {
                    if (!isOwnLocked(read, self)) return@launch
                    if (read !in wanted || restLocked(read)) return@launch endLocked(read)
                }
            }
        }
        out.job = job
        // Cut off, and not by a connect.
        job.invokeOnCompletion { synchronized(lock) { if (isOwnLocked(read, job)) endLocked(read) } }
        job.start()
    }

    /** True: the one that is wanted after [read] waits for the server's time. */
    private fun restLocked(read: TaskRead): Boolean {
        val wait = waits.remove(read) ?: return false
        wanted.remove(read)
        rests[read] = scope.launch {
            delay(wait)
            start(read)
        }
        return true
    }

    private fun noteLimitLocked(read: TaskRead, error: Exception) {
        val answer = (error as? HttpException)?.takeIf { it.code() == 429 }?.let(UploadApiException::of) ?: return
        waits[read] = answer.retryAfterMs ?: DEFAULT_REST_MS
    }

    private fun endLocked(read: TaskRead) {
        val out = reading.remove(read)
        // An answer that says nothing any more, and no read follows: the reader is not left waiting.
        if (read == TaskRead.MineRead) mineLocked { it.copy(loading = false, failure = it.failure ?: TaskFailure.UNAVAILABLE.takeIf { _ -> it.items == null && !access.isRefused }) }
        out?.ended?.complete()
    }

    private suspend fun perform(read: TaskRead) {
        when (read) {
            TaskRead.MineRead -> performMine()
            is TaskRead.ListRead -> performList(read.projectKey)
            is TaskRead.CardRead -> performCard(read.route)
            is TaskRead.ColumnsRead -> performChoices(
                read,
                { slug -> boardColumnList(slug, read.projectKey).map { TaskColumn(it.id.toString(), it.name, it.category) } },
                { state, change -> state.copy(columns = state.columns + (read.projectKey to change(state.columns[read.projectKey] ?: TaskChoices()))) },
            )
            is TaskRead.PeopleRead -> performChoices(
                read,
                { slug -> taskListAssignees(slug, read.projectKey).map { TaskPerson(it.id.toString(), it.name) } },
                { state, change -> state.copy(people = state.people + (read.projectKey to change(state.people[read.projectKey] ?: TaskChoices()))) },
            )
        }
    }

    private suspend fun <T> performChoices(
        read: TaskRead,
        ask: suspend TasksApi.(String) -> List<T>,
        put: (WorkspaceTasks, (TaskChoices<T>) -> TaskChoices<T>) -> WorkspaceTasks,
    ) {
        if (!isLive) return
        val projectKey = read.projectKey
        val (epoch, askedAt) = leave(read)
        var loss: TaskFailure? = null
        var isWorkspaceGone = false
        try {
            val change: (TaskChoices<T>) -> TaskChoices<T> = try {
                val items = signIns.bound(place.signIn) { tasksApi { ask(place.slug) } };
                { TaskChoices(items) }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (over: SignInChangedException) {
                throw over
            } catch (error: Exception) {
                val failure = TaskFailure.of(error)
                synchronized(lock) { noteLimitLocked(read, error) }
                isWorkspaceGone = error.namesNoWorkspace()
                loss = projectLossOf(error).takeUnless { isWorkspaceGone };
                { TaskChoices(if (failure.isLoss) null else it.items, failure) }
            }
            signIns.bound(place.signIn) {
                write {
                    synchronized(lock) {
                        // While the project is closed they show nothing, and let nobody in: that is for its tasks and the lists to say.
                        if (isSameLocked(projectKey, epoch) && access.block(projectKey) == null) mutableState.value = put(mutableState.value, change)
                        askedIn[read] = ANSWERED
                        loss?.let { unsaved.projectRefusedLocked(projectKey, it, askedAt, by = read) }
                    }
                    if (isWorkspaceGone) closeWorkspace(askedAt, read)
                }
            }
        } catch (_: SignInChangedException) {
        }
    }

    /** A read goes out: the epoch its answer counts in, and its moment. */
    private fun leave(read: TaskRead): Pair<Int, Long> = synchronized(lock) {
        val epoch = access.losses(read.projectKey)
        askedIn[read] = epoch
        epoch to plaques.asking()
    }

    private suspend fun performList(projectKey: String) {
        if (!isLive) return
        val losses = synchronized(lock) { lossCount }
        val read = TaskRead.ListRead(projectKey)
        val (epoch, askedAt) = leave(read)
        try {
            val answer = signIns.bound(place.signIn) {
                tasksApi { taskList(place.slug, projectKey) }
            }
            signIns.bound(place.signIn) {
                write {
                    synchronized(lock) {
                        if (isSameLocked(projectKey, epoch) && askedAt > connectedAt) {
                            unconfirmedOf(read).settle()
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
                            unsaved.admitLocked(projectKey, askedAt)
                        }
                    }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SignInChangedException) {
        } catch (error: Exception) {
            try {
                signIns.bound(place.signIn) {
                    write {
                        val isWorkspaceGone = error.namesNoWorkspace()
                        synchronized(lock) {
                            val loss = projectLossOf(error)
                            noteLimitLocked(read, error)
                            askedIn[read] = ANSWERED
                            if (isWorkspaceGone) {
                                // Below.
                            } else if (loss != null) {
                                // Also when the answer is not used any more: the reader is out all the same.
                                unsaved.projectRefusedLocked(projectKey, loss, askedAt, by = read)
                            } else if (isSameLocked(projectKey, epoch) && mutableState.value.lists[projectKey]?.failure?.isLoss != true) {
                                failedLocked(read, askedAt)
                                val list = mutableState.value.lists[projectKey] ?: ProjectTasks()
                                // Nothing said yet why the project is closed, and this read does not let the reader in.
                                val failure = access.block(projectKey) ?: TaskFailure.of(error)
                                mutableState.value = mutableState.value.copy(
                                    lists = mutableState.value.lists + (projectKey to list.copy(failure = failure)),
                                )
                            }
                        }
                        if (isWorkspaceGone) closeWorkspace(askedAt, read)
                    }
                }
            } catch (_: SignInChangedException) {
            }
        }
    }

    private suspend fun performCard(route: TaskRoute) {
        if (!isLive) return
        val (losses, ask) = synchronized(lock) { lossCount to ++cardAsks }
        val read = TaskRead.CardRead(route)
        val (epoch, askedAt) = leave(read)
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
                            unsaved.admitLocked(route.projectKey, askedAt)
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
                        val isWorkspaceGone = error.namesNoWorkspace()
                        synchronized(lock) {
                            val failure = TaskFailure.of(error)
                            if (failure.isLoss) cardRefusals[route.taskKey] = ask
                            cardFailures[route.taskKey] = ask to failure
                            val loss = projectLossOf(error)
                            noteLimitLocked(read, error)
                            askedIn[read] = ANSWERED
                            if (loss != null) {
                                val value = mutableState.value
                                if (route.taskKey !in value.cards && !retired) mutableState.value = value.copy(cards = value.cards + (route.taskKey to TaskCardState()))
                                if (!isWorkspaceGone) unsaved.projectRefusedLocked(route.projectKey, loss, askedAt, by = read)
                            } else if (isSameLocked(route.projectKey, epoch)) {
                                val value = mutableState.value
                                when {
                                    failure == TaskFailure.TASK_GONE -> {
                                        taskGoneLocked(route)
                                        unsaved.refuseLocked { it == route.taskKey }
                                    }
                                    value.cards[route.taskKey]?.failure?.isLoss != true -> {
                                        val card = value.cards[route.taskKey] ?: TaskCardState()
                                        mutableState.value = value.copy(cards = value.cards + (route.taskKey to card.copy(failure = access.block(route.projectKey) ?: failure)))
                                    }
                                }
                            }
                        }
                        if (isWorkspaceGone) closeWorkspace(askedAt, read)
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
        cutMineLocked(rereads = false) { it.key == route.taskKey }
    }

    /** They went with a lost project, or their read failed. */
    private fun readMissingChoicesLocked(projectKey: String) {
        val value = mutableState.value
        fun isMissing(read: TaskRead, choices: TaskChoices<*>?) =
            read !in refusedChoices && (choices?.items == null || choices.failure != null) && !isAnsweringLocked(read)
        if (isMissing(TaskRead.ColumnsRead(projectKey), value.columns[projectKey])) readColumns(projectKey)
        if (isMissing(TaskRead.PeopleRead(projectKey), value.people[projectKey])) readPeople(projectKey)
    }

    /** Everything shown of a project goes; [failure] says why, null while it is asked again. */
    private fun dropLocked(projectKey: String, failure: TaskFailure?) {
        val current = mutableState.value
        fun <T> Map<String, TaskChoices<T>>.without(read: TaskRead) =
            if (read in refusedChoices) this + (projectKey to TaskChoices(failure = access.block(projectKey))) else this - projectKey
        var value = current.copy(
            columns = current.columns.without(TaskRead.ColumnsRead(projectKey)),
            people = current.people.without(TaskRead.PeopleRead(projectKey)),
        )
        if (value.lists.containsKey(projectKey)) {
            value = value.copy(lists = value.lists + (projectKey to ProjectTasks(failure = failure)))
        }
        value.cards.keys.filter { it.startsWith("$projectKey-") }.forEach { key ->
            value = value.copy(cards = value.cards + (key to TaskCardState(failure = failure)))
        }
        mutableState.value = value
        showAccessLocked()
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

    internal companion object {
        /** No project key is empty. */
        const val WORKSPACE = ""

        /** The rounds of "My work" are its own: no project key has a space. */
        private const val MINE = "my work"

        /** Of reads that nobody asked for: one that tells, and some for refusals that come while it is out. */
        private const val MAX_ROUNDS = 4

        /** No epoch: whatever opens the project now does not wait for this read. */
        private const val ANSWERED = -1

        /** After a 429 that does not say how long. */
        private const val DEFAULT_REST_MS = 30_000L
    }
}
