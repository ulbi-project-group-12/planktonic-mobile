package app.mobile.tasks

import app.mobile.api.models.TaskListMine200ResponseInner
import java.time.OffsetDateTime

/** An open task assigned to the reader, as "My work" lists it (UL-661): less than a [TaskItem], and without a version. */
data class MyTask(
    val id: String,
    val key: String,
    val projectKey: String,
    val projectName: String,
    val title: String,
    val priority: String,
    val dueAt: OffsetDateTime?,
    val column: TaskColumn,
) {
    fun isOverdue(now: OffsetDateTime): Boolean = isOverdue(dueAt, column, now)
}

fun MyTask(task: TaskListMine200ResponseInner) = MyTask(
    id = task.id.toString(),
    key = task.key.uppercase(),
    projectKey = task.project.key.uppercase(),
    projectName = task.project.name,
    title = task.title,
    priority = task.priority,
    dueAt = task.dueAt,
    column = TaskColumn(task.column.id.toString(), task.column.name, task.column.category),
)

/** The tasks of one project under its name. */
data class MyProjectTasks(val key: String, val name: String, val items: List<MyTask>)

/** The reader's tasks of all projects of the workspace, in the order of the server. */
data class MyTasks(
    /** Null until a read succeeds, and again once the workspace is lost. */
    val items: List<MyTask>? = null,
    /** The last read failed: [items] may be out of date. */
    val failure: TaskFailure? = null,
    val loading: Boolean = false,
) {
    val byProject: List<MyProjectTasks> = items.orEmpty().groupBy { it.projectKey }.map { (key, tasks) -> MyProjectTasks(key, tasks.first().projectName, tasks) }
}
