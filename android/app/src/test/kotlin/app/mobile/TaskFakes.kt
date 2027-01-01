package app.mobile

import app.mobile.api.apis.TasksApi
import app.mobile.api.models.BoardGet200Response
import app.mobile.api.models.DecisionList200ResponseInnerTasksInner
import app.mobile.api.models.InviteList200ResponseInnerCreatedBy
import app.mobile.api.models.NotificationList200ResponseItemsInnerActor
import app.mobile.api.models.TaskCreateRequest
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.api.models.TaskList200ResponseInnerSourceMessage
import app.mobile.api.models.TaskListMine200ResponseInner
import app.mobile.api.models.TaskListMine200ResponseInnerColumn
import app.mobile.api.models.TaskMove200Response
import app.mobile.api.models.TaskMoveRequest
import app.mobile.api.models.TaskUpdateRequest
import app.mobile.auth.AskedSignIn
import app.mobile.auth.SignInCalls
import java.time.OffsetDateTime
import java.util.UUID
import okhttp3.OkHttpClient
import okhttp3.Request

/** What the client would know of the request that the caller is making. */
fun askedNow(): AskedSignIn {
    lateinit var tagged: Request
    SignInCalls { request -> OkHttpClient().newCall(request.also { tagged = it }) }.newCall(Request.Builder().url("http://127.0.0.1/").build())
    return checkNotNull(tagged.tag(AskedSignIn::class.java))
}

fun task(
    project: String = "WEB",
    number: Int = 1,
    version: Int = 1,
    title: String = "task $number",
    description: String = "details $number",
    author: UUID = ME,
    category: String = "TODO",
    columnName: String = "To do",
    priority: String = "MEDIUM",
    dueAt: OffsetDateTime? = null,
    source: TaskList200ResponseInnerSourceMessage? = null,
    assignee: NotificationList200ResponseItemsInnerActor? = null,
): TaskList200ResponseInner = TaskList200ResponseInner(
    assignee = assignee,
    author = InviteList200ResponseInnerCreatedBy(id = author, name = if (author == ME) "Me" else "Other"),
    blockedReason = null,
    column = TaskListMine200ResponseInnerColumn(category = category, id = idOf("column:$project:$columnName"), name = columnName),
    createdAt = OffsetDateTime.parse("2026-01-01T10:00:00Z"),
    description = description,
    dueAt = dueAt,
    id = idOf("task:$project:$number"),
    key = "$project-$number",
    number = number,
    priority = priority,
    status = category,
    title = title,
    version = version,
    sourceMessage = source,
)

fun column(name: String, category: String = "TODO", project: String = "WEB") =
    TaskListMine200ResponseInnerColumn(category = category, id = idOf("column:$project:$name"), name = name)

fun person(name: String) = InviteList200ResponseInnerCreatedBy(id = idOf("person:$name"), name = name)

fun taskSource(channel: String = "general", message: String = "message", preview: String? = "words") =
    TaskList200ResponseInnerSourceMessage(
        authorName = "Me",
        channelId = idOf(channel),
        channelReadable = true,
        deleted = false,
        messageId = idOf(message),
        preview = preview,
    )

/** Of a message whose channel the reader cannot read. */
fun hiddenTaskSource() = TaskList200ResponseInnerSourceMessage(
    authorName = null,
    channelId = null,
    channelReadable = false,
    deleted = false,
    messageId = null,
    preview = null,
)

class FakeTasksApi : TasksApi {
    var list: suspend (slug: String, key: String) -> List<TaskList200ResponseInner> = { _, _ -> emptyList() }
    val listCalls = mutableListOf<Pair<String, String>>()

    var byKey: suspend (slug: String, key: String, taskKey: String) -> TaskList200ResponseInner = { _, _, taskKey ->
        task(number = taskKey.substringAfterLast('-').toIntOrNull() ?: 1)
    }
    val cardCalls = mutableListOf<Triple<String, String, String>>()

    var create: suspend (slug: String, key: String, request: TaskCreateRequest) -> TaskList200ResponseInner = { _, key, request ->
        task(project = key, number = 1, title = request.title, description = request.description.orEmpty())
    }
    val createCalls = mutableListOf<Triple<String, String, TaskCreateRequest>>()

    override suspend fun taskList(slug: String, key: String): List<TaskList200ResponseInner> {
        listCalls += slug to key
        return list(slug, key)
    }

    override suspend fun taskGetByKey(slug: String, key: String, taskKey: String): TaskList200ResponseInner {
        cardCalls += Triple(slug, key, taskKey)
        return byKey(slug, key, taskKey)
    }

    override suspend fun taskCreate(slug: String, key: String, taskCreateRequest: TaskCreateRequest): TaskList200ResponseInner {
        createCalls += Triple(slug, key, taskCreateRequest)
        return create(slug, key, taskCreateRequest)
    }

    var columns: suspend (String) -> List<TaskListMine200ResponseInnerColumn> = { listOf(column("To do"), column("Done", "DONE")) }
    var people: suspend (String) -> List<InviteList200ResponseInnerCreatedBy> = { listOf(person("Ada"), person("Grace")) }
    var update: suspend (slug: String, taskKey: String, TaskUpdateRequest) -> TaskList200ResponseInner = { _, _, _ -> unused() }
    val updates: MutableList<TaskUpdateRequest> = java.util.Collections.synchronizedList(mutableListOf())
    val columnCalls = mutableListOf<String>()
    val peopleCalls = mutableListOf<String>()

    override suspend fun boardColumnList(slug: String, key: String): List<TaskListMine200ResponseInnerColumn> {
        columnCalls += key
        return columns(key)
    }

    override suspend fun boardGet(slug: String, key: String): BoardGet200Response = unused()
    override suspend fun taskListAssignees(slug: String, key: String): List<InviteList200ResponseInnerCreatedBy> {
        peopleCalls += key
        return people(key)
    }

    var mine: suspend (slug: String) -> List<TaskListMine200ResponseInner> = { emptyList() }

    override suspend fun taskListMine(slug: String): List<TaskListMine200ResponseInner> = mine(slug)
    override suspend fun taskMentions(slug: String, key: String, keys: String): List<DecisionList200ResponseInnerTasksInner> = unused()
    override suspend fun taskMove(slug: String, key: String, taskKey: String, taskMoveRequest: TaskMoveRequest): TaskMove200Response = unused()
    override suspend fun taskUpdate(slug: String, key: String, taskKey: String, taskUpdateRequest: TaskUpdateRequest): TaskList200ResponseInner {
        updates += taskUpdateRequest
        return update(slug, taskKey, taskUpdateRequest)
    }
}
