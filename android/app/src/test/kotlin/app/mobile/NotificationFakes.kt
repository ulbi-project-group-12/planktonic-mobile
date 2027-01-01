package app.mobile

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.mobile.api.apis.NotificationsApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.MessagesList200Response
import app.mobile.api.models.NotificationGetUnreadCount200Response
import app.mobile.api.models.NotificationList200Response
import app.mobile.api.models.NotificationList200ResponseItemsInner
import app.mobile.api.models.NotificationList200ResponseItemsInnerActor
import app.mobile.api.models.NotificationList200ResponseItemsInnerMessage
import app.mobile.api.models.NotificationList200ResponseItemsInnerMessageChannel
import app.mobile.api.models.NotificationList200ResponseItemsInnerTask
import app.mobile.api.models.NotificationMarkAllRead200Response
import app.mobile.api.models.NotificationMarkRead200Response
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelOpening
import app.mobile.chats.DepartedChats
import app.mobile.chats.Forwards
import app.mobile.chats.NewGroups
import app.mobile.notifications.NotificationRow
import app.mobile.notifications.NotificationText
import app.mobile.push.PendingPushOpen
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.ui.notifications.NotificationsViewModel
import app.mobile.ui.tasks.TasksViewModel
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Like the server's: in the order of time. */
fun notificationId(n: Int) = UUID(0x0190_0000_0000_7000L, n.toLong())

/**
 * The number [n] of all notifications. In a [channel] it is a mention, in the thread of [root] with one, or the replies in the thread that [n] began; with a
 * [task] it is of that.
 */
data class ServerNotification(
    val n: Int, val channel: String? = null, val task: String? = null, val type: String = if (task != null) "task_assigned" else "mention", val root: UUID? = null, val isDeleted: Boolean = false, val isRead: Boolean = false,
    val payload: Map<String, JsonElement>? = null,
) {
    val messageId: UUID get() = idOf("notified:$n")
}

/** Of [MyWorkWorld]: it names only what the reader may see now, as `notification.service.ts` does. "elsewhere" is a channel of the workspace "other". */
class NotificationServer(private val world: MyWorkWorld) {
    val all = mutableListOf(ServerNotification(1, "general"), ServerNotification(2, "backend"), ServerNotification(3, "bob"), ServerNotification(4, task = "WEB-1"))
    var pageSize = 30

    /** Messages that are not there any more. */
    val gone = mutableSetOf<UUID>()

    private fun slugOf(channel: String) = if (channel == "elsewhere") "other" else "team"

    private fun wire(one: ServerNotification): NotificationList200ResponseItemsInner {
        val channel = one.channel?.takeIf(world::mayRead)
        val task = one.task?.takeIf { world.isMember && it.substringBefore('-') in world.joined }
        val isHidden = channel == null && task == null
        val payload = when {
            isHidden -> emptyMap()
            one.payload != null -> one.payload
            one.type == "thread_replies" -> mapOf("channelId" to text(idOf(channel!!)), "rootMessageId" to text(one.messageId), "count" to JsonPrimitive(3))
            channel != null -> mapOf("channelId" to text(idOf(channel)), "messageId" to text(one.messageId), "parentId" to (one.root?.let(::text) ?: JsonNull))
            else -> mapOf("dueAt" to JsonPrimitive("2027-01-04T12:00:00.000Z"))
        }
        return NotificationList200ResponseItemsInner(
            actor = NotificationList200ResponseItemsInnerActor(idOf("user:Ada"), "Ada").takeUnless { isHidden }, createdAt = createdAt(one.n),
            entityId = if (one.task != null) "${idOf("task:${one.task}")}" else if (isHidden) "" else "${one.messageId}", entityType = if (one.task != null) "TASK" else "MESSAGE", groupKey = null, id = notificationId(one.n),
            message = channel?.let {
                NotificationList200ResponseItemsInnerMessage(NotificationList200ResponseItemsInnerMessageChannel(it.takeIf { it != "bob" }, if (it == "bob") "DM" else "PUBLIC", slugOf(it)), idOf(it), one.isDeleted, one.messageId, one.root)
            },
            payload = payload, pullRequest = null, readAt = READ_AT.takeIf { one.isRead },
            task = task?.let { NotificationList200ResponseItemsInnerTask(idOf("task:$it"), it, it.substringBefore('-'), "title of $it", "team") }, type = one.type,
        )
    }

    private fun text(id: UUID) = JsonPrimitive("$id")

    val api = object : NotificationsApi {
        override suspend fun notificationList(cursor: UUID?, limit: String?): NotificationList200Response = world.answerOf(if (cursor == null) "notifications" else "notifications older") {
            val rows = all.sortedByDescending { it.n }.filter { cursor == null || it.n < cursor.leastSignificantBits }
            NotificationList200Response(rows.take(pageSize).map(::wire), rows.getOrNull(pageSize - 1)?.takeIf { rows.size > pageSize }?.let { notificationId(it.n) })
        }

        override suspend fun notificationGetUnreadCount(): NotificationGetUnreadCount200Response {
            counting += 1
            mostCounting = maxOf(mostCounting, counting)
            onCount()
            try {
                return world.answerOf("unread") { NotificationGetUnreadCount200Response(unread) }
            } finally {
                counting -= 1
            }
        }

        override suspend fun notificationMarkAllRead() = world.answerOf("read all") {
            val upTo = clock()
            val marked = all.filter { !it.isRead && !createdAt(it.n).isAfter(upTo) }.map { it.n }
            marked.forEach(::markRead)
            if (marked.isNotEmpty()) publish("notification:read", readAllAt(upTo))
            if (isLost()) throw java.io.IOException("lost")
            NotificationMarkAllRead200Response(marked.size, upTo)
        }

        override suspend fun notificationMarkRead(id: UUID) = world.answerOf("read") {
            val one = all.firstOrNull { notificationId(it.n) == id } ?: throw httpError(404, """{"code":"notification.not_found"}""")
            if (!one.isRead) {
                markRead(one.n)
                publish("notification:read", readOne(one.n))
            }
            if (isLost()) throw java.io.IOException("lost")
            NotificationMarkRead200Response(id, READ_AT)
        }
    }

    /** Requests for the number that are out, and the most there were at one time. */
    private var counting = 0
    var mostCounting = 0

    /** Each time the phone asks for the number. */
    var onCount: () -> Unit = {}

    /** How many are unread now. */
    val unread: Int get() = all.count { !it.isRead }

    /** The server's time at a "Read all": by default just after the newest. */
    var clock: () -> OffsetDateTime = { createdAt(all.maxOfOrNull { it.n } ?: 0) }

    /** Takes what the server tells all devices of the reader; a test passes it on by [MyWorkWorld.hear], or loses it. */
    var publish: (name: String, payload: JsonObject) -> Unit = { _, _ -> }

    /** The answer to what the server has done already does not arrive. */
    var isLost: () -> Boolean = { false }

    fun readOne(n: Int): JsonObject = buildJsonObject { put("id", "${notificationId(n)}"); put("readAt", "$READ_AT") }

    fun readAllAt(upTo: OffsetDateTime): JsonObject = buildJsonObject { put("all", true); put("upTo", "${upTo.toInstant()}") }

    private fun markRead(n: Int) = all.replaceAll { if (it.n == n) it.copy(isRead = true) else it }

    /** What `notification:new` of the number [n] says at this moment. */
    fun news(n: Int): JsonObject = buildJsonObject {
        put("notification", Serializer.kotlinxSerializationJson.encodeToJsonElement(NotificationList200ResponseItemsInner.serializer(), wire(all.first { it.n == n })))
    }

    /** One message by its id, at the place 7. */
    suspend fun look(channelId: UUID, messageId: UUID): MessagesList200Response = world.answerOf("look") {
        val channel = (world.projectOf.keys + "elsewhere").first { idOf(it) == channelId }
        if (!world.mayRead(channel)) throw noChannel()
        if (messageId in gone) throw httpError(404, """{"code":"message.not_found"}""")
        val isDeleted = all.any { it.messageId == messageId && it.isDeleted }
        MessagesList200Response(hasMore = false, hasMoreAfter = false, messages = listOf(serverMessage(7).copy(id = messageId, channelId = channelId, deletedAt = OffsetDateTime.parse("2026-12-27T10:00:00Z").takeIf { isDeleted })))
    }
}

private val READ_AT: OffsetDateTime = OffsetDateTime.parse("2026-12-27T10:00:00Z")

fun createdAt(n: Int): OffsetDateTime = OffsetDateTime.parse("2026-12-26T10:00:00Z").plusMinutes(n.toLong())

suspend fun MyWorkWorld.hear(name: String, payload: JsonObject) {
    sync.onEvent(name, payload)
    now()
}

/** The server writes the number [n] and tells of it. */
suspend fun MyWorkWorld.comes(n: Int, channel: String = "general") {
    notifications.all += ServerNotification(n, channel)
    hear("notification:new", notifications.news(n))
}

/** Another device of the reader reads the number [n], or all. */
suspend fun MyWorkWorld.readElsewhere(n: Int? = null, isHeard: Boolean = true) {
    val told = mutableListOf<Pair<String, JsonObject>>()
    val before = notifications.publish
    notifications.publish = { name, payload -> told += name to payload }
    if (n == null) notifications.api.notificationMarkAllRead() else notifications.api.notificationMarkRead(notificationId(n))
    notifications.publish = before
    asked.removeAt(asked.lastIndex)
    if (isHeard) told.forEach { (name, payload) -> hear(name, payload) }
}

/** The numbers of the rows that show as unread, the newest first. */
fun MyWorkWorld.unreadRows(): List<Int>? = center.list.value.rows?.filter { it.isUnread }?.map { it.id.takeLast(4).toInt(16) }

/** What the centre says of each row, the newest first; null without a list. */
fun MyWorkWorld.told(): List<String>? = center.list.value.rows?.map { it.told() }

fun NotificationRow.told(): String = when (val text = text) {
    is NotificationText.MentionInChannel -> "mention in ${text.channel}"
    is NotificationText.MentionInDirect -> "mention in direct"
    is NotificationText.MentionDeleted -> "mention deleted"
    is NotificationText.RepliesInChannel -> "${text.count} replies in ${text.channel}"
    is NotificationText.TaskAssigned -> text.key
    NotificationText.MentionHidden -> "mention hidden"
    NotificationText.TaskHidden -> "task hidden"
    else -> "$text"
}.also { told -> if ("hidden" in told) check(target == null && place == null) { "a row that tells nothing leads nowhere" } }

/** The centre with the models of the screens around it: the shell opens what it is given, as `MainScaffold` does. */
@OptIn(ExperimentalCoroutinesApi::class)
class NotificationScreens(private val world: MyWorkWorld) {
    val pushOpen = PendingPushOpen()
    val openings = pushOpen.openings
    val forwards = Forwards(SessionApi(world.messagesApi), world.messages, world.conversations, world.tokens.signIns)
    val model = NotificationsViewModel(world.center, forwards, world.tasks, world.workspaces, pushOpen, world.tokens.signIns)
    private val groups = NewGroups(SessionApi(FakeChannelsApi()), world.tokens.signIns)
    val chats = ChatsViewModel(world.workspaces, world.conversations, FakeRealtime(), pushOpen, world.tokens.signIns, groups, DepartedChats(), world.projects, world.messages.closedChannels)
    val tab = TasksViewModel(world.workspaces, world.conversations, world.projects, world.tasks, world.tokens.signIns, FakeRealtime(), SavedStateHandle(), messages = world.messages, mentioned = world.mentioned)
    val opened = mutableListOf<String>()

    /** False: the shell is busy and takes nothing of what waits for it. */
    var takes = true

    init {
        world.scope.launch { chats.opened.filterNotNull().collect { if (takes && chats.take(it)) opened += it.told() } }
        world.scope.launch { tab.openedTask.filterNotNull().collect { if (takes && tab.takeOpenedTask(it)) opened += "${world.current.slug.value} ${it.taskKey}" } }
        world.now()
    }

    private fun ChannelOpening.told() = "$slug ${(world.projectOf.keys + "elsewhere").first { "${idOf(it)}" == channelId }} " + (threadRootId?.let { "thread $it" } ?: "at $seq")

    fun row(n: Int): NotificationRow = world.center.list.value.rows!!.first { it.id == "${notificationId(n)}" }

    fun tap(n: Int) {
        model.open(row(n), tab::openTask)
        world.now()
    }

    /** The shell tells of every change that the user made. */
    fun goElsewhere() = chats.leave()

    fun end() = listOf(model, chats, tab).forEach { it.viewModelScope.cancel() }
}

@OptIn(ExperimentalCoroutinesApi::class)
fun notificationScreens(connected: Boolean = true, test: suspend MyWorkWorld.(NotificationScreens) -> Unit) = myWorkWorld(connected) {
    Dispatchers.setMain(StandardTestDispatcher(this.test.testScheduler))
    val screens = NotificationScreens(this)
    try {
        screens.model.show()
        now()
        test(screens)
    } finally {
        screens.end()
        now()
        Dispatchers.resetMain()
    }
}
