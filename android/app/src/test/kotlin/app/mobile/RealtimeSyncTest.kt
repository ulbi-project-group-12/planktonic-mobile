package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.Tokens
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.MessagesList200ResponseMessagesInnerForwarded
import app.mobile.api.models.MessagesList200ResponseMessagesInnerThread
import app.mobile.api.models.ThreadsList200ResponseRepliesInner
import app.mobile.api.models.MessagesList200ResponseMessagesInnerAttachmentsInner
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.ThreadRepository
import app.mobile.data.Clock
import app.mobile.data.local.forwarded
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageTask
import app.mobile.data.local.WorkspaceDao
import app.mobile.data.local.WorkspaceEntity
import app.mobile.data.local.attachments
import app.mobile.data.local.reactions
import app.mobile.data.local.tasks
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.time.OffsetDateTime

@OptIn(ExperimentalCoroutinesApi::class)
class RealtimeSyncTest {
    private val conversationDao = FakeConversationDao()
    private val messageDao = FakeMessageDao(conversationDao)
    private val api = FakeMessagesApi(pageSize = 3)
    private val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team"), workspace("other")) } }
    /** Test hook when the workspaces are read; it may throw as Room does. */
    private var onWorkspaces: suspend () -> Unit = {}
    private val workspaceDao = object : WorkspaceDao() {
        val stored = FakeWorkspaceDao()

        override fun observeAll() = stored.observeAll().onEach { onWorkspaces() }

        override suspend fun ids() = stored.ids()

        override suspend fun clear() = stored.clear()

        override suspend fun upsert(workspaces: List<WorkspaceEntity>) = stored.upsert(workspaces)

        override suspend fun slugOf(id: String) = stored.slugOf(id)

        override suspend fun idOf(slug: String) = stored.idOf(slug)

        override suspend fun nextPosition() = stored.nextPosition()
    }
    private val tokens = signedInStore()
    private val workspaces = WorkspaceRepository(workspaceDao, MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val messages = MessageRepository(messageDao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1_765_000_000_000L }, tokens.signIns)
    private val channelsApi = FakeChannelsApi()
    private val conversations = ConversationRepository(conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns, closed = messages.closedChannels)
    private val channel = CHANNEL.toString()
    private lateinit var taskApi: FakeTasksApi
    private lateinit var tasks: TaskRepository

    private val threadsApi = FakeThreadsApi(api)
    private lateinit var threads: ThreadRepository

    private fun runSyncTest(test: suspend TestScope.(RealtimeSync) -> Unit) = runTest {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + StandardTestDispatcher(testScheduler))
        taskApi = FakeTasksApi()
        tasks = TaskRepository(SessionApi(taskApi), SessionApi(taskApi), tokens.signIns, scope, messages.plaques)
        threads = ThreadRepository(messages, conversations, SessionApi(threadsApi), tokens.signIns, scope)
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, tasks = tasks, threads = threads)
        // An event comes on a live connection only.
        sync.onState(ConnectionState.CONNECTED)
        try {
            test(sync)
        } finally {
            job.cancel()
        }
    }

    private fun json(message: MessagesList200ResponseMessagesInner): JsonElement =
        buildJsonObject { put("message", Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), message)) }

    private fun imageAttachment(
        fileId: java.util.UUID,
        status: String = "PENDING",
        width: Int? = null,
        height: Int? = null,
    ) = MessagesList200ResponseMessagesInnerAttachmentsInner(
        fileId = fileId,
        height = height,
        mime = "image/png",
        name = "image.png",
        propertySize = 12_345,
        status = status,
        width = width,
    )

    private fun fileReadyEvent(
        message: MessagesList200ResponseMessagesInner,
        fileId: java.util.UUID,
        status: String,
        width: Int? = null,
        height: Int? = null,
    ): JsonElement = buildJsonObject {
        put("channelId", message.channelId.toString())
        put("messageId", message.id.toString())
        put("fileId", fileId.toString())
        put("status", status)
        width?.let { put("width", it) }
        height?.let { put("height", it) }
    }

    private suspend fun bodies() = messages.observe(channel).first().map { it.body }

    private suspend fun loaded(count: Int) {
        api.seed(count)
        messages.refreshLatest(channel)
    }

    /** The channel in the conversation list, whether or not its feed was ever opened. */
    private suspend fun listed(lastReadSeq: String = "9", unreadCount: Int = 0, mentionCount: Int = 0) {
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = lastReadSeq, unreadCount = unreadCount, mentionCount = mentionCount))
        }
        conversations.refresh("team")
    }


    /** Runs [during] after the conversation-list request has left but before its answer arrives. */
    private suspend fun TestScope.withChannelListInFlight(during: suspend () -> Unit) {
        val previous = channelsApi.channels
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        channelsApi.channels = { key ->
            if (!entered.isCompleted) entered.complete(Unit)
            release.await()
            previous(key)
        }
        val refresh = async { conversations.refresh("team") }
        entered.await()
        during()
        release.complete(Unit)
        refresh.await()
    }



    private fun taskEvent(slug: String = "team", projectKey: String = "WEB", key: String = "WEB-1") = buildJsonObject {
        put("workspaceSlug", slug)
        put(
            "task",
            buildJsonObject {
                put("key", key)
                put("projectKey", projectKey)
                put("title", "Task")
                put("status", "TODO")
            },
        )
        put("version", 2)
    }

    private fun projectEvent(name: String, slug: String = "team", projectKey: String = "WEB") = buildJsonObject {
        put("workspaceSlug", slug)
        put("projectKey", projectKey)
    }

    private fun createdEvent(slug: String = "team", key: String = "WEB-1", message: Long = 1) = buildJsonObject {
        taskEvent(slug, key.substringBefore('-'), key).forEach { (name, value) -> put(name, value) }
        put("channelId", channel)
        put("messageId", idOf("message:$message").toString())
        put("version", 1)
    }

    private fun plaques(message: Long = 1) = messageDao.messages.value.first { it.seq == message }.let { messages.plaques.shown(it) to it.tasks() }

    /** The rows of every workspace count as current while the connection is up (UL-643). */
    @Test
    fun aTaskEventOfAnyWorkspaceReachesTheMessagesAndRoom() = runSyncTest { sync ->
        val collecting = backgroundScope.launch { messages.plaques.saves.collect { messages.saveReactions() } }
        workspaces.refresh()
        loaded(1)
        for (slug in listOf("team", "other")) {
            messages.plaques.clear()
            conversationDao.rows.value = listOf(ConversationEntity(slug, channel, ConversationKind.CHANNEL, "general", false, true, null, null, 0, null, null, null))
            sync.onEvent("task:created", createdEvent(slug))
            runCurrent()
            assertEquals(slug, listOf("WEB-1") to listOf("WEB-1"), plaques().let { (shown, stored) -> shown.map { it.key } to stored.map { it.key } })
            sync.onEvent("project:removed", projectEvent("project:removed", slug))
            runCurrent()
            assertEquals(slug, emptyList<MessageTask>() to emptyList<MessageTask>(), plaques())
        }
        // Only the open workspace has a list to read.
        assertTrue(taskApi.listCalls.all { it.first == "team" })
        collecting.cancel()
    }

    @Test
    fun halfATaskEventMakesNoPlaque() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(1)
        for (name in listOf("channelId", "messageId")) sync.onEvent("task:created", JsonObject(createdEvent() - name))
        for (name in listOf("title", "status")) {
            val event = createdEvent()
            sync.onEvent("task:created", JsonObject(event + ("task" to JsonObject((event["task"] as JsonObject) - name))))
        }
        runCurrent()
        assertEquals(emptyList<MessageTask>() to emptyList<MessageTask>(), plaques())
    }

    @Test
    fun aMalformedTaskEventIsIgnored() = runSyncTest { sync ->
        workspaces.refresh()
        sync.onEvent("task:updated", buildJsonObject { put("workspaceSlug", "team") })
        sync.onEvent("task:updated", buildJsonObject {
            put("workspaceSlug", "team")
            put("task", buildJsonObject { put("key", "WEB-1") })
        })
        sync.onEvent("task:updated", JsonPrimitive("no"))
        runCurrent()
        assertEquals(0, taskApi.listCalls.size)
        assertEquals(0, taskApi.cardCalls.size)
    }

    /** The account changes while the event of the former one asks which workspace is open. */
    @Test
    fun aTaskEventOfTheFormerAccountChangesNothingForTheNext() = runSyncTest { sync ->
        val events = listOf("project:removed" to projectEvent("project:removed"), "project:added" to projectEvent("project:added"), "task:updated" to taskEvent())
        for ((index, event) in events.withIndex()) {
            val (name, payload) = event
            workspaces.refresh()
            taskApi.list = { _, _ -> listOf(task()) }
            var reads = -1
            onWorkspaces = {
                onWorkspaces = {}
                tasks.onSignOut()
                tokens.save(Tokens("access of $index", "refresh of $index"))
                tasks.readList("team", "WEB")
                runCurrent()
                reads = taskApi.listCalls.size
            }
            assertTrue(name, runCatching { sync.onEvent(name, payload) }.exceptionOrNull() is SignInChangedException)
            assertEquals(name, 1, tasks.current(tokens.current.signIn, "team").lists["WEB"]?.items?.size)
            runCurrent()
            assertEquals(name, reads, taskApi.listCalls.size)
        }
    }

    @Test
    fun aTaskEventDoesNotHoldUpMessages() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(1)
        tasks.readList("team", "WEB")
        runCurrent()
        val firstReads = taskApi.listCalls.size
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        taskApi.list = { _, _ ->
            if (!entered.isCompleted) entered.complete(Unit)
            release.await()
            emptyList()
        }

        repeat(3) { sync.onEvent("task:updated", taskEvent()) }
        runCurrent()
        entered.await()
        assertEquals(firstReads + 1, taskApi.listCalls.size)

        val live = serverMessage(2)
        api.server += live
        sync.onEvent("message:new", json(live))
        assertEquals(listOf("m1", "m2"), bodies())

        release.complete(Unit)
        runCurrent()
        assertEquals(firstReads + 2, taskApi.listCalls.size)
    }

    @Test
    fun aTaskReadThatDoesNotAnswerHoldsNoReconnect() = runSyncTest { sync ->
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("WEB")) }
        channelsApi.channels = { emptyList() }
        tasks.readList("team", "WEB")
        tasks.show("team", TaskRoute("WEB", "WEB-1"))
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        taskApi.list = { _, _ ->
            gate.await()
            emptyList()
        }
        val connected = async { sync.onConnected() }
        runCurrent()

        assertTrue(connected.isCompleted)
        assertTrue(taskApi.listCalls.size >= 2)
        assertEquals(1, taskApi.cardCalls.size)
    }

    @Test
    fun aProjectEventReadsTheProjectsAgain() = runSyncTest { sync ->
        workspaces.refresh()
        var projectReads = 0
        workspaceApi.projects = {
            projectReads += 1
            listOf(project("WEB"))
        }
        channelsApi.channels = { emptyList() }

        sync.onEvent("project:added", projectEvent("project:added"))
        runCurrent()
        assertEquals(1, projectReads)
        assertEquals(0, taskApi.listCalls.size)

        tasks.readList("team", "WEB")
        runCurrent()
        val reads = taskApi.listCalls.size
        sync.onEvent("project:added", projectEvent("project:added"))
        runCurrent()
        assertEquals(reads + 1, taskApi.listCalls.size)

        sync.onEvent("project:removed", projectEvent("project:removed"))
        runCurrent()
        assertEquals(reads + 2, taskApi.listCalls.size)
        val afterRemoval = projectReads
        sync.onEvent("project:removed", projectEvent("project:removed", slug = "other"))
        runCurrent()
        assertEquals(afterRemoval, projectReads)
        assertEquals("known for what waits there", TaskFailure.PROJECT_GONE, tasks.current(tokens.current.signIn, "other").block("WEB"))
    }

    @Test
    fun aLiveMessageJoinsALoadedFeed() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(2)
        val live = serverMessage(3)
        api.server += live

        sync.onEvent("message:new", json(live))

        assertEquals(listOf("m1", "m2", "m3"), bodies())
    }

    private fun reactionEvent(vararg changed: Pair<String, JsonElement?>): JsonElement = buildJsonObject {
        put("channelId", "$CHANNEL")
        put("messageId", "${serverMessage(1).id}")
        put("actorId", "$ME")
        put("emoji", "👍")
        put("added", true)
        put("actorReacted", true)
        put("reactions", kotlinx.serialization.json.buildJsonArray { add(buildJsonObject { put("emoji", "👍"); put("count", 2) }) })
        for ((key, value) in changed) if (value == null) put(key, kotlinx.serialization.json.JsonNull) else put(key, value)
    }

    private fun chips(seq: Long) = messageDao.messages.value.first { it.seq == seq }.reactions().text()

    @Test
    fun aReactionEventIsApplied() = runSyncTest { sync ->
        loaded(1)
        sync.onEvent("reaction:changed", reactionEvent())
        assertEquals("👍2*", chips(1))
        val none = kotlinx.serialization.json.JsonPrimitive(0)
        sync.onEvent("reaction:changed", reactionEvent("reactions" to kotlinx.serialization.json.buildJsonArray { add(buildJsonObject { put("emoji", "👍"); put("count", none) }) }))
        assertEquals("", chips(1))
    }

    /** The profile is not known yet, which holds up messages. */
    @Test
    fun aReactionEventDoesNotWaitBehindChannelMessages() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(1)
        users.user.value = null
        val live = serverMessage(2)
        api.server += live
        val waiting = async { sync.onEvent("message:new", json(live)) }
        runCurrent()
        sync.onEvent("reaction:changed", reactionEvent())
        assertEquals("👍2*", chips(1))
        waiting.cancel()
    }

    @Test
    fun aMalformedReactionPayloadIsSkipped() = runSyncTest { sync ->
        loaded(1)
        val text = kotlinx.serialization.json.JsonPrimitive("no")
        val half = kotlinx.serialization.json.buildJsonArray { add(buildJsonObject { put("emoji", "👍") }) }
        for (key in listOf("channelId", "messageId", "actorId", "emoji", "actorReacted", "reactions")) sync.onEvent("reaction:changed", reactionEvent(key to null))
        for (damaged in listOf("messageId" to text, "actorReacted" to text, "reactions" to text, "reactions" to half)) sync.onEvent("reaction:changed", reactionEvent(damaged))
        sync.onEvent("reaction:changed", text)
        assertEquals("", chips(1))
        assertEquals(1, messageDao.messages.value.size)
    }

    private fun replyEvent(n: Int, vararg changed: Pair<String, JsonElement?>): JsonElement = buildJsonObject {
        val json = Serializer.kotlinxSerializationJson
        put("reply", json.encodeToJsonElement(ThreadsList200ResponseRepliesInner.serializer(), serverReply(n)))
        put("thread", json.encodeToJsonElement(MessagesList200ResponseMessagesInnerThread.serializer(), summaryOf(n)))
        for ((key, value) in changed) if (value == null) put(key, kotlinx.serialization.json.JsonNull) else put(key, value)
    }

    private fun replies(seq: Long = 1) = messageDao.messages.value.first { it.seq == seq }.threadReplyCount

    /** Also of a conversation whose unread messages wait: a reply is none of them. */
    @Test
    fun aThreadReplyNeverTouchesTheUnreadCount() = runSyncTest { sync ->
        listed(lastReadSeq = "0", unreadCount = 2)
        loaded(2)
        val before = conversationDao.rows.value
        sync.onEvent("thread:reply:new", replyEvent(1))
        sync.onEvent("thread:reply:new", replyEvent(2))
        runCurrent()
        assertEquals(2, replies())
        assertEquals(before, conversationDao.rows.value)
        assertEquals(listOf("m1", "m2"), bodies())
    }

    /** The profile is not known yet, which holds up messages. */
    @Test
    fun aThreadReplyDoesNotWaitBehindChannelMessages() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(1)
        users.user.value = null
        val live = serverMessage(2)
        api.server += live
        val waiting = async { sync.onEvent("message:new", json(live)) }
        runCurrent()
        sync.onEvent("thread:reply:new", replyEvent(1))
        assertEquals(1, replies())
        waiting.cancel()
    }

    @Test
    fun threadEventsReachTheOpenThread() = runSyncTest { sync ->
        loaded(1)
        val thread = threads.open(channel, "${idOf("message:1")}")!!
        runCurrent()
        val changed = { reply: ThreadsList200ResponseRepliesInner ->
            buildJsonObject { put("reply", Serializer.kotlinxSerializationJson.encodeToJsonElement(ThreadsList200ResponseRepliesInner.serializer(), reply)) }
        }
        sync.onEvent("thread:reply:new", replyEvent(1))
        sync.onEvent("thread:reply:new", replyEvent(2))
        sync.onEvent("thread:reply:updated", changed(serverReply(1, body = "edited", version = 2)))
        sync.onEvent("thread:reply:deleted", changed(serverReply(2, version = 2, deleted = true)))
        assertEquals(listOf("edited", "–"), thread.state.value.bodies())
        assertEquals("a deletion lowers nothing", 2, replies())
        // Its read brings what the lost connection did not.
        sync.onState(ConnectionState.RECONNECTING)
        assertEquals(1, threadsApi.asked.size)
        sync.onState(ConnectionState.CONNECTED)
        runCurrent()
        assertEquals(2, threadsApi.asked.size)
        threads.close(thread)
    }

    @Test
    fun anUnknownThreadPayloadIsSkipped() = runSyncTest { sync ->
        loaded(1)
        val text = kotlinx.serialization.json.JsonPrimitive("no")
        for (key in listOf("reply", "thread")) for (value in listOf(null, text, buildJsonObject { put("replyCount", 4) })) {
            sync.onEvent("thread:reply:new", replyEvent(1, key to value))
        }
        for (name in listOf("thread:reply:updated", "thread:reply:deleted")) sync.onEvent(name, replyEvent(1, "reply" to text))
        sync.onEvent("thread:reply:new", text)
        sync.onEvent("thread:reply:pinned", replyEvent(1))
        assertEquals(0, replies())
    }

    @Test
    fun fileReadySettlesAPendingImageInTheLoadedFeed() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(2)
        val fileId = java.util.UUID.randomUUID()
        val live = serverMessage(3, attachments = listOf(imageAttachment(fileId)))
        api.server += live
        sync.onEvent("message:new", json(live))

        sync.onEvent("file:ready", fileReadyEvent(live, fileId, "READY", width = 1_280, height = 720))
        runCurrent()

        val stored = messages.observe(channel).first().first { it.id == live.id.toString() }.attachments().single()
        assertEquals("READY", stored.status)
        assertEquals(1_280, stored.width)
        assertEquals(720, stored.height)
    }

    @Test
    fun fileRejectedSettlesAPendingImageWithoutASize() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(2)
        val fileId = java.util.UUID.randomUUID()
        val live = serverMessage(3, attachments = listOf(imageAttachment(fileId)))
        api.server += live
        sync.onEvent("message:new", json(live))

        sync.onEvent("file:ready", fileReadyEvent(live, fileId, "REJECTED"))
        runCurrent()

        val stored = messages.observe(channel).first().first { it.id == live.id.toString() }.attachments().single()
        assertEquals("REJECTED", stored.status)
        assertEquals(null, stored.width)
        assertEquals(null, stored.height)
    }

    @Test
    fun fileReadyBeforeItsMessageStillSettlesTheRowWhenItArrives() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(2)
        val fileId = java.util.UUID.randomUUID()
        val live = serverMessage(3, attachments = listOf(imageAttachment(fileId)))
        api.server += live

        sync.onEvent("file:ready", fileReadyEvent(live, fileId, "READY", width = 640, height = 480))
        sync.onEvent("message:new", json(live))
        runCurrent()

        val stored = messages.observe(channel).first().first { it.id == live.id.toString() }.attachments().single()
        assertEquals("READY", stored.status)
        assertEquals(640, stored.width)
        assertEquals(480, stored.height)
    }

    @Test
    fun openingRereadsAnOlderPageWithAPendingAttachment() = runSyncTest {
        workspaces.refresh()
        val fileId = java.util.UUID.randomUUID()
        api.server += (1L..5L).map { seq ->
            serverMessage(seq, attachments = if (seq == 1L) listOf(imageAttachment(fileId)) else null)
        }
        messages.refreshLatest(channel)
        messages.loadOlder(channel)

        val index = api.server.indexOfFirst { it.seq == "1" }
        api.server[index] = api.server[index].copy(
            attachments = listOf(imageAttachment(fileId, status = "READY", width = 640, height = 480)),
        )
        api.listArgs.clear()
        messages.refreshLatest(channel)
        runCurrent()

        val stored = messages.observe(channel).first().first { it.body == "m1" }.attachments().single()
        assertEquals("READY", stored.status)
        assertEquals(640, stored.width)
        assertEquals(1, api.listArgs.count { it.third == "1" })
    }

    @Test
    fun catchUpRereadsAnOlderPageWithAPendingAttachment() = runSyncTest {
        workspaces.refresh()
        val fileId = java.util.UUID.randomUUID()
        api.server += (1L..5L).map { seq ->
            serverMessage(seq, attachments = if (seq == 1L) listOf(imageAttachment(fileId)) else null)
        }
        messages.refreshLatest(channel)
        messages.loadOlder(channel)

        val index = api.server.indexOfFirst { it.seq == "1" }
        api.server[index] = api.server[index].copy(
            attachments = listOf(imageAttachment(fileId, status = "READY", width = 640, height = 480)),
        )
        api.server += serverMessage(6)
        api.listArgs.clear()
        messages.catchUp(channel)
        runCurrent()

        val stored = messages.observe(channel).first().first { it.body == "m1" }.attachments().single()
        assertEquals("READY", stored.status)
        assertEquals(480, stored.height)
        assertEquals(1, api.listArgs.count { it.third == "1" })
    }

    @Test
    fun aSettledAttachmentIsNotChangedAgain() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(2)
        val fileId = java.util.UUID.randomUUID()
        val alreadyReady = imageAttachment(fileId, status = "READY", width = 100, height = 80)
        val live = serverMessage(3, attachments = listOf(alreadyReady))
        api.server += live
        sync.onEvent("message:new", json(live))

        sync.onEvent("file:ready", fileReadyEvent(live, fileId, "REJECTED"))
        runCurrent()

        val stored = messages.observe(channel).first().first { it.id == live.id.toString() }.attachments().single()
        assertEquals("READY", stored.status)
        assertEquals(100, stored.width)
        assertEquals(80, stored.height)
    }

    @Test
    fun fileReadyForAnotherChannelDoesNotSettleTheRow() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(2)
        val fileId = java.util.UUID.randomUUID()
        val live = serverMessage(3, attachments = listOf(imageAttachment(fileId)))
        api.server += live
        sync.onEvent("message:new", json(live))
        runCurrent()

        val foreign = buildJsonObject {
            put("channelId", java.util.UUID.randomUUID().toString())
            put("messageId", live.id.toString())
            put("fileId", fileId.toString())
            put("status", "READY")
            put("width", 640)
            put("height", 480)
        }
        sync.onEvent("file:ready", foreign)
        runCurrent()

        val untouched = messages.observe(channel).first().first { it.id == live.id.toString() }.attachments().single()
        assertEquals("PENDING", untouched.status)

        sync.onEvent("file:ready", fileReadyEvent(live, fileId, "READY", width = 640, height = 480))
        runCurrent()

        val settled = messages.observe(channel).first().first { it.id == live.id.toString() }.attachments().single()
        assertEquals("READY", settled.status)
    }

    @Test
    fun signOutForgetsARememberedSettlement() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(2)
        val fileId = java.util.UUID.randomUUID()
        val live = serverMessage(3, attachments = listOf(imageAttachment(fileId)))

        // The event precedes its row, so it is only remembered, then the account ends.
        sync.onEvent("file:ready", fileReadyEvent(live, fileId, "READY", width = 640, height = 480))
        runCurrent()
        messages.onSignOut()

        // The next account reads the row fresh: nothing of the last one's settlement may show.
        api.server += live
        messages.refreshLatest(channel)
        runCurrent()

        val stored = messages.observe(channel).first().first { it.id == live.id.toString() }.attachments().single()
        assertEquals("PENDING", stored.status)
    }

    @Test
    fun aFeedNeverOpenedIgnoresTheMessageButCountsIt() = runSyncTest { sync ->
        listed()

        sync.onEvent("message:new", json(serverMessage(10)))
        sync.onEvent("message:new", json(serverMessage(10)))

        assertTrue(bodies().isEmpty())
        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun liveForeignPositionsCountOnceAndNeverARepeatTwice() = runSyncTest { sync ->
        listed()

        sync.onEvent("message:new", json(serverMessage(10)))
        sync.onEvent("message:new", json(serverMessage(12)))
        sync.onEvent("message:new", json(serverMessage(12)))
        sync.onEvent("message:new", json(serverMessage(8)))

        assertEquals(ChannelUnread(9, 2, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun anOwnMessageMovesThePointerAndAnOlderReadDoesNotMoveItBack() = runSyncTest { sync ->
        listed(unreadCount = 2, mentionCount = 1)

        sync.onEvent("message:new", json(serverMessage(10, author = ME)))
        assertEquals(ChannelUnread(10, 2, 1), conversations.observeUnread(channel).first())

        sync.onEvent(
            "read:updated",
            buildJsonObject { put("channelId", channel); put("lastReadSeq", "11"); put("unreadCount", 0); put("mentionCount", 0) },
        )
        assertEquals(ChannelUnread(11, 0, 0), conversations.observeUnread(channel).first())

        sync.onEvent(
            "read:updated",
            buildJsonObject { put("channelId", channel); put("lastReadSeq", "10"); put("unreadCount", 2); put("mentionCount", 2) },
        )
        assertEquals(ChannelUnread(11, 0, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aMessageAfterAStartedListRequestIsNotLostByItsAnswer() = runSyncTest { sync ->
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "9", unreadCount = 0, mentionCount = 0))
        }

        withChannelListInFlight {
            sync.onEvent("message:new", json(serverMessage(10)))
        }

        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aMessageSurvivesAListAnswerFromAnyRefreshStartedBeforeIt() = runSyncTest { sync ->
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "9", unreadCount = 0, mentionCount = 0))
        }

        withChannelListInFlight {
            sync.onEvent("message:new", json(serverMessage(10)))
            runCurrent()
        }

        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aMessageWaitsForTheProfileBeforeTheOwnForeignCall() = runSyncTest { sync ->
        users.user.value = null
        listed()

        sync.onEvent("message:new", json(serverMessage(10)))
        sync.onEvent("message:new", json(serverMessage(11, author = ME)))
        runCurrent()
        assertEquals(ChannelUnread(9, 0, 0), conversations.observeUnread(channel).first())

        users.user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
        runCurrent()

        // The foreign 10 counts and blocks the own 11: own messages never jump over unread foreign ones.
        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aMentionRaisesItsBadgeAndTheServerListKeepsTheTruth() = runSyncTest { sync ->
        listed()
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "9", unreadCount = 1, mentionCount = 1))
        }

        sync.onEvent(
            "mention:new",
            buildJsonObject {
                put("channelId", channel)
                put("messageId", idOf("message:10").toString())
                put("seq", "10")
                put("authorId", idOf("user:Ada").toString())
                put("kind", "USER")
            },
        )
        runCurrent()

        assertEquals(ChannelUnread(9, 1, 1), conversations.observeUnread(channel).first())
    }

    @Test
    fun aBurstOfChangesReadsTheListOnceMoreAndNeverHoldsUpTheConnection() = runSyncTest { sync ->
        listed()
        runCurrent()
        var reads = 0
        val release = CompletableDeferred<Unit>()
        val answer = channelsApi.channels
        channelsApi.channels = { key ->
            reads++
            release.await()
            answer(key)
        }

        // Each returns although the list request it asked for is still out.
        sync.onEvent("channel:changed", listChanged)
        runCurrent()
        repeat(5) { sync.onEvent("channel:changed", listChanged) }
        sync.onEvent("message:new", json(serverMessage(10)))
        runCurrent()
        assertEquals(1, reads)
        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())

        release.complete(Unit)
        runCurrent()
        assertEquals(2, reads)
    }

    @Test
    fun aReadOnAnotherDeviceWaitsForAListRowStillOnTheWire() = runSyncTest { sync ->
        workspaces.refresh()
        for ((seq, mentions) in listOf("11" to 1, "10" to 2)) {
            sync.onEvent("read:updated", buildJsonObject { put("channelId", channel); put("lastReadSeq", seq); put("unreadCount", mentions); put("mentionCount", mentions) })
        }

        listed(lastReadSeq = "9", unreadCount = 3, mentionCount = 2)
        runCurrent()

        assertEquals(ChannelUnread(11, 1, 1), conversations.observeUnread(channel).first())
    }

    @Test
    fun aMessageWaitingForTheProfileOutlivesAProfileRefreshAndAListAnswer() = runSyncTest { sync ->
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "9", unreadCount = 0, mentionCount = 0))
        }
        val me = users.user.value
        users.user.value = null
        runCurrent()

        withChannelListInFlight {
            sync.onEvent("message:new", json(serverMessage(10)))
            users.user.value = me
            runCurrent()
        }

        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
    }

    private fun mention(seq: Long) = buildJsonObject { put("channelId", channel); put("seq", "$seq"); put("authorId", idOf("user:Ada").toString()) }

    private fun readElsewhere(seq: Long, unread: Int?) = buildJsonObject {
        put("channelId", channel)
        put("lastReadSeq", "$seq")
        if (unread != null) put("unreadCount", unread)
    }

    /** Counts the list reads from here on; each gives [lastReadSeq] and [unreadCount]. */
    private suspend fun countingLists(lastReadSeq: String, unreadCount: Int, mentionCount: Int = 0): () -> Int {
        listed(lastReadSeq, unreadCount, mentionCount)
        val answer = channelsApi.channels
        var reads = 0
        channelsApi.channels = { key -> reads++; answer(key) }
        return { reads }
    }

    @Test
    fun aReadOnAnotherDeviceReachesAnArchivedChannel() = runSyncTest { sync ->
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(
                channel("general", archivedAt = java.time.OffsetDateTime.parse("2026-12-10T10:00:00Z"))
                    .copy(id = CHANNEL, lastReadSeq = "9", unreadCount = 3),
            )
        }
        conversations.refresh("team")
        runCurrent()

        sync.onEvent("read:updated", readElsewhere(12, unread = 0))
        runCurrent()

        assertEquals(ChannelUnread(12, 0, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aDoubtfulCountIsSettledByOneListReadAfterAPause() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 3)
        runCurrent()

        // Position 15 may be one of the three the list has just counted.
        sync.onEvent("message:new", json(serverMessage(15)))
        assertEquals(ChannelUnread(9, 4, 0), conversations.observeUnread(channel).first())
        runCurrent()
        assertEquals(0, reads())

        advanceTimeBy(RealtimeSync.FIRST_SETTLE_PAUSE_MS + 1)
        assertEquals(1, reads())
        assertEquals(ChannelUnread(9, 3, 0), conversations.observeUnread(channel).first())
        advanceTimeBy(600_000)
        assertEquals(1, reads())
    }

    @Test
    fun aDoubtFoundWhileAListIsMergedIsSettledToo() = runSyncTest { sync ->
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "9", unreadCount = 3)) }

        // The answer may have 15 among its three, or not.
        withChannelListInFlight { sync.onEvent("message:new", json(serverMessage(15))) }
        assertEquals(ChannelUnread(9, 4, 0), conversations.observeUnread(channel).first())
        advanceTimeBy(RealtimeSync.FIRST_SETTLE_PAUSE_MS + 1)

        assertEquals(ChannelUnread(9, 3, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aReadWithoutCountsIsSettledToo() = runSyncTest { sync ->
        listed(unreadCount = 5)
        runCurrent()
        val answer = channelsApi.channels
        channelsApi.channels = { key -> answer(key).map { it.copy(lastReadSeq = "12", unreadCount = 0) } }

        sync.onEvent("read:updated", readElsewhere(12, unread = null))
        assertEquals(ChannelUnread(12, 5, 0), conversations.observeUnread(channel).first())
        advanceTimeBy(RealtimeSync.FIRST_SETTLE_PAUSE_MS + 1)

        assertEquals(ChannelUnread(12, 0, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aBusyChannelNeitherStormsTheServerNorPostponesTheSettling() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 3)
        runCurrent()

        // Ten minutes of a message each second, every one above a hole the list may have counted.
        for (i in 0L until 600) {
            sync.onEvent("message:new", json(serverMessage(15 + 2 * i)))
            advanceTimeBy(1_000)
            if (i == 3L) assertEquals(1, reads())
        }

        assertTrue("reads ${reads()}", reads() in 5..20)
    }

    /** HTTP errors and timeouts alike: the socket may outlive both. */
    private val listFailures = listOf<() -> Throwable>({ httpError(503) }, { IOException("timeout") })

    @Test
    fun aFailedSettlingIsTriedAgain() {
        for (failure in listFailures) runSyncTest { sync ->
            conversations.onSignOut()
            val reads = countingLists(lastReadSeq = "9", unreadCount = 3)
            runCurrent()
            val answer = channelsApi.channels
            var failures = 1
            channelsApi.channels = { key -> answer(key).also { if (failures-- > 0) throw failure() } }

            sync.onEvent("message:new", json(serverMessage(15)))
            advanceTimeBy(60_000)

            assertEquals(2, reads())
            assertEquals(ChannelUnread(9, 3, 0), conversations.observeUnread(channel).first())
        }
    }

    @Test
    fun aFailedListReadOfAConnectIsTriedAgain() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        runCurrent()
        val answer = channelsApi.channels
        var failures = 1
        channelsApi.channels = { key -> answer(key).map { it.copy(unreadCount = 20) }.also { if (failures-- > 0) throw IOException("timeout") } }

        sync.onConnected()
        advanceTimeBy(60_000)

        assertEquals(2, reads())
        assertEquals(ChannelUnread(9, 20, 0), conversations.observeUnread(channel).first())

        // Nothing is owed any more: a doubt that another read settles asks for none of its own.
        advanceTimeBy(600_000)
        sync.onEvent("message:new", json(serverMessage(60)))
        conversations.refresh("team")
        advanceTimeBy(600_000)
        assertEquals(3, reads())
    }

    @Test
    fun aDoubtIsSettledHoweverLongAgoTheLastAnswerWas() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        val answer = channelsApi.channels
        advanceTimeBy(3_600_000)

        // Twenty messages were missed and nobody said so: the 21st one shows the hole.
        channelsApi.channels = { key -> answer(key).map { it.copy(unreadCount = 21) } }
        sync.onEvent("message:new", json(serverMessage(30)))
        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
        advanceTimeBy(60_000)
        assertEquals(ChannelUnread(9, 21, 0), conversations.observeUnread(channel).first())

        // An event far behind the list that counted it.
        channelsApi.channels = { key -> answer(key).map { it.copy(unreadCount = 22) } }
        conversations.refresh("team")
        advanceTimeBy(3_600_000)
        sync.onEvent("message:new", json(serverMessage(40)))
        assertEquals(ChannelUnread(9, 23, 0), conversations.observeUnread(channel).first())
        advanceTimeBy(60_000)
        assertEquals(ChannelUnread(9, 22, 0), conversations.observeUnread(channel).first())
        assertEquals(3, reads())
    }

    @Test
    fun steadyTrafficWithAFailingListIsNoStorm() {
        for (failure in listFailures) runSyncTest { sync ->
            conversations.onSignOut()
            val reads = countingLists(lastReadSeq = "9", unreadCount = 3)
            runCurrent()
            val answer = channelsApi.channels
            var down = true
            channelsApi.channels = { key -> answer(key).also { if (down) throw failure() } }

            for (i in 0L until 600) {
                sync.onEvent("message:new", json(serverMessage(15 + 2 * i)))
                advanceTimeBy(1_000)
            }
            assertTrue("reads ${reads()}", reads() in 5..20)

            // It comes back: the next try settles the count, and then it is quiet.
            down = false
            advanceTimeBy(RealtimeSync.LONGEST_SETTLE_PAUSE_MS + 1_000)
            assertEquals(ChannelUnread(9, 3, 0), conversations.observeUnread(channel).first())
            val settled = reads()
            advanceTimeBy(3_600_000)
            assertEquals(settled, reads())
        }
    }

    @Test
    fun aMentionAfterTheDeleteOfItsMessageStaysOut() = runSyncTest { sync ->
        listed()
        runCurrent()
        val answer = channelsApi.channels
        channelsApi.channels = { key -> answer(key).map { it.copy(unreadCount = 1) } }

        sync.onEvent("message:new", json(serverMessage(10)))
        sync.onEvent("message:deleted", json(serverMessage(10)))
        sync.onEvent("mention:new", mention(10))

        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
        advanceTimeBy(60_000)
        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun theAnswerOfAnOlderListRequestDoesNotReplaceANewerOne() = runSyncTest {
        listed(unreadCount = 1)
        val old = channelsApi.channels
        val release = CompletableDeferred<Unit>()
        channelsApi.channels = { key -> release.await(); old(key) }
        val late = async { conversations.refresh("team") }
        runCurrent()

        channelsApi.channels = { old(it) + channel("new") }
        conversations.refresh("team")
        release.complete(Unit)
        late.await()

        assertEquals(listOf("general", "new"), conversations.observe("team").first().map { it.name })
    }

    @Test
    fun eventsWaitingForTheProfileAreBoundedAndTheListMakesUpForTheRest() = runSyncTest { sync ->
        val me = users.user.value
        users.user.value = null
        val reads = countingLists(lastReadSeq = "0", unreadCount = 0)
        runCurrent()
        (1L..700L).forEach { sync.onEvent("message:new", json(serverMessage(it))) }
        val answer = channelsApi.channels
        channelsApi.channels = { key -> answer(key).map { it.copy(unreadCount = 700) } }

        users.user.value = me
        runCurrent()

        assertEquals(1, reads())
        assertEquals(ChannelUnread(0, 700, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aListReadBeforeARemovalDoesNotKeepTheChannel() = runSyncTest { sync ->
        listed()
        runCurrent()
        val before = channelsApi.channels
        val release = CompletableDeferred<Unit>()
        var captured = false
        channelsApi.channels = { key -> before(key).also { captured = true; release.await() } }
        sync.onEvent("channel:changed", buildJsonObject { put("workspaceSlug", "team"); put("channelId", channel) })
        runCurrent()
        assertTrue("the old answer is on its way", captured)

        sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(channel)) }) })
        channelsApi.channels = { emptyList() }
        release.complete(Unit)
        runCurrent()

        assertTrue(conversations.observe("team").first().isEmpty())
    }

    @Test
    fun aBusyChannelOfAnotherWorkspaceDoesNotPushOutAWaitingMessage() = runSyncTest { sync ->
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "9", unreadCount = 0, mentionCount = 0))
        }
        val other = idOf("elsewhere")

        withChannelListInFlight {
            (1L..600L).forEach { sync.onEvent("message:new", json(serverMessage(it).copy(channelId = other))) }
            sync.onEvent("message:new", json(serverMessage(10)))
        }

        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aMessageAboveAHoleCatchesUpTheMissedOnes() = runSyncTest { sync ->
        sync.onState(ConnectionState.CONNECTED)
        loaded(2)
        api.server += (3L..5L).map { serverMessage(it) }

        // 3 and 4 were lost on the way: 5 shows the hole.
        sync.onEvent("message:new", json(api.server.last()))
        runCurrent()

        assertEquals(listOf("m1", "m2", "m3", "m4", "m5"), bodies())
    }

    @Test
    fun editsAndDeletesReplaceTheStoredCopyButNeverGoBack() = runSyncTest { sync ->
        loaded(2)
        val edited = serverMessage(2).copy(body = "m2 edited", version = 2, editedAt = OffsetDateTime.parse("2026-12-02T10:00:00Z"))
        sync.onEvent("message:updated", json(edited))
        assertEquals(listOf("m1", "m2 edited"), bodies())

        // A late copy of version 1 does not undo the edit.
        sync.onEvent("message:updated", json(serverMessage(2)))
        assertEquals(listOf("m1", "m2 edited"), bodies())

        val deleted = edited.copy(body = "", version = 3, deletedAt = OffsetDateTime.parse("2026-12-03T10:00:00Z"))
        sync.onEvent("message:deleted", json(deleted))
        assertTrue(messages.observe(channel).first().last().deleted)

        // Nor does a copy from before the delete bring the message back.
        sync.onEvent("message:updated", json(edited.copy(version = 3)))
        assertTrue(messages.observe(channel).first().last().deleted)
    }

    /** UL-608: what it quotes is an extra; the message itself is not lost for it. */
    @Test
    fun aMessageWhoseOriginalCannotBeReadIsKept() = runSyncTest { sync ->
        loaded(1)
        val event = json(serverMessage(2)).jsonObject
        val broken = event.getValue("message").jsonObject + ("forwarded" to buildJsonObject { put("messageId", "no id") })
        sync.onEvent("message:new", buildJsonObject { put("message", JsonObject(broken)) })
        runCurrent()
        assertEquals(listOf("m1", "m2"), bodies())
    }

    /** Nor does the stored card go: what a message forwards never changes. */
    @Test
    fun anEditWhoseOriginalCannotBeReadKeepsTheStoredCard() = runSyncTest { sync ->
        loaded(1)
        val copy = serverMessage(2).copy(forwarded = MessagesList200ResponseMessagesInnerForwarded("first", CHANNEL, serverMessage(1).createdAt, serverMessage(1).id))
        sync.onEvent("message:new", json(copy))
        val edited = json(copy.copy(body = "edited", version = 2)).jsonObject.getValue("message").jsonObject
        sync.onEvent("message:updated", buildJsonObject { put("message", JsonObject(edited + ("forwarded" to buildJsonObject { put("messageId", "no id") }))) })
        runCurrent()
        assertEquals("edited" to "first", messages.observe(channel).first().last().let { it.body to it.forwarded()?.body })
        sync.onEvent("message:deleted", json(copy.copy(body = "", version = 3, deletedAt = copy.createdAt, forwarded = null)))
        runCurrent()
        assertNull(messages.observe(channel).first().last().forwardedJson)
    }

    @Test
    fun theSendersOwnLiveCopyAndPostAnswerAreOneRow() = runSyncTest { sync ->
        loaded(1)
        messages.send(channel, "mine")
        val local = messages.observe(channel).first().last()
        val confirmed = serverMessage(2, author = ME, body = "mine", clientMsgId = java.util.UUID.fromString(local.clientMsgId))

        sync.onEvent("message:new", json(confirmed))

        assertEquals(listOf("m1", "mine"), bodies())
        assertEquals(listOf(1L, 2L), messages.observe(channel).first().map { it.seq })
    }

    @Test
    fun aRemovedChannelLeavesTheDevice() = runSyncTest { sync ->
        loaded(2)
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general")) }
        conversations.refresh("team")

        sync.onEvent(
            "channel:removed",
            buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(channel)); add(JsonPrimitive(idOf("general").toString())) }) },
        )

        assertTrue(bodies().isEmpty())
        assertTrue(messageDao.history.value.isEmpty())
        assertTrue(conversations.observe("team").first().isEmpty())
    }

    @Test
    fun aChangedChannelListIsReadAgainForTheShownWorkspaceOnly() = runSyncTest { sync ->
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general"), channel("new")) }

        sync.onEvent("channel:changed", buildJsonObject { put("workspaceSlug", "other"); put("channelId", "x") })
        assertTrue(conversations.observe("other").first().isEmpty())

        sync.onEvent("direct-messages:changed", buildJsonObject { put("workspaceSlug", "team"); put("channelId", "x") })
        runCurrent()
        assertEquals(listOf("general", "new"), conversations.observe("team").first().map { it.name })
    }

    @Test
    fun aReconnectCatchesUpWhatWasMissedWhileAway() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(3)
        api.server += (4L..5L).map { serverMessage(it) }

        sync.onConnected()

        assertEquals(listOf("m1", "m2", "m3", "m4", "m5"), bodies())
    }

    @Test
    fun missingMoreThanAPageResetsToTheNewestPage() = runSyncTest { sync ->
        workspaces.refresh()
        loaded(3)
        api.server += (4L..10L).map { serverMessage(it) }

        sync.onConnected()

        // 4..6 then hasMore: the feed jumps to the newest page instead of paging forward.
        assertEquals(listOf("m8", "m9", "m10"), bodies())
        assertTrue(messages.observeHasMoreBefore(channel).first())
    }

    @Test
    fun aReplayThatFailsIsTriedAgainAndListReadsGoOn() = runSyncTest { sync ->
        workspaces.refresh()
        runCurrent()
        sync.onEvent(
            "read:updated",
            buildJsonObject { put("channelId", channel); put("lastReadSeq", "10"); put("unreadCount", 0); put("mentionCount", 0) },
        )
        val reads = countingLists(lastReadSeq = "9", unreadCount = 1)
        // Both readers fail: the one that sees the new rows and the one that reads the list.
        var failures = 2
        conversationDao.beforeApplyRead = { if (failures-- > 0) throw IOException("disk full") }
        val changed = buildJsonObject { put("workspaceSlug", "team"); put("channelId", channel) }

        sync.onEvent("channel:changed", changed)
        runCurrent()
        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
        advanceTimeBy(60_000)
        assertEquals(ChannelUnread(10, 0, 0), conversations.observeUnread(channel).first())

        val before = reads()
        sync.onEvent("channel:changed", changed)
        runCurrent()
        assertEquals(before + 1, reads())
    }

    @Test
    fun anOlderListDoesNotPayForOneThatFailedAfterIt() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        runCurrent()
        val answer = channelsApi.channels
        val older = CompletableDeferred<Unit>()
        channelsApi.channels = { key -> answer(key).also { older.await() } }
        sync.onEvent("channel:changed", buildJsonObject { put("workspaceSlug", "team"); put("channelId", channel) })
        runCurrent()

        channelsApi.channels = { key -> answer(key); throw IOException("timeout") }
        sync.onConnected()
        channelsApi.channels = { key -> answer(key).map { it.copy(unreadCount = 20) } }
        older.complete(Unit)
        advanceTimeBy(60_000)

        assertEquals(3, reads())
        assertEquals(ChannelUnread(9, 20, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun theListOfOneWorkspaceDoesNotPayForAnotherOnes() = runSyncTest { sync ->
        listed()
        runCurrent()
        val team = CompletableDeferred<Unit>()
        val elsewhere = idOf("elsewhere")
        var down = true
        var otherReads = 0
        workspaceApi.projects = { slug -> listOf(project(if (slug == "team") "CORE" else "WEB")) }
        channelsApi.channels = { key ->
            if (key == "CORE") {
                team.await()
                listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "9"))
            } else {
                otherReads++
                if (down) throw IOException("timeout")
                listOf(channel("elsewhere").copy(id = elsewhere, lastReadSeq = "5", unreadCount = 4))
            }
        }
        sync.onEvent("channel:changed", buildJsonObject { put("workspaceSlug", "team"); put("channelId", channel) })
        runCurrent()
        workspaces.switchTo("other")
        sync.onConnected()
        assertEquals(1, otherReads)

        down = false
        team.complete(Unit)
        advanceTimeBy(60_000)

        assertEquals(2, otherReads)
        assertEquals(ChannelUnread(5, 4, 0), conversations.observeUnread(elsewhere.toString()).first())
    }

    @Test
    fun aRoomFailureDoesNotEndTheSettling() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 3)
        runCurrent()
        var asked = 0
        var broken = true
        conversationDao.beforeRows = { if (broken) { asked++; throw IllegalStateException("disk full") } }
        sync.onEvent("message:new", json(serverMessage(15)))
        advanceTimeBy(600_000)
        assertEquals(0, reads())
        assertTrue("asked $asked times", asked in 5..20)

        broken = false
        advanceTimeBy(RealtimeSync.LONGEST_SETTLE_PAUSE_MS + 1)
        assertEquals(1, reads())
        assertEquals(ChannelUnread(9, 3, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aProfileThatCouldNotBeReadIsReadAgain() = runSyncTest { sync ->
        val me = users.user.value
        users.user.value = null
        listed()
        var failures = 2
        sync.onEvent("message:new", json(serverMessage(10)))
        users.onRead = { if (failures-- > 0) throw IllegalStateException("disk full") }
        runCurrent()
        advanceTimeBy(60_000)
        users.user.value = me
        runCurrent()

        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aReloadGoesOnAfterRoomFailedAroundIt() = runSyncTest { sync ->
        val me = users.user.value
        users.user.value = null
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        runCurrent()
        sync.onEvent("message:new", json(serverMessage(10)))
        val changed = buildJsonObject { put("workspaceSlug", "team"); put("channelId", channel) }
        var failures = 1
        users.onRead = { if (failures-- > 0) throw IllegalStateException("disk full") }
        sync.onEvent("channel:changed", changed)
        runCurrent()
        assertEquals(1, reads())
        advanceTimeBy(60_000)
        assertEquals("the reload is done again, once", 2, reads())

        users.user.value = me
        sync.onEvent("channel:changed", changed)
        runCurrent()
        assertEquals(3, reads())
    }

    @Test
    fun aListOwedByAWorkspaceIsReadWhenTheReaderComesBackToIt() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        runCurrent()
        val answer = channelsApi.channels
        channelsApi.channels = { key -> answer(key); throw IOException("timeout") }
        sync.onConnected()
        assertEquals(1, reads())
        workspaceApi.projects = { slug -> if (slug == "team") listOf(project("CORE")) else emptyList() }
        workspaces.switchTo("other")
        channelsApi.channels = { key -> answer(key).map { it.copy(unreadCount = 20) } }
        advanceTimeBy(600_000)
        assertEquals("another workspace is open", 1, reads())

        workspaces.switchTo("team")
        advanceTimeBy(RealtimeSync.LONGEST_SETTLE_PAUSE_MS)
        assertEquals(2, reads())
        assertEquals(ChannelUnread(9, 20, 0), conversations.observeUnread(channel).first())

        // Nothing is owed any more.
        workspaces.switchTo("other")
        advanceTimeBy(600_000)
        workspaces.switchTo("team")
        advanceTimeBy(600_000)
        assertEquals(2, reads())
    }

    /** Whatever feed is open, or none: the check of a row ends with the connection it was made on (UL-833). */
    @Test
    fun aDropMakesEveryStoredRowDoubtful() = runSyncTest { sync ->
        sync.onState(ConnectionState.CONNECTED)
        loaded(2)
        assertEquals(null, messages.unverifiedAt(channel, listOf(1, 2)))

        sync.onState(ConnectionState.RECONNECTING)
        assertEquals("nothing can be checked", null, messages.unverifiedAt(channel, listOf(1, 2)))
        // The catch-up reads on, but only what was missed after the run.
        sync.onState(ConnectionState.SYNCING)
        sync.onConnected()
        sync.onState(ConnectionState.CONNECTED)

        assertEquals(1L, messages.unverifiedAt(channel, listOf(1, 2)))
    }

    /** The counts come first: when they fail, the feed does not hear of the event at all. */
    @Test
    fun anEventLostBeforeTheFeedMakesItsChannelDoubtful() = runSyncTest { sync ->
        sync.onState(ConnectionState.CONNECTED)
        api.seed(3)
        for (event in listOf("message:new", "message:deleted")) {
            messages.refreshLatest(channel)
            assertEquals(null, messages.unverifiedAt(channel, listOf(1, 2, 3)))
            conversationDao.beforeChannelRows = { throw IOException("disk") }
            val message = if (event == "message:new") serverMessage(4) else api.server.last().copy(body = "", version = 2, deletedAt = OffsetDateTime.now())

            assertTrue(event, runCatching { sync.onEvent(event, json(message)) }.isFailure)

            conversationDao.beforeChannelRows = {}
            assertEquals(event, 1L, messages.unverifiedAt(channel, listOf(1, 2, 3)))
        }
    }

    private val listChanged = buildJsonObject { put("workspaceSlug", "team"); put("channelId", channel) }

    /** What [app.mobile.realtime.RealtimeClient] does with a connect. */
    private suspend fun connect(sync: RealtimeSync) {
        sync.onState(ConnectionState.SYNCING)
        runCatching { sync.onConnected() }
        sync.onState(ConnectionState.CONNECTED)
    }

    /** Without a network, in the background, or with a server that does not answer. */
    private val lost = listOf(ConnectionState.OFFLINE, ConnectionState.RECONNECTING, ConnectionState.CONNECTING)

    @Test
    fun withoutAConnectionTheListIsNotReadAndTheNextConnectReadsItOnce() {
        for (state in lost) runSyncTest { sync ->
            conversations.onSignOut()
            val reads = countingLists(lastReadSeq = "9", unreadCount = 3)
            runCurrent()
            sync.onEvent("message:new", json(serverMessage(15)))
            sync.onState(state)

            advanceTimeBy(3_600_000)
            assertEquals("$state", 0, reads())

            connect(sync)
            assertEquals("$state: at once", 1, reads())
            assertEquals(ChannelUnread(9, 3, 0), conversations.observeUnread(channel).first())
            advanceTimeBy(3_600_000)
            assertEquals("$state: that read was for the waiting request too", 1, reads())
        }
    }

    /** Before the first connection too: a push can start the app in the background. */
    @Test
    fun beforeTheFirstConnectionTheListIsNotRead() = runTest {
        val job = SupervisorJob()
        RealtimeSync(messages, conversations, workspaces, tokens.signIns, CoroutineScope(job + StandardTestDispatcher(testScheduler)))
        val reads = countingLists(lastReadSeq = "9", unreadCount = 3)
        runCurrent()

        conversations.doubtCount(channel)
        advanceTimeBy(3_600_000)

        assertEquals(0, reads())
        job.cancel()
    }

    @Test
    fun aReadThatFailsWithTheConnectionWaitsForTheNextOne() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        runCurrent()
        val answer = channelsApi.channels
        val release = CompletableDeferred<Unit>()
        channelsApi.channels = { key -> answer(key); release.await(); throw IOException("network lost") }
        sync.onEvent("channel:changed", listChanged)
        runCurrent()
        assertEquals(1, reads())

        sync.onState(ConnectionState.OFFLINE)
        release.complete(Unit)
        advanceTimeBy(3_600_000)
        assertEquals(1, reads())

        channelsApi.channels = { key -> answer(key).map { it.copy(unreadCount = 20) } }
        connect(sync)
        advanceTimeBy(3_600_000)
        assertEquals(2, reads())
        assertEquals(ChannelUnread(9, 20, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun severalShortConnectionsReadTheListOnceEach() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 3)
        runCurrent()
        val answer = channelsApi.channels
        channelsApi.channels = { key -> answer(key); CompletableDeferred<Unit>().await(); emptyList() }
        sync.onState(ConnectionState.RECONNECTING)
        conversations.doubtCount(channel)

        // Each is lost while its own list read is out.
        repeat(3) {
            advanceTimeBy(600_000)
            sync.onState(ConnectionState.SYNCING)
            val connected = launch { sync.onConnected() }
            advanceTimeBy(10_000)
            connected.cancel()
            runCurrent()
            sync.onState(ConnectionState.RECONNECTING)
        }
        assertEquals(3, reads())

        channelsApi.channels = answer
        connect(sync)
        advanceTimeBy(3_600_000)
        assertEquals(4, reads())
        assertTrue(!conversations.needsSettling("team"))
    }

    @Test
    fun aChangeHeardBeforeTheConnectReadsTheListWaitsForThatRead() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        runCurrent()
        sync.onState(ConnectionState.RECONNECTING)
        sync.onState(ConnectionState.SYNCING)
        sync.onEvent("channel:changed", listChanged)
        runCurrent()
        assertEquals(0, reads())

        sync.onConnected()
        sync.onState(ConnectionState.CONNECTED)
        advanceTimeBy(600_000)
        assertEquals(1, reads())
    }

    /** The feeds of a slow connect may take long: a new channel does not wait for them. */
    @Test
    fun aChangeHeardWhileTheConnectReadsTheFeedsIsReadAtOnce() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        loaded(2)
        runCurrent()
        sync.onState(ConnectionState.SYNCING)
        api.beforeList = { _, _, _ -> CompletableDeferred<Unit>().await() }
        val connected = launch { sync.onConnected() }
        runCurrent()
        assertEquals(1, reads())
        assertTrue(connected.isActive)

        sync.onEvent("channel:changed", listChanged)
        runCurrent()

        assertEquals(2, reads())
        connected.cancel()
    }

    @Test
    fun aFailureToResumeSendingStopsNeitherTheListNorTheFeeds() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        loaded(2)
        runCurrent()
        api.server += serverMessage(3)
        var failures = 1
        users.onRead = { if (failures-- > 0) throw IllegalStateException("disk full") }

        assertTrue(runCatching { sync.onConnected() }.isFailure)

        assertTrue("it did fail", failures <= 0)
        assertEquals(1, reads())
        assertEquals(listOf("m1", "m2", "m3"), bodies())
    }

    @Test
    fun aConnectCancelledWhileItResumesSendingGoesNoFurther() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        runCurrent()
        users.onRead = { throw CancellationException("the connection was lost") }

        assertTrue(runCatching { sync.onConnected() }.exceptionOrNull() is CancellationException)

        assertEquals(0, reads())
    }

    @Test
    fun aConnectThatCannotTellTheWorkspaceReadsTheFeedsAndTheListLater() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        loaded(2)
        runCurrent()
        api.server += serverMessage(3)
        sync.onState(ConnectionState.RECONNECTING)
        var broken = true
        onWorkspaces = { if (broken) throw IllegalStateException("disk full") }

        connect(sync)
        assertEquals(listOf("m1", "m2", "m3"), bodies())
        assertEquals(0, reads())

        broken = false
        advanceTimeBy(60_000)
        assertEquals(1, reads())
    }

    @Test
    fun aFailedFeedDoesNotKeepAWaitingReadFromTheCounts() = runSyncTest { sync ->
        workspaces.refresh()
        runCurrent()
        sync.onEvent("read:updated", readElsewhere(10, unread = 0))
        var failures = 1
        conversationDao.beforeApplyRead = { if (failures-- > 0) throw IOException("disk full") }
        listed(unreadCount = 1)
        runCurrent()
        loaded(2)
        api.listFailure = { IOException("timeout") }
        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())

        assertTrue(runCatching { sync.onConnected() }.isFailure)

        assertEquals(ChannelUnread(10, 0, 0), conversations.observeUnread(channel).first())
    }

    /** The row is on the device, but this process has not met the channel: its first event reads Room. */
    private suspend fun countingListsAfterARestart(lastReadSeq: String, unreadCount: Int, mentionCount: Int): () -> Int {
        listed()
        val rows = conversationDao.rows.value
        conversations.onSignOut()
        conversationDao.rows.value = rows
        val answer = channelsApi.channels
        var reads = 0
        channelsApi.channels = { key ->
            reads++
            answer(key).map { it.copy(lastReadSeq = lastReadSeq, unreadCount = unreadCount, mentionCount = mentionCount) }
        }
        return { reads }
    }

    @Test
    fun anEventThatRoomCouldNotTakeIsMadeUpForByTheList() {
        val events = listOf(
            Triple("read:updated", readElsewhere(12, unread = 0), ChannelUnread(12, 0, 0)),
            Triple("mention:new", mention(10), ChannelUnread(9, 1, 1)),
            Triple("message:new", json(serverMessage(10)), ChannelUnread(9, 1, 0)),
        )
        for ((name, event, truth) in events) runSyncTest { sync ->
            conversations.onSignOut()
            val reads = countingListsAfterARestart("${truth.lastReadSeq}", truth.unreadCount, truth.mentionCount)
            runCurrent()
            conversationDao.beforeChannelRows = { throw IOException("disk full") }

            assertTrue(name, runCatching { sync.onEvent(name, event) }.isFailure)
            conversationDao.beforeChannelRows = {}
            assertEquals(ChannelUnread(9, 0, 0), conversations.observeUnread(channel).first())
            advanceTimeBy(RealtimeSync.FIRST_SETTLE_PAUSE_MS + 1)

            assertEquals(name, 1, reads())
            assertEquals(name, truth, conversations.observeUnread(channel).first())
            advanceTimeBy(600_000)
            assertEquals(name, 1, reads())
        }
    }

    @Test
    fun anEventThatWaitsForTheEndOfItsAccountLeavesTheNextOneNoDoubt() {
        for ((name, event) in listOf("mention:new" to mention(10), "read:updated" to readElsewhere(10, unread = 0), "message:updated" to json(serverMessage(10)))) {
            runSyncTest { sync ->
                val ending = CompletableDeferred<Unit>()
                conversationDao.beforeClear = { ending.await() }
                val signOut = launch {
                    tokens.signIns.change {
                        conversations.onSignOut()
                        sync.onSignOut()
                        tokens.save(null)
                        tokens.save(Tokens("next", "next"))
                    }
                }
                runCurrent()
                val late = async { runCatching { sync.onEvent(name, event) } }
                runCurrent()
                ending.complete(Unit)
                signOut.join()

                assertTrue(name, late.await().exceptionOrNull() is SignInChangedException)
                // The next account has the same channel.
                conversationDao.rows.value = listOf(row())
                assertTrue(name, !conversations.needsSettling("team"))
            }
        }
    }

    private fun row() = ConversationEntity(
        workspaceSlug = "team", id = channel, kind = ConversationKind.CHANNEL, name = "general", isPrivate = false, active = true,
        projectKey = "CORE", projectName = "Core", position = 0, lastReadSeq = 9, unreadCount = 0, mentionCount = 0,
    )

    @Test
    fun editsAndDeletesReadTheListOnceAfterAPause() {
        for (event in listOf("message:updated", "message:deleted")) runSyncTest { sync ->
            conversations.onSignOut()
            val reads = countingLists(lastReadSeq = "9", unreadCount = 1, mentionCount = 1)
            runCurrent()
            val answer = channelsApi.channels
            channelsApi.channels = { key -> answer(key).map { it.copy(mentionCount = 0) } }

            repeat(5) { sync.onEvent(event, json(serverMessage(10))) }
            runCurrent()
            assertEquals(event, 0, reads())
            advanceTimeBy(RealtimeSync.FIRST_SETTLE_PAUSE_MS + 1)

            assertEquals(event, 1, reads())
            assertEquals(event, ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
            advanceTimeBy(600_000)
            assertEquals(event, 1, reads())
        }
    }

    @Test
    fun editsWithoutEndNeitherStormTheServerNorPostponeTheReload() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 1)
        runCurrent()

        for (i in 0 until 600) {
            sync.onEvent("message:updated", json(serverMessage(2)))
            advanceTimeBy(1_000)
            if (i == 3) assertEquals(1, reads())
        }

        assertTrue("reads ${reads()}", reads() in 5..20)
    }

    @Test
    fun anEditThisAppCannotReadStillReloadsTheList() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 1)
        runCurrent()

        assertTrue(runCatching { sync.onEvent("message:updated", buildJsonObject { put("message", buildJsonObject { put("channelId", channel) }) }) }.isFailure)
        advanceTimeBy(60_000)

        assertEquals(1, reads())
    }

    /** The answer may be from before the edit. */
    @Test
    fun anEditWhileTheFirstListIsOnItsWayReadsItAgain() = runSyncTest { sync ->
        workspaces.refresh()
        workspaceApi.projects = { listOf(project("CORE")) }
        var mentions = 1
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "9", unreadCount = 1, mentionCount = mentions)) }

        withChannelListInFlight { sync.onEvent("message:updated", json(serverMessage(10))) }
        assertEquals(ChannelUnread(9, 1, 1), conversations.observeUnread(channel).first())
        mentions = 0
        advanceTimeBy(60_000)

        assertEquals(ChannelUnread(9, 1, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun aWaitingReadIsAppliedWithoutTheProfile() = runSyncTest { sync ->
        users.user.value = null
        workspaces.refresh()
        runCurrent()
        sync.onEvent("read:updated", readElsewhere(11, unread = 1))
        sync.onEvent("message:new", json(serverMessage(12)))

        listed(lastReadSeq = "9", unreadCount = 3)
        runCurrent()

        assertEquals(ChannelUnread(11, 1, 0), conversations.observeUnread(channel).first())
    }

    /** The other way round 11 lies above an unknown 10, and the pointer stays behind it. */
    @Test
    fun aWaitingReadGoesBeforeTheWaitingMessagesOfItsChannel() = runSyncTest { sync ->
        val me = users.user.value
        users.user.value = null
        workspaces.refresh()
        runCurrent()
        sync.onEvent("read:updated", readElsewhere(10, unread = 0))
        sync.onEvent("message:new", json(serverMessage(11, author = ME)))
        val reads = countingLists(lastReadSeq = "9", unreadCount = 1)
        // Both are applied with the profile: the row and it come in one moment.
        users.user.value = me
        runCurrent()

        assertEquals(ChannelUnread(11, 0, 0), conversations.observeUnread(channel).first())
        advanceTimeBy(600_000)
        assertEquals("nothing is in doubt", 0, reads())
    }

    @Test
    fun aWaitingReadThatFailedOnceStillGoesBeforeTheMessages() = runSyncTest { sync ->
        val me = users.user.value
        users.user.value = null
        workspaces.refresh()
        runCurrent()
        sync.onEvent("read:updated", readElsewhere(10, unread = 0))
        sync.onEvent("message:new", json(serverMessage(11, author = ME)))
        listed(unreadCount = 1)
        var failures = 1
        conversationDao.beforeApplyRead = { if (failures-- > 0) throw IOException("disk full") }

        users.user.value = me
        runCurrent()

        assertTrue("it did fail", failures <= 0)
        assertEquals(ChannelUnread(11, 0, 0), conversations.observeUnread(channel).first())
    }

    @Test
    fun waitingMessagesCountOnlyAboveTheWaitingRead() = runSyncTest { sync ->
        val me = users.user.value
        users.user.value = null
        workspaces.refresh()
        runCurrent()
        sync.onEvent("mention:new", mention(10))
        sync.onEvent("read:updated", buildJsonObject { put("channelId", channel); put("lastReadSeq", "11"); put("unreadCount", 0); put("mentionCount", 0) })
        sync.onEvent("mention:new", mention(12))

        listed(lastReadSeq = "9", unreadCount = 2, mentionCount = 1)
        runCurrent()
        assertEquals(ChannelUnread(11, 0, 0), conversations.observeUnread(channel).first())
        users.user.value = me
        runCurrent()

        assertEquals(ChannelUnread(11, 1, 1), conversations.observeUnread(channel).first())
    }

    /** A reload that has begun and is still finding out which workspace is open, until the result is completed. */
    private suspend fun TestScope.reloadInItsLookup(sync: RealtimeSync): CompletableDeferred<Unit> {
        val release = CompletableDeferred<Unit>()
        // Not the lookup of the event itself.
        var lookups = 0
        onWorkspaces = { if (++lookups == 2) release.await() }
        sync.onEvent("channel:changed", listChanged)
        runCurrent()
        assertEquals(2, lookups)
        return release
    }

    @Test
    fun aConnectionLostDuringTheLookupOfAReloadLeavesItToTheNextOne() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        runCurrent()
        val lookup = reloadInItsLookup(sync)

        sync.onState(ConnectionState.OFFLINE)
        lookup.complete(Unit)
        advanceTimeBy(3_600_000)
        assertEquals(0, reads())

        // Not asked for again by anybody.
        sync.onState(ConnectionState.CONNECTED)
        advanceTimeBy(3_600_000)
        assertEquals("the request is not lost, and is read once", 1, reads())
    }

    @Test
    fun aReloadWhoseLookupOutlastsTheNextConnectIsNotReadTwice() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        runCurrent()
        val lookup = reloadInItsLookup(sync)

        sync.onState(ConnectionState.OFFLINE)
        connect(sync)
        assertEquals(1, reads())
        lookup.complete(Unit)
        advanceTimeBy(3_600_000)
        assertEquals("the connect read it", 1, reads())

        sync.onEvent("channel:changed", listChanged)
        runCurrent()
        assertEquals("a later request is another one", 2, reads())
    }

    @Test
    fun aRequestWithoutAWorkspaceEnds() = runSyncTest { sync ->
        sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(channel)) }) })
        runCurrent()

        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        runCurrent()
        assertEquals(0, reads())
    }

    @Test
    fun aRequestOfAnEndedSignInEnds() = runSyncTest { sync ->
        val reads = countingLists(lastReadSeq = "9", unreadCount = 0)
        runCurrent()
        conversations.doubtCount(channel)
        tokens.save(null)
        advanceTimeBy(RealtimeSync.FIRST_SETTLE_PAUSE_MS + 1)

        tokens.save(Tokens("next", "next"))
        runCurrent()
        assertEquals(0, reads())
    }

    /** With the row missing, the read and the own message after it wait together. */
    @Test
    fun anOwnMessageWaitsForAReadThatWaitsForItsRow() {
        for (profileLate in listOf(true, false)) runSyncTest { sync ->
            val me = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
            conversations.onSignOut()
            workspaces.refresh()
            users.user.value = if (profileLate) null else me
            runCurrent()
            sync.onEvent("read:updated", readElsewhere(10, unread = 0))
            sync.onEvent("message:new", json(serverMessage(11, author = ME)))
            users.user.value = me
            runCurrent()

            listed(lastReadSeq = "9", unreadCount = 1)
            runCurrent()

            assertEquals("late $profileLate", ChannelUnread(11, 0, 0), conversations.observeUnread(channel).first())
            // It does not come a second time.
            sync.onEvent("message:new", json(serverMessage(12)))
            assertEquals(ChannelUnread(11, 1, 0), conversations.observeUnread(channel).first())
        }
    }

    @Test
    fun aReadThatCannotBeStoredHoldsUpNoOtherChannel() = runSyncTest { sync ->
        val me = users.user.value
        users.user.value = null
        val others = listOf("read", "written").map(::idOf)
        workspaces.refresh()
        runCurrent()
        sync.onEvent("read:updated", readElsewhere(10, unread = 0))
        sync.onEvent("read:updated", buildJsonObject { put("channelId", others[0].toString()); put("lastReadSeq", "5"); put("unreadCount", 0) })
        sync.onEvent("message:new", json(serverMessage(1).copy(channelId = others[1])))
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = {
            listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "9", unreadCount = 1), channel("read"), channel("written"))
        }
        conversationDao.beforeApplyRead = { throw IOException("disk full") }
        conversations.refresh("team")
        runCurrent()

        // From now on only the first write of a pass fails, which is the read of the first channel.
        var writes = 0
        conversationDao.beforeApplyRead = { if (writes++ == 0) throw IOException("disk full") }
        sync.onConnected()
        assertEquals(5L, conversations.observeUnread(others[0].toString()).first()?.lastReadSeq)
        conversationDao.beforeApplyRead = { throw IOException("disk full") }
        runCurrent()
        writes = 0
        conversationDao.beforeApplyRead = { if (writes++ == 0) throw IOException("disk full") }
        users.user.value = me
        runCurrent()

        assertEquals(1, conversations.observeUnread(others[1].toString()).first()?.unreadCount)
        advanceTimeBy(60_000)
        assertEquals("tried again", 10L, conversations.observeUnread(channel).first()?.lastReadSeq)
    }

    /** UL-631: what reaches the pages of projects and the right to create one. */
    @Test
    fun eventsAndAConnectReadTheProjectPagesAgain() = runTest {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + StandardTestDispatcher(testScheduler))
        try {
            val world = ProjectWorld(scope, tokens)
            val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, tasks = world.tasks, projectPages = world.pages, newProjects = world.new)
            workspaces.refresh()
            sync.onState(ConnectionState.CONNECTED)
            world.pages.show(world.core)
            runCurrent()
            suspend fun asked(act: suspend () -> Unit): Set<String> {
                world.calls.clear()
                act()
                runCurrent()
                return world.calls.toSet() - "list"
            }
            suspend fun event(name: String, slug: String = "team", key: String? = "core") = asked {
                sync.onEvent(name, buildJsonObject { put("workspaceSlug", slug); key?.let { put("projectKey", it) } })
            }
            assertEquals(setOf("read"), event("project:changed"))
            assertEquals(setOf("read"), event("project:added"))
            assertEquals("another project", emptySet<String>(), event("project:changed", key = "WEB"))
            assertEquals("without a key", emptySet<String>(), event("project:changed", key = null))
            assertEquals("another workspace", emptySet<String>(), event("project:changed", slug = "other"))
            assertEquals(setOf("read", "right"), event("workspace:changed", key = null))
            assertEquals(emptySet<String>(), event("workspace:changed", slug = "other", key = null))
            assertEquals(setOf("read", "right"), asked { sync.onState(ConnectionState.SYNCING) })
            world.server[0].isReadable = false
            event("project:removed")
            assertNull(world.page.details)
        } finally {
            job.cancel()
        }
    }
}
