package app.mobile

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.NotificationList200Response
import app.mobile.notifications.NotificationPlace
import app.mobile.notifications.NotificationRow
import app.mobile.notifications.NotificationTarget
import app.mobile.notifications.NotificationText
import app.mobile.notifications.notificationOf
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** From the wire to a row (UL-671): each type, and everything that is none of them. */
class NotificationRowsTest {
    private val channel = idOf("general")
    private val message = idOf("message")
    private val root = idOf("root")
    private val task = idOf("task")

    private fun json(
        type: String, entityType: String = "MESSAGE", entityId: Any = this.message, payload: String = "{}", message: String = "null", task: String = "null", actor: String = """{"id":"${idOf("Ada")}","name":"Ada"}""", pullRequest: String = "null",
    ) = """{"id":"${idOf("n")}","type":"$type","entityType":"$entityType","entityId":"$entityId","payload":$payload,"groupKey":null,"createdAt":"2026-12-26T10:00:00.000Z","readAt":null,"actor":$actor,"message":$message,"task":$task,"pullRequest":$pullRequest}"""

    private fun rows(vararg items: String): List<NotificationRow> =
        Serializer.kotlinxSerializationJson.decodeFromString(NotificationList200Response.serializer(), """{"items":[${items.joinToString()}],"nextCursor":null}""").items.map(::notificationOf)

    private fun message(id: Any = message, parent: Any? = null, isDeleted: Boolean = false, type: String = "PUBLIC", name: String? = "general") =
        """{"id":"$id","channelId":"$channel","parentId":${parent?.let { "\"$it\"" }},"deleted":$isDeleted,"channel":{"type":"$type","name":${name?.let { "\"$it\"" }},"workspaceSlug":"team"}}"""

    private fun mentioned(parent: Any? = null, id: Any = message) = """{"channelId":"$channel","messageId":"$id","parentId":${parent?.let { "\"$it\"" }},"authorId":"${idOf("Ada")}","kind":"USER"}"""

    private val place = NotificationPlace("team", "$channel")
    private fun target(id: Any, isThread: Boolean) = NotificationTarget.Message("team", "$channel", "$id", isThread)

    private fun check(text: NotificationText, target: NotificationTarget?, place: NotificationPlace?, item: String) {
        val row = rows(item).single()
        assertEquals(text, row.text)
        assertEquals(target, row.target)
        assertEquals(place, row.place)
    }

    @Test
    fun `a mention leads to its message or its thread`() {
        check(NotificationText.MentionInChannel("Ada", "general"), target(message, false), place, json("mention", payload = mentioned(), message = message()))
        check(NotificationText.MentionInChannel("Ada", "general"), target(root, true), place, json("mention", payload = mentioned(root), message = message(parent = root)))
        for (type in listOf("DM", "GROUP")) check(NotificationText.MentionInDirect("Ada"), target(message, false), place.copy(isOfProject = false), json("mention", payload = mentioned(), message = message(type = type, name = null)))
        check(NotificationText.MentionInDirect(null), target(message, false), place.copy(isOfProject = false), json("mention", payload = mentioned(), message = message(type = "DM"), actor = "null"))
        check(NotificationText.MentionDeleted("Ada"), null, place, json("mention", payload = mentioned(), message = message(isDeleted = true)))
        check(NotificationText.MentionHidden, null, null, json("mention", entityId = "", actor = "null"))
    }

    /** As the web: what the payload says and what the server found have to be the same thing. */
    @Test
    fun `what does not fit together leads nowhere`() {
        val text = NotificationText.MentionInChannel("Ada", "general")
        check(text, null, place, json("mention", payload = mentioned(), message = message(), entityType = "TASK"))
        check(text, null, place, json("mention", payload = mentioned(), message = message(), entityId = root))
        check(text, null, place, json("mention", payload = mentioned(id = root), message = message()))
        check(text, null, place, json("mention", payload = mentioned(root), message = message()))
        check(text, null, place, json("mention", payload = mentioned().replace("$channel", "$root"), message = message()))
        check(text, null, place, json("mention", payload = """{"channelId":7,"messageId":["x"],"parentId":"none"}""", message = message()))
        val found = """{"id":"$task","key":"WEB-1","title":"Fix","projectKey":"WEB","workspaceSlug":"team"}"""
        check(NotificationText.TaskAssigned("Ada", "WEB-1", "Fix"), null, NotificationPlace("team", projectKey = "WEB"), json("task_assigned", "TASK", message, task = found))
        check(NotificationText.RepliesInChannel(2, "general"), null, place, json("thread_replies", payload = """{"channelId":"$channel","rootMessageId":"$root","count":2}""", message = message()))
    }

    @Test
    fun `replies lead to their thread, also under a deleted message`() {
        val payload = """{"channelId":"$channel","rootMessageId":"$message","count":5,"firstReplyId":"$root"}"""
        for (isDeleted in listOf(false, true)) check(NotificationText.RepliesInChannel(5, "general"), target(message, true), place, json("thread_replies", payload = payload, message = message(isDeleted = isDeleted)))
        check(NotificationText.RepliesInDirect(5), target(message, true), place.copy(isOfProject = false), json("thread_replies", payload = payload, message = message(type = "GROUP", name = null)))
        check(NotificationText.RepliesHidden, null, null, json("thread_replies", entityId = ""))
    }

    @Test
    fun `a task leads to its card`() {
        val found = """{"id":"$task","key":"WEB-1","title":"Fix","projectKey":"WEB","workspaceSlug":"team"}"""
        val card = NotificationTarget.Task("team", "WEB", "WEB-1")
        val web = NotificationPlace("team", projectKey = "WEB")
        check(NotificationText.TaskAssigned("Ada", "WEB-1", "Fix"), card, web, json("task_assigned", "TASK", task, task = found))
        check(NotificationText.TaskBlocked(null, "WEB-1", "Fix"), card, web, json("task_blocked", "TASK", task, task = found, actor = "null"))
        check(NotificationText.TaskDue("WEB-1", "Fix", Instant.parse("2027-01-04T12:00:00Z")), card, web, json("task_due_soon", "TASK", task, """{"dueAt":"2027-01-04T12:00:00.000Z"}""", task = found))
        for (type in listOf("task_assigned", "task_blocked", "task_due_soon")) check(NotificationText.TaskHidden, null, null, json(type, "TASK", task, actor = "null"))
    }

    @Test
    fun `a standup is told and leads nowhere yet`() {
        val payload = """{"workspaceSlug":"team","projectKey":"WEB","localDate":"2026-12-30","runId":"$root"}"""
        check(NotificationText.Standup("WEB", LocalDate.of(2026, 12, 30)), null, NotificationPlace("team", projectKey = "WEB"), json("standup_reminder", "STANDUP_RUN", root, payload, actor = "null"))
        check(NotificationText.StandupHidden, null, null, json("standup_reminder", "STANDUP_RUN", "", actor = "null"))
    }

    /** One that this app cannot read costs the others nothing. */
    @Test
    fun `an unknown type or a broken payload is a notification without more`() {
        val found = """{"id":"$task","key":"WEB-1","title":"Fix","projectKey":"WEB","workspaceSlug":"team"}"""
        val broken = listOf(
            json("new_thing", "ROCKET", "x", """{"a":{"b":[1]}}"""),
            json("review_requested", "PULL_REQUEST", root, pullRequest = """{"id":"$root","repository":"a/b","number":1,"title":"t","url":"https://example.com"}"""),
            json("thread_replies", message = message()),
            json("thread_replies", payload = """{"count":"many"}""", message = message()),
            json("thread_replies", payload = """{"count":"3"}""", message = message()),
            json("thread_replies", payload = """{"count":{"n":1}}""", message = message()),
            json("thread_replies", payload = """{"count":0}""", message = message()),
            json("thread_replies", payload = """{"count":99999999999}""", message = message()),
            json("task_due_soon", "TASK", task, """{"dueAt":"tomorrow"}""", task = found),
            json("task_due_soon", "TASK", task, """{"dueAt":5}""", task = found),
            json("standup_reminder", "STANDUP_RUN", root, """{"workspaceSlug":"team","projectKey":"WEB","localDate":"2026-13-40"}"""),
            json("standup_reminder", "STANDUP_RUN", root, """{"projectKey":"WEB","localDate":"2026-12-30"}"""),
            json("standup_reminder", "STANDUP_RUN", root),
        )
        val rows = rows(*broken.toTypedArray(), json("mention", payload = mentioned(), message = message()))
        assertEquals(List(broken.size) { NotificationText.Other }, rows.dropLast(1).map { it.text })
        assertTrue(rows.dropLast(1).all { it.target == null && it.place == null && it.isUnread })
        assertEquals(NotificationText.MentionInChannel("Ada", "general"), rows.last().text)
    }

    @Test
    fun `a hidden row names nothing`() {
        val row = rows(json("mention", payload = mentioned(), message = message())).single()
        assertEquals(NotificationText.MentionHidden, row.hidden.text)
        assertNull(row.hidden.target)
        assertNull(row.hidden.place)
        assertEquals(row.id, row.hidden.id)
        assertFalse("Ada" in "${row.hidden}" || "general" in "${row.hidden}")
        assertEquals(row.hidden, row.hidden.hidden)
    }
}
