package app.mobile

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.ChannelList200ResponseInner
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.GroupMembership
import app.mobile.chats.LeaveResult
import app.mobile.chats.MessageRepository
import app.mobile.chats.PendingRemovals
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.realtime.RealtimeSync.RemovalCause
import app.mobile.realtime.RealtimeSync.RemovalResult
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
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
import java.io.IOException
import java.util.UUID
import kotlin.concurrent.thread
import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlin.coroutines.EmptyCoroutineContext

/** A lost channel whose messages Room could not delete: they go later, unless the user is back (UL-902). */
@OptIn(ExperimentalCoroutinesApi::class)
class ChannelRemovalRetryTest {
    // What outlives a process.
    private val conversationDao = FakeConversationDao()
    private val messageDao = FakeMessageDao(conversationDao)
    private val preferences = FakePreferences()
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

    private val lost = CHANNEL.toString()
    private val other = idOf("other").toString()

    /** The app from its start to its end. */
    private inner class Process(scope: CoroutineScope, io: CoroutineContext) {
        val removals = PendingRemovals(preferences.file("channels"))
        val departed = DepartedChats()
        val access = ChannelAccess()
        val messages = MessageRepository(
            messageDao, SessionApi(messagesApi), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1_765_000_000_000L },
            tokens.signIns, departed, removals,
        )
        val conversations = ConversationRepository(
            conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
            access, removals,
        )
        val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns,
        )
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, removals = removals)
        val membership = GroupMembership(SessionApi(channelsApi), SessionApi(channelsApi), sync, messages, tokens.signIns, io)

        suspend fun start() = tokens.signIns.change {
            messages.onStart()
            sync.onStart()
        }

        suspend fun signOut() = tokens.signIns.change {
            sync.onSignOut()
            conversations.onSignOut()
            messages.onSignOut()
            tokens.save(null)
        }

        suspend fun removed(vararg ids: String) = runCatching {
            sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { ids.forEach { add(JsonPrimitive(it)) } }) })
        }
    }

    private var job = SupervisorJob()

    private fun TestScope.process(io: CoroutineContext = EmptyCoroutineContext): Process {
        job.cancel()
        job = SupervisorJob()
        return Process(CoroutineScope(job + StandardTestDispatcher(testScheduler)), io)
    }

    private fun TestScope.restarted(): Process {
        preferences.restart()
        return process()
    }

    private fun runRetryTest(test: suspend TestScope.() -> Unit) = runTest {
        try {
            test()
        } finally {
            job.cancel()
        }
    }

    private fun notFound(): Throwable = httpError(404, """{"code":"channel.not_found"}""")

    private fun listing(vararg ids: String) {
        channelsApi.channels = { ids.map { channel("general").copy(id = UUID.fromString(it)) } }
    }

    /** The channel is listed with two messages of the server and one that waits to be sent. */
    private suspend fun Process.loaded() {
        listing(lost)
        workspaces.refresh()
        conversations.refresh("team")
        messagesApi.seed(2)
        messages.refreshLatest(lost)
        messages.send(lost, "unsent")
    }

    /** The user is out, and Room deletes no messages. */
    private suspend fun Process.lostWithoutDeletion() {
        loaded()
        serverSaysOut()
        messageDao.deleteChannelFailure = IOException("disk full")
        removed(lost)
        assertEquals(3, stored().size)
    }

    private fun serverSaysOut() {
        listing()
        messagesApi.listFailure = ::notFound
    }

    private fun serverSaysIn() {
        listing(lost)
        messagesApi.listFailure = null
    }

    private fun stored(channelId: String = lost) = messageDao.messages.value.filter { it.channelId == channelId }

    private fun questions() = messagesApi.listArgs.size

    @Test
    fun aFailedDeleteIsRepeatedAfterARestart() = runRetryTest {
        process().lostWithoutDeletion()
        messageDao.deleteChannelFailure = null

        val next = restarted()
        next.start()
        runCurrent()

        assertTrue(stored().isEmpty())
        assertTrue(messageDao.history.value.isEmpty())
        assertTrue(next.removals.notes.isEmpty())
        assertTrue("and for the next one", restarted().removals.notes.isEmpty())
    }

    @Test
    fun aFailedDeleteIsRepeatedWhenTheListIsRefreshed() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        messageDao.deleteChannelFailure = null

        app.conversations.refresh("team")
        runCurrent()

        assertTrue(stored().isEmpty())
        assertTrue(app.removals.notes.isEmpty())
        assertFalse("the chat stays with its draft, as after any removal", lost in app.departed)
    }

    @Test
    fun aFailedDeleteIsRepeatedOnAConnectWhoseListFails() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        // What the first lists asked for is over.
        runCurrent()
        messageDao.deleteChannelFailure = null
        channelsApi.channels = { throw IOException("offline") }

        runCatching { app.sync.onConnected() }
        runCurrent()

        assertTrue(stored().isEmpty())
    }

    /** One question for each time something may have changed, and one after each of the growing pauses (UL-1055): never a tight loop. */
    @Test
    fun aRoomThatKeepsFailingIsAskedForEachListAndAfterGrowingPauses() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        app.sync.onState(ConnectionState.CONNECTED)
        runCurrent()
        val before = questions()

        app.conversations.refresh("team")
        runCurrent()
        assertEquals("the list", before + 1, questions())
        testScheduler.advanceTimeBy(600_000)
        runCurrent()

        assertEquals("after 80, 160 and 320 seconds: it had failed before", before + 4, questions())
        assertEquals(3, stored().size)
        assertNotNull(app.removals.of(lost))
    }

    @Test
    fun aFailedMessageDeleteStillUnlistsTheChannelAndAsksForTheList() = runRetryTest {
        val app = process()
        app.loaded()
        app.sync.onState(ConnectionState.CONNECTED)
        runCurrent()
        serverSaysOut()
        var lists = 0
        channelsApi.channels = { emptyList<ChannelList200ResponseInner>().also { lists++ } }
        messageDao.deleteChannelFailure = IOException("disk full")

        assertTrue("the failure is told", app.removed(lost).isFailure)

        assertTrue(app.conversations.observe("team").first().isEmpty())
        runCurrent()
        assertEquals(1, lists)
    }

    @Test
    fun aListRowThatCouldNotBeDeletedGoesLater() = runRetryTest {
        val app = process()
        app.loaded()
        messagesApi.listFailure = ::notFound
        conversationDao.beforeDelete = { throw IOException("disk full") }
        app.removed(lost)
        assertTrue(stored().isEmpty())
        assertEquals(1, conversationDao.rows.value.size)
        conversationDao.beforeDelete = {}

        val next = restarted()
        next.start()
        runCurrent()

        assertTrue(conversationDao.rows.value.isEmpty())
    }

    @Test
    fun theSecondOfTwoChannelsIsDeletedWhenTheFirstFails() = runRetryTest {
        val app = process()
        app.loaded()
        app.messages.send(other, "there")
        messageDao.deleteChannelFailure = IOException("disk full")
        messageDao.deleteChannelFailureOf = lost

        app.removed(lost, other)

        assertTrue(stored(other).isEmpty())
        assertEquals(listOf(lost), app.removals.notes.map { it.channelId })
    }

    @Test
    fun aRemovalThatWorkedLeavesNoNote() = runRetryTest {
        val app = process()
        app.loaded()

        app.removed(lost)

        assertTrue(stored().isEmpty())
        assertTrue(restarted().removals.notes.isEmpty())
    }

    /** The process may end in the middle of the deletion. */
    @Test
    fun theNoteIsOnTheDiskBeforeTheDeletion() = runRetryTest {
        val app = process()
        app.loaded()
        var noted = emptyList<String>()
        messageDao.afterClear = { noted = preferences.file("channels").read()!!.decodeToString().split('\n') }

        app.removed(lost)

        assertEquals(listOf("${tokens.signIns.currentId} $lost"), noted)
    }

    @Test
    fun accessGivenBackBeforeTheRetryKeepsTheMessages() = runRetryTest {
        process().lostWithoutDeletion()
        messageDao.deleteChannelFailure = null
        serverSaysIn()

        val next = restarted()
        next.start()
        runCurrent()

        assertEquals(3, stored().size)
        assertTrue(next.removals.notes.isEmpty())
    }

    /** Messages may have been missed while the user was out, so the rows that stayed are to be read again. */
    @Test
    fun theMessagesThatStayAreStale() = runRetryTest {
        val app = process()
        app.sync.onState(ConnectionState.CONNECTED)
        app.lostWithoutDeletion()
        assertEquals(1L, app.messages.unverifiedAt(lost, listOf(1, 2)))
        runCurrent()
        val doubted = mutableListOf<String>()
        val watching = launch { app.messages.doubts.collect(doubted::add) }
        messagesApi.listFailure = null

        app.conversations.refresh("team")
        runCurrent()
        watching.cancel()

        assertEquals(listOf(lost), doubted)
        assertEquals(3, stored().size)
    }

    @Test
    fun aLaterListWithTheChannelKeepsTheMessagesOnceTheChannelIsRead() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        // What the first lists asked for is over.
        runCurrent()
        messageDao.deleteChannelFailure = null
        serverSaysIn()
        val before = questions()

        app.conversations.refresh("team")
        runCurrent()

        assertEquals(3, stored().size)
        assertTrue(app.removals.notes.isEmpty())
        assertEquals("closed since the removal", before + 1, questions())
        assertFalse(lost in app.messages.closedChannels)
    }

    @Test
    fun aGroupOrADirectMessageInALaterListKeepsItsMessagesToo() = runRetryTest {
        val app = process()
        val group = groupConversation("Ada", "Alan")
        val direct = directMessage("Grace")
        channelsApi.groups = { listOf(group) }
        channelsApi.directMessages = { listOf(direct) }
        app.removals.note(tokens.signIns.currentId!!, listOf(group.channelId.toString(), direct.channelId.toString()))
        // Another list of the same refresh fails.
        channelsApi.channels = { throw IOException("offline") }

        runCatching { app.conversations.refresh("team") }

        assertTrue(app.removals.notes.isEmpty())
    }

    @Test
    fun aListAskedBeforeTheRemovalDoesNotCancelTheRetry() = runRetryTest {
        val app = process()
        app.loaded()
        val release = CompletableDeferred<Unit>()
        val before = channelsApi.channels
        channelsApi.channels = { key -> before(key).also { release.await() } }
        launch { app.conversations.refresh("team") }
        runCurrent()
        messagesApi.listFailure = ::notFound
        messageDao.deleteChannelFailure = IOException("disk full")
        app.removed(lost)
        messageDao.deleteChannelFailure = null

        release.complete(Unit)
        runCurrent()

        assertTrue(stored().isEmpty())
        assertTrue(app.conversations.observe("team").first().isEmpty())
    }

    /** A 404 of a proxy, a 5xx, no network: nothing is deleted, and the next occasion after a pause asks again. */
    @Test
    fun withoutAClearAnswerNothingIsDeleted() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        messageDao.deleteChannelFailure = null
        for (unclear in listOf(httpError(404), httpError(403), bareError(404), bareError(403), httpError(500), IOException("offline"))) {
            messagesApi.listFailure = { unclear }
            app.conversations.refresh("team")
            runCurrent()
            assertEquals("$unclear", 3, stored().size)
            assertNotNull("$unclear", app.removals.of(lost))
            testScheduler.advanceTimeBy(600_000)
        }
        messagesApi.listFailure = ::notFound

        app.conversations.refresh("team")
        runCurrent()

        assertTrue(stored().isEmpty())
    }

    private suspend fun Process.liveMessage() {
        val message = Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), serverMessage(3))
        sync.onEvent("message:new", buildJsonObject { put("message", message) })
    }

    /** [sign] came while the user was out all the time: only the server's word counts, whatever asks for it. */
    private fun outInSpiteOf(sign: suspend Process.() -> Unit) {
        val occasions = mapOf<String, suspend ChannelRemovalRetryTest.(TestScope, Process) -> Process>(
            "restart" to { scope, _ -> scope.restarted().also { it.start() } },
            "list" to { _, app -> app.also { it.conversations.refresh("team") } },
            "connect" to { _, app ->
                channelsApi.channels = { throw IOException("offline") }
                app.also { runCatching { it.sync.onConnected() } }
            },
        )
        for ((name, occasion) in occasions) with(ChannelRemovalRetryTest()) {
            runRetryTest {
                val app = process()
                app.lostWithoutDeletion()
                runCurrent()
                app.sign()
                messageDao.deleteChannelFailure = null

                val asking = occasion(this, app)
                runCurrent()

                assertEquals(name, emptyList<MessageEntity>(), stored())
                assertTrue(name, asking.removals.notes.isEmpty())
            }
        }
    }

    @Test
    fun aKeyPressInTheOpenChatDoesNotKeepTheMessages() = outInSpiteOf { messages.noteWriting(lost) }

    /** It has nowhere to go, as in a leave that the server confirms after the tap. */
    @Test
    fun aMessageWrittenAfterTheRemovalGoesToo() = outInSpiteOf { messages.send(lost, "written after it") }

    @Test
    fun aLateLiveEventDoesNotKeepTheMessages() = outInSpiteOf { liveMessage() }

    @Test
    fun backInWithAnEventBeforeTheRetryKeepsTheMessages() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        runCurrent()
        messageDao.deleteChannelFailure = null
        serverSaysIn()
        app.liveMessage()
        assertNotNull(app.removals.of(lost))
        // No list tells of it: the retry's own answer does.
        channelsApi.channels = { throw IOException("offline") }

        runCatching { app.sync.onConnected() }
        runCurrent()

        assertTrue(stored().any { it.body == "unsent" })
        assertTrue(stored().size >= 3)
        assertTrue(app.removals.notes.isEmpty())
    }

    /** A change that comes while the server is asked: its "not found" may be older. */
    private fun changedDuringTheQuestion(noteStays: Boolean, change: suspend Process.() -> Unit) = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        // What the first lists asked for is over: one question is out below.
        runCurrent()
        messageDao.deleteChannelFailure = null
        val release = CompletableDeferred<Unit>()
        messagesApi.beforeList = { _, _, _ -> release.await() }
        app.conversations.refresh("team")
        runCurrent()

        app.change()
        release.complete(Unit)
        runCurrent()

        assertEquals(3, stored().size)
        assertEquals(noteStays, app.removals.of(lost) != null)
    }

    @Test
    fun typingDuringTheQuestionIsAskedAboutTheNextTime() = changedDuringTheQuestion(noteStays = true) { messages.noteWriting(lost) }

    /** The event alone: a message would be stored beside the others. */
    @Test
    fun aLiveEventDuringTheQuestionIsAskedAboutTheNextTime() = changedDuringTheQuestion(noteStays = true) {
        sync.onEvent("mention:new", buildJsonObject { put("channelId", lost) })
    }

    @Test
    fun aListWithTheChannelDuringTheQuestionKeepsTheMessages() = changedDuringTheQuestion(noteStays = false) {
        serverSaysIn()
        conversations.refresh("team")
    }

    /** Another list of the same refresh fails: only the note tells of the answer. */
    @Test
    fun aListThatIsNotStoredDuringTheQuestionKeepsTheMessages() = changedDuringTheQuestion(noteStays = false) {
        removals.returned(removals.notes, listOf(lost))
    }

    /** It was asked for before the removal, so the note stays; the server is asked again the next time. */
    @Test
    fun anOlderAnswerDuringTheQuestionIsAskedAboutTheNextTime() = changedDuringTheQuestion(noteStays = true) { access.note(lost) }

    @Test
    fun aRemovalDuringTheQuestionIsAskedAboutTheNextTime() = changedDuringTheQuestion(noteStays = true) {
        messageDao.deleteChannelFailure = IOException("disk full")
        removed(lost)
        messageDao.deleteChannelFailure = null
    }

    /** Its answer came while the server was asked about the one before it. */
    @Test
    fun aNoteThatIsGoneByItsTurnIsNotAskedAbout() = runRetryTest {
        val app = process()
        app.removals.note(tokens.signIns.currentId!!, listOf(lost, other))
        val release = CompletableDeferred<Unit>()
        messagesApi.beforeList = { _, _, _ -> release.await() }
        app.start()
        runCurrent()
        val before = questions()
        app.removals.returned(app.removals.notes, listOf(other))

        release.complete(Unit)
        runCurrent()

        assertEquals(before, questions())
    }

    @Test
    fun signOutBeforeTheRetryLeavesNothingToRepeat() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()

        app.signOut()

        assertTrue(app.removals.notes.isEmpty())
        assertTrue(restarted().removals.notes.isEmpty())
    }

    /** Room failed at the end of the session too: the note is still there, and the next user reads that channel. */
    @Test
    fun aNoteOfAnotherSignInIsNeverActedOn() = runRetryTest {
        process().lostWithoutDeletion()
        messageDao.deleteChannelFailure = null
        tokens.save(null)
        tokens.save(Tokens("access-2", "refresh-2"))
        listing(lost)
        val before = questions()

        val next = restarted()
        next.start()
        next.conversations.refresh("team")
        runCurrent()

        assertEquals(before, questions())
        assertTrue(stored().isNotEmpty())
    }

    @Test
    fun aSignOutDuringTheQuestionDeletesNothingOfTheNextUser() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        messageDao.deleteChannelFailure = null
        val release = CompletableDeferred<Unit>()
        messagesApi.beforeList = { _, _, _ -> release.await() }
        app.conversations.refresh("team")
        runCurrent()
        app.signOut()
        tokens.save(Tokens("access-2", "refresh-2"))
        messageDao.upsert(listOf(row()))

        release.complete(Unit)
        runCurrent()

        assertEquals(1, stored().size)
    }

    private fun row() = MessageEntity(
        authorId = idOf("user:Ada").toString(), clientMsgId = "c", channelId = lost, id = "m", seq = 1, body = "theirs", createdAt = 1,
        editedAt = null, deleted = false, deletedByModerator = false, version = 1, status = MessageStatus.SENT,
    )

    @Test
    fun aNoteThatCannotBeWrittenStillDeletesNowAndIsKeptForThisProcess() = runRetryTest {
        val app = process()
        app.loaded()
        app.messages.send(other, "there")
        serverSaysOut()
        preferences.fails = true
        messageDao.deleteChannelFailure = IOException("disk full")
        messageDao.deleteChannelFailureOf = lost
        app.removed(lost, other)
        assertTrue(stored(other).isEmpty())
        assertEquals(3, stored().size)
        messageDao.deleteChannelFailure = null

        app.conversations.refresh("team")
        runCurrent()

        assertTrue(stored().isEmpty())
    }

    @Test
    fun aNoteThatDidNotReachTheDiskIsWrittenAtTheNextOccasion() = runRetryTest {
        val app = process()
        preferences.broken = "channels"
        app.lostWithoutDeletion()
        preferences.broken = null

        app.conversations.refresh("team")
        runCurrent()

        assertNotNull(restarted().removals.of(lost))
    }

    @Test
    fun aLeaveWhoseDeletionFailedIsFinishedAtTheNextStartWithoutAnotherRequest() = runRetryTest {
        val app = process()
        app.loaded()
        serverSaysOut()
        messageDao.deleteChannelFailure = IOException("disk full")
        assertEquals(LeaveResult.FAILED, app.membership.leave("team", lost))
        assertEquals(3, stored().size)
        messageDao.deleteChannelFailure = null

        val next = restarted()
        next.start()
        runCurrent()

        assertTrue(stored().isEmpty())
        assertTrue(conversationDao.rows.value.isEmpty())
        assertEquals(1, channelsApi.leftChannels.size)
    }

    /** "About channel" stays open after a failed leave, and closes by this count. */
    @Test
    fun aRetryThatEmptiesTheDeviceCountsAsARemoval() = runRetryTest {
        val app = process()
        app.loaded()
        serverSaysOut()
        messageDao.deleteChannelFailure = IOException("disk full")
        val before = app.membership.removals(lost)
        app.membership.leave("team", lost)
        assertFalse(app.membership.isRemoved(lost, before))
        messageDao.deleteChannelFailure = null

        app.conversations.refresh("team")
        runCurrent()

        assertTrue(app.membership.isRemoved(lost, before))
    }

    @Test
    fun aLeaveThatIsNotConfirmedLeavesNoNoteAndKeepsAnEarlierOne() = runRetryTest {
        val app = process()
        app.loaded()

        assertEquals(RemovalResult.NOTHING_DELETED, app.sync.removeMembership(lost, RemovalCause.CONFIRMED_LEAVE) { false })
        assertNull(app.removals.of(lost))

        app.removals.note(tokens.signIns.currentId!!, listOf(lost))
        assertEquals(RemovalResult.NOTHING_DELETED, app.sync.removeMembership(lost, RemovalCause.CONFIRMED_LEAVE) { false })
        assertNotNull(app.removals.of(lost))
        assertEquals(3, stored().size)
    }

    /** The note was dropped, and the disk kept it: what goes then is what `channel:removed` takes, and only when the user is out. */
    @Test
    fun aRefusedRemovalWhoseNoteStayedOnTheDiskEndsAsTheServerSays() {
        suspend fun ChannelRemovalRetryTest.refused(scope: TestScope): Process = with(scope) {
            val app = process()
            app.loaded()
            val note = app.removals.note(tokens.signIns.currentId!!, listOf(lost)).single()
            preferences.fails = true
            app.removals.drop(note)
            assertNull(app.removals.of(lost))
            preferences.fails = false
            restarted().also { assertNotNull(it.removals.of(lost)) }
        }

        fun ChannelRemovalRetryTest.left() = listOf(messageDao.messages.value, messageDao.history.value, conversationDao.rows.value)

        lateinit var removed: List<Any>
        with(ChannelRemovalRetryTest()) {
            runRetryTest {
                val app = process()
                app.loaded()
                serverSaysOut()
                app.removed(lost)
                runCurrent()
                removed = left()
            }
        }
        with(ChannelRemovalRetryTest()) {
            runRetryTest {
                val next = refused(this)
                serverSaysOut()
                next.start()
                runCurrent()
                assertEquals(removed, left())
                assertFalse("the chat stays with its draft", lost in next.departed)
            }
        }
        with(ChannelRemovalRetryTest()) {
            runRetryTest {
                val next = refused(this)
                next.start()
                runCurrent()
                assertEquals(3, stored().size)
                assertEquals(1, conversationDao.rows.value.size)
                assertTrue(next.removals.notes.isEmpty())
            }
        }
    }

    /** One that Room kept from being cleared would else stand in for the note of this sign-in. */
    @Test
    fun aLeaveIsNotedOverANoteOfAnotherSignIn() = runRetryTest {
        val app = process()
        app.loaded()
        app.removals.note("ended", listOf(lost))
        messageDao.deleteChannelFailure = IOException("disk full")

        app.membership.leave("team", lost)

        assertEquals(listOf(tokens.signIns.currentId), app.removals.notes.map { it.signInId })
    }

    @Test
    fun aLeaveThatWorkedLeavesNoNote() = runRetryTest {
        val app = process()
        app.loaded()

        assertEquals(LeaveResult.LEFT, app.membership.leave("team", lost))

        assertTrue(restarted().removals.notes.isEmpty())
    }

    /** The caller is the main thread, and the removal writes its note to the disk under every lock. */
    @Test
    fun aLeaveDeletesOnTheThreadsOfTheDisk() = runRetryTest {
        val io = StandardTestDispatcher(testScheduler, "io")
        val app = process(io)
        app.loaded()
        var deletedOn: Any? = null
        messageDao.afterClear = { deletedOn = currentCoroutineContext()[ContinuationInterceptor] }

        assertEquals(LeaveResult.LEFT, app.membership.leave("team", lost))

        assertEquals(io, deletedOn)
    }

    @Test
    fun aLeaveOnRealThreadsWorks() = runRetryTest {
        val app = process(Dispatchers.IO)
        app.loaded()

        assertEquals(LeaveResult.LEFT, app.membership.leave("team", lost))

        assertTrue(stored().isEmpty())
        assertTrue(app.removals.notes.isEmpty())
    }

    /** The screen goes while the deletion has not begun: nothing is deleted. Once it has, it runs to its end. */
    @Test
    fun aLeaveThatIsCancelledOnTheOtherThreadIsWholeOrNothing() {
        for (begun in listOf(false, true)) with(ChannelRemovalRetryTest()) {
            runRetryTest {
                val app = process(StandardTestDispatcher(testScheduler, "io"))
                app.loaded()
                val reached = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                messageDao.afterClear = {
                    reached.complete(Unit)
                    release.await()
                }
                if (!begun) channelsApi.leave = { reached.complete(Unit) }
                val leaving = launch { app.membership.leave("team", lost) }
                reached.await()

                leaving.cancel()
                release.complete(Unit)
                leaving.join()

                assertEquals(if (begun) 0 else 3, stored().size)
                assertEquals(begun, lost in app.departed)
                assertEquals("asked about later when it had not begun", begun, app.removals.notes.isEmpty())
            }
        }
    }

    // A leave whose answer was lost (UL-941).

    /** The group is loaded, and the server can be asked for nothing. */
    private suspend fun Process.loadedAndOffline() {
        loaded()
        channelsApi.leave = { throw IOException("offline") }
        channelsApi.byId = { throw IOException("offline") }
        messagesApi.listFailure = { IOException("offline") }
    }

    private suspend fun Process.leaveWithoutAnAnswer() {
        loadedAndOffline()
        assertEquals(LeaveResult.FAILED, membership.leave("team", lost))
        assertEquals(3, stored().size)
    }

    @Test
    fun aLostLeaveIsFinishedOnceTheServerSaysOut() {
        for (restarts in listOf(false, true)) with(ChannelRemovalRetryTest()) {
            runRetryTest {
                val app = process()
                app.leaveWithoutAnAnswer()
                serverSaysOut()

                val asking = if (restarts) restarted().also { it.start() } else app.also { it.conversations.refresh("team") }
                runCurrent()

                assertTrue(stored().isEmpty())
                assertTrue(asking.removals.notes.isEmpty())
                assertEquals("the leave is never repeated", 1, channelsApi.leftChannels.size)
                assertFalse("the user was told that it failed: the open chat keeps its draft", lost in asking.departed)
            }
        }
    }

    @Test
    fun aLostLeaveOfAGroupTheUserIsStillInDeletesNothing() = runRetryTest {
        val app = process()
        app.leaveWithoutAnAnswer()
        app.messages.send(lost, "staying")
        messagesApi.listFailure = null

        app.sync.start()
        runCurrent()

        assertTrue(stored().any { it.body == "staying" })
        assertTrue(stored().any { it.body == "unsent" })
        assertTrue(app.removals.notes.isEmpty())
    }

    private suspend fun RealtimeSync.start() = tokens.signIns.change { onStart() }

    @Test
    fun aLostLeaveWaitsForAClearAnswer() = runRetryTest {
        val app = process()
        app.leaveWithoutAnAnswer()

        // A list without the group is no answer.
        listing()
        app.conversations.refresh("team")
        runCurrent()

        assertEquals(3, stored().size)
        assertNotNull(app.removals.of(lost))
    }

    /** The same rule as after any removal: it has nowhere to go. */
    @Test
    fun whatIsWrittenAfterALostLeaveGoesWhenTheServerSaysOut() = runRetryTest {
        val app = process()
        app.leaveWithoutAnAnswer()
        app.messages.send(lost, "after it")
        serverSaysOut()

        app.conversations.refresh("team")
        runCurrent()

        assertTrue(stored().isEmpty())
    }

    @Test
    fun aProcessThatEndsWhileTheLeaveIsOutAsksAtTheNextStart() = runRetryTest {
        val app = process()
        app.loadedAndOffline()
        channelsApi.leave = { awaitCancellation() }
        val leaving = launch { app.membership.leave("team", lost) }
        runCurrent()
        // The process ends: nothing of it runs any more, and the disk is as it is.
        val next = restarted()
        serverSaysOut()

        next.start()
        runCurrent()
        leaving.cancel()

        assertTrue(stored().isEmpty())
    }

    /** The server had not handled the leave yet: neither answer says how it ended. */
    @Test
    fun aListAskedWhileTheLeaveIsOutDoesNotDropIt() {
        for (late in listOf(false, true)) with(ChannelRemovalRetryTest()) {
            runRetryTest {
                val app = process()
                app.loadedAndOffline()
                val answer = CompletableDeferred<Unit>()
                val list = CompletableDeferred<Unit>()
                channelsApi.leave = {
                    answer.await()
                    throw IOException("the answer is lost")
                }
                val leaving = launch { app.membership.leave("team", lost) }
                runCurrent()
                val lists = channelsApi.channels
                channelsApi.channels = { key -> lists(key).also { if (late) list.await() } }
                val reading = launch { app.conversations.refresh("team") }
                runCurrent()
                assertNotNull(app.removals.of(lost))

                answer.complete(Unit)
                leaving.join()
                list.complete(Unit)
                reading.join()

                assertNotNull("late: $late", app.removals.of(lost))
            }
        }
    }

    @Test
    fun nothingIsAskedByTheNoteWhileTheLeaveIsOut() = runRetryTest {
        val app = process()
        app.loadedAndOffline()
        runCurrent()
        val answer = CompletableDeferred<Unit>()
        channelsApi.leave = { answer.await() }
        val leaving = launch { app.membership.leave("team", lost) }
        runCurrent()
        val before = questions()

        app.sync.start()
        runCurrent()

        assertEquals(before, questions())
        answer.complete(Unit)
        leaving.join()
        assertTrue(app.removals.notes.isEmpty())
    }

    @Test
    fun aLeaveThatTheServerRefusesLeavesNoNoteButKeepsAnEarlierOne() {
        for (earlier in listOf(false, true)) for (refused in listOf(false, true)) with(ChannelRemovalRetryTest()) {
            runRetryTest {
                val app = process()
                app.loaded()
                if (earlier) app.removals.note(tokens.signIns.currentId!!, listOf(lost))
                // Refused, or no answer and then "in the group".
                channelsApi.leave = { throw if (refused) httpError(429) else IOException("offline") }
                channelsApi.byId = { channelDetails("GROUP") }

                assertEquals(LeaveResult.FAILED, app.membership.leave("team", lost))

                assertEquals("$earlier $refused", earlier, app.removals.of(lost) != null)
                assertEquals("$earlier $refused", earlier, restarted().removals.of(lost) != null)
            }
        }
    }

    @Test
    fun aSecondTryThatWorksLeavesNoNote() = runRetryTest {
        val app = process()
        app.leaveWithoutAnAnswer()
        channelsApi.leave = {}

        assertEquals(LeaveResult.LEFT, app.membership.leave("team", lost))

        assertTrue(app.removals.notes.isEmpty())
    }

    /** The screen went: the leave may have reached the server all the same. */
    @Test
    fun aLeaveCancelledWhileItIsOutIsAskedAboutLater() = runRetryTest {
        val app = process()
        app.loadedAndOffline()
        channelsApi.leave = { awaitCancellation() }
        val leaving = launch { app.membership.leave("team", lost) }
        runCurrent()

        leaving.cancel()
        leaving.join()
        serverSaysOut()
        app.conversations.refresh("team")
        runCurrent()

        assertTrue(stored().isEmpty())
    }

    /** The event emptied the device: what is written in the open chat after it is not to go by this leave. */
    @Test
    fun aRemovalThatWorkedWhileTheLeaveIsOutLeavesNoNote() = runRetryTest {
        val app = process()
        app.loadedAndOffline()
        channelsApi.leave = {
            app.removed(lost)
            throw IOException("the answer is lost")
        }

        assertEquals(LeaveResult.FAILED, app.membership.leave("team", lost))

        assertTrue(app.removals.notes.isEmpty())
    }

    @Test
    fun aSignOutWhileTheLeaveIsOutLeavesNoNoteForTheNextUser() = runRetryTest {
        val app = process()
        app.loadedAndOffline()
        val answer = CompletableDeferred<Unit>()
        channelsApi.leave = {
            answer.await()
            throw IOException("offline")
        }
        var result: LeaveResult? = null
        val leaving = launch { result = app.membership.leave("team", lost) }
        runCurrent()
        app.signOut()
        tokens.save(Tokens("access-2", "refresh-2"))

        answer.complete(Unit)
        leaving.join()

        assertEquals(LeaveResult.ABANDONED, result)
        assertTrue(app.removals.notes.isEmpty())
        assertTrue(restarted().removals.notes.isEmpty())
    }

    @Test
    fun aLeaveIsNotNotedForASignInThatCameMeanwhile() = runRetryTest {
        val app = process()

        val held = runCatching {
            tokens.signIns.bound {
                tokens.save(Tokens("access-2", "refresh-2"))
                app.sync.holdRemoval(this, lost)
            }
        }

        assertTrue(held.isFailure)
        assertTrue(app.removals.notes.isEmpty())
    }

    /**
     * At the lock of the notes, which the caller has. BLOCKED alone may be any other lock, such as one of the class
     * loader, before the leave has even taken its sign-in.
     */
    private fun Thread.waitsToHold(): Boolean {
        val at = stackTrace.firstOrNull() ?: return false
        return at.className == PendingRemovals::class.java.name && at.methodName == "hold" && state == Thread.State.BLOCKED
    }

    private fun Thread.awaitHold() {
        val deadline = System.nanoTime() + 10_000_000_000
        while (!waitsToHold()) {
            check(isAlive && System.nanoTime() < deadline) { "the leave never came to the lock: ${stackTrace.firstOrNull()}" }
            Thread.yield()
        }
    }

    /** The leave is about to be noted when the user signs out, and the next one leaves the same group. */
    @Test
    fun aLateLeaveDoesNotReplaceTheNoteOfTheNextSignIn() = runRetryTest {
        val app = process()
        var late: Result<Unit>? = null
        val leaving = thread(start = false) {
            late = runCatching { runBlocking { tokens.signIns.bound { app.sync.holdRemoval(this, lost) } } }
        }
        val next = synchronized(app.removals) {
            leaving.start()
            leaving.awaitHold()
            tokens.save(null)
            tokens.save(Tokens("access-2", "refresh-2"))
            runBlocking { tokens.signIns.bound { app.sync.holdRemoval(this, lost) } }
        }
        leaving.join()

        assertTrue(late!!.isFailure)
        assertSame(next, app.removals.notes.single())
    }

    /** It never goes back while the sign-in lasts, whatever becomes of the notes. */
    @Test
    fun everyLeaveAndRemovalCountsUntilTheSignOut() = runRetryTest {
        val app = process()
        val signIn = tokens.signIns.currentId!!
        val seen = mutableListOf(app.removals.changes(lost))
        fun counted(name: String) {
            seen += app.removals.changes(lost.uppercase())
            assertTrue(name, seen.last() > seen[seen.size - 2])
        }

        app.removals.note(signIn, listOf(lost.uppercase()))
        counted("a removal")
        app.removals.returned(app.removals.notes, listOf(lost))
        counted("a read that takes it away")
        val leave = app.removals.hold(lost) { signIn }
        counted("a leave begins")
        app.removals.release(leave, open = false)
        counted("and ends")
        assertTrue(app.removals.notes.isEmpty())
        val done = app.removals.note(signIn, listOf(lost)).single()
        counted("another removal")
        app.removals.finish(done)
        counted("that is done")
        assertTrue(app.removals.notes.isEmpty())
        app.removals.note(signIn, listOf(lost))
        assertEquals("of its own channel", 0, app.removals.changes(other))

        app.signOut()
        assertEquals(0, app.removals.changes(lost))
    }

    /** A leave begins right when an answer is compared: it waits for the decision, and the note of that is not its own. */
    @Test
    fun aLeaveThatBeginsDuringTheComparisonWaitsForTheDecision() {
        for (left in listOf(true, false)) with(ChannelRemovalRetryTest()) {
            runRetryTest {
                val app = process()
                app.loaded()
                var held: PendingRemovals.Note? = null
                val leaving = thread(start = false) { held = runBlocking { tokens.signIns.bound { app.sync.holdRemoval(this, lost) } } }
                // The deletion goes on only once the leave is noted.
                messageDao.afterClear = { leaving.join() }
                val asNoted = {
                    leaving.start()
                    leaving.awaitHold()
                    true
                }

                val removed = app.sync.removeMembership(lost, RemovalCause.LOSS, isAsNoted = asNoted) {
                    assertTrue("not before the decision", leaving.waitsToHold())
                    left
                }
                leaving.join()

                assertEquals(if (left) RemovalResult.CHAT_STAYS else RemovalResult.NOTHING_DELETED, removed)
                assertSame(held, app.removals.notes.single())
                assertEquals(if (left) 0 else 3, stored().size)
            }
        }
    }

    /** Noted after the sign-out had cleared the notes, and before the session was gone. */
    @Test
    fun aNoteOfAnEndedSignInDoesNotStayForEver() = runRetryTest {
        val app = process()
        app.removals.note("ended", listOf(lost))
        app.removals.note(tokens.signIns.currentId!!, listOf(other))
        messagesApi.listFailure = { IOException("offline") }

        app.start()
        runCurrent()

        assertEquals(listOf(other), app.removals.notes.map { it.channelId })
        assertEquals(listOf(other), restarted().removals.notes.map { it.channelId })
    }

    @Test
    fun twoLostLeavesAreFinishedEachByItsOwnAnswer() = runRetryTest {
        val app = process()
        app.loaded()
        app.messages.send(other, "there")
        // What the first list asked for is over.
        listing(lost, other)
        app.conversations.refresh("team")
        runCurrent()
        channelsApi.leave = { throw IOException("offline") }
        channelsApi.byId = { throw IOException("offline") }
        app.membership.leave("team", lost)
        app.membership.leave("team", other)
        assertEquals(setOf(lost, other), app.removals.notes.map { it.channelId }.toSet())
        // The user is still in the one, and out of the other.
        listing(other)
        messagesApi.listFailure = ::notFound

        app.conversations.refresh("team")
        runCurrent()

        assertTrue(stored().isEmpty())
        assertEquals(1, stored(other).size)
        assertTrue(app.removals.notes.isEmpty())
    }
}
