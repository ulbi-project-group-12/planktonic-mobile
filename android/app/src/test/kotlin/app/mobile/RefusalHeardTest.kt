package app.mobile

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.MessagesApi
import app.mobile.api.apis.PinsApi
import app.mobile.api.apis.ReactionsApi
import app.mobile.api.apis.ReadStateApi
import app.mobile.api.apis.SavedMessagesApi
import app.mobile.api.apis.ThreadsApi
import app.mobile.api.models.ChannelCreateGroupConversationRequest
import app.mobile.api.models.ChannelCreateInviteRequest
import app.mobile.api.models.ChannelListMembers200Response
import app.mobile.api.models.ChannelMarkReadRequest
import app.mobile.api.models.ChannelOpenDirectMessage200Response
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesList200ResponseMessagesInnerTasksInner
import app.mobile.api.models.MessagesUpdateRequest
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAsk
import app.mobile.chats.ChannelClosure
import app.mobile.chats.ChannelMembers
import app.mobile.chats.ConversationRepository
import app.mobile.chats.CreateGroupResult
import app.mobile.chats.DrainResult
import app.mobile.chats.GroupMembership
import app.mobile.chats.LeaveResult
import app.mobile.chats.MessageRepository
import app.mobile.chats.NewGroups
import app.mobile.chats.OpenThread
import app.mobile.chats.PendingRemovals
import app.mobile.chats.PinRepository
import app.mobile.chats.ReactionRepository
import app.mobile.chats.SavedRepository
import app.mobile.chats.ThreadChange
import app.mobile.chats.ThreadFailure
import app.mobile.chats.ThreadRepository
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.data.Clock
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.LostChannels
import app.mobile.realtime.RealtimeSync
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import java.io.IOException
import java.util.UUID
import kotlin.random.Random

/** A refusal of the channel counts from when it is heard, whoever asked (UL-1077): the real repositories and the real decider, over fakes. */
@OptIn(ExperimentalCoroutinesApi::class)
class RefusalHeardTest {
    private class World(val test: TestScope, val scope: CoroutineScope, seed: Int) {
        val channel = "$CHANNEL"
        val root = "${idOf("message:1")}"

        /** What each kind of request ends with, decided when it goes out. */
        val fails = mutableMapOf<String, () -> Throwable>()

        /** Holds the next answer of a kind, which the server has given already. */
        val gates = mutableMapOf<String, CompletableDeferred<Unit>>()
        val asked = mutableListOf<String>()

        /** The `clientMsgId` of each request to send. */
        val sentKeys = mutableListOf<String>()
        private val limit = RequestLimit()

        /** How long each answer is on its way. */
        var latency: () -> Long = { 0 }

        /** Told of each request and its end, for a model. */
        var onAsk: (String) -> Any? = { null }
        var onAnswer: (String, Any?, Throwable?) -> Unit = { _, _, _ -> }

        /** As the client is about to write the request. */
        var beforeSend: suspend () -> Unit = {}

        private suspend fun <T> serve(name: String, answer: suspend () -> T): T {
            asked += name
            limit.count(name)
            val token = onAsk(name)
            val failure = fails[name]?.invoke()
            val result = if (failure == null) runCatching { answer() } else Result.failure(failure)
            gates.remove(name)?.await()
            latency().takeIf { it > 0 }?.let { kotlinx.coroutines.delay(it) }
            onAnswer(name, token, result.exceptionOrNull())
            return result.getOrThrow()
        }

        val tokens = signedInStore()
        val api = FakeMessagesApi(pageSize = 10).apply { seed(4); server += serverMessage(5, author = ME) }
        val pinsApi = FakePinsApi(api).apply { set(1, on = true) }
        val savedApi = FakeSavedApi(api.server).apply { set(2, on = true) }
        val threadsApi = FakeThreadsApi(api).apply { put(serverReply(1)) }
        val reactionsApi = FakeReactionsApi(api)
        val channelsApi = FakeChannelsApi().apply {
            members = { listOf("Ada") }
            byId = { channelDetails(id = it) }
            channels = { serve("list") { listOf(channel("general").copy(id = CHANNEL)) } }
            leave = { serve("leave") {} }
        }
        val readApi = FakeReadStateApi()
        val messagesWire = object : MessagesApi by api {
            override suspend fun messagesList(channelId: UUID, afterSeq: String?, beforeSeq: String?, aroundSeq: String?, aroundMessageId: UUID?, limit: String?) =
                serve(if (limit == "1" && aroundMessageId == null) "question" else "page") { api.messagesList(channelId, afterSeq, beforeSeq, aroundSeq, aroundMessageId, limit) }

            override suspend fun messagesCreate(channelId: UUID, messagesCreateRequest: MessagesCreateRequest) = beforeSend().let {
                sentKeys += "${messagesCreateRequest.clientMsgId}"
                serve("send") { api.messagesCreate(channelId, messagesCreateRequest) }
            }

            override suspend fun messagesUpdate(channelId: UUID, messageId: UUID, messagesUpdateRequest: MessagesUpdateRequest) =
                serve("edit") { api.messagesUpdate(channelId, messageId, messagesUpdateRequest) }

            override suspend fun messagesDelete(channelId: UUID, messageId: UUID) = serve("delete") { api.messagesDelete(channelId, messageId) }
        }
        val pinsWire = object : PinsApi by pinsApi {
            override suspend fun pinsList(channelId: UUID) = serve("pins") { pinsApi.pinsList(channelId) }

            override suspend fun pinsPin(channelId: UUID, messageId: UUID) = serve("pin") { pinsApi.pinsPin(channelId, messageId) }
        }
        val savedWire = object : SavedMessagesApi by savedApi {
            override suspend fun savedMessageListInChannel(channelId: UUID) = serve("saved") { savedApi.savedMessageListInChannel(channelId) }

            override suspend fun savedMessageSave(channelId: UUID, messageId: UUID) = serve("save") { savedApi.savedMessageSave(channelId, messageId) }
        }
        val threadsWire = object : ThreadsApi by threadsApi {
            override suspend fun threadsList(channelId: UUID, messageId: UUID, afterThreadSeq: String?, limit: String?) =
                serve("thread") { threadsApi.threadsList(channelId, messageId, afterThreadSeq, limit) }
        }
        val reactionsWire = object : ReactionsApi by reactionsApi {
            override suspend fun reactionsAdd(channelId: UUID, messageId: UUID, emoji: String) = serve("reaction") { reactionsApi.reactionsAdd(channelId, messageId, emoji) }
        }
        val channelsWire = object : ChannelsApi by channelsApi {
            override suspend fun channelGetById(slug: String, channelId: UUID) = serve("rights") { channelsApi.channelGetById(slug, channelId) }

            override suspend fun channelListMembers(slug: String, channelId: UUID, includeBlocked: ChannelsApi.IncludeBlockedChannelListMembers?) =
                serve("members") { channelsApi.channelListMembers(slug, channelId, includeBlocked) }

            override suspend fun channelListInvites(slug: String, channelId: UUID) = serve("invitations") { channelsApi.channelListInvites(slug, channelId) }

            override suspend fun channelCreateInvite(slug: String, channelId: UUID, channelCreateInviteRequest: ChannelCreateInviteRequest) =
                serve("invite") { channelsApi.channelCreateInvite(slug, channelId, channelCreateInviteRequest) }

            override suspend fun channelCreateGroupConversation(slug: String, channelCreateGroupConversationRequest: ChannelCreateGroupConversationRequest) =
                serve("made") { ChannelOpenDirectMessage200Response(CHANNEL) }
        }

        /** That of "About" and of a leave. */
        val aboutWire = object : ChannelsApi by channelsWire {
            override suspend fun channelGetById(slug: String, channelId: UUID) = serve("participants") { channelsApi.channelGetById(slug, channelId) }
        }
        val readWire = object : ReadStateApi by readApi {
            override suspend fun channelMarkRead(channelId: UUID, channelMarkReadRequest: ChannelMarkReadRequest) = serve("mark") { readApi.channelMarkRead(channelId, channelMarkReadRequest) }
        }
        val workspaceApi = FakeWorkspaceApi().apply {
            list = { listOf(workspace("team"), workspace("other")) }
            projects = { listOf(project("CORE")) }
        }
        val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
        val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
        val conversationDao = FakeConversationDao()

        /** After a message was looked up by its key, as each pass does before it sends it. */
        var afterLookUp: suspend () -> Unit = {}
        val dao: FakeMessageDao = object : FakeMessageDao(conversationDao) {
            override suspend fun find(authorId: String, clientMsgId: String) = super.find(authorId, clientMsgId).also { afterLookUp() }
        }
        val scheduler = FakeSendScheduler()
        val removals = PendingRemovals()
        val messages = MessageRepository(dao, SessionApi(messagesWire), SessionApi(workspaceApi), users, scheduler, clock(test), tokens.signIns, pendingRemovals = removals)
        val closed = messages.closedChannels
        val conversations = ConversationRepository(conversationDao, SessionApi(channelsWire), SessionApi(workspaceApi), users, SessionApi(readWire), tokens.signIns, closed = closed)
        val pins = PinRepository(messages, conversations, SessionApi(pinsWire), tokens.signIns, scope)
        val saved = SavedRepository(messages, conversations, SessionApi(savedWire), tokens.signIns, scope)
        val threads = ThreadRepository(messages, conversations, SessionApi(threadsWire), tokens.signIns, scope)
        val reactions = ReactionRepository(messages, conversations, SessionApi(reactionsWire), tokens.signIns, scope)
        val members = ChannelMembers(SessionApi(channelsWire), tokens.signIns, AppConfiguration.Ready(AppEnvironment.PROD, "https://app.example.com"), closed)
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, random = Random(seed), removals = removals, pins = pins, saved = saved, threads = threads)
        val membership = GroupMembership(SessionApi(aboutWire), SessionApi(aboutWire), sync, messages, tokens.signIns, StandardTestDispatcher(test.testScheduler))
        val groups = NewGroups(SessionApi(channelsWire), tokens.signIns, closed = closed)
        var thread: OpenThread? = null

        /** A conversation that the server has already: it answers with this channel. */
        suspend fun make() {
            val sent = conversations.asking()
            val made = groups.create("team", listOf("$BOB"), UUID.randomUUID()) as CreateGroupResult.Created
            conversations.addCreated("team", made.channelId, ConversationKind.GROUP, "Bob", asked = sent, isFound = true)
        }

        val isClosed get() = channel in closed
        fun count(name: String) = asked.count { it == name }
        fun now() = test.runCurrent()
        fun later(millis: Long) {
            test.advanceTimeBy(millis)
            now()
        }

        fun begin(block: suspend () -> Unit) {
            scope.launch { runCatching { block() } }
            now()
        }

        /** Holds the next answer of [name] until it is opened. */
        fun hold(name: String) = CompletableDeferred<Unit>().also { gates[name] = it }

        fun release(gate: CompletableDeferred<Unit>) {
            gate.complete(Unit)
            now()
        }

        suspend fun connect() {
            sync.onState(ConnectionState.CONNECTING)
            sync.onState(ConnectionState.SYNCING)
            runCatching { sync.onConnected() }
            sync.onState(ConnectionState.CONNECTED)
            now()
        }

        suspend fun reconnect() {
            sync.onState(ConnectionState.RECONNECTING)
            now()
            connect()
        }

        /** The feed, its pins, its saves and a thread on screen. */
        suspend fun show() {
            conversationDao.rows.value = listOf(ConversationEntity("team", channel, ConversationKind.CHANNEL, "general", false, true, null, null, 0, null, null, null, false))
            workspaces.refresh()
            conversations.refresh("team")
            connect()
            messages.refreshLatest(channel)
            pins.open(channel)
            saved.open(channel)
            thread = threads.open(channel, root)
            later(1_000)
        }

        /** Everything of the channel shows. */
        fun assertShown(why: String) {
            assertFalse(why, isClosed)
            assertNotNull(why, pins.state.value?.pins)
            assertNotNull(why, saved.marks.value[channel]?.get("${idOf("message:2")}"))
            assertNotNull(why, thread?.state?.value?.root)
        }

        fun assertHidden(why: String) {
            assertTrue(why, isClosed)
            assertNull(why, pins.state.value?.pins)
            assertNull(why, saved.marks.value[channel]?.get("${idOf("message:2")}"))
            assertNull(why, thread?.state?.value?.root)
        }
    }

    /** [run] asks; [kind] is the request that is refused, and [isWrite] one that closes only with "no such channel". */
    private class Asker(val name: String, val kind: String = name, val isWrite: Boolean = false, val run: suspend World.() -> Unit)

    private val askers = listOf(
        Asker("page") { messages.refreshLatest(channel) },
        Asker("older page", "page") { messages.readWindowAround(channel, 2, 3) },
        Asker("mark") { conversations.markRead(channel, 4, tokens.signIns.current!!) },
        Asker("pins") { pins.reload(channel) },
        Asker("saved") { saved.connected() },
        Asker("rights") { conversations.moderates("team", channel) },
        Asker("names", "members") { conversations.mentionable("team", channel) },
        Asker("members") { members.read("team", channel, isPrivate = true) },
        Asker("participants") { membership.participants("team", channel) },
        Asker("thread") { threads.noteMissed(root) },
        Asker("pin") { pins.pin(channel, "${idOf("message:2")}") },
        Asker("save") { saved.set(channel, "${idOf("message:3")}", on = true, fromList = false) },
        Asker("reaction") { reactions.toggle(channel, "${idOf("message:2")}", 2, emptyList(), "👍") },
        Asker("send", isWrite = true) { messages.send(channel, "mine"); messages.drain(channel) },
        Asker("edit", isWrite = true) { messages.edit("$ME", "${api.server.first { it.authorId == ME }.clientMsgId}", "new") },
        Asker("delete", isWrite = true) { messages.delete("$ME", "${api.server.first { it.authorId == ME }.clientMsgId}") },
        Asker("invite", isWrite = true) { members.invite("team", channel, "$BOB") },
        Asker("an earlier group", "rights") { groups.find("team", channel) },
    )

    private fun world(isShown: Boolean = true, seed: Int = 0, test: suspend World.() -> Unit) = runTest {
        val job = SupervisorJob()
        val world = World(this, CoroutineScope(job + StandardTestDispatcher(testScheduler)), seed)
        try {
            if (isShown) {
                world.show()
                world.assertShown("at the start")
            }
            world.test()
        } finally {
            world.fails.clear()
            world.gates.values.forEach { it.complete(Unit) }
            job.cancel()
        }
    }

    private fun each(test: suspend World.(Asker) -> Unit) = askers.forEach { asker ->
        try {
            world { test(asker) }
        } catch (error: Throwable) {
            throw AssertionError("${asker.name}: ${error.message}", error)
        }
    }

    // Whoever asks.

    @Test
    fun anyRefusalClosesAtOnceAndOneReadOpens() = each { asker ->
        fails[asker.kind] = ::noChannel
        val question = hold("question")
        val questions = count("question")
        begin { asker.run(this) }
        assertHidden("closed before any answer of the question")
        assertEquals("one question", questions + 1, count("question"))
        fails.clear()
        release(question)
        later(1_000)
        assertShown("the question was let in")
        later(60_000)
        assertEquals("and no other", questions + 1, count("question"))
    }

    /** Without a clear answer nothing opens, nothing is asked for beside the question, and nothing written is lost. */
    @Test
    fun anyRefusalStaysUntilTheQuestionIsAnswered() {
        val troubles = listOf({ httpError(503) }, { IOException("offline") }, { httpError(429, """{"retryAfterSeconds":20}""") })
        for (trouble in troubles) each { asker ->
            messages.send(channel, "waits")
            fails[asker.kind] = ::noChannel
            fails["question"] = trouble
            begin { asker.run(this) }
            fails -= asker.kind
            asked.clear()
            later(9_000)
            assertHidden("nobody knows yet")
            assertEquals("nothing beside the question", emptyList<String>(), asked - "question")
            fails.clear()
            later(40_000)
            assertShown("the server answers again")
            // UL-1079. A send met the message that waits first, and had it refused: that is its answer.
            assertEquals("nothing waits in an open channel", 0, dao.messages.value.count { it.status == MessageStatus.PENDING })
            assertTrue(dao.messages.value.any { it.body == "waits" })
        }
    }

    /** What is about one message, one right, the account, or what the channel is in. */
    @Test
    fun aRefusalOfSomethingElseClosesNothing() = each { asker ->
        val codes = listOf("message.not_found", "pin.forbidden", "auth.required", "platform.blocked", "workspace.not_found", "project.not_found") + if (asker.isWrite) listOf("channel.forbidden") else emptyList()
        for (code in codes) for (status in listOf(403, 404)) {
            fails[asker.kind] = { httpError(status, """{"code":"$code"}""") }
            begin { asker.run(this) }
            assertFalse("$status $code", isClosed)
        }
        // Of a proxy or a deploy: no word on anything.
        for (status in listOf(403, 404)) {
            fails[asker.kind] = { bareError(status) }
            begin { asker.run(this) }
            assertFalse("$status without a code", isClosed)
        }
    }

    /** UL-1122. What names the message elsewhere, such as a notification, goes by this. */
    @Test
    fun whoeverHearsThatAMessageIsGoneTellsIt() {
        val own: World.() -> String = { "${api.server.first { it.authorId == ME }.id}" }
        val about = mapOf<String, World.() -> String>(
            "thread" to { root }, "pin" to { "${idOf("message:2")}" }, "save" to { "${idOf("message:3")}" }, "reaction" to { "${idOf("message:2")}" }, "edit" to own, "delete" to own,
        )
        for (asker in askers.filter { it.name in about }) world {
            val id = about.getValue(asker.name)()
            for (failure in listOf(httpError(403, """{"code":"message.not_found"}"""), bareError(404), httpError(404, """{"code":"pin.forbidden"}"""))) {
                fails[asker.kind] = { failure }
                begin { asker.run(this) }
                assertEquals("${asker.name}: $failure", 0, messages.plaques.missingAt(id))
            }
            fails[asker.kind] = { httpError(404, """{"code":"message.not_found"}""") }
            val before = messages.plaques.asking()
            begin { asker.run(this) }
            assertTrue(asker.name, messages.plaques.missingAt(id) > before)
            assertTrue("asked for since", messages.plaques.asking() > messages.plaques.missingAt(id))
        }
    }

    // Whatever overlaps.

    /** Asked before, answered after a page that was asked for later and let in. */
    @Test
    fun aRefusalOlderThanAPageThatLandedCloses() = each { asker ->
        fails[asker.kind] = ::noChannel
        val late = hold(asker.kind)
        begin { asker.run(this) }
        fails.clear()
        if (asker.kind != "page") {
            messages.refreshLatest(channel)
            now()
            assertFalse(isClosed)
        }
        val question = hold("question")
        release(late)
        assertHidden("heard last")
        release(question)
        later(1_000)
        assertShown("one read later")
    }

    /** A page that was out when the refusal was heard: its rows are not proof, and it is not asked for twice. */
    @Test
    fun aPageThatIsOutWhenTheRefusalIsHeardOpensNothing() = each { asker ->
        if (asker.kind == "page") return@each
        val page = hold("page")
        begin { messages.refreshLatest(channel) }
        fails[asker.kind] = ::noChannel
        val question = hold("question")
        begin { asker.run(this) }
        val pages = count("page")
        release(page)
        assertHidden("asked for before")
        assertEquals("neither cancelled nor repeated", pages, count("page"))
        fails.clear()
        release(question)
        later(1_000)
        assertShown("the question was asked after it")
    }

    /** Refused again while the question is out: one more question, not a loop. */
    @Test
    fun aRefusalDuringTheQuestionAsksOnceMore() = each { asker ->
        // Not asked for while the channel is closed: its request has to be out before.
        fails[asker.kind] = ::noChannel
        val late = hold(asker.kind)
        begin { asker.run(this) }
        val questions = count("question")
        val question = hold("question")
        messages.noteRefused(channel, ChannelAsk.Press)
        now()
        release(late)
        fails.clear()
        assertEquals(questions + 1, count("question"))
        val second = hold("question")
        release(question)
        assertHidden("asked for before the second refusal")
        assertEquals("at once", questions + 2, count("question"))
        release(second)
        later(1_000)
        assertShown("the second one was let in")
        later(60_000)
        assertEquals(questions + 2, count("question"))
    }

    /** The question met trouble and waits longer and longer; the reader's own read opened the channel meanwhile. */
    @Test
    fun aLateRefusalDoesNotWaitForAnOldPause() = world {
        fails["page"] = ::noChannel
        fails["question"] = { httpError(503) }
        begin { messages.refreshLatest(channel) }
        later(200_000)
        fails.clear()
        begin { messages.refreshLatest(channel) }
        assertFalse(isClosed)
        messages.noteRefused(channel, ChannelAsk.PINS)
        assertTrue(isClosed)
        later(1_000)
        assertFalse("asked at once", isClosed)
    }

    /** Pages that are refused again and again while the question is let in: the pauses grow. */
    @Test
    fun aChannelThatAnswersBothWaysIsAskedWithPauses() = world {
        fails["page"] = ::noChannel
        begin { messages.refreshLatest(channel) }
        repeat(600) {
            if (!isClosed) begin { messages.refreshLatest(channel) }
            later(1_000)
        }
        assertTrue("${count("question")} questions", count("question") <= 12)
    }

    // Who is told late.

    @Test
    fun aRefusalOfAnotherSignInClosesNothing() = each { asker ->
        fails[asker.kind] = ::noChannel
        val late = hold(asker.kind)
        begin { asker.run(this) }
        tokens.signIns.change {
            sync.onSignOut(); pins.onSignOut(); saved.onSignOut(); threads.onSignOut(); reactions.onSignOut(); conversations.onSignOut(); messages.onSignOut()
            tokens.save(Tokens("next", "next"))
        }
        fails.clear()
        release(late)
        later(1_000)
        assertFalse(isClosed)
    }

    @Test
    fun aRefusalIsHeardAfterItsScreenIsGone() = world {
        for (kind in listOf("pins", "saved", "thread")) {
            fails[kind] = ::noChannel
            val late = hold(kind)
            when (kind) {
                "pins" -> { pins.reload(channel); now(); pins.close(channel); pins.open("${idOf("other")}") }
                "saved" -> { saved.connected(); now(); saved.close(channel); saved.openWorkspace("other") }
                else -> { threads.noteMissed(root); now(); threads.close(thread!!) }
            }
            fails.clear()
            val question = hold("question")
            release(late)
            assertTrue(kind, isClosed)
            release(question)
            assertFalse(kind, isClosed)
        }
    }

    /** Heard while the group is being left: the leave's own doing, unless it fails. */
    @Test
    fun aRefusalDuringALeaveIsToldIfTheUserStays() {
        for (isLeft in listOf(true, false)) world {
            fails["participants"] = ::noChannel
            val late = hold("participants")
            begin { membership.participants("team", channel) }
            val leave = hold("leave")
            if (!isLeft) fails["leave"] = { httpError(503) }
            begin { membership.leave("team", channel) }
            release(late)
            assertFalse("held", isClosed)
            // The leave asks for the channel itself after an unclear answer.
            fails["participants"] = { httpError(503) }
            release(leave)
            if (isLeft) {
                assertTrue("removed, not refused", channel !in closed.refused)
            } else {
                later(1_000)
                assertTrue("told", count("question") > 0)
                assertShown("and one read has opened it")
            }
        }
    }

    /** The way back from the disk's thread throws in a leave that was cancelled: all of its end runs all the same. */
    @Test
    fun aCancelledLeaveTellsItsRefusalAndIsOver() = world {
        fails["participants"] = ::noChannel
        val leave = hold("leave")
        val job = scope.launch { membership.leave("team", channel) }
        now()
        begin { membership.participants("team", channel) }
        assertFalse("held", isClosed)
        val question = hold("question")
        job.cancel()
        now()
        assertTrue("told", isClosed)
        release(question)
        later(1_000)
        assertFalse(isClosed)
        begin { membership.participants("team", channel) }
        later(1_000)
        assertEquals("a later one is told by itself", 2, count("question"))
        release(leave)
    }

    /** Heard while the leave is out, when nobody may ask about the channel: its end does, however it ends. */
    @Test
    fun aChannelRefusedDuringALeaveThatFailsIsAskedAbout() {
        for (isCancelled in listOf(false, true)) each { asker ->
            fails[asker.kind] = ::noChannel
            val late = hold(asker.kind)
            begin { asker.run(this) }
            fails.clear()
            fails["leave"] = { httpError(403, """{"code":"channel.leave_forbidden"}""") }
            val answer = hold("leave")
            val leave = scope.launch { membership.leave("team", channel) }
            now()
            release(late)
            later(5_000)
            if (isCancelled) leave.cancel()
            release(answer)
            later(1_000)
            assertShown("cancelled: $isCancelled")
        }
    }

    /** The leave has no clear answer, and the look for the user finds the channel refused: it does not say that they are out. */
    @Test
    fun aRefusedLookDuringALeaveIsTold() {
        for (code in listOf("channel.forbidden", "access.forbidden", null)) world {
            fails["leave"] = { httpError(503) }
            fails["participants"] = { httpError(403, code?.let { """{"code":"$it"}""" }.orEmpty()) }
            hold("question")
            var result: LeaveResult? = null
            begin { result = membership.leave("team", channel) }
            assertEquals("the user may be in", LeaveResult.FAILED, result)
            assertEquals("$code", code != null, isClosed)
        }
    }

    /** One that no list has, but messages of it are here. Room answers when nobody waits for the read any more. */
    @Test
    fun aRefusalIsHeardAlthoughItsReaderIsGone() {
        for ((isLockTaken, isSameUser) in listOf(false to true, true to true, true to false)) world {
            conversationDao.rows.value = emptyList()
            fails["page"] = ::noChannel
            hold("question")
            val room = CompletableDeferred<Unit>()
            dao.afterFind = { room.await() }
            begin { messages.retry("$ME", "nothing") }
            // Taken by the time the refusal is written down, and by the next sign-in in one case.
            if (isLockTaken) scope.launch { tokens.signIns.change { room.await(); if (!isSameUser) tokens.save(Tokens("next", "next")) } }
            val job = scope.launch { runCatching { messages.readById(channel, root, isListed = false) } }
            now()
            job.cancel()
            now()
            assertFalse("nobody knows yet", isClosed)
            room.complete(Unit)
            dao.afterFind = {}
            now()
            assertEquals(isSameUser, isClosed)
        }
    }

    // Before any list has the channel.

    /** Opened from a push; the pages meet trouble, and then a list lands that is older than the refusal. */
    @Test
    fun anOlderListShowsNothingOfARefusedChannel() = world(isShown = false) {
        workspaces.refresh()
        val list = hold("list")
        begin { conversations.refresh("team") }
        scope.launch { reconnect0() }
        now()
        pins.open(channel)
        saved.open(channel)
        thread = threads.open(channel, root)
        fails["question"] = { httpError(503) }
        fails["page"] = ::noChannel
        begin { messages.refreshLatest(channel) }
        assertHidden("refused")
        fails["page"] = { httpError(503) }
        release(list)
        later(5_000)
        assertTrue("listed", conversationDao.rows.value.any { it.id == channel })
        assertHidden("the list is no read")
        assertEquals(ChannelClosure.REFUSED, closedNow())
    }

    /** Whoever asks for a channel that is none of those here: the older list makes it one. A later list is news of its own. */
    @Test
    fun aRefusalOfAnUnlistedChannelMeetsAnOlderList() {
        val asks = listOf<suspend World.() -> Unit>({ groups.find("team", channel) }, { messages.readById(channel, root, isListed = false) })
        for (ask in asks) for (isOlder in listOf(true, false)) world(isShown = false) {
            workspaces.refresh()
            for (kind in listOf("page", "rights")) fails[kind] = ::noChannel
            val list = hold("list")
            if (isOlder) begin { conversations.refresh("team") }
            begin { ask() }
            assertFalse("nothing of it is here", isClosed)
            if (!isOlder) begin { conversations.refresh("team") }
            hold("question")
            release(list)
            assertTrue(conversationDao.rows.value.any { it.id == channel })
            assertEquals("older: $isOlder", isOlder, isClosed)
        }
    }

    /** The list is being stored while the refusal looks for the channel. */
    @Test
    fun aRefusalDuringTheStoringOfAListCloses() {
        val asks = listOf<suspend World.() -> Unit>({ groups.find("team", channel) }, { messages.readById(channel, root, isListed = false) })
        for (ask in asks) world(isShown = false) {
            workspaces.refresh()
            for (kind in listOf("page", "rights")) fails[kind] = ::noChannel
            val room = CompletableDeferred<Unit>()
            conversationDao.beforeReplace = { room.await() }
            begin { conversations.refresh("team") }
            begin { ask() }
            val question = hold("question")
            room.complete(Unit)
            now()
            assertTrue(conversationDao.rows.value.any { it.id == channel })
            assertTrue("closed", isClosed)
            assertEquals("and asked about", 1, count("question"))
            fails.clear()
            release(question)
            assertFalse(isClosed)
        }
    }

    /** A page asked for after the refusal is newer than it, whatever an older list says. One that was out by then is not. */
    @Test
    fun anOlderListDoesNotOutweighALaterPage() {
        for (isLater in listOf(true, false)) world(isShown = false) {
            workspaces.refresh()
            val list = hold("list")
            begin { conversations.refresh("team") }
            val page = hold("page")
            if (!isLater) begin { messages.refreshLatest(channel) }
            hold("question")
            fails["rights"] = ::noChannel
            begin { groups.find("team", channel) }
            if (isLater) begin { messages.refreshLatest(channel) }
            release(page)
            assertEquals("the page, later: $isLater", !isLater, isClosed)
            release(list)
            assertEquals("the list, later: $isLater", !isLater, isClosed)
            assertTrue(conversationDao.rows.value.any { it.id == channel })
        }
    }

    /** So is a message read by its id. */
    @Test
    fun anOlderListDoesNotOutweighALaterMessage() {
        for (isLater in listOf(true, false)) world(isShown = false) {
            workspaces.refresh()
            val list = hold("list")
            begin { conversations.refresh("team") }
            hold("question")
            fails["rights"] = ::noChannel
            begin { groups.find("team", channel) }
            if (isLater) messages.readById(channel, root, isListed = false)
            release(list)
            assertTrue(conversationDao.rows.value.any { it.id == channel })
            assertEquals("later: $isLater", !isLater, isClosed)
        }
    }

    /** The later page is still out when the older list brings the channel: it opens it, with its tasks, and the question is not needed for that. */
    @Test
    fun aRefusalThatWaitedForAListIsAsOldAsItWasHeard() {
        val bringers = mapOf<String, suspend World.() -> Unit>("list" to { conversations.refresh("team") }, "made" to { make() })
        for ((kind, bring) in bringers) world(isShown = false) {
            api.server[1] = api.server[1].copy(tasks = listOf(MessagesList200ResponseMessagesInnerTasksInner("CORE-1", "CORE", "TODO", "v1")))
            workspaces.refresh()
            val answer = hold(kind)
            begin { bring() }
            hold("question")
            fails["rights"] = ::noChannel
            begin { groups.find("team", channel) }
            val page = hold("page")
            begin { messages.refreshLatest(channel) }
            release(answer)
            assertTrue(kind, isClosed)
            release(page)
            assertFalse(kind, isClosed)
            val row = dao.messages.value.first { it.seq == 2L }
            assertEquals(kind, listOf("CORE-1"), messages.plaques.shown(row).map { it.key })
        }
    }

    /** The answer to a request that made or found a conversation is a list of one. */
    @Test
    fun aRefusalIsNewerThanAnOlderCreation() {
        for (isLater in listOf(true, false)) world(isShown = false) {
            workspaces.refresh()
            val made = hold("made")
            hold("question")
            if (!isLater) begin { make() }
            fails["rights"] = ::noChannel
            begin { groups.find("team", channel) }
            if (isLater) begin { make() }
            release(made)
            assertTrue(conversationDao.rows.value.any { it.id == channel })
            assertEquals("later: $isLater", !isLater, isClosed)
            assertEquals("later: $isLater", if (isLater) 0 else 1, count("question"))
        }
    }

    /** Messages around one that was opened are on a screen, but not in Room, and no list has the channel. */
    @Test
    fun aRefusalClosesWhatOnlyAScreenHas() = world(isShown = false) {
        workspaces.refresh()
        messages.readWindowAround(channel, 2, 3)
        assertTrue(dao.messages.value.isEmpty())
        fails["rights"] = ::noChannel
        hold("question")
        begin { groups.find("team", channel) }
        assertTrue(isClosed)
    }

    /** The removal is the newer news: an older list is no reason to ask about the channel. */
    @Test
    fun aRemovalEndsARefusalThatWaitsForAList() = world(isShown = false) {
        workspaces.refresh()
        val list = hold("list")
        begin { conversations.refresh("team") }
        fails["rights"] = ::noChannel
        begin { groups.find("team", channel) }
        begin { sync.onEvent("channel:removed", buildJsonObject { put("channelIds", JsonArray(listOf(JsonPrimitive(channel)))) }) }
        release(list)
        assertTrue(conversationDao.rows.value.isEmpty())
        assertTrue(closed.closings.value.isEmpty())
        assertEquals(0, count("question"))
    }

    /** Nobody knows then whether something of the channel is here. */
    @Test
    fun aRefusalClosesWhenRoomCannotTell() = world(isShown = false) {
        workspaces.refresh()
        conversations.refresh("team")
        fails["rights"] = ::noChannel
        hold("question")
        dao.beforeWorkspaceOf = { throw IOException("disk") }
        begin { groups.find("team", channel) }
        dao.beforeWorkspaceOf = {}
        assertTrue(isClosed)
    }

    /** The sign-in ends while the question is out, and the next one hears a refusal of the same channel before that is over. */
    @Test
    fun aQuestionOfAnEndedSignInHoldsNoOtherBack() = world {
        val old = hold("question")
        messages.noteRefused(channel, ChannelAsk.PINS)
        now()
        tokens.signIns.change {
            sync.onSignOut()
            messages.onSignOut()
            tokens.save(Tokens("next", "next"))
        }
        connect()
        messages.noteRefused(channel, ChannelAsk.PINS)
        now()
        release(old)
        later(1_000)
        assertFalse(isClosed)
    }

    private suspend fun World.closedNow() = closed.observe(channel, flowOf(false)).first()

    // What waits to be sent.

    /** Refused because the channel was closed, which it is no more when that is heard: those behind it wait all the same. */
    @Test
    fun aMessageHeldBackByAClosedChannelHoldsTheLaterOnes() = world {
        messages.send(channel, "one")
        messages.send(channel, "two")
        val question = hold("question")
        beforeSend = {
            messages.noteRefused(channel, ChannelAsk.PINS)
            try {
                askedNow().ensureMayLeave()
            } finally {
                messages.reactions.take(channel, emptyList(), messages.reactions.nextMoment())
            }
        }
        assertEquals("the worker comes again", DrainResult.Retry, messages.drain(channel))
        beforeSend = {}
        assertFalse(isClosed)
        assertEquals(0, count("send"))
        assertEquals(DrainResult.Done, messages.drain(channel))
        assertEquals(listOf("one", "two"), api.createRequests.map { it.body })
        release(question)
    }

    /** Deleted at the last moment: nobody waits for it, also in a channel that has closed. */
    @Test
    fun aMessageThatIsGoneHoldsNobody() = world {
        messages.send(channel, "one")
        messages.send(channel, "two")
        val one = dao.messages.value.single { it.body == "one" }.clientMsgId
        beforeSend = {
            beforeSend = {}
            messages.delete("$ME", one)
            askedNow().ensureMayLeave()
        }
        assertEquals(DrainResult.Done, messages.drain(channel))
        assertEquals(listOf("two"), api.createRequests.map { it.body })
    }

    /** "Send again" by the worker, with no feed there. */
    @Test
    fun aRefusedRetryIsToldWithoutAFeed() = world(isShown = false) {
        messages.send(channel, "mine")
        fails["send"] = { httpError(400) }
        messages.drain(channel)
        val mine = dao.messages.value.single { it.body == "mine" }
        assertEquals(MessageStatus.FAILED, mine.status)
        messages.retry("$ME", mine.clientMsgId)
        fails["send"] = ::noChannel
        hold("question")
        messages.drain(channel)
        assertTrue(isClosed)
        assertEquals("kept", MessageStatus.FAILED, dao.messages.value.single { it.body == "mine" }.status)
    }

    @Test
    fun aMessageWaitsForAClosedChannel() = world {
        val question = hold("question")
        messages.noteRefused(channel, ChannelAsk.PINS)
        now()
        messages.send(channel, "mine")
        assertEquals(DrainResult.Retry, messages.drain(channel))
        assertEquals("no request", 0, count("send"))
        assertEquals(MessageStatus.PENDING, dao.messages.value.single { it.body == "mine" }.status)
        release(question)
        assertEquals(DrainResult.Done, messages.drain(channel))
        assertEquals(1, count("send"))
        assertEquals(MessageStatus.SENT, dao.messages.value.single { it.body == "mine" }.status)
    }

    /** The last attempt says so, and the text stays. */
    @Test
    fun aMessageIsNotSentWhenTheChannelStaysClosed() = world {
        fails["question"] = { httpError(503) }
        messages.noteRefused(channel, ChannelAsk.Page)
        messages.send(channel, "mine")
        assertEquals(DrainResult.Done, messages.drain(channel, last = true))
        assertEquals(MessageStatus.FAILED, dao.messages.value.single { it.body == "mine" }.status)
        assertEquals(0, count("send"))
    }

    // What waited goes out when the channel opens (UL-1079).

    private fun World.stored() = dao.messages.value.filter { (it.seq ?: 6) > 5 }.associate { it.body to it.status }
    private val World.mine get() = api.server.drop(5).map { it.body }

    /** One read for the refusal of a part, held. */
    private suspend fun World.close(): CompletableDeferred<Unit> {
        val question = hold("question")
        messages.noteRefused(channel, ChannelAsk.Press)
        now()
        assertTrue(isClosed)
        return question
    }

    private suspend fun World.flap() = release(close())

    @Test
    fun whatWaitedGoesWhenTheChannelOpens() = world {
        val question = close()
        messages.send(channel, "one")
        messages.send(channel, "two")
        assertEquals(DrainResult.Retry, messages.drain(channel))
        later(9_000)
        assertEquals("not before a read is let in", 0, count("send"))
        release(question)
        assertEquals("at once, in the order written", listOf("one", "two"), mine)
        assertEquals(mapOf("one" to MessageStatus.SENT, "two" to MessageStatus.SENT), stored())
        assertEquals("the worker finds nothing", DrainResult.Done, messages.drain(channel, last = true))
        assertEquals(2, count("send"))
    }

    /** Written while the channel was closed, or left by a worker that waits for something else: no pass has met the closure. */
    @Test
    fun aMessageThatNoPassHasTriedGoesToo() = world {
        fails["send"] = { httpError(503) }
        messages.send(channel, "one")
        assertEquals(DrainResult.Retry, messages.drain(channel))
        fails.clear()
        val question = close()
        messages.send(channel, "two")
        release(question)
        assertEquals(listOf("one", "two"), mine)
    }

    /** Closed and open again before anybody has looked: the message met the closure all the same. */
    @Test
    fun anOpeningThatNobodySawCounts() = world {
        messages.send(channel, "one")
        messages.noteRefused(channel, ChannelAsk.Press)
        assertEquals(DrainResult.Retry, messages.drain(channel))
        messages.reactions.take(channel, emptyList(), messages.reactions.nextMoment())
        assertEquals(0, count("send"))
        now()
        assertEquals(listOf("one"), mine)
    }

    @Test
    fun aPageFromBeforeTheRefusalSendsNothing() = world {
        messages.send(channel, "one")
        val page = hold("page")
        begin { messages.refreshLatest(channel) }
        fails["question"] = { httpError(503) }
        messages.noteRefused(channel, ChannelAsk.Page)
        release(page)
        later(9_000)
        assertTrue(isClosed)
        assertEquals(0, count("send"))
        fails.clear()
        later(10_000)
        assertEquals("the read asked for after it", listOf("one"), mine)
    }

    /** The two meet in the same channel, whichever comes first. */
    @Test
    fun twoPassesOfAChannelAreNeverOutTogether() {
        for (isWorkerFirst in listOf(true, false)) world {
            messages.send(channel, "one")
            messages.send(channel, "two")
            val sending = hold("send")
            if (isWorkerFirst) begin { messages.drain(channel) }
            flap()
            if (!isWorkerFirst) begin { messages.drain(channel) }
            assertEquals("$isWorkerFirst", 1, count("send"))
            release(sending)
            assertEquals(listOf("one", "two"), mine)
            assertEquals("each once", 2, count("send"))
        }
    }

    /** A pass takes minutes with a slow server: any number of openings meanwhile is one more look at the queue. */
    @Test
    fun openingsDuringAPassAreOneMore() = world {
        messages.send(channel, "one")
        fails["send"] = { httpError(503) }
        val sending = hold("send")
        repeat(20) { flap() }
        assertEquals(1, count("send"))
        release(sending)
        assertEquals(2, count("send"))
        later(5_000)
        assertEquals(2, count("send"))
    }

    /** The last attempt says "not sent" of what no pass is sending: the next one waits until it has. */
    @Test
    fun theLastAttemptGivesNothingUpThatAnotherPassSends() = world {
        messages.send(channel, "one")
        fails["send"] = { httpError(503) }
        assertEquals(DrainResult.Retry, messages.drain(channel))
        val sending = hold("send")
        begin { messages.drain(channel, last = true) }
        flap()
        fails.clear()
        val lock = CompletableDeferred<Unit>()
        begin { tokens.signIns.change { lock.await() } }
        release(sending)
        assertEquals("not beside the end of the last attempt", 2, count("send"))
        release(lock)
        assertEquals(mapOf("one" to MessageStatus.FAILED), stored())
        assertEquals(2, count("send"))
    }

    /** Whatever goes wrong, the message waits for the worker as before, and goes with the key it had. */
    @Test
    fun anOpeningGivesNothingUp() {
        val troubles = listOf({ httpError(503) }, { httpError(401) }, { IOException("offline") }, { httpError(429, """{"retryAfterSeconds":60}""") })
        for (trouble in troubles) world {
            messages.send(channel, "one")
            messages.send(channel, "two")
            val scheduled = scheduler.scheduled.size
            fails["send"] = trouble
            repeat(12) {
                flap()
                later(1_000)
            }
            assertEquals(mapOf("one" to MessageStatus.PENDING, "two" to MessageStatus.PENDING), stored())
            assertTrue("${sentKeys.size}", sentKeys.size <= 12)
            assertEquals("the worker is as it was", scheduled, scheduler.scheduled.size)
            fails.clear()
            assertEquals(DrainResult.Done, messages.drain(channel))
            assertEquals(listOf("one", "two"), mine)
            assertEquals("one key for each", 2, sentKeys.toSet().size)
        }
    }

    /** The server has the message and its answer was lost. */
    @Test
    fun aMessageWithoutAClearAnswerKeepsItsKey() = world {
        messages.send(channel, "one")
        api.lostResponse = true
        // Nothing but the pass tells of it.
        fails["page"] = { httpError(503) }
        assertEquals(DrainResult.Retry, messages.drain(channel))
        flap()
        assertEquals(2, sentKeys.size)
        assertEquals(1, sentKeys.toSet().size)
        assertEquals(listOf("one"), mine)
        assertEquals(mapOf("one" to MessageStatus.SENT), stored())
    }

    /** The limit is the server's, and no opening shortens it. The worker has a pause of its own. */
    @Test
    fun anOpeningKeepsToTheLimit() {
        for ((answer, seconds) in listOf("""{"retryAfterSeconds":60}""" to 60, "" to 10)) world {
            messages.send(channel, "one")
            fails["send"] = { httpError(429, answer) }
            assertEquals(DrainResult.Retry, messages.drain(channel))
            fails.clear()
            repeat(seconds - 1) {
                flap()
                later(1_000)
            }
            assertEquals("$seconds", 1, count("send"))
            later(1_000)
            flap()
            assertEquals("$seconds", listOf("one"), mine)
        }
    }

    // Who is out sends nothing.

    /** Another read lets the user in while the leave is out. */
    @Test
    fun nothingGoesWhileALeaveIsOut() = world {
        messages.send(channel, "one")
        fails["leave"] = { httpError(503) }
        val leave = hold("leave")
        begin { membership.leave("team", channel) }
        messages.noteRefused(channel, ChannelAsk.Press)
        begin { messages.refreshLatest(channel) }
        assertFalse(isClosed)
        assertEquals(0, count("send"))
        release(leave)
        later(60_000)
        assertEquals("the worker's", DrainResult.Done, messages.drain(channel))
        assertEquals(listOf("one"), mine)
    }

    /** Where a pass can wait after it has begun with a message: Room looks the message up, or the client is about to write the request. */
    private fun World.waitIn(isLast: Boolean) = CompletableDeferred<Unit>().also { gate ->
        if (isLast) {
            beforeSend = {
                beforeSend = {}
                gate.await()
                askedNow().ensureMayLeave()
            }
        } else {
            afterLookUp = {
                afterLookUp = {}
                gate.await()
            }
        }
    }

    @Test
    fun aLeaveThatBeginsWhileAnOpeningWaitsStopsIt() {
        for (isLast in listOf(false, true)) world {
            messages.send(channel, "one")
            messages.send(channel, "two")
            val waiting = waitIn(isLast)
            flap()
            fails["leave"] = { httpError(503) }
            val leave = hold("leave")
            begin { membership.leave("team", channel) }
            release(waiting)
            assertEquals("$isLast", 0, count("send"))
            assertEquals(mapOf("one" to MessageStatus.PENDING, "two" to MessageStatus.PENDING), stored())
            release(leave)
            later(60_000)
            assertEquals("the worker's", DrainResult.Done, messages.drain(channel))
            assertEquals(listOf("one", "two"), mine)
        }
    }

    /** A reply hears of the limit meanwhile. What did not go out is told as not sent when the channel is lost then. */
    @Test
    fun aLimitThatIsHeardWhileAnOpeningWaitsStopsIt() {
        for (isLast in listOf(false, true)) for (isLost in listOf(false, true)) world {
            messages.send(channel, "one")
            messages.send(channel, "two")
            val waiting = waitIn(isLast)
            flap()
            messages.sendLimit.note(60_000, test.testScheduler.currentTime)
            release(waiting)
            assertEquals("$isLast", 0, count("send"))
            assertEquals(mapOf("one" to MessageStatus.PENDING, "two" to MessageStatus.PENDING), stored())
            if (isLost) {
                remove()
                assertEquals("$isLast", listOf("one" to false, "two" to false), messages.lostTexts.all.value.map { it.text to it.mayBeSent })
            } else {
                assertEquals("the worker's", DrainResult.Done, messages.drain(channel))
                assertEquals(listOf("one", "two"), mine)
            }
        }
    }

    /** The limit is over again when that is heard: the later messages wait all the same, or they would overtake the first. */
    @Test
    fun aMessageHeldBackByALimitHoldsTheLaterOnes() = world {
        messages.send(channel, "one")
        messages.send(channel, "two")
        beforeSend = {
            beforeSend = {}
            messages.sendLimit.note(60_000, test.testScheduler.currentTime)
            try {
                askedNow().ensureMayLeave()
            } finally {
                messages.sendLimit.clear()
            }
        }
        flap()
        assertEquals(0, count("send"))
        assertEquals(DrainResult.Done, messages.drain(channel))
        assertEquals(listOf("one", "two"), mine)
    }

    /** Neither stops the worker, whose attempts and pauses are its own. */
    @Test
    fun theWorkerGoesOnWithBoth() {
        for (isLast in listOf(false, true)) for (isLeave in listOf(false, true)) world {
            messages.send(channel, "one")
            val waiting = waitIn(isLast)
            begin { messages.drain(channel) }
            if (isLeave) {
                hold("leave")
                begin { membership.leave("team", channel) }
            } else {
                messages.sendLimit.note(60_000, test.testScheduler.currentTime)
            }
            release(waiting)
            assertEquals("$isLast $isLeave", listOf("one"), mine)
        }
    }

    private suspend fun World.remove() = sync.onEvent("channel:removed", buildJsonObject { put("channelIds", JsonArray(listOf(JsonPrimitive(channel)))) })

    /** What was there goes with the removal. What is written after it is not sent by the return. */
    @Test
    fun aReturnAfterALossSendsNothing() {
        for (isRefusedToo in listOf(false, true)) world {
            messages.send(channel, "one")
            remove()
            messages.send(channel, "two")
            if (isRefusedToo) messages.noteRefused(channel, ChannelAsk.Press)
            conversations.refresh("team")
            messages.refreshLatest(channel)
            later(60_000)
            assertFalse(isClosed)
            assertEquals(mapOf("two" to MessageStatus.PENDING), stored())
            assertEquals(0, count("send"))
        }
    }

    private suspend fun World.signOut() = tokens.signIns.change {
        sync.onSignOut()
        conversations.onSignOut()
        messages.onSignOut()
        tokens.save(null)
    }

    private fun World.signInAgain() {
        tokens.save(Tokens("next", "next"))
        tokens.noteUser("$ME")
    }

    @Test
    fun aSignOutEndsWhatWaited() {
        for (isNext in listOf(false, true)) world {
            messages.send(channel, "one")
            val question = close()
            signOut()
            if (isNext) signInAgain()
            release(question)
            now()
            if (isNext) messages.refreshLatest(channel)
            later(60_000)
            assertEquals(0, count("send"))
        }
    }

    /** Of the last sign-in: the next one has a worker of its own, and nothing was closed for it. */
    @Test
    fun anOpeningIsOfItsSignIn() = world {
        flap()
        signOut()
        signInAgain()
        messages.send(channel, "next")
        now()
        assertEquals(0, count("send"))
        flap()
        assertEquals(1, count("send"))
    }

    /** Whoever hears of an opening, on any thread, finds the channel open: a pass that does not would be the last one. */
    @Test
    fun anOpeningIsToldOnceTheChannelIsOpen() = world {
        val found = mutableListOf<Boolean>()
        val listener = scope.launch(Dispatchers.Unconfined) { closed.openings.collect { if (it.isNotEmpty()) found += isClosed } }
        flap()
        flap()
        assertEquals(listOf(false, false), found)
        listener.cancel()
    }

    /** A request that hangs is given up with its sign-in, as that of the worker: the next one does not wait for it. */
    @Test
    fun aPassEndsWithItsSignIn() = world {
        messages.send(channel, "one")
        hold("send")
        flap()
        assertEquals(1, count("send"))
        signOut()
        signInAgain()
        now()
        messages.send(channel, "next")
        begin { messages.drain(channel) }
        assertTrue(mine.toString(), "next" in mine)
    }

    /** One that waits for its turn when the sign-in ends touches nothing of the next one. */
    @Test
    fun aPassThatWaitedIsOfItsOwnSignIn() = world {
        messages.send(channel, "one")
        val sending = hold("send")
        scope.launch { messages.drain(channel) }
        now()
        scope.launch { messages.drain(channel, last = true) }
        now()
        signOut()
        signInAgain()
        // Its place is known, so its first request is the only thing that is not on the disk.
        begin { messages.refreshLatest(channel) }
        messages.send(channel, "next")
        release(sending)
        assertEquals(MessageStatus.PENDING, stored()["next"])
        assertEquals(1, count("send"))
        messages.drain(channel)
        assertEquals("still known as never sent, so without reactions", "[]", dao.messages.value.single { it.body == "next" }.reactionsJson)
    }

    /** The queue is of its channel, whichever workspace is open. */
    @Test
    fun anotherWorkspaceHoldsNothingBack() = world {
        messages.send(channel, "one")
        val question = close()
        workspaces.select("other")
        now()
        release(question)
        assertEquals(listOf("one"), mine)
        assertEquals(1, count("send"))
    }

    /**
     * The channel closes and opens, the server has trouble or loses answers, and the worker comes with its own pauses. No two requests are out
     * together, none follows an answer, the order stays, and a request without success costs a pass.
     */
    @Test
    fun inAnyOrderWhatWaitsGoesOnceAndInItsOrder() {
        var openings = 0L
        var beside = 0
        for ((seed, pauses) in seeds()) world(seed = pauses) {
            val random = Random(seed)
            val log = mutableListOf<String>()
            val wrong = mutableListOf<String>()
            val delivered = mutableSetOf<String>()
            var isOut = false
            var failed = 0
            var passes = 0
            var isWorking = false
            var chain = 0
            var worker: Job? = null
            // As WorkManager: one after the other, each with its pauses.
            suspend fun work() {
                while (chain > 0) {
                    var pause = 10_000L
                    while (true) {
                        passes++
                        isWorking = true
                        val result = messages.drain(channel)
                        isWorking = false
                        if (result == DrainResult.Done) break
                        kotlinx.coroutines.delay(pause)
                        pause *= 2
                    }
                    chain--
                }
            }
            scheduler.onSchedule = { if (chain++ == 0) worker = scope.launch { work() } }
            latency = { random.nextLong(0, 3_000) }
            onAsk = { name ->
                if (name == "send") {
                    if (isOut) wrong += "two at once"
                    if (sentKeys.last() in delivered) wrong += "again after its answer"
                    if (isWorking) beside++
                    isOut = true
                }
                sentKeys.lastOrNull()
            }
            onAnswer = { name, key, error ->
                if (name == "send") {
                    isOut = false
                    if (error == null) delivered += key as String else failed++
                }
            }
            val written = mutableListOf<String>()
            fun server(answer: (() -> Throwable)?) = listOf("send", "page", "question").forEach { if (answer == null) fails -= it else fails[it] = answer }
            repeat(60) { step ->
                when (random.nextInt(12)) {
                    0, 1, 2 -> { log += "write"; "text $step".let { written += it; messages.send(channel, it) } }
                    3, 4, 5 -> { log += "refused"; scope.launch { messages.noteRefused(channel, listOf(ChannelAsk.Press, ChannelAsk.PINS, ChannelAsk.Page).random(random)) } }
                    6 -> { log += "page"; scope.launch { runCatching { messages.refreshLatest(channel) } } }
                    7 -> { log += "503"; server { httpError(503) } }
                    8 -> { log += "limited"; fails["send"] = { httpError(429, """{"retryAfterSeconds":${random.nextInt(1, 20)}}""") } }
                    9 -> { log += "lost answer"; api.lostResponse = true }
                    else -> { log += "well"; server(null) }
                }
                later(random.nextLong(0, 2_000))
                val where = "seed $seed/$pauses step $step\n${log.joinToString("\n")}"
                assertEquals(where, emptyList<String>(), wrong)
                assertTrue(where, dao.messages.value.none { it.status == MessageStatus.FAILED })
                assertEquals(where, written.take(mine.size), mine)
            }
            // Without the worker, and with nothing in the way: the next opening takes all. A request that is cancelled has no end here.
            server(null)
            api.lostResponse = false
            while (isOut) later(100)
            worker?.cancel()
            later(1_300_000)
            flap()
            later(300_000)
            val where = "seed $seed/$pauses at the end\n${log.joinToString("\n")}"
            assertFalse(where, isClosed)
            assertEquals(where, written, mine)
            assertTrue(where, dao.messages.value.none { it.status == MessageStatus.PENDING })
            assertEquals(where, emptyList<String>(), wrong)
            val opened = closed.openings.value.values.maxOrNull() ?: 0
            assertTrue("$where\n$failed requests without success, $opened openings, $passes passes of the worker", failed <= opened + passes)
            openings += opened
        }
        assertTrue("$openings openings, $beside by the worker", System.getenv("REFUSAL_SEEDS") != null || openings > 1_000 && beside > 200)
    }

    // A part that is refused for good.

    /** Seconds in which the channel was closed, of [seconds]. */
    private suspend fun World.closedSeconds(seconds: Int, every: Int, during: suspend World.(Int) -> Unit = {}): Int {
        var closedFor = 0
        for (second in 1..seconds) {
            if (second % every == 0) scope.launch { reconnect0() }
            during(second)
            later(1_000)
            if (isClosed) closedFor++
        }
        return closedFor
    }

    private suspend fun World.reconnect0() {
        sync.onState(ConnectionState.RECONNECTING)
        sync.onState(ConnectionState.CONNECTING)
        sync.onState(ConnectionState.SYNCING)
        runCatching { sync.onConnected() }
        sync.onState(ConnectionState.CONNECTED)
    }

    @Test
    fun aPartThatIsRefusedForGoodClosesTheChannelThreeTimes() {
        for (part in listOf("pins", "saved", "thread")) for (every in listOf(5, 20, 60)) world {
            val where = "$part, a reconnect every $every s"
            latency = { 300 }
            fails[part] = ::noChannel
            val asks = count(part)
            val closedFor = closedSeconds(600, every)
            assertTrue("$where: closed for $closedFor s", closedFor <= 6)
            assertEquals(where, 3, count(part) - asks)
            assertFalse(where, isClosed)
            if (part == "thread") assertEquals("with \"Try again\"", ThreadFailure.NOT_LOADED, thread!!.state.value.failure)
            // An event about it gives one more try, a visit or "Try again" all of them.
            val tried = count(part)
            when (part) {
                "pins" -> sync.onEvent("pin:removed", buildJsonObject { put("channelId", channel); put("messageId", root) })
                "saved" -> sync.onEvent("channel:changed", buildJsonObject { put("workspaceSlug", "team"); put("channelId", channel) })
                else -> threads.apply(ThreadChange(serverReply(2), summaryOf(2)))
            }
            later(30_000)
            assertEquals("$where: an event", 1, count(part) - tried)
            when (part) {
                "pins" -> pins.reload(channel)
                "saved" -> closed.renew(channel)
                else -> thread!!.reload()
            }
            later(30_000)
            assertEquals("$where: the reader asks", 4, count(part) - tried)
            fails.clear()
            closed.retry(channel)
            if (part == "thread") thread!!.reload()
            later(30_000)
            assertShown("$where: let in again")
            // A real loss is still noticed.
            for (kind in listOf("page", "question", part)) fails[kind] = { httpError(403) }
            scope.launch { reconnect0() }
            later(20_000)
            assertHidden("$where: a real loss")
        }
    }

    /** Those that a screen asks for, again and again by itself. */
    @Test
    fun aPartOfAScreenIsGivenUpAndAskedForWithANewVisit() {
        val parts = mapOf<String, Pair<String, suspend World.() -> Unit>>(
            "names" to ("members" to { conversations.mentionable("team", channel) }),
            "rights" to ("rights" to { conversations.moderates("team", channel) }),
            "invitations" to ("invitations" to { members.read("team", channel, isPrivate = true) }),
        )
        for ((name, part) in parts) world {
            val (kind, ask) = part
            channelsApi.roster = { ChannelListMembers200Response(canInvite = true, inviteCandidates = emptyList(), members = emptyList()) }
            channelsApi.invites = { emptyList() }
            fails[kind] = ::noChannel
            suspend fun askOften() = repeat(20) { begin { ask() }; later(1_000) }
            askOften()
            assertEquals(name, 3, count(kind))
            assertFalse(name, isClosed)
            if (kind == "invitations") members.renew(channel) else closed.renew(channel)
            askOften()
            assertEquals("$name, a visit", 6, count(kind))
        }
    }

    /** Whatever wants one, and whoever presses. */
    @Test
    fun noPartIsAskedForWhileTheChannelIsClosed() = world {
        fails["question"] = { httpError(503) }
        messages.noteRefused(channel, ChannelAsk.Press)
        now()
        asked.clear()
        pins.reload(channel)
        saved.connected()
        threads.noteMissed(root)
        thread!!.reload()
        begin { conversations.mentionable("team", channel) }
        begin { conversations.moderates("team", channel) }
        later(9_000)
        assertEquals(emptyList<String>(), asked - "question")
    }

    /** An answer from before the refusal is no sign that the part can be read. */
    @Test
    fun anOlderSuccessGivesNoNewTries() = world {
        repeat(5) {
            val good = hold("members")
            begin { conversations.mentionable("team", channel) }
            fails["members"] = ::noChannel
            val question = hold("question")
            begin { conversations.mentionable("team", channel) }
            release(good)
            release(question)
            later(1_000)
            fails.clear()
        }
        val asks = count("members")
        begin { conversations.mentionable("team", channel) }
        assertEquals("given up", asks, count("members"))
    }

    /** The part was given up, and then the whole channel is lost and comes back: that may have been the part's reason. */
    @Test
    fun aPageThatIsLetInAgainGivesNewTries() = world {
        fails["pins"] = ::noChannel
        repeat(5) { begin { pins.reload(channel) }; later(1_000); if (it < 3) reconnect() }
        closedSeconds(60, every = 5)
        val asks = count("pins")
        closedSeconds(60, every = 5)
        assertEquals("given up", asks, count("pins"))
        fails.clear()
        fails["page"] = ::noChannel
        begin { messages.refreshLatest(channel) }
        fails.clear()
        // The channel was asked about a while ago.
        later(LostChannels.FIRST_PAUSE_MS + 1_000)
        assertShown("asked for again")
    }

    /** Pages were refused before, so their pause has grown: a part heard during the question waits for none of it and adds nothing to it. */
    @Test
    fun aPartThatIsRefusedHasNoPartInThePause() {
        val waits = listOf(false, true).map { isPartRefused ->
            var seconds = 0
            world {
                suspend fun refusePage() {
                    fails["page"] = ::noChannel
                    begin { messages.refreshLatest(channel) }
                    fails.clear()
                }
                repeat(3) {
                    refusePage()
                    // Until the question of the pause is out.
                    val question = if (it == 2) hold("question") else null
                    val asks = count("question")
                    repeat(100) { if (isClosed && (question == null || count("question") == asks)) later(1_000) }
                    if (question != null) {
                        assertTrue("the pause has grown", isClosed)
                        if (isPartRefused) messages.noteRefused(channel, ChannelAsk.PINS)
                        now()
                        release(question)
                        later(1_000)
                    }
                    assertFalse("round $it, a part: $isPartRefused", isClosed)
                }
                refusePage()
                while (isClosed && seconds < 1_000) {
                    later(1_000)
                    seconds++
                }
            }
            seconds
        }
        assertEquals(waits[0], waits[1])
        assertTrue("$waits", waits[0] >= 20)
    }

    /** The same when a page has opened the channel in between. */
    @Test
    fun anOlderSuccessGivesNoNewTriesAfterAReopening() = world {
        for (part in listOf("names" to "members", "participants" to "participants")) {
            val (name, kind) = part
            suspend fun ask() { if (name == "names") conversations.mentionable("team", channel) else membership.participants("team", channel) }
            repeat(3) {
                val good = hold(kind)
                begin { ask() }
                fails[kind] = ::noChannel
                begin { ask() }
                fails.clear()
                later(1_000)
                assertFalse("open again", isClosed)
                release(good)
            }
            assertFalse(name, closed.mayAsk(channel, if (name == "names") ChannelAsk.NAMES else ChannelAsk.PARTICIPANTS))
        }
    }

    /** The event comes when the third try has been refused but not counted yet, or is still out: its own try is another one. */
    @Test
    fun anEventsTryIsNotEatenByAnOlderRefusal() {
        for (isHeard in listOf(true, false)) for (events in listOf(1, 3)) world {
            val event = buildJsonObject { put("channelId", channel); put("messageId", root) }
            fails["pins"] = ::noChannel
            latency = { 100 }
            val before = count("pins")
            pins.reload(channel)
            repeat(200) { if (count("pins") < before + 3) later(10) }
            assertEquals("the third is out", before + 3, count("pins"))
            val question = hold("question")
            if (isHeard) later(150)
            assertEquals(isHeard, isClosed)
            repeat(events) { sync.onEvent("pin:removed", event) }
            later(1_000)
            release(question)
            later(30_000)
            assertEquals("heard: $isHeard, $events events", before + 4, count("pins"))
            assertFalse(isClosed)
        }
    }

    /** Pages were refused again and again and the pause is long. Another read opens the channel: a part refused after it closes for one read. */
    @Test
    fun aLongPauseEndsWithAnotherRead() = world {
        fun refusePage() {
            fails["page"] = ::noChannel
            begin { messages.refreshLatest(channel) }
            fails.clear()
        }
        repeat(4) { round ->
            refusePage()
            if (round < 3) repeat(200) { if (isClosed) later(1_000) }
        }
        later(20_000)
        assertTrue("a long one", isClosed)
        begin { messages.refreshLatest(channel) }
        assertFalse(isClosed)
        val questions = count("question")
        messages.noteRefused(channel, ChannelAsk.PINS)
        later(1_000)
        assertFalse("one read", isClosed)
        assertEquals(questions + 1, count("question"))
    }

    /** A right to manage is no refusal of the channel. */
    @Test
    fun invitationsThatMayNotBeReadCloseNothing() = world {
        channelsApi.roster = { ChannelListMembers200Response(canInvite = true, inviteCandidates = emptyList(), members = emptyList()) }
        fails["invitations"] = { httpError(403, """{"code":"channel.forbidden"}""") }
        begin { members.read("team", channel, isPrivate = true) }
        assertFalse(isClosed)
    }

    /** One that is refused for good, and a reply every ten seconds. */
    @Test
    fun aBusyThreadThatIsRefusedForGoodClosesTheChannelOncePerReply() = world {
        latency = { 300 }
        fails["thread"] = ::noChannel
        val asks = count("thread")
        var n = 1
        closedSeconds(300, every = 1_000) { if (it % 10 == 0) threads.apply(ThreadChange(serverReply(++n), summaryOf(n))) }
        assertTrue("${count("thread") - asks}", count("thread") - asks <= 3 + 30)
        assertFalse(isClosed)
    }

    /** The whole channel is refused and comes back again and again: that uses no tries up. */
    @Test
    fun aRealLossUsesNoTriesUp() = world {
        repeat(5) {
            for (kind in listOf("page", "question", "pins", "saved", "thread")) fails[kind] = { httpError(403) }
            // All of them are out when the first refusal is heard.
            val late = listOf("page", "pins", "saved", "thread").map(::hold)
            begin { pins.reload(channel) }
            begin { saved.connected() }
            begin { threads.noteMissed(root) }
            begin { messages.refreshLatest(channel) }
            for (gate in late) release(gate)
            reconnect()
            assertHidden("loss $it")
            fails.clear()
            messages.refreshLatest(channel)
            later(1_000)
            assertShown("return $it")
        }
    }

    /**
     * A page opens the channel while the question is out, and the question ends without a clear answer. What is refused later, in the
     * pause of that question or after it, is asked about.
     */
    @Test
    fun aRefusalAfterAnUnclearQuestionIsAskedAbout() {
        val troubles = listOf({ httpError(503) }, { IOException("offline") }, { httpError(429, """{"retryAfterSeconds":3}""") })
        for (trouble in troubles) for (seconds in listOf(5L, 11L, 60L)) each { asker ->
            fails["pins"] = ::noChannel
            fails["question"] = trouble
            val question = hold("question")
            begin { pins.reload(channel) }
            fails.clear()
            begin { messages.refreshLatest(channel) }
            assertFalse("a page has opened it", isClosed)
            release(question)
            later(seconds * 1_000)
            assertFalse(isClosed)
            val questions = count("question")
            fails[asker.kind] = ::noChannel
            val next = hold("question")
            begin { asker.run(this) }
            assertHidden("$seconds s later")
            fails.clear()
            // A page and the read mark go out by themselves again: they wait for the end of the pause. Any other is asked about at once.
            if (asker.kind in listOf("page", "mark") && seconds == 5L) later(5_100)
            assertEquals("$seconds s later", questions + 1, count("question"))
            release(next)
            later(1_000)
            assertShown("$seconds s later")
        }
    }

    /** A page is refused two seconds after another has opened the channel, in the pause of a question that failed: closed for what is left of it. */
    @Test
    fun aPageRefusedInAPauseWaitsForItsEnd() {
        for ((failures, seconds) in listOf(1 to 8, 2 to 18, 5 to 158, 6 to 318, 7 to 598)) for (isDuring in listOf(true, false)) world {
            fails["question"] = { httpError(503) }
            var last = hold("question")
            messages.noteRefused(channel, ChannelAsk.PINS)
            now()
            repeat(failures - 1) {
                val asked = count("question")
                val next = hold("question")
                release(last)
                repeat(700) { if (count("question") == asked) later(1_000) }
                last = next
            }
            if (isDuring) begin { messages.refreshLatest(channel) }
            release(last)
            if (!isDuring) begin { messages.refreshLatest(channel) }
            fails.clear()
            assertFalse(isClosed)
            later(2_000)
            messages.noteRefused(channel, ChannelAsk.Page)
            now()
            assertTrue(isClosed)
            var closedFor = 0
            while (isClosed && closedFor < 2_000) later(1_000).also { closedFor++ }
            assertEquals("$failures failures, opened during the last: $isDuring", seconds.toDouble(), closedFor.toDouble(), 1.0)
        }
    }

    /** The question has failed and nothing has opened the channel: another refusal is no reason to ask before the end of the pause. */
    @Test
    fun aRefusalOfAClosedChannelDoesNotEndThePause() {
        for (ask in listOf(ChannelAsk.PINS, ChannelAsk.Press, ChannelAsk.Page)) world {
            fails["question"] = { httpError(503) }
            messages.noteRefused(channel, ask)
            now()
            fails.clear()
            val questions = count("question")
            repeat(9) {
                later(1_000)
                messages.noteRefused(channel, ask)
                now()
                assertEquals("$ask, $it", questions, count("question"))
            }
            later(1_100)
            assertEquals("$ask", questions + 1, count("question"))
            assertFalse(isClosed)
        }
    }

    /** A page has opened the channel, a part is refused, and the question ends with trouble, all while the account's lock is taken. */
    @Test
    fun aRefusalWhileTheEndOfAQuestionWaitsIsNotLost() = world {
        fails["question"] = { httpError(503) }
        val question = hold("question")
        messages.noteRefused(channel, ChannelAsk.PINS)
        begin { messages.refreshLatest(channel) }
        assertFalse(isClosed)
        val lock = CompletableDeferred<Unit>()
        begin { tokens.signIns.change { lock.await() } }
        begin { messages.noteRefused(channel, ChannelAsk.PINS) }
        release(question)
        begin { messages.noteRefused(channel, ChannelAsk.SAVED) }
        fails.clear()
        // What the opening made the feed read is no part of this.
        fails["page"] = { httpError(503) }
        val questions = count("question")
        val next = hold("question")
        release(lock)
        assertTrue(isClosed)
        assertEquals("a page had opened it, so at once", questions + 1, count("question"))
        release(next)
        assertFalse(isClosed)
    }

    // In any order.

    /**
     * Seeds, each with the seed of the pauses that the app itself draws: the same two give the same run each time. REFUSAL_SEEDS: how
     * many, or one with so many different pauses, "1123x500".
     */
    private fun seeds(vararg known: Pair<Int, Int>): List<Pair<Int, Int>> {
        val wanted = System.getenv("REFUSAL_SEEDS") ?: "200"
        if ('x' in wanted) return wanted.split('x').let { (seed, times) -> (1..times.toInt()).map { seed.toInt() to it } }
        return known.toList() + (1..wanted.toInt()).map { it to it }
    }

    /**
     * The server lets the user in and out, everybody asks, and answers take their time. The model knows only when the newest refusal was
     * heard and when each good page that was heard had been asked for.
     */
    @Test
    fun inAnyOrderOnlyAReadAskedForAfterTheLastRefusalShows() {
        var closings = 0
        for ((seed, pauses) in seeds()) world(seed = pauses) {
            val random = Random(seed)
            val log = mutableListOf<String>()
            var clock = 0
            var refusedAt = 0
            var readAt = 1
            var isIn = true
            latency = { random.nextLong(0, 3_000) }
            onAsk = { ++clock }
            onAnswer = { name, token, error ->
                // Of a write only "no such channel" is one.
                if (name != "send" && error is HttpException && error.code() in listOf(403, 404)) refusedAt = ++clock
                if (error == null && name in listOf("page", "question")) readAt = maxOf(readAt, token as Int)
            }
            val kinds = askers.map { it.kind }.toSet() + "question"
            fun server(answer: (() -> Throwable)?) = kinds.forEach { if (answer == null) fails -= it else fails[it] = answer }
            messages.send(channel, "waits")
            repeat(60) { step ->
                when (random.nextInt(12)) {
                    0 -> { log += "out"; isIn = false; server { httpError(403) } }
                    1, 2 -> { log += "in"; isIn = true; server(null) }
                    3 -> { log += "trouble"; server { IOException("offline") } }
                    4 -> { log += "connect"; scope.launch { reconnect0() } }
                    5 -> { log += "try again"; closed.retry(channel, isAsked = random.nextBoolean()) }
                    else -> askers.filterNot { it.isWrite }.random(random).let { asker -> log += asker.name; scope.launch { runCatching { asker.run(this@world) } } }
                }
                // Also at the very moment of an answer.
                later(random.nextLong(0, 2_000))
                val where = "seed $seed/$pauses step $step\n${log.joinToString("\n")}"
                assertEquals(where, refusedAt > readAt, isClosed)
                if (isClosed) {
                    closings++
                    assertHidden(where)
                }
            }
            server(null)
            reconnect0()
            closed.retry(channel)
            later(1_300_000)
            thread!!.reload()
            pins.reload(channel)
            later(10_000)
            val where = "seed $seed/$pauses at the end\n${log.joinToString("\n")}"
            assertShown(where)
            assertTrue(where, dao.messages.value.any { it.body == "waits" })
        }
        assertTrue("$closings", System.getenv("REFUSAL_SEEDS") != null || closings > 1_000)
    }

    /**
     * The same with leaves that are refused, lost, taken or cancelled. A refusal of the participants during one is told at its end, so the
     * model knows only when the channel has to be closed; and that it is not closed for ever, with nobody's help.
     */
    @Test
    fun inAnyOrderWithLeavesNothingShowsTooEarlyAndNothingStaysClosed() {
        var leaves = 0
        var held = 0
        // A refusal after a question without a clear answer, and nobody asked again.
        for ((seed, pauses) in seeds(1123 to 6, 1123 to 13)) world(seed = pauses) {
            val random = Random(seed)
            val log = mutableListOf<String>()
            var clock = 0
            var refusedAt = 0
            var heldAt = 0
            var readAt = 1
            var out: Job? = null
            var isTaken = false
            latency = { random.nextLong(0, 3_000) }
            onAsk = { ++clock }
            onAnswer = { name, token, error ->
                val isRefusal = name != "send" && error is HttpException && error.code() in listOf(403, 404)
                when {
                    name == "leave" -> if (error == null) isTaken = true
                    isRefusal && name == "participants" && out?.isActive == true -> { heldAt = ++clock; held++ }
                    isRefusal -> refusedAt = ++clock
                }
                if (error == null && name in listOf("page", "question")) readAt = maxOf(readAt, token as Int)
            }
            val kinds = askers.map { it.kind }.toSet() + "question" + "leave"
            fun server(answer: (() -> Throwable)?) = kinds.forEach { if (answer == null) fails -= it else fails[it] = answer }
            messages.send(channel, "waits")
            repeat(60) { step ->
                when (random.nextInt(14)) {
                    0 -> { log += "out"; server { httpError(403) } }
                    1, 2 -> { log += "in"; server(null) }
                    3 -> { log += "trouble"; server { IOException("offline") } }
                    4 -> { log += "connect"; scope.launch { reconnect0() } }
                    5, 6 -> if (out?.isActive != true) {
                        log += "leave"
                        leaves++
                        // Seldom taken: there is less to see after it.
                        when (random.nextInt(8)) {
                            0 -> fails -= "leave"
                            in 1..4 -> fails["leave"] = { httpError(403, """{"code":"channel.leave_forbidden"}""") }
                            else -> fails["leave"] = { httpError(503) }
                        }
                        out = scope.launch { membership.leave("team", channel) }
                    }
                    7 -> { log += "leave cancelled"; out?.cancel() }
                    else -> askers.filterNot { it.isWrite }.random(random).let { asker -> log += asker.name; scope.launch { runCatching { asker.run(this@world) } } }
                }
                later(random.nextLong(0, 2_000))
                val where = "seed $seed/$pauses step $step\n${log.joinToString("\n")}"
                if (refusedAt > readAt || heldAt > readAt && out?.isActive != true) assertHidden(where)
            }
            server(null)
            later(1_300_000)
            val where = "seed $seed/$pauses at the end, taken: $isTaken\n${log.joinToString("\n")}"
            if (isTaken) assertFalse(where, channel in closed.refused) else assertFalse(where, isClosed)
            if (!isTaken) assertTrue(where, dao.messages.value.any { it.body == "waits" })
            reconnect0()
            messages.refreshLatest(channel)
            thread!!.reload()
            pins.reload(channel)
            closed.renew(channel)
            later(10_000)
            assertShown(where)
            // No leave is left behind that would swallow this one.
            fails["participants"] = ::noChannel
            fails["question"] = { httpError(503) }
            begin { membership.participants("team", channel) }
            later(5_000)
            assertHidden(where)
        }
        assertTrue("$leaves $held", System.getenv("REFUSAL_SEEDS") != null || leaves > 1_000 && held > 100)
    }

    /**
     * No list has the channel at first. Lists take their time to come and to be stored, and meanwhile it is refused to whoever asks for it by
     * its id, or read. A request that makes or finds a conversation answers with it too. Listed, it is closed unless a page, a list or such a
     * request was asked for after the newest refusal; open once a page asked for after it was let in; and never closed for ever.
     */
    @Test
    fun inAnyOrderWithListsBeingStoredNoRefusalIsLost() {
        var closings = 0
        var during = 0
        for ((seed, pauses) in seeds().flatMap { (seed, pauses) -> List(5) { seed * 5 + it to pauses } }) world(isShown = false, seed = pauses) {
            val random = Random(seed)
            val log = mutableListOf<String>()
            var clock = 0
            var refusedAt = 0
            var newerAt = 0
            var storing = 0
            workspaces.refresh()
            // A connect reads the list too.
            fails["list"] = { httpError(503) }
            connect()
            fails -= "list"
            assertTrue(conversationDao.rows.value.isEmpty())
            latency = { random.nextLong(0, 1_500) }
            conversationDao.beforeReplace = {
                storing++
                kotlinx.coroutines.delay(random.nextLong(0, 1_500))
                storing--
            }
            onAsk = { ++clock }
            onAnswer = { name, token, error ->
                if (error is HttpException && error.code() in listOf(403, 404)) {
                    refusedAt = ++clock
                    if (storing > 0) during++
                }
                if (error == null && name in listOf("page", "question", "list", "made")) newerAt = maxOf(newerAt, token as Int)
            }
            val kinds = listOf("page", "question", "rights")
            var openedAt = 0
            // Only the first list that lands can find a refusal without a channel, so one is out from the start.
            scope.launch { runCatching { conversations.refresh("team") } }
            repeat(12) { step ->
                when (random.nextInt(10)) {
                    0, 1 -> { log += "out"; for (kind in kinds) fails[kind] = ::noChannel }
                    2 -> { log += "in"; fails.clear() }
                    3 -> { log += "list"; scope.launch { runCatching { conversations.refresh("team") } } }
                    4, 5 -> { log += "find"; scope.launch { runCatching { groups.find("team", channel) } } }
                    6, 7 -> { log += "message"; scope.launch { runCatching { messages.readById(channel, root, isListed = false) } } }
                    8 -> { log += "made"; scope.launch { runCatching { make() } } }
                    else -> {
                        log += "page"
                        // A refusal that waits for a store to end counts from then.
                        val at = if (storing == 0) ++clock else 0
                        scope.launch { runCatching { messages.refreshLatest(channel) }.onSuccess { openedAt = maxOf(openedAt, at) } }
                    }
                }
                later(random.nextLong(0, 600))
                val isListed = conversationDao.rows.value.any { it.id == channel }
                if (openedAt > refusedAt) assertFalse("seed $seed/$pauses step $step\n${log.joinToString("\n")}", isClosed)
                if (storing == 0 && isListed && refusedAt > newerAt) {
                    assertTrue("seed $seed/$pauses step $step\n${log.joinToString("\n")}", isClosed)
                    closings++
                }
            }
            fails.clear()
            later(1_300_000)
            conversations.refresh("team")
            later(1_300_000)
            assertFalse("seed $seed/$pauses at the end\n${log.joinToString("\n")}", isClosed)
        }
        assertTrue("$closings $during", System.getenv("REFUSAL_SEEDS") != null || closings > 200 && during > 50)
    }
}

private fun clock(test: TestScope) = object : Clock {
    override fun now() = test.testScheduler.currentTime
    override fun elapsedRealtime() = test.testScheduler.currentTime
}
