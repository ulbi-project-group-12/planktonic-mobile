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
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID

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
    private inner class Process(scope: CoroutineScope) {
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
        val membership = GroupMembership(SessionApi(channelsApi), SessionApi(channelsApi), sync, messages, tokens.signIns)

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

    private fun TestScope.process(): Process {
        job.cancel()
        job = SupervisorJob()
        return Process(CoroutineScope(job + StandardTestDispatcher(testScheduler)))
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

    /** One question for each time something may have changed: a Room that keeps failing is no loop. */
    @Test
    fun aRoomThatKeepsFailingIsAskedOnceForEachList() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        app.sync.onState(ConnectionState.CONNECTED)
        runCurrent()
        val before = questions()

        app.conversations.refresh("team")
        testScheduler.advanceTimeBy(600_000)
        runCurrent()

        assertEquals(before + 1, questions())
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
    fun aLaterListWithTheChannelKeepsTheMessagesWhateverTheServerSaysThen() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        messageDao.deleteChannelFailure = null
        listing(lost)
        val before = questions()

        app.conversations.refresh("team")
        runCurrent()

        assertEquals(3, stored().size)
        assertTrue(app.removals.notes.isEmpty())
        assertEquals(before, questions())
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

    /** A 404 of a proxy, a 5xx, no network: nothing is deleted, and the next occasion asks again. */
    @Test
    fun withoutAClearAnswerNothingIsDeleted() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        messageDao.deleteChannelFailure = null
        for (unclear in listOf(httpError(404), httpError(403), httpError(500), IOException("offline"))) {
            messagesApi.listFailure = { unclear }
            app.conversations.refresh("team")
            runCurrent()
            assertEquals("$unclear", 3, stored().size)
            assertNotNull("$unclear", app.removals.of(lost))
        }
        messagesApi.listFailure = ::notFound

        app.conversations.refresh("team")
        runCurrent()

        assertTrue(stored().isEmpty())
    }

    @Test
    fun whatTheUserWritesAfterTheRemovalStaysAlsoAfterARestart() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        app.messages.send(lost, "written after it")
        messageDao.deleteChannelFailure = null

        val next = restarted()
        next.start()
        next.conversations.refresh("team")
        runCurrent()

        assertEquals(4, stored().size)
    }

    @Test
    fun aLiveEventAfterTheRemovalKeepsTheMessages() = runRetryTest {
        val app = process()
        app.lostWithoutDeletion()
        messageDao.deleteChannelFailure = null

        val message = Serializer.kotlinxSerializationJson.encodeToJsonElement(MessagesList200ResponseMessagesInner.serializer(), serverMessage(3))
        app.sync.onEvent("message:new", buildJsonObject { put("message", message) })
        app.conversations.refresh("team")
        runCurrent()

        assertTrue(app.removals.notes.isEmpty())
        assertTrue(stored().any { it.body == "unsent" })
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
    fun typingDuringTheQuestionKeepsTheMessages() = changedDuringTheQuestion(noteStays = false) { messages.noteWriting(lost) }

    @Test
    fun aListWithTheChannelDuringTheQuestionKeepsTheMessages() = changedDuringTheQuestion(noteStays = false) {
        listing(lost)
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

        assertFalse(app.sync.removeMembership(lost) { false })
        assertNull(app.removals.of(lost))

        app.removals.note(tokens.signIns.currentId!!, listOf(lost))
        assertFalse(app.sync.removeMembership(lost) { false })
        assertNotNull(app.removals.of(lost))
        assertEquals(3, stored().size)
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
}
