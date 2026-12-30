package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.api.models.MessagesList200ResponseMessagesInnerAttachmentsInner
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.attachments
import app.mobile.ui.feed.FeedNotice
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertNull
import app.mobile.auth.Tokens
import app.mobile.data.local.CurrentUserDao
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.onEach
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class FeedViewModelTest {
    private val tokens = signedInStore()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val api = FakeMessagesApi(pageSize = 3)
    private val scheduler = FakeSendScheduler()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val dao = FakeMessageDao()
    private val messages = MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, scheduler, Clock { 1_765_000_000_000L }, tokens.signIns)
    private val conversationDao = FakeConversationDao()
    private val readStateApi = FakeReadStateApi()
    private val conversations = ConversationRepository(
        conversationDao, SessionApi(FakeChannelsApi()), SessionApi(workspaceApi), users, SessionApi(readStateApi), tokens.signIns,
    )
    private val channel = CHANNEL.toString()

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun opened(realtime: FakeRealtime = FakeRealtime(onState = messages::noteConnection)): FeedViewModel {
        workspaces.refresh()
        return FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1_765_000_000_000L }).also { it.open(channel) }
    }

    private suspend fun row(archived: Boolean) = conversationDao.insert(
        listOf(ConversationEntity("team", channel, ConversationKind.CHANNEL, "general", false, true, "CORE", "Core", 0, 0, 0, 0, archived)),
    )

    /** An open feed of the channel, listed, with five messages of which the fifth is the reader's own. */
    private suspend fun kotlinx.coroutines.test.TestScope.listedFeed(archived: Boolean): FeedViewModel {
        api.seed(4)
        api.server += serverMessage(5, author = ME)
        row(archived)
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        return viewModel
    }

    private fun FeedViewModel.ownItem() = items.value.orEmpty().single { it.own }

    @Test
    fun nothingNewIsTakenInAnArchivedChannelAndNoRefusalCountsAsWriting() = runTest {
        val viewModel = listedFeed(archived = true)
        assertTrue(viewModel.archived.value)
        val writings = messages.writings(channel)
        val shown = viewModel.items.value.orEmpty().size

        assertFalse(viewModel.send("hello"))
        viewModel.noteDraft()
        advanceUntilIdle()

        assertEquals(writings, messages.writings(channel))
        assertEquals(shown, viewModel.items.value.orEmpty().size)
    }

    @Test
    fun editAndDeleteAreHiddenAndRefusedInAnArchivedChannel() = runTest {
        val viewModel = listedFeed(archived = false)
        val offered = viewModel.ownItem()
        assertTrue(offered.canEdit)
        assertTrue(offered.canDelete)

        row(archived = true)
        advanceUntilIdle()
        assertFalse(viewModel.ownItem().canEdit)
        assertFalse(viewModel.ownItem().canDelete)
        val writings = messages.writings(channel)

        // What a menu or a question that was open before still holds.
        viewModel.startEdit(offered)
        viewModel.delete(offered)
        advanceUntilIdle()

        assertNull(viewModel.editing.value)
        assertFalse(viewModel.ownItem().deleted)
        assertEquals(writings, messages.writings(channel))
    }

    @Test
    fun anOpenEditKeepsItsTextAndCannotBeSaved() = runTest {
        val viewModel = listedFeed(archived = false)
        viewModel.startEdit(viewModel.ownItem())
        viewModel.setEditText("changed")
        row(archived = true)
        advanceUntilIdle()
        val writings = messages.writings(channel)

        assertFalse(viewModel.saveEdit("changed"))
        advanceUntilIdle()

        assertEquals("changed", viewModel.editing.value?.text)
        assertFalse(viewModel.editing.value!!.saving)
        assertEquals("m5", viewModel.ownItem().body)
        assertEquals(writings, messages.writings(channel))
    }

    @Test
    fun anEditOfADeletedMessageIsNotSentAsNewIntoAnArchivedChannel() = runTest {
        val viewModel = listedFeed(archived = false)
        viewModel.startEdit(viewModel.ownItem())
        viewModel.setEditText("changed")
        val own = api.server.indexOfFirst { it.seq == "5" }
        api.server.removeAt(own)
        viewModel.saveEdit("changed")
        advanceUntilIdle()
        assertEquals(app.mobile.ui.feed.EditProblem.GONE, viewModel.editing.value?.problem)
        row(archived = true)
        advanceUntilIdle()
        val writings = messages.writings(channel)

        assertFalse(viewModel.sendEditAsNew("changed"))
        assertEquals(writings, messages.writings(channel))
    }

    @Test
    fun anOpenChannelThatIsArchivedKeepsItsWindow() = runTest {
        api.seed(300)
        row(archived = false)
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        viewModel.jumpTo(50)
        advanceUntilIdle()
        val shown = viewModel.items.value

        row(archived = true)
        advanceUntilIdle()

        assertTrue(viewModel.archived.value)
        assertTrue(viewModel.windowActive.value)
        assertEquals(shown?.map { it.seq }, viewModel.items.value?.map { it.seq })
    }

    @Test
    fun aRestoredChannelSendsAgain() = runTest {
        val viewModel = listedFeed(archived = true)
        row(archived = false)
        advanceUntilIdle()

        assertFalse(viewModel.archived.value)
        assertTrue(viewModel.ownItem().canEdit)
        assertTrue(viewModel.send("back"))
    }

    @Test
    fun aChannelLostWhileArchivedStaysClosed() = runTest {
        val viewModel = listedFeed(archived = true)
        conversations.removeChannels(listOf(channel))
        advanceUntilIdle()

        assertTrue(viewModel.archived.value)
    }

    @Test
    fun theMarkDoesNotFollowToAnotherChannelOrSignIn() = runTest {
        val viewModel = listedFeed(archived = true)
        viewModel.open(UUID.randomUUID().toString())
        advanceUntilIdle()
        assertFalse(viewModel.archived.value)

        viewModel.open(channel)
        advanceUntilIdle()
        assertTrue(viewModel.archived.value)
        conversations.removeChannels(listOf(channel))
        tokens.save(Tokens("other-access", "other-refresh"))
        advanceUntilIdle()
        assertFalse(viewModel.archived.value)
    }

    @Test
    fun aFailedMessageIsNotSentAgainWhileTheChannelIsArchived() = runTest {
        val viewModel = listedFeed(archived = false)
        assertTrue(viewModel.send("unsent"))
        advanceUntilIdle()
        val own = dao.messages.value.single { it.body == "unsent" }
        dao.setStatus(own.authorId, own.clientMsgId, MessageStatus.FAILED)
        advanceUntilIdle()
        val offered = viewModel.items.value.orEmpty().single { it.body == "unsent" }
        assertTrue(offered.canRetry)
        row(archived = true)
        advanceUntilIdle()
        val writings = messages.writings(channel)
        fun status() = dao.messages.value.single { it.body == "unsent" }.status

        assertFalse(viewModel.items.value.orEmpty().single { it.body == "unsent" }.canRetry)
        viewModel.retry(offered)
        advanceUntilIdle()
        assertEquals(MessageStatus.FAILED, status())
        assertEquals(writings, messages.writings(channel))

        row(archived = false)
        advanceUntilIdle()
        viewModel.retry(viewModel.items.value.orEmpty().single { it.body == "unsent" })
        advanceUntilIdle()
        assertEquals(MessageStatus.PENDING, status())
    }

    @Test
    fun aDiscardInAnArchivedChannelNeverDeletesACopyThatWentOut() = runTest {
        val viewModel = listedFeed(archived = true)
        // The question was opened while the message was "not sent"; it has gone out since.
        val asked = viewModel.ownItem().copy(status = MessageStatus.FAILED)

        viewModel.delete(asked)
        advanceUntilIdle()

        assertTrue(api.deletes.isEmpty())
        assertFalse(viewModel.ownItem().deleted)
    }

    @Test
    fun aDiscardInAnArchivedChannelNeverDeletesACopyInAWindowEither() = runTest {
        api.seed(300)
        val index = api.server.indexOfFirst { it.seq == "50" }
        api.server[index] = api.server[index].copy(authorId = ME)
        row(archived = true)
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        viewModel.jumpTo(50)
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)
        val asked = viewModel.items.value.orEmpty().single { it.seq == 50L }.copy(status = MessageStatus.FAILED)

        viewModel.delete(asked)
        advanceUntilIdle()

        assertTrue(api.deletes.isEmpty())
        assertFalse(viewModel.items.value.orEmpty().single { it.seq == 50L }.deleted)
    }

    @Test
    fun openingShowsTheNewestPageWithAuthorNames() = runTest {
        api.seed(5)
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()

        val items = viewModel.items.value.orEmpty()
        assertEquals(listOf("m3", "m4", "m5"), items.map { it.body })
        assertEquals("Ada", items.first().authorName)
        assertTrue(viewModel.hasMoreBefore.value)
        assertFalse(viewModel.refreshing.value)
    }

    @Test
    fun aReconnectRetriesFailedLinkSigns() = runTest {
        api.seed(5)
        val filesApi = FakeFilesApi(now = { 1_000_000L }, time = { testScheduler.currentTime })
        val links = app.mobile.files.FileLinkRepository(
            filesApi = SessionApi(filesApi),
            signIns = tokens.signIns,
            clock = Clock { 1_000_000L },
            applicationScope = this,
        )
        val realtime = FakeRealtime(onState = messages::noteConnection)
        workspaces.refresh()
        val viewModel = FeedViewModel(messages, workspaces, realtime, conversations, tokens, Clock { 1_765_000_000_000L }, fileLinks = links)
        viewModel.open(channel)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()

        // Every sign attempt fails: the link ends in the failure state, asking nothing more.
        filesApi.failures = 10
        filesApi.failure = java.io.IOException("offline")
        val fileId = UUID.randomUUID().toString()
        links.request(fileId)
        advanceUntilIdle()
        assertEquals(app.mobile.files.AttachmentLinkState.Failed, links.states.value[fileId])
        val signsBefore = filesApi.signRequests.size

        filesApi.failures = 0
        realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING
        realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
        advanceUntilIdle()

        assertTrue("a reconnect retries the failed sign", filesApi.signRequests.size > signsBefore)
        assertTrue(links.states.value[fileId] is app.mobile.files.AttachmentLinkState.Signed)
    }

    @Test
    fun fileReadySettlesAnImageInADetachedWindow() = runTest {
        api.seed(300)
        val fileId = UUID.randomUUID()
        val index = api.server.indexOfFirst { it.seq == "50" }
        val wire = api.server[index].copy(
            attachments = listOf(
                MessagesList200ResponseMessagesInnerAttachmentsInner(
                    fileId = fileId,
                    height = null,
                    mime = "image/png",
                    name = "image.png",
                    propertySize = 12_345,
                    status = "PENDING",
                    width = null,
                ),
            ),
        )
        api.server[index] = wire
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()

        viewModel.jumpTo(50)
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)
        val before = viewModel.items.value.orEmpty().first { it.body == "m50" }.attachments.single()
        assertEquals("PENDING", before.status)

        messages.applyFileReady(channel, wire.id.toString(), fileId.toString(), "READY", width = 640, height = 480)
        advanceUntilIdle()

        val settled = viewModel.items.value.orEmpty().first { it.body == "m50" }.attachments.single()
        assertEquals("READY", settled.status)
        assertEquals(640, settled.width)
        assertEquals(480, settled.height)
    }

    @Test
    fun reconnectRereadsAPendingImageInADetachedWindow() = runTest {
        api.seed(300)
        val fileId = UUID.randomUUID()
        val pending = MessagesList200ResponseMessagesInnerAttachmentsInner(
            fileId = fileId,
            height = null,
            mime = "image/png",
            name = "image.png",
            propertySize = 12_345,
            status = "PENDING",
            width = null,
        )
        val index = api.server.indexOfFirst { it.seq == "50" }
        api.server[index] = api.server[index].copy(attachments = listOf(pending))
        val realtime = FakeRealtime(onState = messages::noteConnection)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        viewModel.jumpTo(50)
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)
        assertEquals("PENDING", viewModel.items.value.orEmpty().first { it.body == "m50" }.attachments.single().status)

        api.server[index] = api.server[index].copy(
            attachments = listOf(
                pending.copy(status = "READY", width = 640, height = 480),
            ),
        )
        realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING
        advanceUntilIdle()
        realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
        advanceUntilIdle()

        val settled = viewModel.items.value.orEmpty().first { it.body == "m50" }.attachments.single()
        assertEquals("READY", settled.status)
        assertEquals(640, settled.width)
        assertEquals(480, settled.height)
    }

    private val realtime = FakeRealtime(onState = messages::noteConnection)

    private fun reconnect() {
        realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING
        realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
    }

    private fun setAttachment(seq: Long, status: String) {
        val index = api.server.indexOfFirst { it.seq == "$seq" }
        api.server[index] = api.server[index].copy(
            attachments = listOf(
                MessagesList200ResponseMessagesInnerAttachmentsInner(
                    fileId = UUID(0, seq), height = null, mime = "image/png", name = "image.png",
                    propertySize = 12_345, status = status, width = null,
                ),
            ),
        )
    }

    /** A detached window at 50 with a PENDING file, and its re-read of a reconnect held until [release]. */
    private suspend fun kotlinx.coroutines.test.TestScope.heldWindowRepair(release: CompletableDeferred<Unit>): FeedViewModel {
        api.seed(300)
        setAttachment(50, "PENDING")
        setAttachment(150, "PENDING")
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        viewModel.jumpTo(50)
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)
        api.listArgs.clear()
        api.beforeList = { _, _, aroundSeq -> if (aroundSeq == "50") release.await() }
        reconnect()
        advanceUntilIdle()
        assertEquals(1, windowRepairs(50))
        return viewModel
    }

    private fun windowRepairs(seq: Long) = api.listArgs.count { it.third == "$seq" }

    private fun FeedViewModel.attachmentStatus(seq: Long) =
        items.value.orEmpty().first { it.body == "m$seq" }.attachments.single().status

    @Test
    fun aReconnectDuringAWindowRereadStartsItAnew() = runTest {
        val release = CompletableDeferred<Unit>()
        val viewModel = heldWindowRepair(release)
        setAttachment(50, "READY")

        reconnect()
        release.complete(Unit)
        advanceUntilIdle()

        assertEquals("READY", viewModel.attachmentStatus(50))
        assertEquals(2, windowRepairs(50))
    }

    @Test
    fun everyConnectionRereadsTheWindowOnceAndNoLoop() = runTest {
        val release = CompletableDeferred<Unit>()
        val viewModel = heldWindowRepair(release)

        repeat(4) { reconnect() }
        release.complete(Unit)
        advanceUntilIdle()

        // The file stays PENDING, and nothing asks again until the next reconnect.
        assertEquals("PENDING", viewModel.attachmentStatus(50))
        assertEquals(5, windowRepairs(50))
    }

    @Test
    fun anotherWindowDropsTheRememberedRereadAndGetsItsOwn() = runTest {
        val release = CompletableDeferred<Unit>()
        val viewModel = heldWindowRepair(release)
        reconnect()

        viewModel.jumpTo(150)
        advanceUntilIdle()
        assertEquals("PENDING", viewModel.attachmentStatus(150))
        setAttachment(150, "READY")
        // The re-read of the window before is still out: this one does not wait for it.
        reconnect()
        advanceUntilIdle()
        assertEquals("READY", viewModel.attachmentStatus(150))

        release.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, windowRepairs(50))
    }

    private fun change(seq: Long, deleted: Boolean = false) {
        val index = api.server.indexOfFirst { it.seq == "$seq" }
        val row = api.server[index]
        val at = java.time.OffsetDateTime.parse("2026-12-10T10:00:00Z")
        api.server[index] = if (deleted) {
            row.copy(body = "", version = row.version + 1, deletedAt = at)
        } else {
            row.copy(body = "${row.body} edited", version = row.version + 1, editedAt = at)
        }
    }

    private fun FeedViewModel.item(seq: Long) = items.value.orEmpty().first { it.seq == seq }

    /** A detached window at 150 with the rows 100..199. */
    private suspend fun kotlinx.coroutines.test.TestScope.detachedWindow(): FeedViewModel {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        viewModel.jumpTo(150)
        advanceUntilIdle()
        assertTrue(viewModel.hasMoreAfter.value)
        api.listArgs.clear()
        return viewModel
    }

    @Test
    fun editsAndDeletionsMadeOfflineReachADetachedWindowInPlace() = runTest {
        val viewModel = detachedWindow()
        val seqs = viewModel.items.value.orEmpty().map { it.seq }
        val token = viewModel.jumpToken.value
        change(120)
        change(130, deleted = true)
        // Not in the answer, which does not make it a deleted one.
        api.server.removeAll { it.seq == "140" }

        reconnect()
        advanceUntilIdle()

        assertEquals("m120 edited", viewModel.item(120).body)
        assertTrue(viewModel.item(130).deleted)
        assertEquals("m140", viewModel.item(140).body)
        assertFalse(viewModel.item(140).deleted)
        assertEquals(seqs, viewModel.items.value.orEmpty().map { it.seq })
        assertEquals("the list is not moved", token, viewModel.jumpToken.value)
        assertTrue(viewModel.hasMoreAfter.value)
        assertEquals("one re-read, and one of Room's run", listOf("150", "299"), api.listArgs.map { it.third })
    }

    @Test
    fun aWindowAskedForOfflineIsRereadWhenItsAnswerComesAfterTheReconnect() = runTest {
        api.seed(300)
        realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        val release = CompletableDeferred<Unit>()
        val answers = ArrayDeque(listOf(release))
        api.afterList = { answers.removeFirstOrNull()?.await() }
        viewModel.jumpTo(150)
        advanceUntilIdle()
        assertTrue("the page is out", answers.isEmpty())
        change(120)
        change(130, deleted = true)
        realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
        advanceUntilIdle()

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals("m120 edited", viewModel.item(120).body)
        assertTrue(viewModel.item(130).deleted)
    }

    @Test
    fun aFeedOpenedOnALiveConnectionIsNotReread() = runTest {
        api.seed(300)
        realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
        // Rows are stored from a visit before.
        val before = opened(realtime)
        advanceUntilIdle()
        before.viewModelScope.cancel()
        api.listArgs.clear()
        // As on a device: the feed learns the connection's state only after it was opened.
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        testScheduler.advanceTimeBy(300_000)
        val opening = api.listArgs.toList()
        realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING
        testScheduler.runCurrent()
        realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
        testScheduler.advanceTimeBy(300_000)
        val reconnected = api.listArgs.drop(opening.size)
        viewModel.viewModelScope.cancel()

        // Only the newest page.
        assertEquals(listOf(Triple(null, null, null)), opening)
        assertTrue("a reconnect does read again", reconnected.any { it.third != null })
    }

    /** Nothing was stored at the reconnect, so nothing could be read again then. */
    @Test
    fun theFirstPageOfAChannelReadAcrossADropIsReread() = runTest {
        api.seed(300)
        val release = CompletableDeferred<Unit>()
        val answers = ArrayDeque(listOf(release))
        api.afterList = { answers.removeFirstOrNull()?.await() }
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        assertTrue("the page is out", answers.isEmpty())
        change(299)
        change(300, deleted = true)
        reconnectWithCatchUp()

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals("m299 edited", viewModel.item(299).body)
        assertTrue(viewModel.item(300).deleted)
        assertEquals("once", 1, api.listArgs.size)
    }

    @Test
    fun aRereadStopsWithTheScreenAndGoesOnWithTheNextOne() = runTest {
        val viewModel = detachedWindow()
        viewModel.noteShown()
        change(130, deleted = true)
        api.listFailure = { java.io.IOException("offline") }
        reconnect()
        testScheduler.runCurrent()
        assertEquals(1, windowRepairs(150))

        viewModel.noteHidden()
        val asked = api.listArgs.size
        testScheduler.advanceTimeBy(300_000)
        // Nor does a reconnect ask for a channel that nobody looks at.
        reconnect()
        testScheduler.advanceTimeBy(300_000)
        val askedOffScreen = api.listArgs.size - asked
        api.listFailure = null
        viewModel.noteShown()
        testScheduler.advanceTimeBy(300_000)
        val deleted = viewModel.item(130).deleted
        val askedAgain = windowRepairs(150)
        // Read once: another screen has nothing to ask for.
        viewModel.noteHidden()
        viewModel.noteShown()
        testScheduler.advanceTimeBy(300_000)
        val askedInTheEnd = windowRepairs(150)
        viewModel.viewModelScope.cancel()

        assertEquals(0, askedOffScreen)
        assertTrue(deleted)
        assertEquals(2, askedAgain)
        assertEquals(2, askedInTheEnd)
    }

    /** Rotation: the last screen goes before the next one comes. */
    @Test
    fun aRereadThatWasOutWhenTheScreenWasMadeAnewIsAskedForAgain() = runTest {
        val viewModel = detachedWindow()
        viewModel.noteShown()
        change(130, deleted = true)
        val release = CompletableDeferred<Unit>()
        api.beforeList = { _, _, aroundSeq -> if (aroundSeq == "150") release.await() }
        reconnect()
        advanceUntilIdle()

        viewModel.noteHidden()
        viewModel.noteShown()
        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.item(130).deleted)
        assertEquals(2, windowRepairs(150))
    }

    /** When the layout changes, the next screen may come before the last one goes. */
    @Test
    fun aRereadGoesOnWhileAnotherScreenShowsTheFeed() = runTest {
        val viewModel = detachedWindow()
        viewModel.noteShown()
        change(130, deleted = true)
        val release = CompletableDeferred<Unit>()
        api.beforeList = { _, _, aroundSeq -> if (aroundSeq == "150") release.await() }
        reconnect()
        advanceUntilIdle()

        viewModel.noteShown()
        viewModel.noteHidden()
        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.item(130).deleted)
        assertEquals(1, windowRepairs(150))
    }

    @Test
    fun aPageThatComesAfterTheScreenIsGoneIsRereadByTheNextOne() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        viewModel.noteShown()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        val release = CompletableDeferred<Unit>()
        val answers = ArrayDeque(listOf(release))
        api.afterList = { answers.removeFirstOrNull()?.await() }
        viewModel.loadOlder()
        advanceUntilIdle()
        change(296, deleted = true)
        reconnect()
        advanceUntilIdle()
        viewModel.noteHidden()
        release.complete(Unit)
        advanceUntilIdle()
        assertFalse(viewModel.item(296).deleted)

        viewModel.noteShown()
        advanceUntilIdle()

        assertTrue(viewModel.item(296).deleted)
    }

    @Test
    fun aRoomFailureDoesNotEndTheReread() = runTest {
        api.seed(300)
        val viewModel = openInRoom(100L..300L, place = 150)
        change(110, deleted = true)
        change(290, deleted = true)
        // The run's place, then the check before the second page.
        for (failing in listOf(1, 4)) {
            var reads = 0
            dao.beforeSeqs = { if (++reads == failing) throw IOException("disk") }
            reconnect()
            testScheduler.advanceTimeBy(300_000)
            assertTrue("failed at $failing", reads > failing)
            assertTrue("failed at $failing", viewModel.item(110).deleted && viewModel.item(290).deleted)
            change(110)
            change(290)
        }
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun aWindowThatKeepsFailingDoesNotHoldUpRoom() = runTest {
        val viewModel = detachedWindow()
        change(299, deleted = true)
        api.listFailureFor = { _, _, aroundSeq -> if (aroundSeq == "150") IOException("offline") else null }
        reconnect()
        testScheduler.advanceTimeBy(300_000)
        val tried = windowRepairs(150)
        val deleted = messages.observe(channel).first().single { it.seq == 299L }.deleted
        viewModel.viewModelScope.cancel()

        assertTrue("$tried", tried > 2)
        assertTrue(deleted)
    }

    @Test
    fun aSettledFileFarFromTheReaderInALongWindowIsReadToo() = runTest {
        api.seed(3000)
        setAttachment(910, "PENDING")
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        viewModel.jumpTo(1500)
        advanceUntilIdle()
        repeat(6) {
            viewModel.loadOlder()
            advanceUntilIdle()
            viewModel.loadNewer()
            advanceUntilIdle()
        }
        assertTrue(viewModel.windowActive.value)
        setAttachment(910, "READY")

        api.listArgs.clear()
        reconnect()
        advanceUntilIdle()

        assertEquals("READY", viewModel.attachmentStatus(910))
        // Ten pages around the reader, that file's, and Room's three rows.
        assertEquals(12, api.listArgs.size)
    }

    @Test
    fun aFailedWindowRereadIsRepeatedLessAndLess() = runTest {
        val viewModel = detachedWindow()
        change(130, deleted = true)
        val asked = mutableListOf<Long>()
        val start = testScheduler.currentTime
        api.listFailureFor = { _, _, aroundSeq ->
            if (aroundSeq == "150") asked += testScheduler.currentTime - start
            if (asked.size <= 3) java.io.IOException("offline") else null
        }

        reconnect()
        advanceUntilIdle()

        assertEquals(listOf(0L, 2_000L, 6_000L, 14_000L), asked)
        assertTrue(viewModel.item(130).deleted)
    }

    @Test
    fun aFailedWindowRereadEndsWithTheConnectionTheWindowAndTheAccount() = runTest {
        val ends = listOf<suspend (FeedViewModel) -> Unit>(
            { realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING },
            { it.jumpToLatest() },
            { it.jumpTo(250) },
            { tokens.save(null) },
        )
        for ((index, end) in ends.withIndex()) {
            api.server.clear()
            api.listFailureFor = null
            tokens.save(app.mobile.auth.Tokens("access$index", "refresh$index"))
            realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
            val viewModel = detachedWindow()
            api.listFailureFor = { _, _, aroundSeq -> if (aroundSeq == "150") java.io.IOException("offline") else null }
            reconnect()
            testScheduler.runCurrent()
            assertEquals(1, windowRepairs(150))

            end(viewModel)
            // Not until idle: a re-read that goes on would never be.
            testScheduler.advanceTimeBy(300_000)
            val asked = windowRepairs(150)
            viewModel.viewModelScope.cancel()

            assertEquals("end $index", 1, asked)
        }
    }

    @Test
    fun aWindowRereadDoesNotUndoANewerLiveEdit() = runTest {
        val viewModel = detachedWindow()
        change(120)
        val release = CompletableDeferred<Unit>()
        api.afterList = { release.await() }
        reconnect()
        advanceUntilIdle()
        change(120)
        // The live event does not wait for the re-read.
        messages.receiveLive(app.mobile.chats.LiveMessageKind.UPDATED, api.server.first { it.seq == "120" })
        advanceUntilIdle()
        assertEquals("m120 edited edited", viewModel.item(120).body)
        change(130, deleted = true)

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals("m120 edited edited", viewModel.item(120).body)
    }

    @Test
    fun rowsThatJoinRoomDuringTheRereadGetItThere() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        viewModel.jumpTo(240)
        advanceUntilIdle()
        val first = viewModel.items.value.orEmpty().minOf { it.seq!! }
        val end = viewModel.items.value.orEmpty().maxOf { it.seq!! }
        val older = CompletableDeferred<Unit>()
        api.beforeList = { _, _, aroundSeq -> if (aroundSeq == "240") older.await() }
        val newer = CompletableDeferred<Unit>()
        val answers = ArrayDeque(listOf(newer))
        api.afterList = { answers.removeFirstOrNull()?.await() }
        viewModel.loadNewer()
        advanceUntilIdle()
        change(first + 5, deleted = true)
        change(end + 2, deleted = true)
        reconnect()
        advanceUntilIdle()
        newer.complete(Unit)
        advanceUntilIdle()
        assertFalse("the window joined Room", viewModel.hasMoreAfter.value)
        assertTrue("the page from before the drop", viewModel.item(end + 2).deleted)
        assertFalse(viewModel.item(first + 5).deleted)

        older.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.item(first + 5).deleted)
    }

    /** What the realtime service does before it says connected. */
    private suspend fun kotlinx.coroutines.test.TestScope.reconnectWithCatchUp() {
        realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING
        messages.catchUpAll()
        api.listArgs.clear()
        realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
        advanceUntilIdle()
    }

    /** The feed with [run] stored in Room, at [place]. */
    private suspend fun kotlinx.coroutines.test.TestScope.openInRoom(run: LongRange, place: Long): FeedViewModel {
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        val rows = api.server.filter { it.seq.toLong() in run }.map(messages::entityFromWire)
        assertTrue(messages.joinWindow(channel, rows, hasMoreBefore = run.first > 1))
        viewModel.jumpTo(place)
        advanceUntilIdle()
        assertFalse("the place is in Room", viewModel.windowActive.value)
        api.listArgs.clear()
        return viewModel
    }

    @Test
    fun aPlaceReachedByPagingUpIsRereadInRoom() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        while (viewModel.items.value.orEmpty().first().seq!! > 121) {
            viewModel.loadOlder()
            advanceUntilIdle()
        }
        viewModel.jumpTo(130)
        advanceUntilIdle()
        assertFalse(viewModel.windowActive.value)
        val seqs = viewModel.items.value.orEmpty().map { it.seq }
        val token = viewModel.jumpToken.value
        change(130, deleted = true)
        change(200)
        change(299, deleted = true)
        var out = 0
        var most = 0
        api.beforeList = { _, _, _ -> most = maxOf(most, ++out) }
        api.afterList = {
            kotlinx.coroutines.yield()
            out -= 1
        }

        reconnectWithCatchUp()

        assertTrue(viewModel.item(130).deleted)
        assertEquals("m200 edited", viewModel.item(200).body)
        assertTrue(viewModel.item(299).deleted)
        assertEquals(seqs, viewModel.items.value.orEmpty().map { it.seq })
        assertEquals("the list is not moved", token, viewModel.jumpToken.value)
        assertEquals("the reader's place first, then the rest", listOf("130", null, null), api.listArgs.map { it.third })
        assertEquals("one page at a time", 1, most)
    }

    @Test
    fun aPlaceWhoseWindowHasJoinedRoomIsReread() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        viewModel.jumpTo(130)
        advanceUntilIdle()
        var pages = 0
        while (viewModel.hasMoreAfter.value && pages++ < 5) {
            viewModel.loadNewer()
            advanceUntilIdle()
        }
        assertFalse("the window joined Room", viewModel.windowActive.value)
        change(130, deleted = true)

        reconnectWithCatchUp()

        assertTrue(viewModel.item(130).deleted)
    }

    @Test
    fun roomsRunBelowADetachedWindowIsRereadToo() = runTest {
        val viewModel = detachedWindow()
        change(299, deleted = true)

        reconnectWithCatchUp()

        assertTrue(messages.observeConfirmed(channel).first().first { it.seq == 299L }.deleted)
        assertTrue(viewModel.windowActive.value)
    }

    @Test
    fun aLongRunIsRereadAroundTheReaderOnly() = runTest {
        api.seed(3_000)
        val viewModel = openInRoom(1L..3_000L, place = 1_500)
        for (seq in listOf(1L, 1_100L, 1_500L, 1_900L, 3_000L)) change(seq, deleted = true)

        reconnectWithCatchUp()

        assertEquals(FeedViewModel.REREAD_PAGES, api.listArgs.size)
        assertEquals(listOf(1_100L, 1_500L, 1_900L), viewModel.items.value.orEmpty().filter { it.deleted }.map { it.seq })
    }

    /** The window joins Room before the reconnect, or while its rows are being read again. */
    private suspend fun kotlinx.coroutines.test.TestScope.jumpInsideRoomDuringTheReread(joinsFirst: Boolean) {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        viewModel.jumpTo(240)
        advanceUntilIdle()
        if (joinsFirst) {
            viewModel.loadNewer()
            advanceUntilIdle()
        }
        change(240, deleted = true)
        val release = CompletableDeferred<Unit>()
        api.beforeList = { _, _, aroundSeq -> if (aroundSeq == "240") release.await() }
        api.listArgs.clear()
        reconnect()
        advanceUntilIdle()
        assertEquals(1, windowRepairs(240))
        if (!joinsFirst) {
            viewModel.loadNewer()
            advanceUntilIdle()
        }
        assertFalse("the window joined Room", viewModel.windowActive.value)
        viewModel.jumpTo(280)
        advanceUntilIdle()
        assertFalse(viewModel.item(240).deleted)

        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.item(240).deleted)
        viewModel.viewModelScope.cancel()
    }

    @Test
    fun aJumpInsideRoomDoesNotEndTheRereadOfAWindowThatJoinedMeanwhile() = runTest { jumpInsideRoomDuringTheReread(joinsFirst = false) }

    @Test
    fun aJumpInsideRoomDoesNotEndTheRereadOfRoom() = runTest { jumpInsideRoomDuringTheReread(joinsFirst = true) }

    @Test
    fun anOlderPageInRoomFromBeforeTheReconnectGetsEditsAndDeletions() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        val release = CompletableDeferred<Unit>()
        val answers = ArrayDeque(listOf(release))
        api.afterList = { answers.removeFirstOrNull()?.await() }
        viewModel.loadOlder()
        advanceUntilIdle()
        assertTrue("the page is out", answers.isEmpty())
        change(296)
        change(297, deleted = true)
        reconnect()
        advanceUntilIdle()

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals("m296 edited", viewModel.item(296).body)
        assertTrue(viewModel.item(297).deleted)
    }

    @Test
    fun aFailedRereadOfRoomEndsWithTheAccount() = runTest {
        api.seed(300)
        val viewModel = openInRoom(100L..300L, place = 150)
        api.listFailureFor = { _, _, _ -> java.io.IOException("offline") }
        reconnect()
        testScheduler.runCurrent()
        assertEquals(1, windowRepairs(150))

        // Even if Room still had the rows, they must not be asked for as the next user.
        tokens.save(null)
        tokens.save(Tokens("next access", "next refresh"))
        testScheduler.advanceTimeBy(300_000)
        val asked = windowRepairs(150)
        viewModel.viewModelScope.cancel()

        assertEquals(1, asked)
    }

    /** [read] asks for the page with the PENDING file at [seq]; its answer waits while the connection drops. */
    private suspend fun kotlinx.coroutines.test.TestScope.settledAcrossADrop(
        seq: Long,
        viewModel: FeedViewModel,
        whileOut: () -> Unit = ::reconnect,
        afterwards: () -> Unit = {},
        read: () -> Unit,
    ) {
        setAttachment(seq, "PENDING")
        val release = CompletableDeferred<Unit>()
        var held = false
        api.afterList = {
            if (!held) {
                held = true
                release.await()
            }
        }
        read()
        advanceUntilIdle()
        assertTrue(held)
        setAttachment(seq, "READY")
        whileOut()
        advanceUntilIdle()
        release.complete(Unit)
        advanceUntilIdle()
        afterwards()
        advanceUntilIdle()

        assertEquals("READY", viewModel.attachmentStatus(seq))
    }

    @Test
    fun anOlderPageReadAcrossADropIsRereadInRoom() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()

        settledAcrossADrop(297, viewModel) { viewModel.loadOlder() }
        // This one comes in before the state says connected again.
        settledAcrossADrop(
            294,
            viewModel,
            whileOut = { realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING },
            afterwards = { realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED },
        ) { viewModel.loadOlder() }
        assertFalse(viewModel.windowActive.value)
    }

    @Test
    fun anOlderPageInRoomIsRereadAlsoWhenAWindowOpenedMeanwhile() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        setAttachment(100, "PENDING")
        setAttachment(297, "PENDING")
        val release = CompletableDeferred<Unit>()
        api.afterList = { if (!release.isCompleted) release.await() }
        viewModel.loadOlder()
        advanceUntilIdle()
        realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING
        release.complete(Unit)
        advanceUntilIdle()
        viewModel.jumpTo(100)
        advanceUntilIdle()
        assertEquals("PENDING", viewModel.attachmentStatus(100))
        setAttachment(100, "READY")
        setAttachment(297, "READY")

        realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
        advanceUntilIdle()

        assertTrue(viewModel.windowActive.value)
        assertEquals("READY", viewModel.attachmentStatus(100))
        assertEquals("READY", messages.observeConfirmed(channel).first().first { it.seq == 297L }.attachments().single().status)
    }

    @Test
    fun anOlderPageThatReachedRoomAfterTheReconnectIsRereadThereUnderAWindow() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        setAttachment(297, "PENDING")
        val release = CompletableDeferred<Unit>()
        var held = false
        api.afterList = {
            if (!held) {
                held = true
                release.await()
            }
        }
        viewModel.loadOlder()
        advanceUntilIdle()
        assertTrue(held)
        setAttachment(297, "READY")
        reconnect()
        viewModel.jumpTo(100)
        advanceUntilIdle()
        assertTrue(viewModel.windowActive.value)

        release.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.windowActive.value)
        assertEquals("READY", messages.observeConfirmed(channel).first().first { it.seq == 297L }.attachments().single().status)
    }

    @Test
    fun aWindowOverTheSameRowsAndRoomAreEachRereadOnce() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        setAttachment(297, "PENDING")
        val older = CompletableDeferred<Unit>()
        val window = CompletableDeferred<Unit>()
        val answers = ArrayDeque(listOf(older, window))
        api.afterList = { answers.removeFirstOrNull()?.await() }
        viewModel.loadOlder()
        advanceUntilIdle()
        realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING
        advanceUntilIdle()
        viewModel.jumpTo(248)
        advanceUntilIdle()
        assertTrue("both are out", answers.isEmpty())
        setAttachment(297, "READY")
        realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
        advanceUntilIdle()
        window.complete(Unit)
        advanceUntilIdle()
        assertTrue(viewModel.hasMoreAfter.value)
        // Asked for without a connection, so the window has been read again by itself.
        assertEquals("READY", viewModel.attachmentStatus(297))
        api.listArgs.clear()

        older.complete(Unit)
        advanceUntilIdle()

        assertTrue(viewModel.windowActive.value)
        assertEquals("READY", viewModel.attachmentStatus(297))
        assertEquals("READY", messages.observeConfirmed(channel).first().first { it.seq == 297L }.attachments().single().status)
        assertEquals("only Room's page", 1, api.listArgs.size)
    }

    @Test
    fun aLatePageOfTheLastChannelLeavesTheWindowOfTheNextOneAlone() = runTest {
        val other = idOf("elsewhere")
        api.seed(300)
        setAttachment(50, "PENDING")
        val file = api.server[49].attachments
        api.server.replaceAll { it.copy(attachments = null) }
        api.server += (1L..300L).map {
            serverMessage(it, clientMsgId = idOf("other:$it"), attachments = if (it == 50L) file else null)
                .copy(id = idOf("other message:$it"), channelId = other)
        }
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        val release = CompletableDeferred<Unit>()
        val answers = ArrayDeque(listOf(release))
        api.afterList = { answers.removeFirstOrNull()?.await() }
        viewModel.loadOlder()
        advanceUntilIdle()
        assertTrue("the page is out", answers.isEmpty())
        reconnect()
        viewModel.open(other.toString())
        advanceUntilIdle()
        viewModel.jumpTo(50)
        advanceUntilIdle()
        assertEquals("PENDING", viewModel.attachmentStatus(50))
        api.listArgs.clear()

        release.complete(Unit)
        advanceUntilIdle()

        assertEquals("no page of the last channel is asked for", 0, api.listArgs.size)
        assertEquals("PENDING", viewModel.attachmentStatus(50))
    }

    @Test
    fun pagesReadWithoutADropAskForNoReread() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        api.listArgs.clear()
        setAttachment(297, "PENDING")
        viewModel.loadOlder()
        advanceUntilIdle()
        assertEquals("PENDING", viewModel.attachmentStatus(297))
        assertEquals("Room's page", 0, api.listArgs.count { it.third != null })

        setAttachment(150, "PENDING")
        viewModel.jumpTo(150)
        advanceUntilIdle()
        assertEquals("PENDING", viewModel.attachmentStatus(150))
        viewModel.loadOlder()
        advanceUntilIdle()
        // Only the jump's own page.
        assertEquals("the window's pages", 1, api.listArgs.count { it.third != null })
    }

    @Test
    fun anOlderPageThatFollowsItsJoinedWindowToRoomIsRereadThere() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        viewModel.jumpTo(240)
        advanceUntilIdle()
        assertTrue(viewModel.hasMoreAfter.value)
        val older = viewModel.items.value.orEmpty().minOf { it.seq!! } - 1

        settledAcrossADrop(
            older,
            viewModel,
            whileOut = {
                var pages = 0
                while (viewModel.hasMoreAfter.value && pages++ < 5) {
                    viewModel.loadNewer()
                    testScheduler.advanceUntilIdle()
                }
                assertFalse("the window joined Room", viewModel.hasMoreAfter.value)
                reconnect()
            },
        ) { viewModel.loadOlder() }
    }

    @Test
    fun aWindowPageReadAcrossADropIsRereadOnceItIsIn() = runTest {
        api.seed(300)
        val viewModel = opened(realtime)
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()

        settledAcrossADrop(150, viewModel) { viewModel.jumpTo(150) }
        assertTrue(viewModel.windowActive.value)
        val older = viewModel.items.value.orEmpty().minOf { it.seq!! } - 1
        settledAcrossADrop(older, viewModel) { viewModel.loadOlder() }
        val newer = viewModel.items.value.orEmpty().maxOf { it.seq!! } + 1
        settledAcrossADrop(newer, viewModel) { viewModel.loadNewer() }
        assertTrue(viewModel.windowActive.value)
    }

    @Test
    fun aRememberedRereadDoesNotGoOnToAnotherWindow() = runTest {
        val release = CompletableDeferred<Unit>()
        val viewModel = heldWindowRepair(release)
        reconnect()
        viewModel.jumpTo(150)
        advanceUntilIdle()
        api.listArgs.clear()

        release.complete(Unit)
        advanceUntilIdle()

        // It was read after the reconnect, so it lacks nothing, and Room's run did not wait.
        assertEquals(emptyList<Any>(), api.listArgs)
    }

    @Test
    fun aRememberedWindowRereadEndsWithTheVisitTheAccountAndTheScreen() = runTest {
        val ends = listOf<suspend (FeedViewModel) -> Unit>(
            { it.open(channel, "another visit") },
            {
                // Without a session nothing is asked at all: the next user shows a re-read that goes on.
                tokens.save(null)
                tokens.save(Tokens("next access", "next refresh"))
            },
            { it.viewModelScope.cancel() },
        )
        for ((index, end) in ends.withIndex()) {
            api.server.clear()
            api.beforeList = null
            api.listFailureFor = null
            tokens.save(app.mobile.auth.Tokens("access$index", "refresh$index"))
            val release = CompletableDeferred<Unit>()
            val viewModel = heldWindowRepair(release)
            api.listFailureFor = { _, _, aroundSeq -> if (aroundSeq == "299") IOException("offline") else null }
            reconnect()

            end(viewModel)
            val askedInRoom = windowRepairs(299)
            // Not until idle: a re-read that goes on may never be.
            testScheduler.advanceTimeBy(300_000)
            release.complete(Unit)
            testScheduler.advanceTimeBy(300_000)
            val asked = windowRepairs(50)
            val askedInRoomLater = windowRepairs(299) - askedInRoom
            viewModel.viewModelScope.cancel()

            assertEquals("end $index", 2, asked)
            // The same channel's stored rows are still wanted by its next visit, and by nobody else.
            assertEquals("Room, end $index: $askedInRoomLater", index == 0, askedInRoomLater > 0)
        }
    }

    @Test
    fun scrollingUpLoadsTheOlderPage() = runTest {
        api.seed(5)
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()

        viewModel.loadOlder()
        advanceUntilIdle()

        assertEquals(listOf("m1", "m2", "m3", "m4", "m5"), viewModel.items.value?.map { it.body })
        assertFalse(viewModel.hasMoreBefore.value)
    }

    @Test
    fun aSentMessageShowsAtOnceAsSending() = runTest {
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()

        assertTrue(viewModel.send("hello **team**"))
        advanceUntilIdle()

        val item = viewModel.items.value.orEmpty().single()
        assertEquals("hello **team**", item.body)
        assertEquals(MessageStatus.PENDING, item.status)
        assertEquals("Me", item.authorName)
        assertEquals(listOf(channel), scheduler.scheduled)
    }

    @Test
    fun aMessageIsStoredAlsoWhenTheScreenGoesAtOnce() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        assertTrue(viewModel.send("hello"))
        viewModel.viewModelScope.cancel()
        advanceUntilIdle()
        val stored = messages.observe(channel).first().single()
        assertEquals("hello" to MessageStatus.PENDING, stored.body to stored.status)
        assertEquals(listOf(channel), scheduler.scheduled)

        api.createFailure = { httpError(400) }
        messages.drain(channel)
        val again = opened()
        backgroundScope.launch { again.items.collect {} }
        advanceUntilIdle()
        again.retry(again.items.value.orEmpty().single())
        again.viewModelScope.cancel()
        advanceUntilIdle()
        assertEquals(listOf(channel, channel), scheduler.scheduled)
    }

    @Test
    fun textThatCouldNotBeStoredComesBack() = runTest {
        val viewModel = opened()
        dao.upsertFailure = IOException("disk")
        assertTrue(viewModel.send("first"))
        advanceUntilIdle()
        dao.upsertFailure = null
        tokens.noteSignOut()
        assertTrue(viewModel.send("second"))
        advanceUntilIdle()
        assertEquals("first\nsecond", viewModel.draftOf(channel))
        assertTrue(scheduler.scheduled.isEmpty())
    }

    @Test
    fun whatOneUserTypedIsNotOfferedToTheNext() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        assertTrue(viewModel.send("stored"))
        advanceUntilIdle()
        messages.drain(channel)
        advanceUntilIdle()
        viewModel.startEdit(viewModel.items.value.orEmpty().single())
        dao.upsertFailure = IOException("disk")
        assertTrue(viewModel.send("returned before"))
        advanceUntilIdle()
        assertEquals("returned before", viewModel.draftOf(channel))
        assertEquals("stored", viewModel.editing.value?.text)

        // The refusal of this one comes only after the next user has signed in.
        assertTrue(viewModel.send("returned after"))
        tokens.save(null)
        tokens.save(Tokens("next", "next"))
        tokens.noteUser("next")
        advanceUntilIdle()

        assertEquals("", viewModel.draftOf(channel))
        assertNull(viewModel.editing.value)
        assertTrue(viewModel.send("the next user's own"))
        advanceUntilIdle()
        assertEquals("the next user's own", viewModel.draftOf(channel))
    }

    /** The refusal is there only after the view model has seen the next user. */
    @Test
    fun aRefusalAfterTheNextSignInBringsNothingBack() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val answer = CompletableDeferred<Unit>()
        val slow = FakeMessageDao().apply { afterClear = { answer.await() } }
        workspaces.refresh()
        val messages = MessageRepository(slow, SessionApi(api), SessionApi(workspaceApi), users, scheduler, Clock { 1_765_000_000_000L }, tokens.signIns)
        val viewModel = FeedViewModel(messages, workspaces, FakeRealtime(onState = messages::noteConnection), conversations, tokens, Clock { 1L })
        viewModel.open(channel)
        advanceUntilIdle()
        launch { messages.removeChannels(listOf("another")) }
        advanceUntilIdle()
        assertTrue(viewModel.send("the first user's"))
        advanceUntilIdle()
        tokens.noteSignOut()
        tokens.save(null)
        launch { messages.onSignOut() }
        advanceUntilIdle()
        tokens.save(Tokens("next", "next"))
        viewModel.open(channel)
        advanceUntilIdle()
        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals("", viewModel.draftOf(channel))
        assertTrue("nor sent as the next user", messages.observe(channel).first().isEmpty())
    }

    @Test
    fun aMessageThatCannotBeSentStaysInTheComposer() = runTest {
        val viewModel = opened()

        assertFalse(viewModel.send("   "))
        assertFalse(viewModel.send("x".repeat(MESSAGE_BODY_MAX_LENGTH + 1)))
        assertTrue(scheduler.scheduled.isEmpty())
    }

    @Test
    fun aFailedReadSaysSoAndKeepsWhatIsStored() = runTest {
        api.seed(2)
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()

        api.listFailure = { IOException("offline") }
        viewModel.refresh()
        advanceUntilIdle()

        assertTrue(viewModel.syncFailed.value)
        assertEquals(listOf("m1", "m2"), viewModel.items.value?.map { it.body })
    }

    @Test
    fun aFailedMessageCanBeSentAgain() = runTest {
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        viewModel.send("hello")
        advanceUntilIdle()
        api.createFailure = { httpError(403) }
        messages.drain(channel)
        advanceUntilIdle()
        val failed = viewModel.items.value.orEmpty().single()
        assertEquals(MessageStatus.FAILED, failed.status)

        viewModel.retry(failed)
        advanceUntilIdle()

        assertEquals(MessageStatus.PENDING, viewModel.items.value.orEmpty().single().status)
    }

    @Test
    fun onlyTheUsersOwnMessagesCanBeEditedOrDeleted() = runTest {
        api.server += serverMessage(1)
        api.server += serverMessage(2, author = ME, body = "mine")
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()

        val (ada, mine) = viewModel.items.value.orEmpty()
        assertFalse(ada.canEdit || ada.canDelete)
        assertTrue(mine.own && mine.canEdit && mine.canDelete)
    }

    @Test
    fun editingPutsTheNewTextInTheFeed() = runTest {
        api.server += serverMessage(1, author = ME, body = "mine")
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()

        viewModel.startEdit(viewModel.items.value.orEmpty().single())
        assertEquals("mine", viewModel.editing.value?.text)
        assertFalse(viewModel.saveEdit(" "))
        assertTrue(viewModel.saveEdit("mine, edited"))
        advanceUntilIdle()

        assertEquals(null, viewModel.editing.value)
        val item = viewModel.items.value.orEmpty().single()
        assertEquals("mine, edited", item.body)
        assertTrue(item.edited)
    }

    /** UL-783: it is not only unheard, it does not go on. */
    @Test
    fun aChangeWithoutAnAnswerEndsWithItsSignIn() = runTest {
        api.server += serverMessage(1, author = ME, body = "mine")
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        var out = 0
        api.changeFailure = {
            out++
            try {
                awaitCancellation()
            } finally {
                out--
            }
        }
        viewModel.delete(viewModel.items.value.orEmpty().single())
        advanceUntilIdle()
        assertEquals(1, out)

        tokens.save(Tokens("next", "next"))
        advanceUntilIdle()
        assertEquals(0, out)
        assertEquals(null, viewModel.notice.value)
    }

    @Test
    fun aRefusedDeleteIsReportedAndTheMessageStays() = runTest {
        api.server += serverMessage(1, author = ME, body = "mine")
        val viewModel = opened()
        backgroundScope.launch { viewModel.items.collect {} }
        advanceUntilIdle()
        api.changeFailure = { httpError(403) }

        viewModel.delete(viewModel.items.value.orEmpty().single())
        advanceUntilIdle()

        assertEquals(FeedNotice.FORBIDDEN, viewModel.notice.value)
        assertFalse(viewModel.items.value.orEmpty().single().deleted)
        viewModel.consumeNotice()
        assertEquals(null, viewModel.notice.value)
    }
}
