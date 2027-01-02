package app.mobile.notifications

import app.mobile.api.models.NotificationList200ResponseItemsInner
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.util.UUID
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/** What a notification tells (UL-671), by `notification-views.tsx` of the web. A null author is somebody the server does not name. */
sealed interface NotificationText {
    data class MentionInChannel(val author: String?, val channel: String) : NotificationText

    data class MentionInDirect(val author: String?) : NotificationText

    data class MentionDeleted(val author: String?) : NotificationText

    data object MentionHidden : NotificationText

    data class RepliesInChannel(val count: Int, val channel: String) : NotificationText

    data class RepliesInDirect(val count: Int) : NotificationText

    data object RepliesHidden : NotificationText

    data class TaskAssigned(val author: String?, val key: String, val title: String) : NotificationText

    data class TaskBlocked(val author: String?, val key: String, val title: String) : NotificationText

    data class TaskDue(val key: String, val title: String, val dueAt: Instant) : NotificationText

    data object TaskHidden : NotificationText

    data class Standup(val project: String, val date: LocalDate) : NotificationText

    data object StandupHidden : NotificationText

    /** Of a type that this app does not know yet, or without what its type needs. */
    data object Other : NotificationText

    /** The same once the reader can no longer see what it is about. */
    val hidden: NotificationText
        get() = when (this) {
            is MentionInChannel, is MentionInDirect, is MentionDeleted, MentionHidden -> MentionHidden
            is RepliesInChannel, is RepliesInDirect, RepliesHidden -> RepliesHidden
            is TaskAssigned, is TaskBlocked, is TaskDue, TaskHidden -> TaskHidden
            is Standup, StandupHidden -> StandupHidden
            Other -> Other
        }
}

/** Where a tap leads. */
sealed interface NotificationTarget {
    val slug: String

    /** [isThread]: the message begins the thread to open; otherwise the conversation opens at it. */
    data class Message(override val slug: String, val channelId: String, val messageId: String, val isThread: Boolean) : NotificationTarget

    data class Task(override val slug: String, val projectKey: String, val taskKey: String) : NotificationTarget
}

/** What the row names is of this place: once the reader has lost it, the row tells nothing of it. */
data class NotificationPlace(
    val slug: String,
    val channelId: String? = null,
    /** Of a channel: null while nobody knows it. */
    val projectKey: String? = null,
    /** False for direct messages and groups. */
    val isOfProject: Boolean = true,
)

data class NotificationRow(
    val id: String,
    /** Epoch milliseconds. */
    val createdAt: Long,
    val isUnread: Boolean,
    val text: NotificationText,
    /** Null when there is nothing to open, or no place for it in this app. */
    val target: NotificationTarget? = null,
    /** Null when it names nothing. */
    val place: NotificationPlace? = null,
    /** What it names in that place, which can be gone alone. */
    val taskKey: String? = null,
    val messageId: String? = null,
    /** The message that began the thread of [messageId], also when the row leads nowhere. */
    val rootId: String? = null,
) {
    val hidden: NotificationRow get() = copy(text = text.hidden, target = null, place = null, taskKey = null, messageId = null, rootId = null)
}

/** The one place that reads the wire: each type with the fields it needs, and [NotificationText.Other] for all else, so that no row fails its page. */
internal fun notificationOf(item: NotificationList200ResponseItemsInner): NotificationRow {
    val row = NotificationRow("${item.id}", item.createdAt.toInstant().toEpochMilli(), isUnread = item.readAt == null, NotificationText.Other)
    return when (item.type) {
        "mention" -> mention(item, row)
        "thread_replies" -> replies(item, row)
        "task_assigned", "task_blocked", "task_due_soon" -> task(item, row)
        "standup_reminder" -> standup(item, row)
        else -> row
    }
}

private fun mention(item: NotificationList200ResponseItemsInner, row: NotificationRow): NotificationRow {
    val message = item.message ?: return row.copy(text = NotificationText.MentionHidden)
    val author = item.actor?.name
    val place = placeOf(item)
    val text = when {
        message.deleted -> NotificationText.MentionDeleted(author)
        place?.isOfProject == false -> NotificationText.MentionInDirect(author)
        else -> NotificationText.MentionInChannel(author, message.channel.name.orEmpty())
    }
    // The payload is of when the notification was written. What does not fit the message is not guessed at.
    val fits = item.entityType == MESSAGE && !message.deleted && item.id("messageId") == message.id && item.entityId.isId(message.id) &&
        item.id("channelId") == message.channelId && item.id("parentId") == message.parentId
    val target = NotificationTarget.Message(message.channel.workspaceSlug, "${message.channelId}", "${message.parentId ?: message.id}", isThread = message.parentId != null)
    return row.copy(text = text, target = target.takeIf { fits }, place = place, messageId = "${message.id}", rootId = message.parentId?.toString())
}

/** [NotificationList200ResponseItemsInner.message] is the one that began the thread. Deleted, it keeps its thread. */
private fun replies(item: NotificationList200ResponseItemsInner, row: NotificationRow): NotificationRow {
    val message = item.message ?: return row.copy(text = NotificationText.RepliesHidden)
    val count = (item.payload["count"] as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it > 0 } ?: return row
    val place = placeOf(item)
    val fits = item.entityType == MESSAGE && item.id("rootMessageId") == message.id && item.entityId.isId(message.id) && item.id("channelId") == message.channelId
    return row.copy(
        text = if (place?.isOfProject == false) NotificationText.RepliesInDirect(count) else NotificationText.RepliesInChannel(count, message.channel.name.orEmpty()),
        target = NotificationTarget.Message(message.channel.workspaceSlug, "${message.channelId}", "${message.id}", isThread = true).takeIf { fits },
        place = place,
        messageId = "${message.id}",
    )
}

private fun task(item: NotificationList200ResponseItemsInner, row: NotificationRow): NotificationRow {
    val task = item.task ?: return row.copy(text = NotificationText.TaskHidden)
    val author = item.actor?.name
    val text = when (item.type) {
        "task_assigned" -> NotificationText.TaskAssigned(author, task.key, task.title)
        "task_blocked" -> NotificationText.TaskBlocked(author, task.key, task.title)
        else -> NotificationText.TaskDue(task.key, task.title, item.text("dueAt")?.let { orNull { Instant.parse(it) } } ?: return row)
    }
    return row.copy(
        text = text,
        target = NotificationTarget.Task(task.workspaceSlug, task.projectKey, task.key).takeIf { item.entityType == "TASK" && item.entityId.isId(task.id) },
        place = NotificationPlace(task.workspaceSlug, projectKey = task.projectKey),
        taskKey = task.key,
    )
}

/** The app has no screen of a standup yet, so the row leads nowhere. */
private fun standup(item: NotificationList200ResponseItemsInner, row: NotificationRow): NotificationRow {
    // The server says so of one whose project the reader cannot see.
    if (item.entityId.isEmpty()) return row.copy(text = NotificationText.StandupHidden)
    val slug = item.text("workspaceSlug") ?: return row
    val project = item.text("projectKey") ?: return row
    val date = item.text("localDate")?.let { orNull { LocalDate.parse(it) } } ?: return row
    return row.copy(text = NotificationText.Standup(project, date), place = NotificationPlace(slug, projectKey = project))
}

private fun placeOf(item: NotificationList200ResponseItemsInner): NotificationPlace? = item.message?.let {
    NotificationPlace(it.channel.workspaceSlug, channelId = "${it.channelId}", isOfProject = it.channel.type != "DM" && it.channel.type != "GROUP")
}

private const val MESSAGE = "MESSAGE"

private fun NotificationList200ResponseItemsInner.text(name: String): String? = (payload[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf { it.isNotEmpty() }

private fun NotificationList200ResponseItemsInner.id(name: String): UUID? = text(name)?.let { orNull { UUID.fromString(it) } }

private fun String.isId(id: UUID) = equals("$id", ignoreCase = true)

private inline fun <T> orNull(read: () -> T): T? = try {
    read()
} catch (_: DateTimeException) {
    null
} catch (_: IllegalArgumentException) {
    null
}
