package app.mobile

import app.mobile.chats.ChannelAsk
import androidx.lifecycle.viewModelScope
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.ChannelOpenDirectMessage200Response
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.auth.SecretFile
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.GroupMembership
import app.mobile.chats.LeaveResult
import app.mobile.chats.MessageRepository
import app.mobile.chats.OpenResult
import app.mobile.chats.PendingRemovals
import app.mobile.chats.ThreadItems
import app.mobile.chats.DrainResult
import app.mobile.chats.ThreadWork
import app.mobile.chats.of
import app.mobile.data.Clock
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.DraftEntity
import app.mobile.data.local.KeptMessageEntity
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.chats.ChannelInfoViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import app.mobile.workspace.WorkspaceResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.random.Random

/** A channel lost while the phone was offline leaves it once the server says so, and only then (UL-889). */
@OptIn(ExperimentalCoroutinesApi::class)
class LostChannelsTest {
    // What outlives a process.
    private val conversationDao = FakeConversationDao()
    private val messageDao = FakeMessageDao(conversationDao)
    private val preferences = FakePreferences()
    private var closedFile: SecretFile? = null
    private val tokens = signedInStore()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }

    // The server.
    private val messagesApi = FakeMessagesApi()
    private val channelsApi = FakeChannelsApi()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        projects = { listOf(project("CORE")) }
    }
    private var lists = 0

    /** What is written in threads (UL-989), by name. */
    private val threadWork = object : ThreadWork {
        override val items = MutableStateFlow<Map<String, ThreadItems>>(emptyMap())
        val names get() = of(lost).names

        fun write(vararg names: String) = items.update { mapOf(lost to ThreadItems(unsent = this.names + names)) }

        /** Notes on the disk at the last removal. */
        var noted: String? = null

        override suspend fun sendReplies(channelId: String, last: Boolean) = DrainResult.Done

        override suspend fun removeChannel(channelId: String, only: Set<String>?) {
            noted = preferences.file("channels").read()?.decodeToString()
            items.update { all ->
                if (only == null) all - channelId else mapOf(channelId to ThreadItems(unsent = all[channelId]?.names.orEmpty() - only))
            }
        }
    }

    private val lost = CHANNEL.toString()
    private val questions get() = messagesApi.accessQuestions

    /** The app from its start to its end. */
    private inner class Process(scope: CoroutineScope) {
        val removals = PendingRemovals(preferences.file("channels"))
        val departed = DepartedChats()
        val access = ChannelAccess()
        val messages = MessageRepository(
            messageDao, SessionApi(messagesApi), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1_765_000_000_000L },
            tokens.signIns, departed, removals, closedChannels = ClosedChannels(closedFile),
        )
        val conversations = ConversationRepository(
            conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
            access, removals,
        )
        val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns,
            access,
        )
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, removals = removals, threadWork = threadWork)
        val membership = GroupMembership(SessionApi(channelsApi), SessionApi(channelsApi), sync, messages, tokens.signIns, EmptyCoroutineContext)

        suspend fun start() {
            workspaces.refresh()
            tokens.signIns.change {
                messages.onStart()
                sync.onStart()
            }
        }

        suspend fun connect() {
            runCatching { sync.onConnected() }
            sync.onState(ConnectionState.CONNECTED)
        }

        suspend fun signOut() = tokens.signIns.change {
            sync.onSignOut()
            conversations.onSignOut()
            messages.onSignOut()
            tokens.save(null)
        }
    }

    private var job = SupervisorJob()

    private fun TestScope.process(): Process {
        job.cancel()
        job = SupervisorJob()
        preferences.restart()
        return Process(CoroutineScope(job + StandardTestDispatcher(testScheduler)))
    }

    private fun runLostTest(test: suspend TestScope.() -> Unit) = runTest {
        try {
            test()
        } finally {
            job.cancel()
        }
    }

    private fun refusal(status: Int, code: String) = httpError(status, """{"code":"$code"}""")

    private fun listing(vararg ids: String) {
        channelsApi.channels = {
            lists++
            ids.map { channel("general").copy(id = UUID.fromString(it)) }
        }
    }

    private fun serverSaysOut() {
        listing()
        messagesApi.accessAnswer = { refusal(404, "channel.not_found") }
    }

    private fun stored(channelId: String = lost) = messageDao.messages.value.filter { it.channelId == channelId }

    /** The channel is listed with two messages of the server and one that waits to be sent. */
    private suspend fun TestScope.loaded(): Process {
        val app = process()
        app.start()
        listing(lost)
        app.conversations.refresh("team")
        messagesApi.seed(2)
        app.messages.refreshLatest(lost)
        app.messages.send(lost, "unsent")
        runCurrent()
        assertEquals("nothing to ask about", emptyList<String>(), questions)
        return app
    }

    /** With messages of this device only, in channels that no list has. */
    private suspend fun TestScope.withUnlisted(count: Int): Pair<Process, List<String>> {
        val app = process()
        app.start()
        val ids = (1..count).map { idOf("lost $it").toString() }
        ids.forEach { app.messages.send(it, "unsent") }
        listing()
        runCurrent()
        return app to ids
    }

    private fun assertGone(app: Process) {
        assertTrue(stored().isEmpty())
        assertTrue(messageDao.history.value.isEmpty())
        assertTrue(conversationDao.rows.value.isEmpty())
        assertTrue(app.removals.notes.isEmpty())
    }

    private suspend fun Process.live(seq: Long) {
        val message = Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), serverMessage(seq))
        sync.onEvent("message:new", buildJsonObject { put("message", message) })
    }

    // Occasions.

    @Test
    fun aListWithoutTheChannelHasItAskedAboutAndDeleted() = runLostTest {
        val app = loaded()
        serverSaysOut()
        val unsent = stored().single { it.seq == null }.clientMsgId
        var noted: String? = null
        messageDao.afterClear = { noted = preferences.file("channels").read()?.decodeToString() }

        app.conversations.refresh("team")
        runCurrent()

        assertGone(app)
        assertEquals("on the disk before the deletion: the process may end in it", "${tokens.signIns.currentId} $lost $unsent", noted)
        assertEquals(listOf(lost), questions)
        assertEquals("an open chat hears of it as of channel:removed", 1, app.messages.removals(lost))
        assertFalse("and stays with its draft", lost in app.departed)
    }

    @Test
    fun aChannelLostWhileTheAppWasClosedGoesWithTheConnect() = runLostTest {
        loaded()
        serverSaysOut()

        val next = process()
        next.start()
        runCurrent()
        assertEquals("the list of the last process is no reason", emptyList<String>(), questions)
        next.connect()
        runCurrent()

        assertGone(next)
        assertEquals(1, questions.size)
    }

    /** The list was stored, and the process ended before or during the question: nothing says so but the rows. */
    @Test
    fun aProcessThatEndsDuringTheQuestionLeavesItToTheNext() = runLostTest {
        val app = loaded()
        serverSaysOut()
        messagesApi.accessAnswer = { awaitCancellation() }
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(1, questions.size)

        val next = process()
        next.start()
        serverSaysOut()
        channelsApi.channels = { throw IOException("offline") }
        next.connect()
        runCurrent()
        assertEquals("no list yet", 1, questions.size)
        assertEquals(3, stored().size)

        listing()
        next.conversations.refresh("team")
        runCurrent()
        assertGone(next)
    }

    @Test
    fun aListThatFailsAsksAndDeletesNothing() = runLostTest {
        val app = loaded()
        serverSaysOut()
        // The projects' lists answer without the channel, and another one fails.
        channelsApi.beforeGroups = {
            delay(1)
            throw IOException("timeout")
        }

        runCatching { app.conversations.refresh("team") }
        app.connect()
        runCurrent()

        assertEquals(emptyList<String>(), questions)
        assertEquals(3, stored().size)
    }

    @Test
    fun anArchivedChannelIsListedAndNotAskedAbout() = runLostTest {
        val app = loaded()
        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL, archivedAt = java.time.OffsetDateTime.parse("2026-12-01T00:00:00Z"))) }

        app.conversations.refresh("team")
        runCurrent()

        assertEquals(emptyList<String>(), questions)
        assertEquals(3, stored().size)
    }

    @Test
    fun theListOfAnotherWorkspaceIsNoReasonToAsk() = runLostTest {
        val app = loaded()
        serverSaysOut()

        app.conversations.refresh("other")
        runCurrent()

        assertEquals(emptyList<String>(), questions)
        assertEquals(3, stored().size)
    }

    /** Its list is read when that workspace is opened, but its feed on every connect. */
    @Test
    fun aLostChannelOfAWorkspaceThatIsNotOpenGoesWithTheConnect() = runLostTest {
        val app = process()
        app.start()
        listing(lost)
        app.conversations.refresh("other")
        messagesApi.seed(2)
        app.messages.refreshLatest(lost)
        serverSaysOut()
        messagesApi.listFailure = { refusal(404, "channel.not_found") }
        // The refusal of the feed comes when the list of the connect is long stored.
        messagesApi.beforeList = { _, _, _ -> delay(1_000) }

        app.connect()
        runCurrent()

        assertGone(app)
    }

    // What is written in its threads (UL-989).

    @Test
    fun onlyAConfirmedLeaveTakesThreadWorkThatCameAfterARemoval() {
        for (confirmed in listOf(false, true)) with(LostChannelsTest()) {
            runLostTest {
                val app = listedWithNames()
                threadWork.write("reply after it")
                if (!confirmed) channelsApi.leave = { throw refusal(404, "channel.not_found") }
                // The chat closes, and nobody would see it again.
                if (confirmed) messageDao.afterClear = { threadWork.write("during it") }

                assertEquals(if (confirmed) LeaveResult.LEFT else LeaveResult.OUT, app.membership.leave("team", lost))

                assertEquals(if (confirmed) emptySet<String>() else setOf("reply after it"), threadWork.names)
                assertEquals(confirmed, lost in app.departed)
                // Nothing else is there: the chat stays for it.
                messageDao.messages.value = emptyList()
                if (!confirmed) assertEquals(LeaveResult.OUT, app.membership.leave("team", lost))
            }
        }
    }

    @Test
    fun aLossTakesOnlyTheThreadWorkItNamed() = runLostTest {
        val app = loaded()
        threadWork.write("before")
        serverSaysOut()
        messageDao.afterClear = { threadWork.write("during it") }

        app.conversations.refresh("team")
        runCurrent()

        assertTrue(stored().isEmpty())
        assertEquals(setOf("during it"), threadWork.names)
        assertTrue("a process that ends there does it again", threadWork.noted.orEmpty().contains(lost))
        assertNull(app.removals.of(lost))
    }

    @Test
    fun theEventTakesAllThreadWork() = runLostTest {
        val app = loaded()
        threadWork.write("reply")
        app.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(lost)) }) })
        assertEquals(emptySet<String>(), threadWork.names)
    }

    @Test
    fun workInAThreadAloneIsAskedAbout() = runLostTest {
        val app = process()
        app.start()
        threadWork.write("reply")
        serverSaysOut()

        app.conversations.refresh("team")
        runCurrent()

        assertEquals(listOf(lost), questions)
        assertEquals(emptySet<String>(), threadWork.names)
    }

    // Answers.

    @Test
    fun onlyAnAnswerAboutTheChannelProvesTheLoss() {
        val answers = mapOf<String, Pair<Throwable?, Boolean>>(
            "channel.not_found" to (refusal(404, "channel.not_found") to true),
            "403 of the channel" to (refusal(403, "channel.read_forbidden") to true),
            "readable" to (null to false),
            "404 of a proxy" to (httpError(404, "<html>") to false),
            "404 of something else" to (refusal(404, "workspace.not_found") to false),
            "403 without a code" to (httpError(403) to false),
            "403 of something else" to (refusal(403, "auth.forbidden") to false),
            "409 of the channel" to (refusal(409, "channel.archived") to false),
            "429" to (refusal(429, "request.rate_limited") to false),
            "503" to (httpError(503) to false),
            "no connection" to (IOException("offline") to false),
        )
        for ((name, answer) in answers) with(LostChannelsTest()) {
            runLostTest {
                val app = loaded()
                listing()
                messagesApi.accessAnswer = { answer.first }

                app.conversations.refresh("team")
                runCurrent()

                assertEquals(name, if (answer.second) 0 else 3, stored().size)
                assertEquals(name, 1, questions.size)
                assertTrue(name, app.removals.notes.isEmpty())
            }
        }
    }

    @Test
    fun aReadableChannelIsLeftAloneForAWhile() = runLostTest {
        val app = loaded()
        listing()
        app.connect()
        runCurrent()
        assertEquals(1, questions.size)

        repeat(5) {
            app.conversations.refresh("team")
            advanceTimeBy(100_000)
        }
        app.connect()
        runCurrent()
        assertEquals(1, questions.size)
        assertEquals(3, stored().size)

        advanceTimeBy(100_001)
        assertEquals("then without another occasion", 2, questions.size)
    }

    /** Neither a list nor the connect asks within the pause, so its end has to. */
    @Test
    fun aReadableChannelLostWithinThePauseGoesWhenItEnds() = runLostTest {
        val app = loaded()
        listing()
        app.connect()
        runCurrent()
        assertEquals(1, questions.size)
        app.sync.onState(ConnectionState.OFFLINE)
        serverSaysOut()
        advanceTimeBy(60_000)
        app.connect()
        advanceTimeBy(539_000)
        assertEquals(3, stored().size)

        advanceTimeBy(1_001)
        assertGone(app)
        assertEquals(2, questions.size)
    }

    /** The first leave never reached the server, the second one did, and neither answer came. */
    @Test
    fun aSecondLostLeaveIsAskedAboutThoughTheChannelCouldJustBeRead() = runLostTest {
        loaded()
        channelsApi.leave = { throw IOException("the answer is lost") }
        channelsApi.byId = { throw IOException("offline") }
        val app = process()
        app.start()
        app.connect()
        app.membership.leave("team", lost)
        channelsApi.channels = { throw IOException("offline") }
        app.connect()
        runCurrent()
        assertTrue("it can be read", app.removals.notes.isEmpty())
        assertEquals(3, stored().size)

        app.sync.onState(ConnectionState.OFFLINE)
        app.membership.leave("team", lost)
        assertNotNull(app.removals.of(lost))
        messagesApi.accessAnswer = { refusal(404, "channel.not_found") }
        app.connect()
        runCurrent()

        assertGone(app)
    }

    /** The catch-up of the connect got no answer, and a repair is refused later. */
    @Test
    fun aFeedThatARepairFindsRefusedIsAskedAbout() = runLostTest {
        val app = process()
        app.start()
        listing(lost)
        app.conversations.refresh("other")
        messagesApi.seed(2)
        app.messages.refreshLatest(lost)
        serverSaysOut()
        messagesApi.listFailure = { httpError(503) }
        app.connect()
        runCurrent()
        assertEquals(emptyList<String>(), questions)

        messagesApi.listFailure = { refusal(404, "channel.not_found") }
        advanceTimeBy(5_000)

        assertGone(app)
    }

    @Test
    fun aChannelListedSinceItCouldBeReadIsAskedAboutAtOnce() = runLostTest {
        val app = loaded()
        listing()
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(1, questions.size)
        // Back, and gone again before anything was asked in between.
        listing(lost)
        app.conversations.refresh("team")
        serverSaysOut()

        app.conversations.refresh("team")
        runCurrent()

        assertGone(app)
    }

    // No storm.

    @Test
    fun anUnclearAnswerIsAskedForAgainWithGrowingPauses() = runLostTest {
        val app = loaded()
        app.connect()
        listing()
        val start = testScheduler.currentTime
        val asked = mutableListOf<Long>()
        messagesApi.accessAnswer = {
            asked += (testScheduler.currentTime - start) / 1000
            httpError(404)
        }
        app.conversations.refresh("team")
        // Lists in between do not hurry it.
        repeat(200) {
            advanceTimeBy(9_000)
            app.conversations.refresh("team")
        }
        assertEquals(listOf(0L, 10, 30, 70, 150, 310, 630, 1230), asked)

        app.connect()
        runCurrent()
        assertEquals("a connect may help", 9, asked.size)

        serverSaysOut()
        advanceTimeBy(10_001)
        assertGone(app)
    }

    @Test
    fun nothingIsAskedWithoutAConnectionOnceItWasLost() = runLostTest {
        val app = loaded()
        app.connect()
        listing()
        messagesApi.accessAnswer = { httpError(404) }
        app.conversations.refresh("team")
        runCurrent()
        app.sync.onState(ConnectionState.OFFLINE)

        advanceTimeBy(3_600_000)
        assertEquals(1, questions.size)

        serverSaysOut()
        app.connect()
        runCurrent()
        assertGone(app)
    }

    /** The server's limit is the user's: neither another channel nor a connect or a list is a reason to go on. */
    @Test
    fun afterTooManyRequestsNothingIsAskedBeforeTheServersTime() = runLostTest {
        val (app, ids) = withUnlisted(3)
        app.sync.onState(ConnectionState.CONNECTED)
        runCurrent()
        messagesApi.accessAnswer = { httpError(429, """{"code":"request.rate_limited","retryAfterMs":120000}""") }
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(1, questions.size)
        serverSaysOut()

        advanceTimeBy(60_000)
        app.connect()
        app.conversations.refresh("team")
        advanceTimeBy(59_000)
        assertEquals(1, questions.size)

        advanceTimeBy(1_001)
        assertEquals(ids.toSet(), questions.drop(1).toSet())
        assertTrue(messageDao.messages.value.isEmpty())
    }

    /** A press is told of the limit while the loop asks about another channel: the loop goes no further, and goes on after it. */
    @Test
    fun aLimitThatAPressHearsOfStopsTheRound() = runLostTest {
        val (app, ids) = withUnlisted(3)
        app.sync.onState(ConnectionState.CONNECTED)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        messagesApi.accessAnswer = { id ->
            if (id == lost) httpError(429, """{"retryAfterMs":120000}""") else gate.await().let { refusal(404, "channel.not_found") }
        }
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(1, questions.size)
        app.messages.closedChannels.retry(lost)
        runCurrent()
        assertEquals(2, questions.size)
        gate.complete(Unit)
        advanceTimeBy(119_000)
        assertEquals("nothing before the server's time", 2, questions.size)
        advanceTimeBy(1_001)
        assertEquals(ids.toSet(), questions.toSet() - lost)
        assertTrue(messageDao.messages.value.isEmpty())
    }

    /** The channel can be read when it is asked about, and is refused before that answer comes: it is asked once more, and then with pauses. */
    @Test
    fun aGoodAnswerOlderThanARefusalOpensNothing() = runLostTest {
        val app = process()
        app.start()
        listing(lost)
        app.conversations.refresh("team")
        messagesApi.seed(2)
        app.messages.refreshLatest(lost)
        app.sync.onState(ConnectionState.CONNECTED)
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        messagesApi.accessAnswer = { gate.await().let { null } }
        app.messages.noteRefused(lost, ChannelAsk.Page)
        runCurrent()
        assertEquals(1, questions.size)
        app.messages.noteRefused(lost, ChannelAsk.Page)
        val second = CompletableDeferred<Unit>()
        messagesApi.accessAnswer = { second.await().let { null } }
        gate.complete(Unit)
        runCurrent()
        assertTrue(lost in app.messages.closedChannels)
        assertEquals("once more at once", 2, questions.size)
        app.messages.noteRefused(lost, ChannelAsk.Page)
        messagesApi.accessAnswer = { null }
        second.complete(Unit)
        runCurrent()
        assertTrue(lost in app.messages.closedChannels)
        assertEquals("then after a pause", 2, questions.size)
        advanceTimeBy(20_001)
        assertEquals(3, questions.size)
        assertFalse(lost in app.messages.closedChannels)
    }

    /** A noted channel, one whose feed is refused and one that no list has. */
    @Test
    fun oneLimitHoldsEveryKindOfQuestionForAsLongAsTheServerSays() = runLostTest {
        val hour = 3_600_000L
        val (app, ids) = withUnlisted(1)
        app.sync.onState(ConnectionState.CONNECTED)
        app.removals.note(tokens.signIns.currentId!!, listOf(idOf("noted").toString()))
        listing(lost)
        app.conversations.refresh("other")
        messagesApi.seed(2)
        app.messages.refreshLatest(lost)
        listing()
        messagesApi.listFailure = { httpError(403) }
        messagesApi.accessAnswer = { httpError(429, """{"code":"request.rate_limited","retryAfterMs":${48 * hour}}""") }
        runCatching { app.messages.catchUpAll() }
        assertEquals(setOf(lost), app.messages.refused.value)

        app.conversations.refresh("team")
        runCurrent()
        assertEquals(1, questions.size)
        advanceTimeBy(47 * hour)
        app.connect()
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(1, questions.size)

        messagesApi.accessAnswer = { refusal(404, "channel.not_found") }
        advanceTimeBy(hour + 1)
        assertEquals(setOf(lost, ids.single(), idOf("noted").toString()), questions.drop(1).toSet())
    }

    /** The list of the workspace before says nothing about a channel of this one. */
    @Test
    fun nothingIsMissingBeforeTheFirstListOfTheOpenWorkspace() = runLostTest {
        workspaceApi.list = { listOf(workspace("team"), workspace("mobile")) }
        val app = process()
        app.start()
        listing()
        app.conversations.refresh("team")
        app.workspaces.switchTo("mobile")
        app.messages.send(lost, "unsent")
        listsFail()
        app.connect()
        runCurrent()
        assertEquals(emptyList<String>(), questions)

        serverSaysOut()
        app.conversations.refresh("mobile")
        runCurrent()
        assertGone(app)
    }

    @Test
    fun withoutAnAnswerOneQuestionIsEnoughAndTheOthersComeFirstNextTime() = runLostTest {
        val (app, _) = withUnlisted(3)
        app.sync.onState(ConnectionState.CONNECTED)
        messagesApi.accessAnswer = { id -> if (id == questions.first()) IOException("timeout") else refusal(404, "channel.not_found") }

        app.conversations.refresh("team")
        runCurrent()
        assertEquals(1, questions.size)

        advanceTimeBy(10_001)
        assertEquals("the one that never answers holds up no other", 1, messageDao.messages.value.size)
    }

    /** How often 100 channels that no list has are asked about: in a minute, in an hour, and in 50 reconnects. */
    @Test
    fun theQuestionsAboutAHundredChannelsAreFew() {
        val answers = mapOf<String, Pair<() -> Throwable?, List<Int>>>(
            // Made anew each time: the body of an error can be read once.
            "lost" to ({ refusal(404, "channel.not_found") } to listOf(100, 100, 100)),
            "readable" to ({ null } to listOf(100, 600, 100)),
            "404 of a proxy" to ({ httpError(404) } to listOf(12, 304, 102)),
            "429 with 2 minutes" to ({ httpError(429, """{"retryAfterMs":120000}""") } to listOf(1, 30, 3)),
            "429 without a time" to ({ httpError(429) } to listOf(3, 11, 5)),
            "500" to ({ httpError(500) } to listOf(12, 304, 102)),
        )
        val counts = answers.mapValues { (_, answer) ->
            val found = mutableListOf<Int>()
            for (reconnects in listOf(false, true)) with(LostChannelsTest()) {
                runLostTest {
                    val (app, _) = withUnlisted(100)
                    messagesApi.accessAnswer = { answer.first() }
                    app.connect()
                    if (reconnects) {
                        repeat(50) {
                            advanceTimeBy(5_000)
                            app.sync.onState(ConnectionState.OFFLINE)
                            app.connect()
                        }
                        runCurrent()
                        found += questions.size
                    } else {
                        advanceTimeBy(60_000)
                        found += questions.size
                        advanceTimeBy(3_540_000)
                        found += questions.size
                    }
                }
            }
            found.toList()
        }
        assertEquals(answers.mapValues { it.value.second }, counts)
    }

    @Test
    fun aHundredLostChannelsAreAskedAboutOneByOneWithOneListForAll() = runLostTest {
        val (app, ids) = withUnlisted(100)
        app.sync.onState(ConnectionState.CONNECTED)
        runCurrent()
        var out = 0
        var most = 0
        messagesApi.accessAnswer = {
            most = maxOf(most, ++out)
            yield()
            out--
            refusal(404, "channel.not_found")
        }
        lists = 0

        app.conversations.refresh("team")
        advanceTimeBy(60_000)

        assertTrue(messageDao.messages.value.isEmpty())
        assertEquals(ids.sorted(), questions.sorted())
        assertEquals("at one time", 1, most)
        assertEquals("the one above and one after them", 2, lists)
    }

    // An answer that something overtook.

    private fun overtaken(goesLater: Boolean, change: suspend Process.() -> Unit) = runLostTest {
        val app = loaded()
        app.connect()
        runCurrent()
        serverSaysOut()
        val release = CompletableDeferred<Unit>()
        messagesApi.accessAnswer = { release.await().let { refusal(404, "channel.not_found") } }
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(1, questions.size)

        app.change()
        release.complete(Unit)
        runCurrent()

        assertTrue("nothing goes by the old answer", stored().any { it.body == "unsent" })
        assertEquals(0, app.messages.removals(lost))
        advanceTimeBy(10_001)
        assertEquals("a later answer decides", goesLater, stored().isEmpty())
        assertEquals(2, questions.size)
    }

    @Test
    fun typingDuringTheQuestion() = overtaken(goesLater = true) { messages.noteWriting(lost) }

    @Test
    fun aMessageWrittenDuringTheQuestion() = overtaken(goesLater = true) { messages.send(lost, "written") }

    @Test
    fun aLiveMessageDuringTheQuestion() = overtaken(goesLater = true) { live(3) }

    @Test
    fun aListThatHasTheChannelAgainDuringTheQuestion() = overtaken(goesLater = false) {
        listing(lost)
        conversations.refresh("team")
        nextQuestionIsReadable()
    }

    private fun nextQuestionIsReadable() {
        val asked = questions.size
        val first = messagesApi.accessAnswer
        messagesApi.accessAnswer = { if (questions.size <= asked) first(it) else null }
    }

    /** Each removal asks for the list, and each list is a reason to ask: neither may go on without end. */
    @Test
    fun aListThatKeepsNamingWhatTheServerRefusesIsNoLoop() = runLostTest {
        val app = loaded()
        app.connect()
        listing(lost)
        messagesApi.accessAnswer = { refusal(404, "channel.not_found") }
        lists = 0
        app.messages.noteRefused(lost, ChannelAsk.Page)
        advanceTimeBy(5_000)
        assertTrue("${questions.size} questions, $lists lists", questions.size <= 3 && lists <= 3)
        advanceTimeBy(3_600_000)
        assertTrue("${questions.size} questions, $lists lists", questions.size <= 15 && lists <= 15)
        assertTrue(lost in app.messages.closedChannels)
        messagesApi.accessAnswer = { null }
        advanceTimeBy(600_001)
        assertFalse(lost in app.messages.closedChannels)
    }

    /** Another list of the same refresh fails, so nothing of it is stored. */
    @Test
    fun aListThatIsNotStoredDuringTheQuestion() = overtaken(goesLater = true) {
        listing(lost)
        channelsApi.beforeGroups = {
            delay(1)
            throw IOException("timeout")
        }
        assertTrue(runCatching { conversations.refresh("team") }.isFailure)
    }

    /** As an upload link does; when the server still says "lost", the channel goes all the same. */
    @Test
    fun anAccessNotedDuringTheQuestion() = overtaken(goesLater = true) { access.note(lost) }

    @Test
    fun aPushDuringTheQuestion() = overtaken(goesLater = true) { access.notePush(lost) }

    private fun listsFail() {
        channelsApi.channels = { throw IOException("timeout") }
    }

    /** The answer names the direct message, and the list read after it fails. */
    @Test
    fun aDirectMessageOpenedAgainDuringTheQuestion() = overtaken(goesLater = true) {
        listsFail()
        channelsApi.open = { ChannelOpenDirectMessage200Response(CHANNEL) }
        assertEquals(OpenResult.Opened(lost), conversations.openDirectMessage("team", idOf("user:Ada").toString()))
        assertTrue(runCatching { conversations.refresh("team") }.isFailure)
    }

    /** As the sheet does it: listed by what is known, though no list has come. */
    @Test
    fun aDirectMessageOpenedAndListedDuringTheQuestion() = overtaken(goesLater = false) {
        listsFail()
        channelsApi.open = { ChannelOpenDirectMessage200Response(CHANNEL) }
        conversations.openDirectMessage("team", idOf("user:Ada").toString())
        conversations.addCreated("team", lost, ConversationKind.DIRECT, "Ada")
        nextQuestionIsReadable()
    }

    @Test
    fun anInvitationAcceptedDuringTheQuestion() = overtaken(goesLater = true) {
        listsFail()
        assertTrue(workspaces.acceptInvite("token") is WorkspaceResult.Success)
    }

    /** Being added comes as an event; the list that is read for it fails. */
    @Test
    fun anEventOfAnotherListDuringTheQuestion() {
        for (name in listOf("direct-messages:changed", "channel:changed", "channel:updated", "project:added")) with(LostChannelsTest()) {
            overtaken(goesLater = true) {
                listsFail()
                sync.onEvent(
                    name,
                    buildJsonObject {
                        put("workspaceSlug", "team")
                        if (name != "project:added") put("channelId", lost)
                    },
                )
            }
        }
    }

    /** Its list was asked for before the loss, and nobody waits for it any more (UL-598). */
    @Test
    fun aListThatOutlivesItsFailedLoadDuringTheQuestionIsNoReturn() = runLostTest {
        val app = loaded()
        serverSaysOut()
        val held = CompletableDeferred<Unit>()
        channelsApi.groups = { held.await().let { listOf(groupConversation("Ada").copy(channelId = CHANNEL)) } }
        workspaceApi.projects = { throw httpError(503) }
        assertTrue(runCatching { app.conversations.refresh("team") }.isFailure)
        runCurrent()
        channelsApi.groups = { emptyList() }
        workspaceApi.projects = { listOf(project("CORE")) }
        val question = CompletableDeferred<Unit>()
        messagesApi.accessAnswer = { question.await().let { refusal(404, "channel.not_found") } }
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(1, questions.size)

        held.complete(Unit)
        runCurrent()
        question.complete(Unit)
        runCurrent()

        assertGone(app)
    }

    /** The leave has its own answer to wait for, and its own way to close the chat. */
    @Test
    fun aLeaveThatIsOutIsNotOvertakenByAQuestion() {
        for (first in listOf(false, true)) with(LostChannelsTest()) {
            runLostTest {
                val app = loaded()
                serverSaysOut()
                val question = CompletableDeferred<Unit>()
                messagesApi.accessAnswer = { question.await().let { refusal(404, "channel.not_found") } }
                val answer = CompletableDeferred<Unit>()
                channelsApi.leave = { answer.await() }
                suspend fun leave() = launch { app.membership.leave("team", lost) }.also { runCurrent() }

                val leaving = if (first) leave() else null
                app.conversations.refresh("team")
                runCurrent()
                assertEquals("$first", if (first) 0 else 1, questions.size)
                val left = leaving ?: leave()
                question.complete(Unit)
                runCurrent()
                assertEquals("$first", 3, stored().size)

                answer.complete(Unit)
                left.join()
                assertGone(app)
                assertTrue("$first", lost in app.departed)
            }
        }
    }

    /** Its note is newer than the question, and its answer may have been lost after the server let the user in again. */
    @Test
    fun aLeaveThatBeganAndFailedDuringTheQuestionMakesItAskAgain() = runLostTest {
        val app = loaded()
        serverSaysOut()
        val question = CompletableDeferred<Unit>()
        messagesApi.accessAnswer = { question.await().let { refusal(404, "channel.not_found") } }
        app.conversations.refresh("team")
        runCurrent()
        channelsApi.leave = { throw IOException("offline") }
        channelsApi.byId = { throw IOException("offline") }
        assertEquals(LeaveResult.FAILED, app.membership.leave("team", lost))
        val note = app.removals.of(lost)
        assertNotNull(note)

        question.complete(Unit)
        runCurrent()

        assertEquals("nothing goes by the old answer", 3, stored().size)
        assertSame("the note of the leave stays", note, app.removals.of(lost))
        advanceTimeBy(10_001)
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(2, questions.size)
        assertGone(app)
    }

    /** A clear refusal of the leave takes its note away again: nothing is left of it but that it was there. */
    @Test
    fun aLeaveThatWasRefusedDuringTheQuestionMakesItAskAgain() {
        for (refused in listOf(429, 403)) with(LostChannelsTest()) {
            runLostTest {
                val app = loaded()
                serverSaysOut()
                val question = CompletableDeferred<Unit>()
                messagesApi.accessAnswer = { question.await().let { refusal(404, "channel.not_found") } }
                app.conversations.refresh("team")
                runCurrent()
                channelsApi.leave = { throw httpError(refused) }
                assertEquals(LeaveResult.FAILED, app.membership.leave("team", lost))
                assertTrue("$refused", app.removals.notes.isEmpty())

                question.complete(Unit)
                runCurrent()

                assertEquals("$refused: nothing goes by the old answer", 3, stored().size)
                advanceTimeBy(10_001)
                app.conversations.refresh("team")
                runCurrent()
                assertEquals("$refused", 2, questions.size)
                assertGone(app)
            }
        }
    }

    // A return.

    @Test
    fun whatIsWrittenAfterAReturnStays() = runLostTest {
        val app = loaded()
        app.connect()
        serverSaysOut()
        app.conversations.refresh("team")
        runCurrent()
        assertGone(app)
        listing(lost)
        messagesApi.accessAnswer = { null }
        app.conversations.refresh("team")
        app.messages.send(lost, "back")

        app.connect()
        app.conversations.refresh("team")
        runCurrent()

        assertEquals(listOf("back"), stored().filter { it.seq == null }.map { it.body })
        assertEquals("and once when a list had it again", 2, questions.size)
    }

    /** Listed again in either way, read again, or another user: what the removal said about later messages is over, and a loss is asked about. */
    @Test
    fun aChannelLostAgainAfterAReturnIsAskedAboutAgain() {
        for (since in listOf("a list", "opened", "a read", "the next user")) with(LostChannelsTest()) {
            runLostTest {
                val app = loaded()
                serverSaysOut()
                app.conversations.refresh("team")
                runCurrent()
                assertGone(app)
                app.messages.send(lost, "into the open chat")
                app.conversations.refresh("team")
                runCurrent()
                assertEquals("stays as not sent", 1, stored().size)
                assertEquals(1, questions.size)

                when (since) {
                    "a list" -> {
                        listing(lost)
                        app.conversations.refresh("team")
                    }
                    "opened" -> app.conversations.addCreated("team", lost, ConversationKind.DIRECT, "Ada")
                    "a read" -> app.access.noteRead(lost) // As the session client does, see ChannelAccessTest.
                    else -> {
                        app.signOut()
                        tokens.save(Tokens("access-2", "refresh-2"))
                        messageDao.upsert(listOf(row("theirs", signIn = tokens.signIns.currentId)))
                    }
                }
                serverSaysOut()
                app.conversations.refresh("team")
                runCurrent()

                assertEquals(since, 2, questions.size)
                assertGone(app)
            }
        }
    }

    /** The removal was handled while the question was out: what is written after it is of the next membership. */
    @Test
    fun aRemovalAndAReturnDuringTheQuestion() = runLostTest {
        val app = loaded()
        listing()
        val release = CompletableDeferred<Unit>()
        messagesApi.accessAnswer = { release.await().let { refusal(404, "channel.not_found") } }
        app.conversations.refresh("team")
        runCurrent()
        app.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(lost)) }) })
        listing(lost)
        app.conversations.refresh("team")
        app.messages.send(lost, "back")
        nextQuestionIsReadable()

        release.complete(Unit)
        runCurrent()

        assertEquals(listOf("back"), stored().map { it.body })
    }

    /** `channel:removed` is handled while the lists are still looked through, and a message follows in the open chat. */
    @Test
    fun whatIsWrittenAfterARemovalDuringTheInventoryStays() = runLostTest {
        val app = loaded()
        serverSaysOut()
        val removed = CompletableDeferred<Unit>()
        val reached = CompletableDeferred<Unit>()
        conversationDao.beforeListed = {
            reached.complete(Unit)
            removed.await()
        }
        app.conversations.refresh("team")
        runCurrent()
        assertTrue(reached.isCompleted)

        app.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(lost)) }) })
        app.messages.send(lost, "after it")
        conversationDao.beforeListed = {}
        removed.complete(Unit)
        runCurrent()
        advanceTimeBy(600_001)

        assertEquals(listOf("after it"), stored().map { it.body })
        assertTrue(app.removals.notes.isEmpty())
    }

    // Accounts.

    @Test
    fun aSignOutDuringTheQuestionDeletesNothingOfTheNextUser() = runLostTest {
        val app = loaded()
        app.connect()
        serverSaysOut()
        val release = CompletableDeferred<Unit>()
        messagesApi.accessAnswer = { release.await().let { refusal(404, "channel.not_found") } }
        app.conversations.refresh("team")
        runCurrent()
        app.signOut()
        tokens.save(Tokens("access-2", "refresh-2"))
        val theirs = row("theirs", signIn = tokens.signIns.currentId)
        messageDao.upsert(listOf(theirs))

        release.complete(Unit)
        advanceTimeBy(60_000)

        assertEquals(listOf(theirs), stored())
        assertEquals("their first list has not come", 1, questions.size)
    }

    /** Neither a pause nor the limit of one user holds up the next. */
    @Test
    fun theNextUserIsAskedForAtOnce() {
        for (answer in listOf(null, httpError(404), httpError(429, """{"retryAfterMs":3600000}"""))) with(LostChannelsTest()) {
            runLostTest {
                val app = loaded()
                listing()
                messagesApi.accessAnswer = { answer }
                app.conversations.refresh("team")
                runCurrent()
                app.signOut()
                tokens.save(Tokens("access-2", "refresh-2"))
                messageDao.upsert(listOf(row("theirs", signIn = tokens.signIns.currentId)))
                serverSaysOut()

                app.conversations.refresh("team")
                runCurrent()

                assertEquals("$answer", 2, questions.size)
                assertTrue("$answer", stored().isEmpty())
            }
        }
    }

    /** They wait for their author (UL-876), aside or, when Room failed at that, still among the messages. */
    @Test
    fun theMessagesOfAnotherAccountStay() = runLostTest {
        val app = loaded()
        serverSaysOut()
        val aside = row("aside", signIn = "before")
        messageDao.upsertKept(listOf(KeptMessageEntity(aside)))
        val other = idOf("other").toString()
        val notYet = row("not yet aside", signIn = "before").copy(channelId = other)
        messageDao.upsert(listOf(notYet))

        app.conversations.refresh("team")
        runCurrent()

        assertTrue(stored().isEmpty())
        assertEquals(listOf(aside), messageDao.kept.value)
        assertEquals(listOf(notYet), stored(other))
        assertEquals(listOf(lost), questions)
    }

    /** Room failed to put them aside, and this user loses the same channel, by whatever way: they wait for their author. */
    @Test
    fun aLossTakesNoUnsentMessageOfAnotherSignInAlong() {
        for (way in listOf("the event", "a leave", "a question")) with(LostChannelsTest()) {
            runLostTest {
                val app = loaded()
                val theirs = row("theirs", signIn = "before")
                messageDao.upsert(listOf(theirs, row("from before version 8", signIn = null)))
                serverSaysOut()

                when (way) {
                    "the event" -> app.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(lost)) }) })
                    "a leave" -> assertEquals(LeaveResult.LEFT, app.membership.leave("team", lost))
                    else -> {
                        app.removals.note(tokens.signIns.currentId!!, listOf(lost))
                        app.conversations.refresh("team")
                    }
                }
                runCurrent()

                assertTrue(way, stored().isEmpty())
                assertEquals(way, listOf(theirs.copy(keptAt = 1_765_000_000_000L)), messageDao.kept.value)
            }
        }
    }

    private fun row(id: String, signIn: String?) = MessageEntity(
        authorId = idOf("user:Ada").toString(), clientMsgId = id, channelId = lost, id = null, seq = null, body = id, createdAt = 1,
        editedAt = null, deleted = false, deletedByModerator = false, version = 1, status = MessageStatus.FAILED, signInId = signIn,
    )

    // The device.

    @Test
    fun aDeletionThatRoomRefusesIsNotedAndRepeated() {
        for (restarts in listOf(false, true)) with(LostChannelsTest()) {
            runLostTest {
                val app = loaded()
                serverSaysOut()
                messageDao.deleteChannelFailure = IOException("disk full")
                app.conversations.refresh("team")
                runCurrent()
                assertEquals("all or nothing", 3, stored().size)
                assertNotNull(app.removals.of(lost))
                assertEquals(0, app.messages.removals(lost))
                messageDao.deleteChannelFailure = null

                val next = if (restarts) process().also { it.start() } else app.also { it.conversations.refresh("team") }
                runCurrent()

                assertGone(next)
            }
        }
    }

    /** Nothing else happens: the growing pauses repeat it (UL-1055). */
    @Test
    fun aDeletionThatRoomRefusesIsRepeatedByItself() = runLostTest {
        val app = loaded()
        app.sync.onState(ConnectionState.CONNECTED)
        runCurrent()
        serverSaysOut()
        messageDao.deleteChannelFailure = IOException("disk full")
        app.conversations.refresh("team")
        advanceTimeBy(3_600_000)
        assertEquals(3, stored().size)
        questions.clear()
        advanceTimeBy(3_600_000)
        assertEquals("every ten minutes in the end", 6, questions.size)
        messageDao.deleteChannelFailure = null
        advanceTimeBy(600_001)
        assertGone(app)
    }

    /** The later answer is about the access, not about what the first deletion was to take. */
    @Test
    fun aRepeatedDeletionTakesOnlyWhatTheFirstOneWasToTake() {
        for (restarts in listOf(false, true)) with(LostChannelsTest()) {
            runLostTest {
                val app = loaded()
                serverSaysOut()
                messageDao.deleteChannelFailure = IOException("disk full")
                app.conversations.refresh("team")
                runCurrent()
                app.messages.send(lost, "after it")
                assertEquals(4, stored().size)
                messageDao.deleteChannelFailure = null

                val next = if (restarts) process().also { it.start() } else app.also { it.conversations.refresh("team") }
                runCurrent()

                assertEquals("restarts: $restarts", listOf("after it"), stored().map { it.body })
                assertTrue(messageDao.history.value.isEmpty())
                assertTrue(conversationDao.rows.value.isEmpty())
                assertTrue(next.removals.notes.isEmpty())
            }
        }
    }

    /** Named, and Room refused it; then the user writes "after it". */
    private suspend fun TestScope.refusedByRoom(): Process {
        val app = loaded()
        serverSaysOut()
        messageDao.deleteChannelFailure = IOException("disk full")
        app.conversations.refresh("team")
        runCurrent()
        assertNotNull(app.removals.of(lost))
        app.messages.send(lost, "after it")
        assertEquals(4, stored().size)
        return app
    }

    /** The names must outlive the process, or the next one decides again and takes more. */
    @Test
    fun withoutItsNoteOnTheDiskNothingIsDeletedInTheBackground() = runLostTest {
        val app = loaded()
        serverSaysOut()
        preferences.broken = "channels"

        app.conversations.refresh("team")
        runCurrent()

        assertEquals(1, questions.size)
        assertEquals(3, stored().size)
        assertEquals(0, app.messages.removals(lost))
        assertTrue("nothing was decided", app.removals.notes.isEmpty())
        preferences.broken = null
        advanceTimeBy(10_001)
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(2, questions.size)
        assertGone(app)
    }

    /**
     * Until the server confirms a leave it takes no more than was named before it, however it ends, and also when the process
     * ends before the note is given back or that write fails.
     */
    @Test
    fun aLeaveOverARefusedDeletionTakesNoMoreThanThatOneWas() {
        for (end in listOf("refused", "refused, not written", "not known", "still out")) for (restarts in listOf(false, true)) with(LostChannelsTest()) {
            if (end == "still out" && !restarts) return@with
            runLostTest {
                val app = refusedByRoom()
                channelsApi.leave = {
                    if (end == "refused, not written") preferences.broken = "channels"
                    when (end) {
                        "not known" -> throw IOException("offline")
                        "still out" -> awaitCancellation()
                        else -> throw httpError(403)
                    }
                }
                channelsApi.byId = { throw IOException("offline") }
                val leaving = launch { app.membership.leave("team", lost) }
                runCurrent()
                assertEquals(end != "still out", leaving.isCompleted)
                messageDao.deleteChannelFailure = null

                val next = if (restarts) process().also { it.start() } else app.also { it.conversations.refresh("team") }
                runCurrent()

                assertEquals("$end, restarts: $restarts", listOf("after it"), stored().map { it.body })
                assertTrue(next.removals.notes.isEmpty())
                leaving.cancel()
            }
        }
    }

    /** "Not in the group" may be the loss of before, whatever led to the question: only a 204 is the server's word about the leave. */
    @Test
    fun aLeaveThatOnlyFindsTheUserOutTakesNoMoreThanWasNamed() {
        val answers = mapOf<String, Process.() -> Throwable>(
            "403, overtaken" to { access.note(lost).let { httpError(403) } },
            "429, overtaken" to { access.note(lost).let { httpError(429) } },
            "out already" to { refusal(404, "channel.not_found") },
            "no answer" to { IOException("offline") },
        )
        for ((name, answer) in answers) for (roomFails in listOf(false, true)) for (restarts in listOf(false, true)) with(LostChannelsTest()) {
            runLostTest {
                val app = refusedByRoom()
                if (!roomFails) messageDao.deleteChannelFailure = null
                channelsApi.leave = { throw app.answer() }
                channelsApi.byId = { throw refusal(404, "channel.not_found") }
                app.sync.onState(ConnectionState.CONNECTED)
                runCurrent()
                val listsBefore = lists

                assertEquals(name, if (roomFails) LeaveResult.FAILED else LeaveResult.OUT, app.membership.leave("team", lost))

                if (!roomFails) assertEquals(name, listOf("after it"), stored().map { it.body })
                assertFalse("$name: the chat stays, with what is left in it", lost in app.departed)
                runCurrent()
                assertEquals("$name: a list read before may bring it back", if (roomFails) 0 else 1, lists - listsBefore)
                messageDao.deleteChannelFailure = null
                val next = if (restarts) process().also { it.start() } else app.also { it.conversations.refresh("team") }
                runCurrent()
                assertEquals("$name, Room fails: $roomFails, restarts: $restarts", listOf("after it"), stored().map { it.body })
                assertTrue(conversationDao.rows.value.isEmpty())
                assertTrue(next.removals.notes.isEmpty())
            }
        }
    }

    /** Still listed: only its feed was refused. A deletion of it is noted, and "after it" is newer. */
    private suspend fun TestScope.listedWithNames(): Process {
        val app = loaded()
        assertNotNull(app.removals.noteOnDisk(tokens.signIns.currentId!!, lost, setOf(stored().single { it.seq == null }.clientMsgId)))
        app.messages.send(lost, "after it")
        messagesApi.accessAnswer = { refusal(404, "channel.not_found") }
        return app
    }

    /**
     * "About channel" of the group, and how often it has closed itself. While the server works on the leave the row goes, and
     * the changed title is read to its end: the leave alone can close the screen then.
     */
    private suspend fun TestScope.about(app: Process, test: suspend (ChannelInfoViewModel, closed: () -> Int) -> Unit) {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val viewModel = ChannelInfoViewModel(app.workspaces, app.membership, app.conversations, tokens.signIns)
            var closed = 0
            val watching = launch { viewModel.state.map { it.closed }.distinctUntilChanged().collect { if (it) closed++ } }
            viewModel.load(lost)
            runCurrent()
            assertEquals(0, closed)
            val answer = channelsApi.leave
            channelsApi.leave = {
                conversationDao.rows.value = emptyList()
                viewModel.load(lost)
                delay(1)
                assertTrue(viewModel.state.value.leaving)
                answer(it)
            }
            test(viewModel) { closed }
            watching.cancel()
            viewModel.viewModelScope.cancel()
        } finally {
            Dispatchers.resetMain()
        }
    }

    /** The chat stays open with what is left in it, so nobody but the screen itself closes it. */
    @Test
    fun aboutChannelClosesWhenTheLeaveOnlyFindsTheUserOut() {
        val answers = mapOf<String, Process.() -> Throwable>(
            "out already" to { refusal(404, "channel.not_found") },
            "403, overtaken" to { access.note(lost).let { httpError(403) } },
            "no answer" to { IOException("offline") },
        )
        for ((name, answer) in answers) for (roomFails in listOf(false, true)) with(LostChannelsTest()) {
            runLostTest {
                val app = listedWithNames()
                channelsApi.byId = { throw refusal(404, "channel.not_found") }
                channelsApi.leave = { throw app.answer() }
                about(app) { viewModel, closed ->
                    if (roomFails) messageDao.deleteChannelFailure = IOException("disk full")
                    viewModel.leave()
                    advanceTimeBy(2)
                    if (roomFails) {
                        assertTrue(name, viewModel.state.value.leaveFailed)
                        assertEquals("$name: for another try", 0, closed())
                        messageDao.deleteChannelFailure = null
                        listing()
                        app.conversations.refresh("team")
                        runCurrent()
                    }

                    assertEquals("$name, Room fails: $roomFails", 1, closed())
                    assertFalse(name, viewModel.state.value.left)
                    assertFalse(name, lost in app.departed)
                    assertEquals(name, listOf("after it"), stored().map { it.body })
                    // Opened again from the chat: nothing is left to leave.
                    viewModel.load(lost)
                    runCurrent()
                    assertTrue(name, viewModel.state.value.closed)
                }
            }
        }
    }

    /** The shell takes the chat away and this screen with it: one that went back by itself too would close one more. */
    @Test
    fun aboutChannelLeavesItToTheShellAfterAConfirmedLeave() = runLostTest {
        val app = listedWithNames()
        about(app) { viewModel, closed ->
            viewModel.leave()
            advanceTimeBy(2)

            assertTrue(viewModel.state.value.left)
            assertTrue(lost in app.departed)
            assertEquals(0, closed())
            assertTrue(stored().isEmpty())
        }
    }

    /** What is there was written after the removal, and stays as after any: only a 204 would be about this leave. */
    @Test
    fun aLeaveOfAChannelThatIsKnownAsLostTakesNothingNewer() {
        for (way in listOf("a leave", "the event")) with(LostChannelsTest()) {
            runLostTest {
                val app = listedWithNames()
                channelsApi.leave = { throw refusal(404, "channel.not_found") }
                if (way == "a leave") app.membership.leave("team", lost)
                else {
                    app.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(lost)) }) })
                    app.messages.send(lost, "after it")
                }
                assertEquals(way, listOf("after it"), stored().map { it.body })

                assertEquals(way, LeaveResult.OUT, app.membership.leave("team", lost))
                runCurrent()

                assertEquals(way, listOf("after it"), stored().map { it.body })
                assertTrue(way, app.removals.notes.isEmpty())
                // With nothing there the empty chat closes, as after any leave.
                messageDao.messages.value = emptyList()
                assertEquals(way, LeaveResult.LEFT, app.membership.leave("team", lost))
                assertTrue(way, lost in app.departed)
            }
        }
    }

    /** Begun without names; a removal, a return and a new loss with names come before its answer. */
    @Test
    fun namesNotedWhileTheLeaveIsOutCount() = runLostTest {
        val app = loaded()
        channelsApi.byId = { throw refusal(404, "channel.not_found") }
        channelsApi.leave = {
            app.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(lost)) }) })
            app.conversations.refresh("team")
            assertNotNull(app.removals.noteOnDisk(tokens.signIns.currentId!!, lost, emptySet()))
            app.messages.send(lost, "after it")
            throw httpError(403)
        }

        app.membership.leave("team", lost)

        assertEquals(listOf("after it"), stored().map { it.body })
        assertFalse(lost in app.departed)
    }

    private suspend fun Process.removedByEvent() =
        sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(lost)) }) })

    /** The note of the leave is replaced, with names or without, and gone again: what is written after that is newer than any decision. */
    @Test
    fun aRemovalWhileTheLeaveIsOutLeavesWhatIsWrittenAfterIt() {
        val answers = mapOf<String, Process.() -> Throwable>(
            "out already" to { refusal(404, "channel.not_found") },
            "403, overtaken" to { httpError(403) },
            "no answer" to { IOException("offline") },
        )
        for ((name, answer) in answers) for (named in listOf(true, false)) for (writes in listOf(true, false)) with(LostChannelsTest()) {
            runLostTest {
                val case = "$name, names: $named, writes: $writes"
                val app = if (named) listedWithNames() else loaded()
                listing()
                channelsApi.byId = { throw refusal(404, "channel.not_found") }
                channelsApi.leave = {
                    app.removedByEvent()
                    if (writes) app.messages.send(lost, "newer")
                    throw app.answer()
                }

                assertEquals(case, if (writes) LeaveResult.OUT else LeaveResult.LEFT, app.membership.leave("team", lost))
                runCurrent()

                assertEquals(case, if (writes) listOf("newer") else emptyList(), stored().map { it.body })
                assertEquals(case, !writes, lost in app.departed)
                assertTrue(case, app.removals.notes.isEmpty())
            }
        }
    }

    /** The event's own deletion failed: it is repeated as the event's, and takes what is there then (UL-902). */
    @Test
    fun aRemovalThatRoomRefusedWhileTheLeaveIsOutTakesWhatIsThere() = runLostTest {
        val app = listedWithNames()
        listing()
        channelsApi.byId = { throw refusal(404, "channel.not_found") }
        channelsApi.leave = {
            messageDao.deleteChannelFailure = IOException("disk full")
            runCatching { app.removedByEvent() }
            messageDao.deleteChannelFailure = null
            app.messages.send(lost, "newer")
            throw refusal(404, "channel.not_found")
        }

        assertEquals(LeaveResult.LEFT, app.membership.leave("team", lost))

        assertGone(app)
    }

    /** The leave is noted over the removal, which then is done: the note of the leave allows nothing that came after it. */
    @Test
    fun aLeaveThatBeginsWhileTheEventIsHandledTakesNothingNewer() {
        for (end in listOf("out already", "not known")) for (restarts in listOf(false, true)) with(LostChannelsTest()) {
            runLostTest {
                val case = "$end, restarts: $restarts"
                val app = loaded()
                serverSaysOut()
                val answer = CompletableDeferred<Unit>()
                channelsApi.byId = { throw if (end == "not known") IOException("offline") else refusal(404, "channel.not_found") }
                channelsApi.leave = {
                    answer.await()
                    throw if (end == "not known") IOException("offline") else refusal(404, "channel.not_found")
                }
                lateinit var leaving: Deferred<LeaveResult>
                messageDao.afterClear = {
                    leaving = async(start = CoroutineStart.UNDISPATCHED) { app.membership.leave("team", lost) }
                    assertTrue(app.removals.of(lost)!!.held)
                }
                app.removedByEvent()
                messageDao.afterClear = {}
                app.messages.send(lost, "newer")
                answer.complete(Unit)
                runCurrent()

                assertEquals(case, if (end == "not known") LeaveResult.FAILED else LeaveResult.OUT, leaving.await())
                val next = if (restarts && end == "not known") process().also { it.start() } else app.also { it.sync.onState(ConnectionState.CONNECTED) }
                next.conversations.refresh("team")
                runCurrent()

                assertEquals(case, listOf("newer"), stored().map { it.body })
                assertTrue(case, next.removals.notes.isEmpty())
            }
        }
    }

    private suspend fun Process.held() = tokens.signIns.bound { sync.holdRemoval(this, lost) }

    private suspend fun TestScope.endsALeave(way: String, app: Process) = when (way) {
        "its screen goes" -> {
            channelsApi.leave = { awaitCancellation() }
            val leaving = launch(start = CoroutineStart.UNDISPATCHED) { app.membership.leave("team", lost) }
            assertTrue(app.removals.of(lost)!!.held)
            leaving.cancelAndJoin()
        }
        "refused" -> app.sync.releaseRemoval(app.held(), open = false)
        "not known, then another" -> repeat(2) { app.sync.releaseRemoval(app.held(), open = true) }
        else -> listOf(app.held(), app.held()).forEach { app.sync.releaseRemoval(it, open = true) }
    }

    /** The leave is over before the removal is: what it leaves noted allows nothing that came after the removal either. */
    @Test
    fun aLeaveThatEndsWhileTheEventIsHandledLeavesNothingNewerToTake() {
        for (way in listOf("its screen goes", "refused", "not known, then another", "two at once")) for (restarts in listOf(false, true)) with(LostChannelsTest()) {
            runLostTest {
                val app = loaded()
                serverSaysOut()
                messageDao.afterClear = { endsALeave(way, app) }
                app.removedByEvent()
                messageDao.afterClear = {}
                assertNotNull(way, app.removals.of(lost))
                app.messages.send(lost, "newer")

                val next = if (restarts) process().also { it.start() } else app.also { it.conversations.refresh("team") }
                runCurrent()

                assertEquals("$way, restarts: $restarts", listOf("newer"), stored().map { it.body })
                assertTrue(way, next.removals.notes.isEmpty())
            }
        }
    }

    /**
     * The removal is done, but the disk still has its note without names. A 403 of the channel is a loss only since the
     * background check: it takes what that has named itself, and by this note nothing. "Not found" repeats the removal (UL-902).
     */
    @Test
    fun aNoteWithoutNamesThatOutlivedItsRemovalGivesA403NoRight() {
        for (way in listOf("the event", "a leave during it", "that leave has ended")) for (notFound in listOf(false, true)) with(LostChannelsTest()) {
            runLostTest {
                val case = "$way, not found: $notFound"
                val app = loaded()
                listing()
                messageDao.afterClear = {
                    val held = if (way == "the event") null else app.held()
                    if (way == "that leave has ended") app.sync.releaseRemoval(held!!, open = true)
                    preferences.broken = "channels"
                }
                app.removedByEvent()
                messageDao.afterClear = {}
                app.messages.send(lost, "newer")
                messagesApi.accessAnswer = { if (notFound) refusal(404, "channel.not_found") else refusal(403, "channel.read_forbidden") }

                val next = process()
                preferences.broken = null
                assertNull(case, next.removals.of(lost)!!.only)
                next.start()
                next.conversations.refresh("team")
                runCurrent()

                assertEquals(case, listOf(lost), questions.distinct())
                assertEquals(case, if (notFound) emptyList() else listOf("newer"), stored().map { it.body })
                assertEquals("$case: it stays for who may act on it", !notFound, next.removals.of(lost) != null)
            }
        }
    }

    /** It is an answer about that channel only: the others are asked about too, also when nothing goes by its note. */
    @Test
    fun a403DoesNotEndTheRound() = runLostTest {
        val (app, ids) = withUnlisted(2)
        app.removals.note(tokens.signIns.currentId!!, ids.take(1))
        messagesApi.accessAnswer = { refusal(403, "channel.read_forbidden") }

        app.conversations.refresh("team")
        runCurrent()

        assertEquals(ids, questions)
        assertEquals(ids.take(1), messageDao.messages.value.map { it.channelId })
    }

    /** As before the background check: a removal that Room refused is repeated after "not found" only. */
    @Test
    fun a403DoesNotRepeatARemovalWithoutNames() = runLostTest {
        val app = loaded()
        listing()
        messageDao.deleteChannelFailure = IOException("disk full")
        runCatching { app.removedByEvent() }
        messageDao.deleteChannelFailure = null
        messagesApi.accessAnswer = { refusal(403, "channel.read_forbidden") }

        app.conversations.refresh("team")
        runCurrent()

        assertEquals(1, questions.size)
        assertEquals(3, stored().size)
        assertNotNull(app.removals.of(lost))

        serverSaysOut()
        advanceTimeBy(600_001)
        app.conversations.refresh("team")
        runCurrent()
        assertGone(app)
    }

    /** Nothing is there any more, so the leave ends as one; if Room refuses even that, its repetition takes nothing newer. */
    @Test
    fun anEmptyDeletionThatRoomRefusesAllowsNothingNewer() {
        for (way in listOf("names", "removed before", "removed during the leave")) for (restarts in listOf(false, true)) with(LostChannelsTest()) {
            runLostTest {
                val case = "$way, restarts: $restarts"
                val app = if (way == "names") listedWithNames() else loaded()
                serverSaysOut()
                if (way == "names") {
                    messageDao.messages.value = emptyList()
                    conversationDao.rows.value = emptyList()
                }
                if (way == "removed before") app.removedByEvent()
                channelsApi.leave = {
                    if (way == "removed during the leave") app.removedByEvent()
                    messageDao.deleteChannelFailure = IOException("disk full")
                    throw refusal(404, "channel.not_found")
                }
                channelsApi.byId = { throw refusal(404, "channel.not_found") }

                assertEquals(case, LeaveResult.FAILED, app.membership.leave("team", lost))
                assertNotNull(case, app.removals.of(lost)?.only)
                app.messages.send(lost, "newer")
                messageDao.deleteChannelFailure = null
                val next = if (restarts) process().also { it.start() } else app.also { it.conversations.refresh("team") }
                runCurrent()

                assertEquals(case, listOf("newer"), stored().map { it.body })
                assertTrue(case, next.removals.notes.isEmpty())
            }
        }
    }

    /** The user is out by their own word and the server's: everything goes, now or when Room can. */
    @Test
    fun aConfirmedLeaveOverARefusedDeletionTakesEverything() {
        for (roomFails in listOf(false, true)) for (restarts in listOf(false, true)) with(LostChannelsTest()) {
            runLostTest {
                val app = refusedByRoom()
                if (!roomFails) messageDao.deleteChannelFailure = null
                assertEquals(if (roomFails) LeaveResult.FAILED else LeaveResult.LEFT, app.membership.leave("team", lost))
                messageDao.deleteChannelFailure = null

                val next = if (restarts) process().also { it.start() } else app.also { it.conversations.refresh("team") }
                runCurrent()

                assertGone(next)
            }
        }
    }

    /** Done, but the disk still has the note: the next process takes what it names, not what came after. */
    @Test
    fun aDoneDeletionWhoseNoteStayedOnTheDiskTakesNothingNewer() = runLostTest {
        val app = loaded()
        serverSaysOut()
        messageDao.afterClear = { preferences.broken = "channels" }
        app.conversations.refresh("team")
        runCurrent()
        assertGone(app)
        messageDao.afterClear = {}
        app.messages.send(lost, "after it")
        preferences.broken = null

        val next = process()
        assertNotNull(next.removals.of(lost))
        next.start()
        runCurrent()

        assertEquals(listOf("after it"), stored().map { it.body })
        assertTrue(next.removals.notes.isEmpty())

        // No list has the channel, so nobody sees it: the start after that asks about it as about any lost channel.
        val third = process().also { it.start() }
        third.conversations.refresh("team")
        runCurrent()
        assertGone(third)
    }

    /** A leave begins while Room commits the deletion before it: that one takes only its own note away. */
    @Test
    fun aLeaveThatBeginsDuringTheDeletionKeepsItsNote() {
        for (way in listOf("a question", "the event")) for (open in listOf(true, false)) with(LostChannelsTest()) {
            runLostTest {
                val app = loaded()
                serverSaysOut()
                lateinit var held: PendingRemovals.Note
                messageDao.afterClear = { held = tokens.signIns.bound { app.sync.holdRemoval(this, lost) } }

                if (way == "a question") app.conversations.refresh("team")
                else app.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(lost)) }) })
                runCurrent()

                assertTrue(stored().isEmpty())
                assertSame("$way, $open", held, app.removals.of(lost))
                app.sync.releaseRemoval(held, open)
                assertEquals("$way: asked about later only when its end is not known", open, app.removals.of(lost) != null)
            }
        }
    }

    /** After a session that the server ended nothing else of the channel is on the device (UL-612). */
    @Test
    fun aChannelWithNothingButADraftIsAskedAbout() = runLostTest {
        val channels = (1..5).map { idOf("lost $it").toString() }
        fun drafts() = messageDao.drafts.value.map { it.channelId }
        messageDao.drafts.value = channels.map { DraftEntity("$ME", it, "", "d $it", "before", "typed") } +
            DraftEntity("$ADA", lost, "", "theirs", "before", "typed")
        listing(channels[4])
        val answers = mutableMapOf<String, HttpException?>(channels[1] to refusal(404, "channel.not_found"), channels[2] to refusal(429, "rate_limited"))
        messagesApi.accessAnswer = { answers[it] }
        val app = process()
        app.start()
        runCurrent()
        assertEquals("the lists come first", emptyList<String>(), questions)
        app.connect()
        runCurrent()
        assertEquals("one at a time, and none after a limit", channels.take(3), questions)
        assertEquals("one that is only in no list keeps it", channels - channels[1] + lost, drafts())
        answers.clear()
        advanceTimeBy(300_000)
        app.conversations.refresh("team")
        runCurrent()
        assertEquals("nor again soon; never one that is listed, or another person's", channels.take(4), questions.distinct())
        assertEquals("one that can be read waits", 1, questions.count { it == channels[0] })
        assertEquals(channels - channels[1] + lost, drafts())
    }

    @Test
    fun aRoomThatCannotSayWhatIsStoredHoldsUpNoNote() = runLostTest {
        val app = loaded()
        serverSaysOut()
        messageDao.storedChannelsFailure = IOException("disk")
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(emptyList<String>(), questions)
        app.removals.note(tokens.signIns.currentId!!, listOf(lost))

        app.conversations.refresh("team")
        runCurrent()

        assertGone(app)
        assertTrue(app.conversations.observe("team").first().isEmpty())
    }

    /** Nothing else happens on the device: the question comes by itself once Room answers again. */
    @Test
    fun aRoomThatCannotSayWhatIsStoredIsAskedAgain() = runLostTest {
        val app = loaded()
        app.sync.onState(ConnectionState.CONNECTED)
        runCurrent()
        serverSaysOut()
        messageDao.storedChannelsFailure = IOException("disk")
        app.messages.noteRefused(lost, ChannelAsk.Page)
        advanceTimeBy(3_600_000)
        assertEquals(emptyList<String>(), questions)
        messageDao.storedChannelsFailure = null
        advanceTimeBy(600_001)
        assertEquals(listOf(lost), questions)
    }

    /** Removed, and refused once more at "Try again": it is asked about like any other, and opens without a new connection or a list that has it. */
    @Test
    fun aRefusalAfterARemovalIsAskedAbout() = runLostTest {
        val app = loaded()
        app.sync.onState(ConnectionState.CONNECTED)
        serverSaysOut()
        app.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(lost)) }) })
        advanceTimeBy(3_600_000)
        questions.clear()
        var answers = 0
        messagesApi.accessAnswer = { if (answers++ == 0) noChannel() else if (answers < 4) IOException("offline") else null }
        app.messages.closedChannels.retry(lost)
        runCurrent()
        assertTrue(lost in app.messages.closedChannels)
        advanceTimeBy(60_000)
        assertEquals("the press, and the loop with its pauses", 4, questions.size)
        assertFalse(lost in app.messages.closedChannels)
    }

    /** The question that a refusal after the removal brings may open the channel, but takes nothing: the loss was known before what is there now (UL-1083). */
    @Test
    fun aRefusalAfterARemovalTakesNothingWrittenSince() {
        for ((status, code) in listOf(404 to "channel.not_found", 403 to "channel.read_forbidden")) with(LostChannelsTest()) {
            runLostTest {
                val app = loaded()
                app.sync.onState(ConnectionState.CONNECTED)
                serverSaysOut()
                messagesApi.accessAnswer = { refusal(status, code) }
                app.removedByEvent()
                assertEquals(emptyList<String>(), stored().map { it.body })
                app.messages.send(lost, "after it")
                threadWork.write("reply after it")

                repeat(2) {
                    app.messages.noteRefused(lost, ChannelAsk.Press)
                    advanceTimeBy(600_001)
                }

                assertEquals("each refusal", 2, questions.size)
                assertEquals(listOf("after it"), stored().map { it.body })
                assertEquals(setOf("reply after it"), threadWork.names)
                assertTrue(app.removals.notes.isEmpty())
                assertTrue(lost in app.messages.closedChannels)

                // Only the next process knows nothing of the removal: it asks anew, and names what is there.
                val next = process()
                next.start()
                next.conversations.refresh("team")
                advanceTimeBy(600_001)
                assertGone(next)
            }
        }
    }

    /** The order in which it was found: the event comes while the leave is out, and the leave then fails with a refusal. */
    @Test
    fun whatIsWrittenAfterALeaveThatARemovalOvertookStays() = runLostTest {
        val app = loaded()
        serverSaysOut()
        channelsApi.leave = {
            app.removedByEvent()
            throw refusal(404, "channel.not_found")
        }
        channelsApi.byId = { throw IOException("offline") }
        assertEquals(LeaveResult.FAILED, app.membership.leave("team", lost))
        app.messages.send(lost, "after it")

        app.conversations.refresh("team")
        advanceTimeBy(600_001)

        assertEquals(listOf(lost), questions)
        assertEquals(listOf("after it"), stored().map { it.body })
        assertTrue(app.removals.notes.isEmpty())
    }

    /** Room refuses what that answer deletes, and the user asks to leave, without a 204: the note of the check names nothing newer, so the leave takes nothing newer. */
    @Test
    fun aLeaveOverTheCheckOfARemovedChannelTakesNothingWrittenSince() = runLostTest {
        val app = loaded()
        serverSaysOut()
        app.removedByEvent()
        app.messages.send(lost, "after it")
        messageDao.deleteChannelFailure = IOException("disk full")
        app.messages.noteRefused(lost, ChannelAsk.Press)
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(emptySet<String>(), app.removals.of(lost)?.only)
        messageDao.deleteChannelFailure = null
        channelsApi.leave = { throw refusal(404, "channel.not_found") }

        assertEquals(LeaveResult.OUT, app.membership.leave("team", lost))

        assertEquals(listOf("after it"), stored().map { it.body })
        assertTrue(app.removals.notes.isEmpty())
    }

    /** Back in the channel since the removal: what is there is part of the next loss again. */
    @Test
    fun aLossAfterAReturnTakesWhatIsThere() = runLostTest {
        val app = loaded()
        app.sync.onState(ConnectionState.CONNECTED)
        app.removedByEvent()
        app.messages.send(lost, "after it")
        messagesApi.accessAnswer = { null }
        app.conversations.refresh("team")
        advanceTimeBy(600_001)
        assertEquals(listOf("after it"), stored().filter { it.seq == null }.map { it.body })

        serverSaysOut()
        app.messages.noteRefused(lost, ChannelAsk.Press)
        app.conversations.refresh("team")
        advanceTimeBy(600_001)

        assertGone(app)
    }

    /** The disk fails once, and so does every question: the next process still knows that the channel is closed. */
    @Test
    fun aClosureThatTheDiskMissedIsWrittenByTheLoop() = runLostTest {
        closedFile = preferences.file("closed")
        val app = loaded()
        app.sync.onState(ConnectionState.CONNECTED)
        advanceTimeBy(60_000)
        messagesApi.accessAnswer = { IOException("offline") }
        preferences.broken = "closed"
        app.messages.noteRefused(lost, ChannelAsk.Page)
        advanceTimeBy(60_000)
        assertEquals(emptySet<String>(), ClosedChannels(preferences.copyOfDisk().file("closed")).ids.value)
        preferences.broken = null
        advanceTimeBy(600_001)
        assertEquals(setOf(lost), ClosedChannels(preferences.copyOfDisk().file("closed")).ids.value)
    }

    // In any order.

    private enum class Take { EVENT, CONFIRMED_LEAVE, LEAVE, BACKGROUND }

    /**
     * Losses, events, leaves, returns and ends of the process in any order, while Room and the writes of the notes fail at
     * any of their steps. A message that was written after the loss was known goes only by who had that right before the
     * background check: the event, a confirmed leave, and "not found" for a note without names.
     */
    private inner class AnyOrder(private val scope: TestScope, private val random: Random) {
        private val log = mutableListOf<String>()
        private lateinit var app: Process
        private var inside = true
        private var written = 0

        /** Unsent, and whether it is newer than a loss that was known. */
        private val newer = mutableMapOf<String, Boolean>()

        /** A removal without names is owed: by this process, and by what the disk may still have. */
        private var wide = false
            set(value) {
                field = value
                if (value) diskWide = true
            }
        private var diskWide = false
        private var taking = Take.BACKGROUND
        private var asked: Triple<Exception?, PendingRemovals.Note?, Set<String>>? = null

        private fun unsent() = stored().filter { it.seq == null }.mapTo(mutableSetOf()) { it.body }
        private fun note() = app.removals.of(lost)
        private fun fail(what: String): Nothing = throw AssertionError("$what\n${log.joinToString("\n")}")

        /** The server let the user in: whatever was known of a loss is over. */
        private fun seen() = newer.keys.forEach { newer[it] = false }

        /** After every deletion, with who made it. */
        private fun deleted() {
            // Those that went out are no longer unsent, and nobody took them (UL-1079: an opened channel sends).
            newer -= messagesApi.server.mapTo(mutableSetOf()) { it.body }
            val gone = newer.keys - unsent()
            val (answer, note, there) = asked ?: Triple(null, null, emptySet())
            log += "  $taking deletes $gone, note ${note()?.let { it.only ?: "all" }}"
            for (id in gone) when (taking) {
                Take.EVENT, Take.CONFIRMED_LEAVE -> Unit
                Take.LEAVE -> if (newer[id] == true && !wide) fail("a leave took $id")
                Take.BACKGROUND -> {
                    if (id !in there) fail("$id was no part of the question")
                    if (note != null && note.only == null) {
                        if ((answer as HttpException).code() == 403) fail("a 403 took $id by a note without names")
                    } else if (newer[id] == true) {
                        fail("the background check took $id")
                    }
                }
            }
            newer -= gone
            // What the note allowed is done, or was never what allowed it.
            wide = false
            newer.keys.forEach { newer[it] = true }
        }

        private suspend fun write() {
            val body = "m${++written}"
            app.messages.send(lost, body)
            if (body in unsent()) newer[body] = !wide && (note()?.only != null || app.sync.isDone(lost))
        }

        private suspend fun event() {
            val before = taking
            taking = Take.EVENT
            inside = false
            wide = true
            val worked = runCatching { app.removedByEvent() }.isSuccess
            wide = !worked
            taking = before
        }

        private suspend fun leave() {
            val answer = random.nextInt(4)
            val during = random.nextInt(4)
            val known = note()?.only != null || app.sync.isDone(lost)
            channelsApi.leave = {
                when (during) {
                    0 -> event()
                    1 -> write()
                    else -> Unit
                }
                if (random.nextInt(4) == 0) preferences.failing = 1
                when (answer) {
                    0 -> throw httpError(403)
                    1 -> throw IOException("offline")
                    2 -> if (inside) throw IOException("lost answer").also { inside = false } else throw refusal(404, "channel.not_found")
                    else -> if (inside) inside = false else throw refusal(404, "channel.not_found")
                }
                taking = Take.CONFIRMED_LEAVE
                wide = true
            }
            if (!known) wide = true
            taking = Take.LEAVE
            val result = app.membership.leave("team", lost)
            log += "  leave $answer, during it $during: $result"
            taking = Take.BACKGROUND
            wide = note()?.let { it.only == null } == true && wide
            app.departed.closed(setOf(lost))
        }

        private suspend fun restart() {
            app = scope.process()
            // Nothing is known of a loss any more: the background check decides again, and names itself what it takes.
            if (note() == null) seen()
            if (note()?.let { it.only == null } == true && !diskWide) fail("the disk allows more than was decided")
            wide = note()?.let { it.only == null } == true
            app.start()
        }

        private suspend fun step() {
            val op = random.nextInt(15)
            log += "$op inside $inside, wide $wide/$diskWide, note ${note()?.let { it.only ?: "all" }}, $newer"
            when (op) {
                0, 1 -> write()
                2, 3 -> runCatching { app.conversations.refresh("team") }
                4 -> app.connect()
                5 -> inside = !inside
                6 -> event()
                7 -> leave()
                8 -> preferences.failing = random.nextInt(1, 4)
                9 -> preferences.broken = if (preferences.broken == null) "channels" else null
                // The next deletion: Room refuses it, a leave begins in it, or the end of its note does not reach the disk.
                10 -> messageDao.deleteChannelFailure = IOException("disk full").takeIf { messageDao.deleteChannelFailure == null }
                11 -> duringDeletion = {
                    val held = app.held()
                    if (random.nextBoolean()) app.sync.releaseRemoval(held, open = random.nextBoolean())
                }
                12 -> duringDeletion = { preferences.broken = "channels" }
                // A request that was on its way, or "Try again": the channel is asked about, also when it is removed already.
                13 -> if (!inside) app.messages.noteRefused(lost, ChannelAsk.Press)
                else -> restart()
            }
            scope.runCurrent()
            if (random.nextInt(3) == 0) scope.advanceTimeBy(random.nextLong(1, 700_000))
            settle()
        }

        private var duringDeletion: suspend () -> Unit = {}

        private fun settle() {
            val isWide = note()?.let { it.only == null } == true
            if (isWide && !wide) fail("a note without names outlives what it was for")
            wide = isWide
            // The disk has caught up, or still has what it had.
            val onDisk = PendingRemovals(preferences.copyOfDisk().file("channels")).of(lost)
            diskWide = wide || onDisk != null && onDisk.only == null
        }

        suspend fun run() {
            channelsApi.channels = {
                if (random.nextInt(5) == 0) throw IOException("list")
                if (inside) seen()
                if (inside) listOf(channel("general").copy(id = UUID.fromString(lost))) else emptyList()
            }
            channelsApi.byId = { throw if (inside || random.nextInt(3) == 0) IOException("offline") else refusal(404, "channel.not_found") }
            messagesApi.accessAnswer = {
                val answer = when {
                    random.nextInt(5) == 0 -> IOException("offline")
                    inside -> null
                    random.nextBoolean() -> refusal(403, "channel.read_forbidden")
                    else -> refusal(404, "channel.not_found")
                }
                asked = Triple(answer, note(), unsent())
                if (answer == null) seen()
                answer
            }
            messageDao.afterClear = {
                duringDeletion.also { duringDeletion = {} }()
                deleted()
            }
            app = scope.process()
            app.start()
            runCatching { app.conversations.refresh("team") }
            repeat(40) { step() }

            inside = false
            messageDao.deleteChannelFailure = null
            duringDeletion = {}
            preferences.broken = null
            preferences.failing = 0
            messagesApi.accessAnswer = { refusal(404, "channel.not_found").also { asked = Triple(it, note(), unsent()) } }
            channelsApi.channels = { emptyList() }
            repeat(2) {
                log += "at last"
                restart()
                app.conversations.refresh("team")
                scope.runCurrent()
                scope.advanceTimeBy(700_000)
            }
            if (stored().isNotEmpty() || app.removals.notes.isNotEmpty()) fail("not cleaned: ${unsent()}")
        }
    }

    @Test
    fun inAnyOrderNothingNewerGoesWhateverTheDiskHas() {
        for (seed in 1..(System.getenv("SEEDS")?.toInt() ?: 300)) with(LostChannelsTest()) {
            try {
                runLostTest { AnyOrder(this, Random(seed)).run() }
            } catch (error: Throwable) {
                throw AssertionError("seed $seed: ${error.message}", error)
            }
        }
    }
}
