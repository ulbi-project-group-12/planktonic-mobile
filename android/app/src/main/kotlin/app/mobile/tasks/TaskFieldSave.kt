package app.mobile.tasks

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.api.models.TaskUpdateRequest
import app.mobile.auth.NotSentException
import app.mobile.json.Nullable
import java.net.ConnectException
import java.net.UnknownHostException
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import retrofit2.HttpException

/** A field of a task that its card can change (UL-637, UL-1048). */
enum class TaskField { TITLE, DESCRIPTION, STATUS, ASSIGNEE, PRIORITY, DUE }

/** A column of the project's board, which is what a task's status is. */
data class TaskColumn(val id: String, val name: String, val category: String) {
    val statusKind: TaskStatusKind get() = TaskStatusKind.of(category)

    /** A base column is shown under its category's translated name, any other as it was named. */
    val hasBaseName: Boolean get() = name == statusKind.seededName
}

data class TaskPerson(val id: String, val name: String)

/** One field's value, whole: a column or a person with the name to show it by. */
sealed class TaskFieldValue(val field: TaskField) {
    data class Title(val text: String) : TaskFieldValue(TaskField.TITLE)
    data class Description(val text: String) : TaskFieldValue(TaskField.DESCRIPTION)
    data class Status(val column: TaskColumn) : TaskFieldValue(TaskField.STATUS)

    /** Null: nobody. */
    data class Assignee(val person: TaskPerson?) : TaskFieldValue(TaskField.ASSIGNEE)
    data class Priority(val name: String) : TaskFieldValue(TaskField.PRIORITY)

    /** Null: no due date. */
    data class Due(val at: OffsetDateTime?) : TaskFieldValue(TaskField.DUE)

    /** The words of a typed field, null for a picked one. */
    val typed: String?
        get() = when (this) {
            is Title -> text
            is Description -> text
            else -> null
        }

    /** Whether the server would hold the same: a renamed column or person is still that one, and the api keeps milliseconds. */
    fun isSame(other: TaskFieldValue): Boolean = when {
        this is Status && other is Status -> column.id.equals(other.column.id, ignoreCase = true)
        this is Assignee && other is Assignee -> person?.id.equals(other.person?.id, ignoreCase = true)
        this is Due && other is Due -> at?.toInstant()?.toEpochMilli() == other.at?.toInstant()?.toEpochMilli()
        else -> this == other
    }

    /** The PATCH body: this field and the version, nothing else. A cleared field is sent as null. */
    fun request(version: Int): TaskUpdateRequest = when (this) {
        is Title -> TaskUpdateRequest(version, title = text)
        // An empty text clears it: the contract refuses null here.
        is Description -> TaskUpdateRequest(version, description = text)
        is Status -> TaskUpdateRequest(version, columnId = UUID.fromString(column.id))
        is Assignee -> TaskUpdateRequest(version, assigneeId = Nullable(person?.let { UUID.fromString(it.id) }))
        is Priority -> TaskUpdateRequest(version, priority = TaskUpdateRequest.Priority.valueOf(name))
        is Due -> TaskUpdateRequest(version, dueAt = Nullable(at?.withOffsetSameInstant(ZoneOffset.UTC)))
    }

    companion object {
        fun typed(field: TaskField, text: String): TaskFieldValue = if (field == TaskField.TITLE) Title(text) else Description(text)
    }
}

fun TaskItem.value(field: TaskField): TaskFieldValue = when (field) {
    TaskField.TITLE -> TaskFieldValue.Title(title)
    TaskField.DESCRIPTION -> TaskFieldValue.Description(description)
    TaskField.STATUS -> TaskFieldValue.Status(column)
    TaskField.ASSIGNEE -> TaskFieldValue.Assignee(assignee)
    TaskField.PRIORITY -> TaskFieldValue.Priority(priority)
    TaskField.DUE -> TaskFieldValue.Due(dueAt)
}

internal fun TaskItem.with(value: TaskFieldValue): TaskItem = when (value) {
    is TaskFieldValue.Title -> copy(title = value.text)
    is TaskFieldValue.Description -> copy(description = value.text)
    is TaskFieldValue.Status -> copy(column = value.column)
    is TaskFieldValue.Assignee -> copy(assignee = value.person)
    is TaskFieldValue.Priority -> copy(priority = value.name)
    is TaskFieldValue.Due -> copy(dueAt = value.at)
}

/**
 * What the reader saw when the edit began. It tells a change of this field by somebody else from a change of another
 * field. Sending the same again keeps it, so a change made meanwhile still shows.
 */
data class TaskBase(
    val version: Int,
    val value: TaskFieldValue,
    /** A former process saw it. What became of the field and of its own saves since is not known. */
    val isRestored: Boolean = false,
)

fun TaskItem.base(field: TaskField) = TaskBase(version, value(field))

/** A value sent from here that the server stored, or may have. It stores one only at the version it was sent for. */
data class SentValue(val value: TaskFieldValue, val version: Int)

/**
 * What the answers of the server told of one task during a sign-in, whichever visit asked. It is never shown by
 * itself: it says what is newest, and whose a value found on the server is.
 */
internal class TaskSightings {
    var newest: TaskItem? = null
        private set

    /** The last version at which the field had another value than in [newest]. */
    private val changed = mutableMapOf<TaskField, Int>()
    private var own = listOf<SentValue>()

    fun note(task: TaskItem) {
        val known = newest ?: task
        for (field in TaskField.entries) {
            if (!task.value(field).isSame(known.value(field))) changed[field] = maxOf(changed[field] ?: 0, minOf(task.version, known.version))
        }
        // The same version can bring a new name of a column or a person.
        if (task.version >= known.version) newest = task
        own = own.filterNot { wasSeenWithout(it.value, after = it.version) }
    }

    fun mayHaveStored(sent: SentValue) {
        if (sent !in own && !wasSeenWithout(sent.value, after = sent.version)) own = own + sent
    }

    /** An earlier try of [value] may have been stored: no answer said so, and none ruled it out. */
    fun mayHave(value: TaskFieldValue): Boolean = own.any { it.value.isSame(value) }

    /**
     * Whether [value] on the server is no change by somebody else since [base]: it is the one the reader saw, or the
     * reader's own. A value that was seen replaced was put back by somebody. Over a base of a former process nobody can
     * tell, so the reader is asked.
     */
    fun isNoChange(value: TaskFieldValue, base: TaskBase): Boolean =
        !base.isRestored && ((value.isSame(base.value) && !wasSeenWithout(value, after = base.version)) || mayHave(value))

    private fun wasSeenWithout(value: TaskFieldValue, after: Int): Boolean {
        val known = newest ?: return false
        return (if (known.value(value.field).isSame(value)) changed[value.field] ?: 0 else known.version) > after
    }
}

/**
 * One save of one field: what is sent, and what a version conflict means for it. The rule of the web's
 * `use-task-field-mutation.ts`, without requests.
 */
data class TaskFieldSave(
    val value: TaskFieldValue,
    val base: TaskBase,
    /** Of the last request. */
    val version: Int = base.version,
    private val repeats: Int = 0,
) {
    internal sealed interface Verdict {
        /** The task has the value already: an earlier answer was lost, or another device was first. */
        data object Saved : Verdict

        /** Only other fields changed: the same value goes out at the newer version. */
        data class Again(val save: TaskFieldSave) : Verdict

        /** The same, too many times in a row. */
        data object TooOften : Verdict
        data object Conflict : Verdict
    }

    /**
     * The server had [answered], newer than what the last request named. The answer can be late: the newest version
     * known by now decides.
     */
    internal fun refusedBy(answered: TaskItem, sightings: TaskSightings): Verdict {
        sightings.note(answered)
        val current = sightings.newest ?: answered
        val theirs = current.value(value.field)
        return when {
            theirs.isSame(value) -> Verdict.Saved
            !sightings.isNoChange(theirs, base) -> Verdict.Conflict
            repeats >= MAX_REPEATS -> Verdict.TooOften
            else -> Verdict.Again(copy(version = current.version, repeats = repeats + 1))
        }
    }

    companion object {
        /** How often a conflict caused by other fields is answered by sending again. */
        const val MAX_REPEATS = 3
    }
}

/** Why a save failed; the kept value stays with it. */
enum class TaskSaveFailure(val canRetry: Boolean) {
    /** The request never left the device. */
    OFFLINE(true),

    /** It left, and no answer came: the value may be stored. */
    NO_ANSWER(true),
    FORBIDDEN(false),
    NOT_A_MEMBER(false),
    NO_SUCH_COLUMN(false),
    INVALID(false),
    TOO_MANY(true),

    /** Other fields changed meanwhile, by whomever, and it was not sent again. */
    TASK_CHANGED(true),
    UNAVAILABLE(true),
}

/** Nothing of the request went out, so it proves nothing. The client must not repeat requests by itself. */
internal fun Throwable.neverLeft(): Boolean = this is UnknownHostException || this is ConnectException || this is NotSentException

/** What a failed PATCH says. The body of an answer can be read once, so all of it is read here. */
internal class TaskRefusal(error: Throwable) {
    private val status = (error as? HttpException)?.code()
    private val body: JsonObject? = (error as? HttpException)?.response()?.errorBody()?.source()?.let { source ->
        try {
            if (source.request(MAX_BODY + 1)) null else Serializer.kotlinxSerializationJson.parseToJsonElement(source.readUtf8()) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
    }
    private val code = (body?.get("code") as? JsonPrimitive)?.contentOrNull

    /** Whether the server may have done what it was asked all the same. */
    val mayHaveLanded = if (status == null) !error.neverLeft() else status == 408 || status >= 500 || isBareRefusal(status, code)

    /** The task as the server has it, which `task.version_conflict` carries. */
    val current: TaskItem? = body?.get("task")?.takeIf { status == 409 }?.let {
        try {
            TaskItem(Serializer.kotlinxSerializationJson.decodeFromJsonElement(TaskList200ResponseInner.serializer(), it))
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /** The server does not have the task, or the project, for the reader. Who may read the tasks of a project may also save them. */
    val loss: TaskFailure? = when {
        !isRefusal(status, code) -> null
        status == 404 -> if (code == "task.not_found") TaskFailure.TASK_GONE else TaskFailure.PROJECT_GONE
        else -> TaskFailure.FORBIDDEN
    }

    val failure: TaskSaveFailure = when {
        status == null -> if (error.neverLeft()) TaskSaveFailure.OFFLINE else TaskSaveFailure.NO_ANSWER
        status == 408 -> TaskSaveFailure.NO_ANSWER
        status == 400 && code == "task.assignee_not_member" -> TaskSaveFailure.NOT_A_MEMBER
        status == 400 && code == "task.column_not_in_project" -> TaskSaveFailure.NO_SUCH_COLUMN
        status == 400 -> TaskSaveFailure.INVALID
        isBareRefusal(status, code) -> TaskSaveFailure.UNAVAILABLE
        // Of the account, and nothing to repeat now either.
        status == 403 -> TaskSaveFailure.FORBIDDEN
        status == 429 -> TaskSaveFailure.TOO_MANY
        else -> TaskSaveFailure.UNAVAILABLE
    }

    private companion object {
        /** A full checklist in Russian takes some 300 KB. */
        const val MAX_BODY = 512L * 1024
    }
}

/** The due date as the pickers give it: a wall-clock minute in the device's zone, stored as an instant. */
object TaskDueInput {
    /**
     * The instant to save for [picked], null for a time the zone skips. A stored one of the same minute stays as it is,
     * so opening and saving changes nothing.
     */
    fun due(picked: LocalDateTime, stored: OffsetDateTime?, zone: ZoneId): OffsetDateTime? = when {
        stored != null && start(stored, stored, zone) == picked -> stored
        zone.rules.getValidOffsets(picked).isEmpty() -> null
        else -> picked.atZone(zone).toOffsetDateTime()
    }

    /** Where the pickers start: at the stored one, else at the next whole hour. */
    fun start(stored: OffsetDateTime?, now: OffsetDateTime, zone: ZoneId): LocalDateTime =
        stored?.atZoneSameInstant(zone)?.toLocalDateTime()?.truncatedTo(ChronoUnit.MINUTES)
            ?: now.atZoneSameInstant(zone).truncatedTo(ChronoUnit.HOURS).plusHours(1).toLocalDateTime()
}
