package app.mobile

import app.mobile.api.models.WorkspaceGetBySlug200Response
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.KeptMessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedNotice
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.feed.ModerationRight
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.util.UUID

/** A moderator deletes somebody else's message (UL-613). */
@OptIn(ExperimentalCoroutinesApi::class)
class ModeratorDeleteTest {
    private val tokens = signedInStore()
    private var role = "MEMBER"
    private val roleReads = mutableListOf<String>()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team"), workspace("other")) }
        get = { slug ->
            roleReads += slug
            WorkspaceGetBySlug200Response(canCreateProject = false, id = UUID.randomUUID(), name = slug, role = role, slug = slug)
        }
        projects = { listOf(project("CORE")) }
    }
    private val workspaces = WorkspaceRepository(
        FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns,
    )

    /** The first message is Ada's, the second one the reader's. */
    private val api = FakeMessagesApi(pageSize = 10).apply {
        server += serverMessage(1, body = "hers")
        server += serverMessage(2, author = ME, body = "mine")
        moderator = true
    }
    private val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
    private val dao = FakeMessageDao()
    private val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { NOW }, tokens.signIns)
    private val conversationDao = FakeConversationDao()
    private val channelsApi = FakeChannelsApi().apply {
        byId = { channelDetails(canManage = true) }
        channels = { listOf(channel("general").copy(id = CHANNEL)) }
    }
    private val conversations = ConversationRepository(
        conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
    )
    private val channel = "$CHANNEL"

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun listed(kind: ConversationKind = ConversationKind.CHANNEL, slug: String = "team") = conversationDao.insert(
        listOf(ConversationEntity(slug, channel, kind, "general", false, true, null, null, 0, 0, 0, 0)),
    )

    private suspend fun TestScope.opened(): FeedViewModel {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        workspaces.refresh()
        // On real threads the last read mark of a workspace switch could outlive the test.
        val application = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        val model = FeedViewModel(messages, workspaces, FakeRealtime(onState = messages::noteConnection), conversations, tokens, Clock { NOW }, application)
        backgroundScope.launch { model.items.collect {} }
        model.open(channel, "visit")
        model.noteShown()
        advanceUntilIdle()
        return model
    }

    private fun FeedViewModel.row(seq: Long): FeedItem = items.value.orEmpty().single { it.seq == seq }

    private val FeedViewModel.hers get() = row(1)

    /** The answer to the next changes waits for the returned one, then is [failure], or the server's. */
    private fun holdChange(failure: Throwable? = null) = CompletableDeferred<Unit>().also { answer ->
        api.changeFailure = {
            answer.await()
            failure
        }
    }

    // Who may.

    @Test
    fun aModeratorSeesDeleteOnAnotherPersonsMessageAndNobodyEditsIt() = runTest {
        val model = opened()

        assertTrue(model.hers.canDelete)
        assertFalse(model.hers.canEdit)
        assertTrue(model.row(2).canDelete && model.row(2).canEdit && !model.row(2).canModerate)
        assertEquals(listOf("team" to CHANNEL), channelsApi.read)
        assertTrue("the role says nothing in a channel", roleReads.isEmpty())
    }

    @Test
    fun aMemberDoesNotWhateverTheRole() = runTest {
        role = "OWNER"
        channelsApi.byId = { channelDetails(canManage = false) }
        val model = opened()

        assertFalse(model.hers.canDelete)
        model.delete(model.hers)
        advanceUntilIdle()
        assertTrue(api.deletes.isEmpty())
        assertTrue(model.row(2).canDelete)
    }

    @Test
    fun inADirectMessageOrGroupTheWorkspaceRoleDecides() = runTest {
        for (kind in listOf(ConversationKind.DIRECT, ConversationKind.GROUP)) {
            listed(kind)
            for ((name, may) in listOf("OWNER" to true, "ADMIN" to true, "MEMBER" to false, "SOMETHING_NEW" to false)) {
                role = name
                assertEquals("$kind $name", may, conversations.moderates("team", channel))
            }
        }
        assertTrue(channelsApi.read.isEmpty())
    }

    @Test
    fun aChannelTheListDoesNotKnowIsAskedForItsType() = runTest {
        role = "ADMIN"
        for (type in listOf("DM", "GROUP")) {
            channelsApi.byId = { channelDetails(type = type) }
            assertEquals(type, true, conversations.moderates("team", channel))
        }
        // A type of a later server: what the server says of the channel, never the role.
        channelsApi.byId = { channelDetails(type = "FORUM") }
        assertEquals(false, conversations.moderates("team", channel))
    }

    @Test
    fun onlyNotFoundIsANoAndEveryOtherFailureIsNoAnswer() = runTest {
        channelsApi.byId = { throw httpError(404) }
        assertEquals(false, conversations.moderates("team", channel))
        val failures = listOf(httpError(401), httpError(403), bareError(403), bareError(404), httpError(429), httpError(503), IOException("offline"), IllegalStateException("not json"))
        for (failure in failures) {
            channelsApi.byId = { throw failure }
            assertNull("$failure", conversations.moderates("team", channel))
        }
        conversationDao.beforeChannelRows = { throw IllegalStateException("Room failed") }
        assertNull(conversations.moderates("team", channel))
    }

    @Test
    fun noModeratorItemOnADeletedMessageOrWhileTheReaderIsUnknown() = runTest {
        users.user.value = null
        val model = opened()
        assertFalse("it could be the reader's own", model.hers.canDelete || model.row(2).canDelete)

        users.user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC")
        advanceUntilIdle()
        assertTrue(model.hers.canDelete)
        assertFalse(model.hers.copy(deleted = true).canDelete)
        assertFalse(model.hers.copy(status = MessageStatus.PENDING).canDelete || model.hers.copy(status = MessageStatus.FAILED).canDelete)
    }

    // When it is read.

    @Test
    fun aStoredListReadsTheRightAgainWhileTheFeedIsOnScreen() = runTest {
        channelsApi.byId = { throw httpError(429) }
        val model = opened()
        assertEquals("a failure is not repeated by itself", 1, channelsApi.read.size)
        assertFalse(model.hers.canDelete)

        channelsApi.byId = { channelDetails(canManage = true) }
        conversations.refresh("team")
        advanceUntilIdle()
        assertTrue(model.hers.canDelete)

        channelsApi.byId = { throw IOException("offline") }
        conversations.refresh("team")
        advanceUntilIdle()
        assertTrue("what was known stays", model.hers.canDelete)
        assertEquals(3, channelsApi.read.size)

        channelsApi.channels = { emptyList() }
        conversations.refresh("other")
        advanceUntilIdle()
        assertEquals("another workspace's list", 3, channelsApi.read.size)

        channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
        model.noteHidden()
        conversations.refresh("team")
        advanceUntilIdle()
        assertEquals("nobody looks", 3, channelsApi.read.size)
    }

    @Test
    fun oneReadAtATimeAndOneMoreForAllThatAskedMeanwhile() = runTest {
        val first = CompletableDeferred<Unit>()
        var out = 0
        var most = 0
        channelsApi.byId = {
            out += 1
            most = maxOf(most, out)
            first.await()
            out -= 1
            channelDetails(canManage = true)
        }
        val model = opened()
        repeat(3) { conversations.refresh("team") }
        advanceUntilIdle()
        assertEquals(1, channelsApi.read.size)
        assertEquals("the feed does not wait for it", "hers", model.hers.body)

        first.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, channelsApi.read.size)
        assertEquals(1, most)
        assertTrue(model.hers.canDelete)
    }

    @Test
    fun aNewVisitStartsWithoutTheRightAndARotationKeepsIt() = runTest {
        val model = opened()
        model.open(channel, "visit")
        advanceUntilIdle()
        assertEquals(1, channelsApi.read.size)
        assertTrue(model.hers.canDelete)

        channelsApi.byId = { throw IOException("offline") }
        model.open(channel, "next visit")
        advanceUntilIdle()
        assertEquals(2, channelsApi.read.size)
        assertFalse(model.hers.canDelete)
    }

    // An answer that comes too late.

    /** The right is being read when [change] happens; then the server says yes to the old question. */
    private suspend fun TestScope.lateRight(change: suspend (FeedViewModel) -> Unit): FeedViewModel {
        val answer = CompletableDeferred<Unit>()
        channelsApi.byId = {
            // As an answer that was handed over already: a cancellation does not stop it.
            withContext(NonCancellable) { answer.await() }
            channelDetails(canManage = true)
        }
        val model = opened()
        channelsApi.byId = { throw IOException("offline") }
        change(model)
        advanceUntilIdle()
        answer.complete(Unit)
        advanceUntilIdle()
        return model
    }

    @Test
    fun anAnswerThatACancellationDoesNotStopIsForgotten() = runTest {
        val answer = CompletableDeferred<Unit>()
        val right = ModerationRight(backgroundScope) {
            withContext(NonCancellable) { answer.await() }
            true
        }
        right.ask()
        testScheduler.runCurrent()
        right.forget()
        answer.complete(Unit)
        testScheduler.runCurrent()
        assertFalse(right.held.value)
    }

    @Test
    fun aLateRightOfThePreviousAccountChangesNothing() = runTest {
        val model = lateRight {
            tokens.save(null)
            advanceUntilIdle()
            tokens.save(Tokens("next", "next"))
        }
        assertFalse(model.hers.canDelete)
    }

    @Test
    fun aLateRightOfAnotherChannelOrVisitChangesNothing() = runTest {
        val model = lateRight { it.open(channel, "next visit") }
        assertFalse(model.hers.canDelete)
    }

    @Test
    fun aLateRightAfterAWorkspaceSwitchChangesNothing() = runTest {
        listed()
        val model = lateRight { workspaces.switchTo("other") }
        assertFalse(model.hers.canDelete)
        assertEquals("a channel of another workspace is not asked for there", listOf("team" to CHANNEL), channelsApi.read)

        channelsApi.byId = { channelDetails(canManage = true) }
        workspaces.switchTo("team")
        advanceUntilIdle()
        assertTrue(model.hers.canDelete)
    }

    @Test
    fun aRightReadBeforeTheChannelWasRemovedIsGone() = runTest {
        val model = lateRight { messages.removeChannels(listOf(channel)) }
        messages.refreshLatest(channel)
        advanceUntilIdle()
        assertFalse(model.hers.canDelete)
    }

    @Test
    fun theRightGoesWithTheChannelsListRow() = runTest {
        listed()
        val model = opened()
        assertTrue(model.hers.canDelete)
        conversations.removeChannels(listOf(channel))
        advanceUntilIdle()
        assertFalse(model.hers.canDelete)
    }

    @Test
    fun theRightGoesWithARowThatHasNoCounts() = runTest {
        role = "OWNER"
        conversationDao.insert(
            listOf(ConversationEntity("team", channel, ConversationKind.DIRECT, "Ada", false, true, null, null, 0, null, null, null)),
        )
        val model = opened()
        assertTrue(model.hers.canDelete)
        conversations.removeChannels(listOf(channel))
        advanceUntilIdle()
        assertFalse(model.hers.canDelete)
    }

    @Test
    fun theRightOfAnotherVisitGoesWithTheRowToo() = runTest {
        listed()
        val model = opened()
        model.open(channel, "next visit")
        advanceUntilIdle()
        assertTrue(model.hers.canDelete)
        conversations.removeChannels(listOf(channel))
        advanceUntilIdle()
        assertFalse(model.hers.canDelete)
    }

    // The deletion.

    @Test
    fun aPendingModeratorDeletionShowsTheModeratorMarkAndTheAnswerKeepsIt() = runTest {
        val model = opened()
        val answer = holdChange()

        model.delete(model.hers)
        advanceUntilIdle()
        assertTrue(model.hers.deleted && model.hers.deletedByModerator)
        assertEquals("", model.hers.body)
        assertFalse(model.hers.canDelete)

        answer.complete(Unit)
        advanceUntilIdle()
        assertTrue(model.hers.deleted && model.hers.deletedByModerator)
        assertTrue(dao.messages.value.single { it.seq == 1L }.deletedByModerator)
        assertNull(model.notice.value)
    }

    @Test
    fun aDeletionOfOnesOwnMessageHasNoModeratorMark() = runTest {
        val model = opened()
        holdChange()
        model.delete(model.row(2))
        advanceUntilIdle()
        assertTrue(model.row(2).deleted)
        assertFalse(model.row(2).deletedByModerator)
    }

    @Test
    fun aMessageInADetachedWindowIsDeletedTheSameWay() = runTest {
        api.server.clear()
        api.seed(300)
        val model = opened()
        model.jumpTo(50)
        advanceUntilIdle()
        val answer = holdChange()
        model.delete(model.row(50))
        advanceUntilIdle()
        assertTrue(model.row(50).deleted && model.row(50).deletedByModerator)

        answer.complete(Unit)
        advanceUntilIdle()
        assertTrue(model.row(50).deleted && model.row(50).deletedByModerator)
        assertEquals(listOf(idOf("message:50")), api.deletes)
    }

    @Test
    fun everyFailureBringsTheRowBackWhole() = runTest {
        val model = opened()
        val before = model.hers
        val failures = listOf(
            httpError(404) to FeedNotice.GONE,
            httpError(500) to FeedNotice.UNAVAILABLE,
            httpError(429) to FeedNotice.UNAVAILABLE,
            java.net.SocketTimeoutException() to FeedNotice.OFFLINE,
            // An answer that cannot be read.
            IllegalArgumentException("not json") to FeedNotice.UNAVAILABLE,
        )
        for ((failure, notice) in failures) {
            api.changeFailure = { failure }
            model.delete(model.hers)
            advanceUntilIdle()
            assertEquals(before, model.hers)
            assertEquals("$failure", notice, model.notice.value)
            model.consumeNotice()
        }
        assertEquals("only a 403 is about the right", 1, channelsApi.read.size)
    }

    @Test
    fun aFailureOfRoomAfterTheAnswerKeepsTheMessageDeleted() = runTest {
        val model = opened()
        dao.upsertFailure = IllegalStateException("Room failed")
        model.delete(model.hers)
        advanceUntilIdle()
        assertTrue(model.hers.deleted && model.hers.deletedByModerator)
        assertNull(model.notice.value)
    }

    @Test
    fun aFailureOfRoomBeforeTheRequestSaysSo() = runTest {
        val model = opened()
        dao.afterFind = { throw IllegalStateException("Room failed") }
        model.delete(model.hers)
        advanceUntilIdle()
        assertEquals(FeedNotice.UNAVAILABLE, model.notice.value)
        assertFalse(model.hers.deleted)
    }

    @Test
    fun aForbiddenAnswerBringsTheRowBackHidesTheItemAndReadsTheRightAgain() = runTest {
        val model = opened()
        val reread = CompletableDeferred<Unit>()
        channelsApi.byId = {
            reread.await()
            channelDetails(canManage = true)
        }
        api.changeFailure = { httpError(403) }

        model.delete(model.hers)
        advanceUntilIdle()
        assertEquals("hers", model.hers.body)
        assertFalse(model.hers.deleted || model.hers.deletedByModerator)
        assertEquals(FeedNotice.FORBIDDEN, model.notice.value)
        assertFalse(model.hers.canDelete)
        assertEquals(2, channelsApi.read.size)

        reread.complete(Unit)
        advanceUntilIdle()
        assertTrue(model.hers.canDelete)
        assertEquals("and only once", 2, channelsApi.read.size)
    }

    @Test
    fun aRightAskedForBeforeTheRefusalNoLongerCounts() = runTest {
        val model = opened()
        val old = CompletableDeferred<Unit>()
        channelsApi.byId = {
            old.await()
            channelDetails(canManage = true)
        }
        conversations.refresh("team")
        advanceUntilIdle()
        channelsApi.byId = { throw IOException("offline") }
        api.changeFailure = { httpError(403) }
        model.delete(model.hers)
        advanceUntilIdle()
        old.complete(Unit)
        advanceUntilIdle()
        assertFalse(model.hers.canDelete)
    }

    @Test
    fun aRefusalOfOnesOwnMessageSaysNothingAboutTheRight() = runTest {
        val model = opened()
        api.changeFailure = { httpError(403) }
        model.delete(model.row(2))
        advanceUntilIdle()
        assertEquals(FeedNotice.FORBIDDEN, model.notice.value)
        assertTrue(model.hers.canDelete)
        assertEquals(1, channelsApi.read.size)
    }

    @Test
    fun aDoubleTapSendsOneRequest() = runTest {
        val model = opened()
        val pressed = model.hers
        val answer = holdChange(httpError(403))
        model.delete(pressed)
        model.delete(pressed)
        advanceUntilIdle()
        model.delete(pressed)
        advanceUntilIdle()
        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, api.deletes.size)
        assertEquals(2, channelsApi.read.size)

        // It can be tried again after that.
        api.changeFailure = null
        model.delete(model.hers)
        advanceUntilIdle()
        assertTrue(model.hers.deleted)
    }

    @Test
    fun aRightLostWhileTheQuestionWasOpenSendsNothingAndSaysSo() = runTest {
        val model = opened()
        val asked = model.hers
        channelsApi.byId = { channelDetails(canManage = false) }
        conversations.refresh("team")
        advanceUntilIdle()

        model.delete(asked)
        advanceUntilIdle()
        assertTrue(api.deletes.isEmpty())
        assertEquals(FeedNotice.FORBIDDEN, model.notice.value)
    }

    @Test
    fun afterARefusalOnlyASuccessfulCheckBringsTheRightBack() = runTest {
        val model = opened()
        api.changeFailure = { httpError(403) }
        channelsApi.byId = { throw httpError(503) }
        model.delete(model.hers)
        advanceUntilIdle()
        assertFalse(model.hers.canDelete)

        channelsApi.byId = { throw httpError(404) }
        conversations.refresh("team")
        advanceUntilIdle()
        channelsApi.byId = { throw httpError(503) }
        conversations.refresh("team")
        advanceUntilIdle()
        assertFalse(model.hers.canDelete)

        channelsApi.byId = { channelDetails(canManage = true) }
        conversations.refresh("team")
        advanceUntilIdle()
        assertTrue(model.hers.canDelete)
    }

    @Test
    fun aRefusalFromAnEarlierVisitLeavesTheNewOneAlone() = runTest {
        val model = opened()
        val answer = holdChange(httpError(403))
        model.delete(model.hers)
        advanceUntilIdle()
        model.open(channel, "next visit")
        advanceUntilIdle()
        channelsApi.byId = { throw httpError(503) }
        answer.complete(Unit)
        advanceUntilIdle()

        assertEquals("hers", model.hers.body)
        assertTrue(model.hers.canDelete)
        assertNull(model.notice.value)
        assertEquals(2, channelsApi.read.size)
    }

    // The deletion's place is gone.

    /** [told]: a press on what was still on screen is refused aloud. */
    private suspend fun TestScope.lateRefusal(told: Boolean = true, change: suspend (FeedViewModel) -> Unit): FeedViewModel {
        listed()
        val model = opened()
        val answer = holdChange(httpError(403))
        val pressed = model.hers
        model.delete(pressed)
        advanceUntilIdle()
        change(model)
        advanceUntilIdle()
        val reads = channelsApi.read.size
        answer.complete(Unit)
        advanceUntilIdle()
        assertNull(model.notice.value)
        assertEquals(reads, channelsApi.read.size)
        model.delete(pressed)
        advanceUntilIdle()
        assertEquals(if (told) FeedNotice.FORBIDDEN else null, model.notice.value)
        assertEquals(1, api.deletes.size)
        return model
    }

    @Test
    fun aRefusalAfterTheChannelWasRemovedShowsNothing() = runTest {
        val model = lateRefusal {
            messages.removeChannels(listOf(channel))
            conversations.removeChannels(listOf(channel))
        }
        assertTrue(model.items.value.orEmpty().isEmpty())
    }

    @Test
    fun aRefusalAfterAWorkspaceSwitchShowsNothing() = runTest {
        lateRefusal { workspaces.switchTo("other") }
    }

    @Test
    fun anotherFailureAfterAWorkspaceSwitchShowsNothingEither() = runTest {
        listed()
        val model = opened()
        val answer = holdChange(IOException("offline"))
        model.delete(model.hers)
        advanceUntilIdle()
        workspaces.switchTo("other")
        advanceUntilIdle()
        answer.complete(Unit)
        advanceUntilIdle()
        assertNull(model.notice.value)
    }

    @Test
    fun aVisitRightAfterTheChannelWasRemovedIsNotTakenForTheOldOne() = runTest {
        listed()
        val model = opened()
        conversations.removeChannels(listOf(channel))
        model.open(channel, "next visit")
        advanceUntilIdle()
        assertTrue(model.hers.canDelete)
    }

    @Test
    fun aRefusalAfterTheNextSignInShowsNothing() = runTest {
        lateRefusal(told = false) {
            tokens.save(null)
            advanceUntilIdle()
            tokens.save(Tokens("next", "next"))
        }
    }

    @Test
    fun anAnswerAfterTheChannelWasRemovedStoresNothing() = runTest {
        listed()
        val model = opened()
        val answer = holdChange()
        model.delete(model.hers)
        advanceUntilIdle()
        messages.removeChannels(listOf(channel))
        advanceUntilIdle()
        answer.complete(Unit)
        advanceUntilIdle()
        assertTrue(dao.messages.value.isEmpty())
        assertNull(model.notice.value)
    }

    // What is the author's.

    @Test
    fun theUnsentCopyThatWaitsForItsAuthorStaysAndTheServersIsDeleted() = runTest {
        val model = opened()
        val stored = dao.messages.value.single { it.seq == 1L }
        val waiting = stored.copy(id = null, seq = null, status = MessageStatus.FAILED, keptAt = NOW)
        dao.upsertKept(listOf(KeptMessageEntity(waiting)))

        model.delete(model.hers)
        advanceUntilIdle()
        assertEquals(listOf(waiting), dao.kept.value)
        assertEquals(listOf(idOf("message:1")), api.deletes)
        assertTrue(model.hers.deleted)
    }

    @Test
    fun aMessageThatIsNotTheServersAnyMoreIsLeftAloneAndCalledGone() = runTest {
        val model = opened()
        val pressed = model.hers
        val unsent = dao.messages.value.single { it.seq == 1L }.copy(id = null, seq = null, status = MessageStatus.FAILED)
        dao.upsert(listOf(unsent))
        advanceUntilIdle()

        model.delete(pressed)
        advanceUntilIdle()
        assertEquals(FeedNotice.GONE, model.notice.value)
        assertTrue(api.deletes.isEmpty())
        assertTrue(unsent in dao.messages.value)
    }

    @Test
    fun anOpenEditOfTheReaderStays() = runTest {
        val model = opened()
        model.startEdit(model.row(2))
        model.setEditText("my text")
        model.delete(model.hers)
        advanceUntilIdle()
        assertTrue(model.hers.deleted)
        assertEquals("my text", model.editing.value?.text)
        assertEquals("mine", model.row(2).body)
    }

    private companion object {
        const val NOW = 1_765_000_000_000L
    }
}
