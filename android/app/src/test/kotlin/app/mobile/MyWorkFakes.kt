package app.mobile

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.MentionsApi
import app.mobile.api.apis.MessagesApi
import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.InviteList200ResponseInnerCreatedBy
import app.mobile.api.models.MentionListMine200Response
import app.mobile.api.models.MentionListMine200ResponseItemsInner
import app.mobile.api.models.MentionListMine200ResponseItemsInnerChannel
import app.mobile.api.models.MentionListMine200ResponseItemsInnerMessage
import app.mobile.api.models.MessagesList200Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.TaskListMine200ResponseInner
import app.mobile.api.models.TaskListMine200ResponseInnerProject
import app.mobile.api.models.ThreadsList200ResponseRepliesInner
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.MentionListState
import app.mobile.chats.MentionRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.notifications.NotificationCenter
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.tasks.MyTasks
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskAttempts
import app.mobile.tasks.TaskRepository
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

private val MENTIONED_AT: OffsetDateTime = OffsetDateTime.parse("2026-12-26T10:00:00Z")

fun myTask(project: String = "WEB", number: Int = 1, title: String = "$project task $number", dueAt: OffsetDateTime? = null, category: String = "TODO", columnName: String = "To do", priority: String = "MEDIUM") =
    TaskListMine200ResponseInner(
        column = column(columnName, category, project), dueAt = dueAt, id = idOf("task:$project-$number"), key = "$project-$number", number = number, priority = priority,
        project = TaskListMine200ResponseInnerProject(project, project.lowercase().replaceFirstChar(Char::uppercase)), status = category, title = title,
    )

/** A message that mentions the reader, the number [n] of all of them. */
data class ServerMention(val n: Int, val channel: String, val text: String = "$channel $n", val isReply: Boolean = false, val kind: String = "USER", val isDeleted: Boolean = false) {
    val messageId: UUID get() = idOf("mentioning:$n")
}

/**
 * The workspace "team" with the projects WEB and CORE over the real repositories and the real realtime handler (UL-661). WEB has the channel "general",
 * CORE has "backend", and there is a direct message with Bob.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class MyWorkWorld(val test: TestScope, val scope: CoroutineScope) {
    val tokens = signedInStore()

    // The server.
    var isMember = true
    var isAdmin = false
    val joined = mutableSetOf("WEB", "CORE")
    val projectOf = mapOf("general" to "WEB", "backend" to "CORE", "bob" to null)
    val hidden = mutableSetOf<String>()
    var tasksOf = mutableListOf(myTask("CORE", 1), myTask("WEB", 1), myTask("WEB", 2))
    val mentions = mutableListOf(ServerMention(1, "general"), ServerMention(2, "backend"), ServerMention(3, "bob"))
    var pageSize = 50

    /** What the next requests of a name end with, one each; before it, [trouble] ends all. */
    val failures = mutableMapOf<String, ArrayDeque<Throwable>>()
    var trouble: (() -> Throwable)? = null

    class Asked(val name: String) {
        val gate = CompletableDeferred<Unit>()
    }

    val asked = mutableListOf<Asked>()

    /** The names of the requests whose answers wait. */
    val held = mutableSetOf<String>()

    /** Before the server decides, and before its answer is there. */
    var pause: suspend () -> Unit = {}

    /** Hears each answer as the app gets it, [at] being when it was asked for. */
    var onAnswer: (name: String, at: Long, answer: Result<Any?>) -> Unit = { _, _, _ -> }

    fun count(name: String) = asked.count { it.name == name }

    fun fail(name: String, vararg with: Throwable) = failures.getOrPut(name, ::ArrayDeque).addAll(with)

    fun mayRead(channel: String) = isMember && channel !in hidden && projectOf[channel].let { it == null || it in joined }

    private suspend fun <T> answer(name: String, answer: () -> T): T {
        val at = tasks.asking()
        val request = Asked(name).also { asked += it }
        pause()
        val result = runCatching {
            trouble?.let { throw it() }
            failures[name]?.removeFirstOrNull()?.let { throw it }
            answer()
        }
        if (name in held) request.gate.await() else request.gate.complete(Unit)
        pause()
        onAnswer(name, at, result)
        return result.getOrThrow()
    }

    private fun enter() {
        if (!isMember) throw httpError(404, """{"code":"workspace.not_found"}""")
    }

    private fun enter(key: String) {
        enter()
        if (key !in joined) throw if (isAdmin) httpError(403, """{"code":"task.read_forbidden"}""") else httpError(404, """{"code":"project.not_found"}""")
    }

    /** The notification centre (UL-671): its server, and what is asked for one message. */
    val notifications = NotificationServer(this)

    suspend fun <T> answerOf(name: String, read: () -> T): T = answer(name, read)

    private fun wire(mention: ServerMention) = MentionListMine200ResponseItemsInner(
        MentionListMine200ResponseItemsInnerChannel(idOf(mention.channel), mention.channel.takeIf { it != "bob" }, if (mention.channel == "bob") "DM" else "PUBLIC"),
        MENTIONED_AT.plusMinutes(mention.n.toLong()), idOf("mention:${mention.n}"), mention.kind,
        MentionListMine200ResponseItemsInnerMessage(
            InviteList200ResponseInnerCreatedBy(idOf("user:Ada"), "Ada"), idOf(mention.channel), mention.text, mention.messageId,
            if (mention.isReply) null else "${mention.n}", idOf("root:${mention.n}").takeIf { mention.isReply },
        ),
    )

    /** What the server would list now. */
    fun readable() = mentions.filter { mayRead(it.channel) && !it.isDeleted }.sortedByDescending { it.n }

    val tasksApi = FakeTasksApi().apply {
        mine = { slug -> if (slug != "team") emptyList() else answer("mine") { enter(); tasksOf.filter { it.project.key in joined }.toList() } }
        list = { _, key -> answer("tasks $key") { enter(key); listOf(task(project = key)) } }
        columns = { key -> answer("choices $key") { enter(key); listOf(column("To do")) } }
        people = { key -> answer("choices $key") { enter(key); listOf(person("Ada")) } }
        create = { _, key, request -> answer("create $key") { enter(key); task(project = key, number = 9, title = request.title) } }
        update = { _, taskKey, _ -> answer("save $taskKey") { enter(taskKey.substringBefore('-')); task(project = taskKey.substringBefore('-'), version = 2) } }
        byKey = { _, key, taskKey -> answer("card $taskKey") { enter(key); if (tasksOf.none { it.key == taskKey }) throw httpError(404, """{"code":"task.not_found"}"""); task(project = key, number = taskKey.substringAfter('-').toInt()) } }
    }
    private val mentionsApi = object : MentionsApi {
        override suspend fun mentionListMine(slug: String, cursor: String?, limit: String?): MentionListMine200Response = if (slug != "team") MentionListMine200Response(emptyList(), null) else answer(if (cursor == null) "mentions" else "mentions older") {
            enter()
            val rows = readable().filter { cursor == null || it.n < cursor.toInt() }
            MentionListMine200Response(rows.take(pageSize).map(::wire), rows.getOrNull(pageSize - 1)?.takeIf { rows.size > pageSize }?.let { "${it.n}" })
        }
    }
    private val fakeWorkspaces = FakeWorkspaceApi().apply { list = { listOf(workspace("team"), workspace("other")) } }
    private val workspaceApi = object : WorkspaceApi by fakeWorkspaces {
        override suspend fun projectList(slug: String) = if (slug != "team") emptyList() else answer("projects") { enter(); listOf("CORE", "WEB").filter { isAdmin || it in joined }.map { key -> project(key).copy(canCreateChannel = key in joined) } }
        override suspend fun workspaceListMembers(slug: String, includeBlocked: WorkspaceApi.IncludeBlockedWorkspaceListMembers?) = if (slug != "team") emptyList() else answer("members") { enter(); emptyList<app.mobile.api.models.WorkspaceListMembers200ResponseInner>() }
    }
    private val channelsApi = object : ChannelsApi by FakeChannelsApi() {
        override suspend fun channelList(slug: String, key: String) = answer("channels $key") {
            enter()
            projectOf.filter { (name, project) -> project == key && mayRead(name) }.map { channel(it.key) }
        }

        override suspend fun channelListDirectMessages(slug: String) = if (slug != "team") emptyList() else answer("directs") { enter(); listOf(directMessage("Bob").copy(channelId = idOf("bob"))).filter { mayRead("bob") } }
    }
    private val messagesFake = FakeMessagesApi(pageSize = 10)
    val messagesApi = object : MessagesApi by messagesFake {
        override suspend fun messagesList(channelId: UUID, afterSeq: String?, beforeSeq: String?, aroundSeq: String?, aroundMessageId: UUID?, limit: String?): MessagesList200Response {
            if (aroundMessageId != null) return notifications.look(channelId, aroundMessageId)
            val name = projectOf.keys.first { idOf(it) == channelId }
            return answer("page $name") {
                if (!mayRead(name)) throw noChannel()
                MessagesList200Response(hasMore = false, hasMoreAfter = false, messages = emptyList())
            }
        }
    }

    // The phone.
    val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
    val projects = ProjectRepository()
    val tasks: TaskRepository = TaskRepository(SessionApi(tasksApi), SessionApi(tasksApi), tokens.signIns, scope, attempts = TaskAttempts { test.testScheduler.currentTime })
    val messages = MessageRepository(FakeMessageDao(), SessionApi(messagesApi), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 0L }, tokens.signIns, DepartedChats(), plaques = tasks.plaques, tasks = tasks)
    val conversationDao = FakeConversationDao()
    val conversations = ConversationRepository(
        conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
        access = ChannelAccess(), projects = projects, tasks = tasks, closed = messages.closedChannels,
    )
    val current = MemoryCurrentWorkspaceStore("team")
    val workspaceDao = FakeWorkspaceDao()
    val workspaces = WorkspaceRepository(workspaceDao, current, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns, tasks = tasks, closed = messages.closedChannels)
    val mentioned = MentionRepository(messages, conversations, SessionApi(mentionsApi), tokens.signIns, scope, tasks)
    val center = NotificationCenter(messages, conversations, tasks, SessionApi(notifications.api), tokens.signIns, scope)
    val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, random = Random(1), tasks = tasks, mentions = mentioned, notifications = center)

    val signIn: Int get() = tokens.signIns.current!!
    val mine: MyTasks? get() = tokens.signIns.current?.let { tasks.current(it, "team").mine }
    val list: MentionListState? get() = mentioned.list.value

    /** The keys of my tasks on screen, null without a list. */
    fun keys(): List<String>? = mine?.items?.map { it.key }

    /** The numbers of the mentions on screen. */
    fun numbers(): List<Int>? = list?.mentions?.map { it.excerpt.substringAfterLast(' ').toInt() }

    fun now() = test.runCurrent()

    fun later(millis: Long) {
        test.advanceTimeBy(millis)
        now()
    }

    /** "My work" comes on screen. */
    fun appear() {
        tasks.activate(signIn, "team")
        tasks.showMine("team", true)
        mentioned.openList("team")
        now()
    }

    /** Another workspace opens, or this one again. */
    suspend fun visit(slug: String, isShown: Boolean) {
        current.set(slug)
        tasks.activate(signIn, slug)
        tasks.showMine(slug, isShown)
        mentioned.openWorkspace(slug)
        now()
    }

    fun leave() {
        tasks.showMine("team", false)
        mentioned.closeList()
        now()
    }

    fun readChats() {
        scope.launch { runCatching { conversations.refresh("team") } }
        now()
    }

    fun release(name: String) {
        held -= name
        asked.filter { it.name == name }.forEach { it.gate.complete(Unit) }
        now()
    }

    /** Lets only the oldest answer through that still waits. */
    fun releaseFirst(name: String) {
        asked.first { it.name == name && !it.gate.isCompleted }.gate.complete(Unit)
        now()
    }

    suspend fun connect() {
        sync.onState(ConnectionState.SYNCING)
        runCatching { sync.onConnected() }
        sync.onState(ConnectionState.CONNECTED)
        now()
    }

    fun disconnect() {
        sync.onState(ConnectionState.RECONNECTING)
        now()
    }

    suspend fun hearProject(key: String, isAdded: Boolean) {
        sync.onEvent(if (isAdded) "project:added" else "project:removed", buildJsonObject { put("workspaceSlug", "team"); put("projectKey", key) })
        now()
    }

    suspend fun hearTask(key: String) {
        sync.onEvent("task:updated", buildJsonObject { put("workspaceSlug", "team"); put("task", buildJsonObject { put("key", key); put("projectKey", key.substringBefore('-')) }) })
        now()
    }

    suspend fun hearRemoved(channel: String) {
        sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive("${idOf(channel)}")) }) })
        now()
    }

    private suspend fun hear(mention: ServerMention) {
        val change = if (mention.isDeleted) "deleted" else "updated"
        val json = Serializer.kotlinxSerializationJson
        if (mention.isReply) {
            val reply = serverReply(mention.n, version = 2, deleted = mention.isDeleted).copy(id = mention.messageId, channelId = idOf(mention.channel), parentId = idOf("root:${mention.n}"))
            sync.onEvent("thread:reply:$change", buildJsonObject { put("reply", json.encodeToJsonElement(ThreadsList200ResponseRepliesInner.serializer(), reply)) })
        } else {
            val row = serverMessage(mention.n.toLong(), body = if (mention.isDeleted) "" else mention.text).copy(id = mention.messageId, channelId = idOf(mention.channel), version = 2, deletedAt = MENTIONED_AT.takeIf { mention.isDeleted })
            sync.onEvent("message:$change", buildJsonObject { put("channelId", "${row.channelId}"); put("message", json.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), row)) })
        }
        now()
    }

    /** Somebody edits or deletes a message that mentions the reader. */
    suspend fun change(n: Int, isHeard: Boolean = true, change: (ServerMention) -> ServerMention) {
        val index = mentions.indexOfFirst { it.n == n }
        mentions[index] = change(mentions[index])
        if (isHeard) hear(mentions[index])
    }

    suspend fun signOut() {
        tokens.signIns.change {
            mentioned.onSignOut()
            center.onSignOut()
            sync.onSignOut()
            conversations.onSignOut()
            projects.onSignOut()
            tasks.onSignOut()
            messages.onSignOut()
            tokens.save(null)
        }
        now()
    }

    suspend fun signIn(name: String) {
        tokens.signIns.change { tokens.save(Tokens(name, name)) }
        now()
    }
}

/** On a live connection, with the lists of the chats read. */
@OptIn(ExperimentalCoroutinesApi::class)
fun myWorkWorld(connected: Boolean = true, test: suspend MyWorkWorld.() -> Unit) = runTest {
    val job = SupervisorJob()
    try {
        val world = MyWorkWorld(this, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
        world.workspaces.refresh()
        world.tasks.activate(world.signIn, "team")
        world.now()
        if (connected) world.connect()
        world.test()
    } finally {
        job.cancel()
    }
}
