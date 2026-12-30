package app.mobile

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.ConversationEntity
import app.mobile.api.models.MessagesCreateRequest
import app.mobile.api.models.MessagesList200ResponseMessagesInnerAttachmentsInner
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ATTACHMENT_INVALID
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.DrainResult
import app.mobile.chats.MessageRepository
import app.mobile.chats.SendResult
import app.mobile.data.Clock
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageAttachment
import app.mobile.data.local.MessageDao
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.attachments
import app.mobile.di.apiJson
import app.mobile.files.AttachmentUploads
import app.mobile.files.UploadFailureReason
import app.mobile.files.UploadFiles
import app.mobile.files.UploadSource
import app.mobile.files.UploadState
import app.mobile.realtime.RealtimeSync
import app.mobile.realtime.RealtimeSync.RemovalCause
import app.mobile.realtime.RealtimeSync.RemovalResult
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

/** A message with files through the send queue, and the composer's side of it (UL-615). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MessageFilesTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val channel = CHANNEL.toString()
    private val api = FakeMessagesApi()
    private val filesApi = FakeFilesApi(now = { 0L })
    private val storage = FakeUploadStorage()
    private val scheduler = FakeSendScheduler()
    private val tokens = signedInStore()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team")) } }
    private val clock = object : Clock {
        override fun now() = 1_765_000_000_000L
        override fun elapsedRealtime() = 0L
    }
    private val fileIds = List(2) { UUID(0x4000, 10L + it) }
    private val files = fileIds.mapIndexed { n, id -> MessageAttachment(id.toString(), "image/png", "$n.png", 10, "PENDING") }

    private val departed = DepartedChats()

    private fun repository(dao: MessageDao) =
        MessageRepository(dao, SessionApi(api), SessionApi(workspaceApi), users, scheduler, clock, tokens.signIns, departed)

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** The server's own copy: what it stored for the ids it was sent. */
    private fun serverStoresFiles() {
        api.createFailure = { request ->
            val attachments = request.attachmentIds.orEmpty().map {
                MessagesList200ResponseMessagesInnerAttachmentsInner(
                    fileId = it, height = 5, mime = "image/png", name = "server.png", propertySize = 10, status = "READY", width = 5,
                )
            }
            if (api.server.none { it.clientMsgId == request.clientMsgId }) {
                api.server += serverMessage(api.server.size + 1L, ME, request.body.orEmpty(), request.clientMsgId, attachments)
            }
            null
        }
    }

    @Test
    fun aQueuedMessageKeepsItsFilesThroughARestartAndALostAnswer() = runTest {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .setQueryCoroutineContext(StandardTestDispatcher(testScheduler)).build()
        try {
            assertEquals(SendResult.Queued, repository(db.messageDao()).send(channel, "", files))
            // The process ended: another repository finds the message in Room.
            val restarted = repository(db.messageDao())
            serverStoresFiles()
            api.lostResponse = true
            assertEquals(DrainResult.Retry, restarted.drain(channel))
            assertEquals(DrainResult.Done, restarted.drain(channel))

            assertEquals(listOf(fileIds, fileIds), api.createRequests.map { it.attachmentIds })
            assertEquals(1, api.createRequests.map { it.clientMsgId }.distinct().size)
            val row = db.messageDao().observe(channel).first().single()
            assertEquals(MessageStatus.SENT, row.status)
            assertEquals("the server's copy", listOf("server.png" to "READY", "server.png" to "READY"), row.attachments().map { it.name to it.status })
        } finally {
            db.close()
        }
    }

    @Test
    fun theRequestIsTheOneTheServerTakes() {
        val json = apiJson.parseToJsonElement(
            apiJson.encodeToString(MessagesCreateRequest.serializer(), MessagesCreateRequest(idOf("client"), fileIds, "")),
        ).jsonObject
        assertEquals("", json.getValue("body").jsonPrimitive.content)
        assertEquals(fileIds.map { it.toString() }, json.getValue("attachmentIds").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun aMessageNeedsTextOrFilesAndHoldsTen() = runTest {
        val messages = repository(FakeMessageDao())
        assertEquals(SendResult.Invalid, messages.send(channel, " "))
        assertEquals(SendResult.Invalid, messages.send(channel, "text", List(11) { files[0] }))
        assertEquals(SendResult.Queued, messages.send(channel, " ", List(10) { files[0] }))
        assertEquals("", messages.observe(channel).first().single().body)
    }

    @Test
    fun filesTheServerNoLongerTakesFailTheMessageForGood() = runTest {
        val messages = repository(FakeMessageDao())
        messages.send(channel, "look", files)
        messages.send(channel, "next")
        api.createFailure = { if (it.attachmentIds.isNullOrEmpty()) null else httpError(400, """{"code":"message.attachment_invalid"}""") }

        assertEquals(DrainResult.Done, messages.drain(channel))

        val refused = messages.observe(channel).first().single { it.body == "look" }
        assertEquals(MessageStatus.FAILED, refused.status)
        assertEquals(listOf(ATTACHMENT_INVALID, ATTACHMENT_INVALID), refused.attachments().map { it.status })
        assertEquals("the others go on", MessageStatus.SENT, messages.observe(channel).first().single { it.body == "next" }.status)
        messages.retry(refused.authorId, refused.clientMsgId)
        assertEquals(MessageStatus.FAILED, messages.observe(channel).first().single { it.body == "look" }.status)
    }

    @Test
    fun theServersCopyDoesNotTakeOverARefusalOfThisDevice() = runTest {
        val messages = repository(FakeMessageDao())
        messages.send(channel, "look", files)
        api.createFailure = { httpError(400, """{"code":"message.attachment_invalid"}""") }
        messages.drain(channel)
        // It had been stored all the same, by a request whose answer was lost.
        val sent = api.createRequests.single()
        api.server += serverMessage(
            1, ME, "look", sent.clientMsgId,
            fileIds.map {
                MessagesList200ResponseMessagesInnerAttachmentsInner(
                    fileId = it, height = null, mime = "image/png", name = "a.png", propertySize = 10, status = "PENDING", width = null,
                )
            },
        )

        messages.refreshLatest(channel)

        val row = messages.observe(channel).first().single()
        assertEquals(MessageStatus.SENT, row.status)
        assertEquals("still being prepared there", listOf("PENDING", "PENDING"), row.attachments().map { it.status })
    }

    @Test
    fun aStoredMessageIsQueuedEvenWhenItsWorkerCannotBeAskedFor() = runTest {
        val dao = FakeMessageDao()
        val composer = composer(dao)
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        scheduler.onSchedule = { throw IllegalStateException("no WorkManager") }

        assertTrue(composer.viewModel.send("look"))
        advanceUntilIdle()

        assertEquals(MessageStatus.PENDING, dao.messages.value.single().status)
        assertEquals("not to be sent twice", "", composer.viewModel.draftOf(channel))
        assertTrue(composer.viewModel.uploads.value.isEmpty())
        composer.messages.resumeSending()
        assertEquals(listOf(channel), scheduler.resumed)
    }

    @Test
    fun anotherRefusalLeavesTheFilesForAnotherTry() = runTest {
        val messages = repository(FakeMessageDao())
        messages.send(channel, "look", files)
        api.createFailure = { httpError(400, """{"code":"request.validation_failed"}""") }
        messages.drain(channel)

        val failed = messages.observe(channel).first().single()
        assertEquals(listOf("PENDING", "PENDING"), failed.attachments().map { it.status })
        messages.retry(failed.authorId, failed.clientMsgId)
        assertEquals(MessageStatus.PENDING, messages.observe(channel).first().single().status)
    }

    private class Composer(val viewModel: FeedViewModel, val uploads: AttachmentUploads, val messages: MessageRepository)

    private suspend fun TestScope.composer(dao: MessageDao = FakeMessageDao(), conversationDao: FakeConversationDao = FakeConversationDao()): Composer {
        val scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val messages = repository(dao)
        val uploads = AttachmentUploads(
            SessionApi(filesApi), tokens.signIns, UploadFiles(context, UnconfinedTestDispatcher(testScheduler)), storage, clock, scope, departed,
        )
        return Composer(viewModel(messages, uploads, scope, conversationDao), uploads, messages)
    }

    private val currentWorkspace = MemoryCurrentWorkspaceStore()

    private suspend fun viewModel(
        messages: MessageRepository, uploads: AttachmentUploads, scope: CoroutineScope, conversationDao: FakeConversationDao = FakeConversationDao(),
    ): FeedViewModel {
        val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(), currentWorkspace, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns,
        ).also { it.refresh() }
        val conversations = ConversationRepository(
            conversationDao, SessionApi(FakeChannelsApi()), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
        )
        return FeedViewModel(
            messages, workspaces, FakeRealtime(onState = messages::noteConnection), conversations, tokens, clock, scope, attachmentUploads = uploads,
        ).also {
            it.open(channel)
            scope.launch { it.items.collect {} }
        }
    }

    private val picker by lazy { PickedFilesProvider.create() }

    private fun picked(name: String) = picker.serve(name, "text/plain", name.toByteArray())

    @Test
    fun sendWaitsForTheFilesAndGoesWithoutText() = runTest {
        val held = CompletableDeferred<Unit>()
        storage.answer = { _, _ -> held.await() }
        val composer = composer()
        composer.viewModel.attach(listOf(picked("1.txt"), picked("2.txt")))
        advanceUntilIdle()
        assertEquals(2, composer.viewModel.uploads.value.size)
        assertFalse("a file is still uploading", composer.viewModel.send("text"))
        assertFalse(FeedViewModel.canSend("text", composer.viewModel.uploads.value))
        held.complete(Unit)
        advanceUntilIdle()
        assertTrue(FeedViewModel.canSend("", composer.viewModel.uploads.value))

        assertTrue(composer.viewModel.send(""))
        advanceUntilIdle()

        val row = composer.messages.observe(channel).first().single()
        assertEquals("in the order picked", listOf("1.txt", "2.txt"), row.attachments().map { it.name })
        assertTrue(composer.viewModel.uploads.value.isEmpty())
        assertFalse("nothing is left to send", composer.viewModel.send(""))
    }

    /** An invitation to a channel of another workspace promises nothing about them, since nothing goes (UL-621). */
    @Test
    fun aWorkspaceSwitchKeepsTheDraftTheFilesAndAnOpenEdit() = runTest {
        workspaceApi.list = { listOf(workspace("team"), workspace("other")) }
        currentWorkspace.set("team")
        api.server += serverMessage(1, ME, "mine")
        val composer = composer()
        val feed = composer.viewModel
        advanceUntilIdle()
        feed.composer(channel).set(ComposerText("half a thought"))
        feed.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        feed.startEdit(feed.items.value!!.single())
        feed.setEditText("mine, better")

        currentWorkspace.set("other")
        advanceUntilIdle()
        currentWorkspace.set("team")
        advanceUntilIdle()

        assertEquals("half a thought", feed.draftOf(channel))
        assertEquals("1.txt", feed.uploads.value.single().name)
        assertEquals("mine, better", feed.editing.value?.text)
    }

    @Test
    fun aMessageThatCouldNotBeStoredGivesTextAndFilesBack() = runTest {
        val dao = FakeMessageDao()
        val composer = composer(dao)
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        dao.upsertFailure = IllegalStateException("disk full")

        assertTrue(composer.viewModel.send("look"))
        advanceUntilIdle()

        assertTrue("nothing is queued as well", dao.messages.value.isEmpty())
        assertEquals("look", composer.viewModel.draftOf(channel))
        val kept = composer.viewModel.uploads.value.single()
        assertTrue(kept.state is UploadState.Ready && !kept.sending)

        composer.viewModel.composer(channel).take()
        composer.viewModel.send("")
        advanceUntilIdle()
        assertEquals("no empty line for the composer", "", composer.viewModel.draftOf(channel))

        dao.upsertFailure = null
        assertTrue(composer.viewModel.send(""))
        advanceUntilIdle()
        assertEquals("queued once", listOf("1.txt"), dao.messages.value.single().attachments().map { it.name })
    }

    @Test
    fun aSecondTapWhileTheMessageIsBeingStoredSendsNothing() = runTest {
        val dao = FakeMessageDao()
        val composer = composer(dao)
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        val storing = CompletableDeferred<Unit>()
        dao.afterUpsert = { storing.await() }

        assertTrue(composer.viewModel.send(""))
        assertFalse(composer.viewModel.send(""))
        storing.complete(Unit)
        advanceUntilIdle()

        assertEquals(1, dao.messages.value.size)
    }

    @Test
    fun theFilesOutliveTheScreenAndItsViewModel() = runTest {
        val held = CompletableDeferred<Unit>()
        storage.answer = { _, onSent ->
            onSent(3)
            held.await()
        }
        val composer = composer()
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()

        val next = viewModel(composer.messages, composer.uploads, backgroundScope)
        advanceUntilIdle()

        assertEquals(composer.viewModel.uploads.value, next.uploads.value)
        assertEquals(UploadState.Uploading(3 * 95 / 5), next.uploads.value.single().state)
    }

    @Test
    fun aRemovedChannelTakesItsFilesAlong() = runTest {
        val composer = composer()
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns,
        )
        val conversations = ConversationRepository(
            FakeConversationDao(), SessionApi(FakeChannelsApi()), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
        )
        val sync = RealtimeSync(composer.messages, conversations, workspaces, tokens.signIns, backgroundScope, composer.uploads)

        val removed = buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(channel)) }) }

        // The account changes at the same time: the event waits for that, and is not the next user's.
        tokens.signIns.change {
            val event = backgroundScope.launch { runCatching { sync.onEvent("channel:removed", removed) } }
            runCurrent()
            assertTrue(event.isActive)
            assertEquals("nothing is removed before the sign-in is certain", 1, composer.viewModel.uploads.value.size)
            tokens.save(Tokens("next", "next"))
        }
        advanceUntilIdle()
        assertEquals(1, composer.uploads.of(channel).size)

        sync.onEvent("channel:removed", removed)
        advanceUntilIdle()
        assertTrue(composer.uploads.of(channel).isEmpty())
    }

    private fun conversations(dao: FakeConversationDao, access: ChannelAccess = ChannelAccess()) = ConversationRepository(
        dao, SessionApi(FakeChannelsApi()), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns, access,
    )

    private suspend fun TestScope.leaving(
        composer: Composer,
        conversationDao: FakeConversationDao = FakeConversationDao(),
        conversations: ConversationRepository = conversations(conversationDao),
    ): RealtimeSync {
        val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns,
        ).also { it.refresh() }
        return RealtimeSync(composer.messages, conversations, workspaces, tokens.signIns, backgroundScope, composer.uploads)
    }

    /** Lost without a connection: a file alone is enough to ask about the channel (UL-889). */
    @Test
    fun aFileInAChannelThatNoListHasGoesOnceTheServerSaysOut() = runTest {
        val composer = composer()
        val conversations = conversations(FakeConversationDao())
        leaving(composer, conversations = conversations)
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        workspaceApi.projects = { emptyList() }

        conversations.refresh("team")
        runCurrent()
        assertEquals("it can be read", 1, composer.uploads.of(channel).size)
        assertEquals(listOf(channel), api.accessQuestions)

        advanceTimeBy(600_001)
        api.accessAnswer = { httpError(404, """{"code":"channel.not_found"}""") }
        conversations.refresh("team")
        runCurrent()
        assertTrue(composer.uploads.of(channel).isEmpty())
        assertFalse("the chat stays open, as after channel:removed", channel in departed)
    }

    private class Lost(val composer: Composer, val conversations: ConversationRepository, val rows: FakeConversationDao, val dao: FakeMessageDao)

    /** A file is in a channel that no list has, and the server says that the user is out. */
    private suspend fun TestScope.lost(): Lost {
        val rows = FakeConversationDao()
        val dao = FakeMessageDao(rows)
        val composer = composer(dao)
        val conversations = conversations(rows)
        leaving(composer, rows, conversations)
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        workspaceApi.projects = { emptyList() }
        api.accessAnswer = { httpError(404, """{"code":"channel.not_found"}""") }
        return Lost(composer, conversations, rows, dao)
    }

    /** Room failed to put the other one's message aside: no file of this user brings the channel back into the question. */
    @Test
    fun aFileDoesNotNominateAChannelWhereAnotherSignInHasUnsentMessages() = runTest {
        val app = lost()
        val theirs = MessageEntity(
            authorId = "ada", clientMsgId = "theirs", channelId = channel, id = null, seq = null, body = "theirs", createdAt = 1, editedAt = null,
            deleted = false, deletedByModerator = false, version = 1, status = MessageStatus.FAILED, signInId = "before",
        )
        app.dao.upsert(listOf(theirs))

        app.conversations.refresh("team")
        runCurrent()

        assertEquals(emptyList<String>(), api.accessQuestions)
        assertEquals(listOf(theirs), app.dao.messages.value)
        assertEquals(1, app.composer.uploads.of(channel).size)

        app.dao.putAsideOthers(tokens.signIns.currentId!!, 1)
        app.conversations.refresh("team")
        runCurrent()
        assertTrue("a file alone is enough again", app.composer.uploads.of(channel).isEmpty())
    }

    /** The answer was about what was there before. The chat is still open, and the photo is the only copy. */
    @Test
    fun aPhotoTakenWhileALostChannelIsDeletedStaysAndSaysThatItCannotGo() = runTest {
        val app = lost()
        filesApi.createAnswer = { throw httpError(404, """{"code":"channel.not_found"}""") }
        val photo = app.composer.viewModel.newPhoto()!!.apply { writeText("photo") }
        app.rows.beforeDelete = { app.composer.viewModel.attachPhoto(photo.path, taken = true) }

        app.conversations.refresh("team")
        runCurrent()

        fun left() = app.composer.uploads.of(channel).single()
        assertEquals("the file of before is gone", UploadFailureReason.FORBIDDEN, (left().state as UploadState.Failed).failure.reason)
        assertTrue(photo.exists())
        // No later question takes it away either, as long as no list has the channel again.
        app.rows.beforeDelete = {}
        advanceTimeBy(600_001)
        app.conversations.refresh("team")
        runCurrent()
        assertTrue(photo.exists())
        assertEquals(1, api.accessQuestions.size)

        app.composer.viewModel.removeUpload(left().id)
        advanceUntilIdle()
        assertFalse(photo.exists())
    }

    @Test
    fun aMessageWrittenWhileALostChannelIsDeletedGoesBackToTheComposer() = runTest {
        val app = lost()
        app.rows.beforeDelete = { assertTrue(app.composer.viewModel.send("written")) }

        app.conversations.refresh("team")
        runCurrent()

        assertTrue(app.dao.messages.value.isEmpty())
        assertEquals("written", app.composer.viewModel.draftOf(channel))
        // Sent once more from the open chat: it stays there as not sent.
        app.rows.beforeDelete = {}
        app.composer.messages.send(channel, "again")
        advanceTimeBy(600_001)
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(listOf("again"), app.dao.messages.value.map { it.body })
        assertEquals(1, api.accessQuestions.size)
    }

    /** Room refuses: what the composer had is still there, and what comes after it is not the repeated deletion's. */
    @Test
    fun aRefusedDeletionOfALostChannelTakesNoPhoto() = runTest {
        val app = lost()
        val before = app.composer.uploads.of(channel).single()
        app.dao.deleteChannelFailure = IllegalStateException("disk")
        app.conversations.refresh("team")
        runCurrent()
        assertEquals(listOf(before.id), app.composer.uploads.of(channel).map { it.id })
        val photo = app.composer.viewModel.newPhoto()!!.apply { writeText("photo") }
        app.composer.viewModel.attachPhoto(photo.path, taken = true)
        runCurrent()
        val after = app.composer.uploads.of(channel).last()
        assertEquals(2, app.composer.uploads.of(channel).size)
        app.dao.deleteChannelFailure = null

        app.conversations.refresh("team")
        runCurrent()

        assertEquals(listOf(after.id), app.composer.uploads.of(channel).map { it.id })
        assertTrue(photo.exists())
        assertTrue(app.dao.messages.value.isEmpty())
    }

    /** The leave finds the user out after the event was handled: a file picked since stays, and so does the chat. */
    @Test
    fun aFileAttachedAfterTheRemovalIsNotTheLeaves() = runTest {
        val composer = composer()
        val sync = leaving(composer)
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(channel)) }) })
        assertTrue(composer.uploads.of(channel).isEmpty())
        composer.viewModel.attach(listOf(picked("2.txt")))
        advanceUntilIdle()

        assertEquals(RemovalResult.CHAT_STAYS, sync.removeMembership(channel, RemovalCause.LEAVE) { true })

        assertEquals(1, composer.uploads.of(channel).size)
        assertFalse(channel in departed)
        assertEquals(RemovalResult.CHAT_CLOSES, sync.removeMembership(channel, RemovalCause.CONFIRMED_LEAVE) { true })
        assertTrue(composer.uploads.of(channel).isEmpty())
    }

    /** The server refuses the channel once more, and the background check asks: that file is newer than the loss (UL-1083). */
    @Test
    fun aFileAttachedAfterTheRemovalIsNotTheBackgroundChecks() = runTest {
        for (cause in listOf(RemovalCause.LOSS, RemovalCause.REFUSAL)) {
            val composer = composer()
            val sync = leaving(composer)
            sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(channel)) }) })
            composer.viewModel.attach(listOf(picked("$cause.txt")))
            advanceUntilIdle()

            assertEquals(RemovalResult.CHAT_STAYS, sync.removeMembership(channel, cause) { true })

            assertEquals("$cause", 1, composer.uploads.of(channel).size)
        }
    }

    /** Leaving a group: a file attached after the server was asked shows that the user is in it. */
    @Test
    fun aFileAttachedSinceTheQuestionKeepsTheChannel() = runTest {
        val composer = composer()
        val sync = leaving(composer)
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        assertFalse("a file alone is something left", sync.isEmptied(channel))
        composer.messages.send(channel, "unsent")
        val asked = sync.membership(channel)
        composer.viewModel.attach(listOf(picked("2.txt")))
        advanceUntilIdle()

        assertEquals(RemovalResult.NOTHING_DELETED, sync.removeMembership(channel, RemovalCause.CONFIRMED_LEAVE) { it == asked })
        assertEquals(2, composer.uploads.of(channel).size)
        assertTrue(composer.messages.hasStored(channel))
        assertFalse(sync.isEmptied(channel))

        assertEquals(RemovalResult.CHAT_CLOSES, sync.removeMembership(channel, RemovalCause.CONFIRMED_LEAVE) { true })
        assertTrue(sync.isEmptied(channel))

        // A file is a sign of a return by itself; one that a removal took is not.
        departed.closed(setOf(channel))
        val empty = sync.membership(channel)
        composer.uploads.attach(channel, listOf(UploadSource.Picked(picked("3.txt"))))
        val withFile = sync.membership(channel)
        assertFalse(withFile.hasNoSignOfReturnSince(empty))
        assertTrue(empty.hasNoSignOfReturnSince(withFile))

        // The tap that opened the camera or a picker has counted; closing it without a file is nothing new.
        val writings = composer.messages.writings(channel)
        composer.viewModel.attach(emptyList())
        composer.viewModel.attachPhoto("nowhere", false)
        assertEquals(writings, composer.messages.writings(channel))
    }

    /** The chat closes, so its composer keeps nothing, whenever it was added. */
    @Test
    fun whatIsAddedDuringTheDeletionGoesWithTheChat() = runTest {
        val conversationDao = FakeConversationDao()
        val dao = FakeMessageDao(conversationDao)
        val composer = composer(dao)
        val sync = leaving(composer, conversationDao)
        conversationDao.beforeDelete = {
            composer.viewModel.attach(listOf(picked("1.txt")))
        }

        assertEquals(RemovalResult.CHAT_CLOSES, sync.removeMembership(channel, RemovalCause.CONFIRMED_LEAVE) { true })
        advanceUntilIdle()
        assertTrue(sync.isEmptied(channel))

        // The shell has not closed it yet.
        composer.viewModel.attach(listOf(picked("2.txt")))
        composer.viewModel.send("too late")
        advanceUntilIdle()
        assertTrue(sync.isEmptied(channel))
        assertEquals("the draft would outlive the chat", "", composer.viewModel.draftOf(channel))

        departed.closed(setOf(channel))
        composer.viewModel.attach(listOf(picked("3.txt")))
        advanceUntilIdle()
        assertEquals(1, composer.uploads.of(channel).size)
    }

    /** Known as lost and empty, so the chat was to close: what comes while Room works keeps it open, unless the server took the leave. */
    @Test
    fun whatIsAddedDuringAnEmptyDeletionKeepsTheChatOfALeaveThatIsNotConfirmed() {
        for (added in listOf("a photo", "a word", "a photo of a tap before")) for (cause in listOf(RemovalCause.LEAVE, RemovalCause.CONFIRMED_LEAVE)) runTest {
            val case = "$added, $cause"
            val conversationDao = FakeConversationDao()
            val composer = composer(FakeMessageDao(conversationDao))
            val sync = leaving(composer, conversationDao)
            sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive(channel)) }) })
            conversationDao.beforeDelete = {
                when (added) {
                    "a photo" -> composer.viewModel.attach(listOf(picked("1.txt")))
                    "a word" -> composer.viewModel.noteDraft()
                    else -> composer.uploads.attach(channel, listOf(UploadSource.Picked(picked("1.txt"))))
                }
            }

            val stays = cause == RemovalCause.LEAVE
            assertEquals(case, if (stays) RemovalResult.CHAT_STAYS else RemovalResult.CHAT_CLOSES, sync.removeMembership(channel, cause) { true })
            advanceUntilIdle()

            assertEquals(case, !stays, channel in departed)
            assertEquals(case, if (stays && added != "a word") 1 else 0, composer.uploads.of(channel).size)
            departed.closed(setOf(channel))
            composer.uploads.removeChannels(listOf(channel))
        }
    }

    /** The user is out for certain: no byte more goes to the server, whatever Room does. */
    @Test
    fun aConfirmedLeaveEndsItsUploadsAlsoWhenRoomFails() = runTest {
        val dao = FakeMessageDao()
        val composer = composer(dao)
        val sync = leaving(composer)
        var ended = false
        storage.answer = { _, _ ->
            try {
                awaitCancellation()
            } finally {
                ended = true
            }
        }
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        assertFalse(ended)
        dao.deleteChannelFailure = IllegalStateException("disk")

        assertTrue(runCatching { sync.removeMembership(channel, RemovalCause.CONFIRMED_LEAVE) { true } }.isFailure)
        advanceUntilIdle()

        assertTrue(ended)
        assertTrue(composer.uploads.of(channel).isEmpty())
        assertTrue(channel !in departed)
        storage.answer = { _, _ -> }
        composer.viewModel.attach(listOf(picked("2.txt")))
        advanceUntilIdle()
        assertEquals("the chat stays open, so its composer works", 1, composer.uploads.of(channel).size)
    }

    /** An archived channel takes no new file (UL-834); what was attached before stays, a taken photo too. */
    @Test
    fun anArchivedChannelTakesNoNewFileAndARefusalIsNotWriting() = runTest {
        val conversationDao = FakeConversationDao()
        suspend fun row(archived: Boolean) = conversationDao.insert(
            listOf(ConversationEntity("team", channel, ConversationKind.CHANNEL, "general", false, true, null, null, 0, 0, 0, 0, archived)),
        )
        row(archived = false)
        val composer = composer(conversationDao = conversationDao)
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        row(archived = true)
        advanceUntilIdle()
        val writings = composer.messages.writings(channel)

        composer.viewModel.attach(listOf(picked("2.txt")))
        composer.viewModel.retryUpload(composer.uploads.of(channel).single().id)
        assertFalse(composer.viewModel.send("with a file"))
        advanceUntilIdle()

        assertEquals(writings, composer.messages.writings(channel))
        assertEquals(listOf("1.txt"), composer.uploads.of(channel).map { it.name })
    }

    /** The api refuses uploads while a channel is archived (UL-834): the files, a photo's only copy, wait for the restore. */
    @Test
    fun filesRefusedWhileArchivedCanBeSentAfterTheRestore() = runTest {
        val conversationDao = FakeConversationDao()
        suspend fun row(archived: Boolean) = conversationDao.insert(
            listOf(ConversationEntity("team", channel, ConversationKind.CHANNEL, "general", false, true, null, null, 0, 0, 0, 0, archived)),
        )
        row(archived = false)
        val composer = composer(conversationDao = conversationDao)
        val held = CompletableDeferred<Unit>()
        storage.answer = { _, _ -> held.await() }
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        val photo = composer.viewModel.newPhoto()!!.apply { writeText("photo") }
        row(archived = true)
        advanceUntilIdle()
        val create = filesApi.createAnswer
        val complete = filesApi.completeAnswer
        filesApi.createAnswer = { throw httpError(403, """{"code":"file.upload_forbidden"}""") }
        filesApi.completeAnswer = { throw httpError(403, """{"code":"file.upload_forbidden"}""") }
        composer.viewModel.attachPhoto(photo.path, taken = true)
        held.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, composer.uploads.of(channel).count { it.state is UploadState.Failed })
        filesApi.createAnswer = create
        filesApi.completeAnswer = complete
        row(archived = false)
        advanceUntilIdle()

        composer.uploads.of(channel).forEach { composer.viewModel.retryUpload(it.id) }
        advanceUntilIdle()

        assertTrue(composer.viewModel.send("text"))
    }

    /** Where the person really may not upload, a Retry asks once and the chip can still be taken off. */
    @Test
    fun aRefusedUploadAsksOncePerRetryAndSendingWithoutItStillWorks() = runTest {
        val composer = composer()
        var asked = 0
        filesApi.createAnswer = { asked++; throw httpError(403, """{"code":"file.upload_forbidden"}""") }
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()
        assertEquals(1, asked)

        composer.viewModel.retryUpload(composer.uploads.of(channel).single().id)
        advanceUntilIdle()
        advanceTimeBy(600_000)

        assertEquals(2, asked)
        composer.viewModel.removeUpload(composer.uploads.of(channel).single().id)
        assertTrue(composer.viewModel.send("without it"))
    }

    /** An archived channel (UL-834) still lets the user discard what never went out. */
    @Test
    fun anUnsentMessageCanBeDiscardedInAnArchivedChannel() = runTest {
        val conversationDao = FakeConversationDao()
        conversationDao.insert(
            listOf(ConversationEntity("team", channel, ConversationKind.CHANNEL, "general", false, true, null, null, 0, 0, 0, 0, true)),
        )
        val dao = FakeMessageDao()
        val composer = composer(dao, conversationDao)
        composer.messages.send(channel, "failed")
        dao.messages.value.single().let { dao.setStatus(it.authorId, it.clientMsgId, MessageStatus.FAILED) }
        advanceUntilIdle()
        val failed = composer.viewModel.items.value.orEmpty().single()
        assertTrue(failed.archived)
        assertTrue(failed.canDelete)

        composer.viewModel.delete(failed)
        advanceUntilIdle()

        assertTrue(dao.messages.value.isEmpty())
    }

    /**
     * After process death a picker's answer can be here before Room has said whether the channel is
     * archived (UL-834): it waits for that.
     */
    @Test
    fun aPickedFileWaitsUntilTheArchiveMarkIsKnown() = runTest {
        for (archived in listOf(true, false)) {
            val conversationDao = FakeConversationDao()
            conversationDao.insert(
                listOf(ConversationEntity("team", channel, ConversationKind.CHANNEL, "general", false, true, null, null, 0, 0, 0, 0, archived)),
            )
            val room = CompletableDeferred<Unit>()
            conversationDao.beforeObserveChannel = { room.await() }
            val composer = composer(conversationDao = conversationDao)
            val writings = composer.messages.writings(channel)

            composer.viewModel.attach(listOf(picked("1.txt")))
            advanceUntilIdle()
            assertTrue(composer.uploads.of(channel).isEmpty())
            room.complete(Unit)
            advanceUntilIdle()

            assertEquals(if (archived) 0 else 1, composer.uploads.of(channel).size)
            assertEquals(if (archived) writings else writings + 1, composer.messages.writings(channel))
        }
    }

    @Test
    fun aPickedFileThatStillWaitsIsNotAttachedForTheNextSignIn() = runTest {
        val conversationDao = FakeConversationDao()
        val room = CompletableDeferred<Unit>()
        conversationDao.beforeObserveChannel = { room.await() }
        val composer = composer(conversationDao = conversationDao)
        composer.viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()

        tokens.save(Tokens("other-access", "other-refresh"))
        advanceUntilIdle()
        room.complete(Unit)
        advanceUntilIdle()

        assertTrue(composer.uploads.of(channel).isEmpty())
    }

    /** What only the screen or an edit has counts as written, too. */
    @Test
    fun aDraftAndARetriedUploadShowThatTheUserIsInTheChannel() = runTest {
        val composer = composer()
        val sync = leaving(composer)
        for (write in listOf({ composer.viewModel.noteDraft() }, { composer.viewModel.retryUpload("any") })) {
            val asked = sync.membership(channel)
            write()
            assertEquals(RemovalResult.NOTHING_DELETED, sync.removeMembership(channel, RemovalCause.CONFIRMED_LEAVE) { it == asked })
        }
    }

    /** A tap counts at once, also when its work still waits for the lock that the leave gets first. */
    @Test
    fun aTapBeforeTheComparisonStopsTheLeave() = runTest {
        val dao = FakeMessageDao()
        val composer = composer(dao)
        val sync = leaving(composer)
        composer.messages.send(channel, "failed")
        dao.messages.value.single().let { dao.setStatus(it.authorId, it.clientMsgId, MessageStatus.FAILED) }
        advanceUntilIdle()
        val failed = composer.viewModel.items.value.orEmpty().single()
        val taps = mapOf<String, () -> Unit>(
            "send" to { assertTrue(composer.viewModel.send("just now")) },
            "retry" to { composer.viewModel.retry(failed) },
            "attach and remove" to {
                composer.viewModel.attach(listOf(picked("1.txt")))
                composer.uploads.of(channel).forEach { composer.viewModel.removeUpload(it.id) }
            },
            "photo and remove" to {
                composer.viewModel.attachPhoto(composer.viewModel.newPhoto()!!.apply { writeText("photo") }.path, taken = true)
                composer.uploads.of(channel).forEach { composer.viewModel.removeUpload(it.id) }
            },
        )
        for ((name, tap) in taps) {
            // Another message is being stored.
            val storing = CompletableDeferred<Unit>()
            dao.afterUpsert = { storing.await() }
            val other = launch { composer.messages.send(channel, "slow") }
            runCurrent()
            val asked = sync.membership(channel)
            val leave = async { sync.removeMembership(channel, RemovalCause.CONFIRMED_LEAVE) { it == asked } }
            runCurrent()
            assertFalse(leave.isCompleted)

            tap()
            dao.afterUpsert = {}
            storing.complete(Unit)

            assertEquals(name, RemovalResult.NOTHING_DELETED, leave.await())
            other.join()
            advanceUntilIdle()
            assertTrue(name, "failed" in dao.messages.value.map { it.body })
        }
        assertTrue("just now" in dao.messages.value.map { it.body })
    }

    /** The comparison comes after every wait: also for the lock of the lists, the last one that the deletion takes. */
    @Test
    fun aReadWhileTheListsAreBusyStopsTheLeaveBeforeAnythingIsDeleted() = runTest {
        val conversationDao = FakeConversationDao()
        val access = ChannelAccess()
        val conversations = conversations(conversationDao, access)
        val composer = composer()
        val sync = leaving(composer, conversationDao, conversations)
        composer.viewModel.attach(listOf(picked("1.txt")))
        composer.messages.send(channel, "unsent")
        advanceUntilIdle()
        conversations.doubtCount(channel)
        val holders = mapOf<String, suspend () -> Unit>(
            "a question about the counts" to { conversations.needsSettling("team") },
            "a list that is stored" to { conversations.refresh("team") },
        )
        for ((name, hold) in holders) {
            val busy = CompletableDeferred<Unit>()
            conversationDao.beforeRows = { busy.await() }
            val holder = launch { hold() }
            runCurrent()
            assertFalse(name, holder.isCompleted)
            val asked = sync.membership(channel)
            val leave = async { sync.removeMembership(channel, RemovalCause.CONFIRMED_LEAVE) { it == asked } }
            runCurrent()
            assertFalse(name, leave.isCompleted)
            assertEquals("$name: nothing goes before the comparison", 1, composer.uploads.of(channel).size)

            access.note(channel)
            conversationDao.beforeRows = {}
            busy.complete(Unit)

            assertEquals(name, RemovalResult.NOTHING_DELETED, leave.await())
            holder.join()
            assertEquals(name, 1, composer.uploads.of(channel).size)
            assertTrue(name, composer.messages.hasStored(channel))
            assertTrue(name, channel !in departed)
        }
    }

    /** Fewer files are no sign by themselves, since a removal takes them: it is the tap that counts. */
    @Test
    fun removingAFileWhileTheLeaveWaitsStopsIt() = runTest {
        val dao = FakeMessageDao()
        val composer = composer(dao)
        val sync = leaving(composer)
        composer.viewModel.attach(listOf(picked("1.txt"), picked("2.txt")))
        advanceUntilIdle()
        val storing = CompletableDeferred<Unit>()
        dao.afterUpsert = { storing.await() }
        val other = launch { composer.messages.send(channel, "slow") }
        runCurrent()
        val asked = sync.membership(channel)
        val leave = async { sync.removeMembership(channel, RemovalCause.CONFIRMED_LEAVE) { it.hasNoSignOfReturnSince(asked) } }
        runCurrent()
        assertFalse(leave.isCompleted)

        composer.viewModel.removeUpload(composer.uploads.of(channel).first().id)
        dao.afterUpsert = {}
        storing.complete(Unit)

        assertEquals(RemovalResult.NOTHING_DELETED, leave.await())
        other.join()
        assertEquals(1, composer.uploads.of(channel).size)
    }

    @Test
    fun aChannelRemovedAfterSendGetsNoMessage() = runTest {
        val dao = FakeMessageDao()
        val messages = repository(dao)
        // Taken by Send, but not stored yet.
        val pressed = messages.press(channel)
        messages.removeChannels(listOf(channel.uppercase()))

        assertEquals(SendResult.ChannelRemoved, messages.send(channel, "look", files, pressed))
        assertTrue(dao.messages.value.isEmpty())
        assertTrue(scheduler.scheduled.isEmpty())

        assertEquals("a channel the user is back in", SendResult.Queued, messages.send(channel, "look", files))
    }

    @Test
    fun aRemovalBetweenSendAndItsStorageLeavesNothingBehind() = runTest {
        val dao = FakeMessageDao()
        val messages = repository(dao)
        // Runs what Send started only when told to, so the removal comes in between.
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val later = CoroutineScope(backgroundScope.coroutineContext + StandardTestDispatcher(testScheduler))
        val uploads = AttachmentUploads(
            SessionApi(filesApi), tokens.signIns, UploadFiles(context, UnconfinedTestDispatcher(testScheduler)), storage, clock, later,
        )
        val viewModel = viewModel(messages, uploads, later)
        viewModel.attach(listOf(picked("1.txt")))
        advanceUntilIdle()

        assertTrue(viewModel.send("look"))
        assertTrue("not stored yet", dao.messages.value.isEmpty())
        uploads.removeChannels(listOf(channel))
        messages.removeChannels(listOf(channel))
        advanceUntilIdle()

        assertTrue(dao.messages.value.isEmpty())
        assertTrue(scheduler.scheduled.isEmpty())
        assertTrue(uploads.items.value.isEmpty())
        assertEquals(emptyList<String>(), java.io.File(context.cacheDir, "uploads").list().orEmpty().toList())
    }

    @Test
    fun whatDoesNotFitIsCountedUntilTheListChanges() = runTest {
        val composer = composer()
        composer.viewModel.attach(List(12) { picked("$it.txt") })
        advanceUntilIdle()
        val first = checkNotNull(composer.viewModel.skippedUploads.value)
        assertEquals(2, first.count)

        composer.viewModel.attach(List(2) { picked("again$it.txt") })
        assertEquals("heard again", first.token + 1, composer.viewModel.skippedUploads.value?.token)

        composer.viewModel.removeUpload(composer.viewModel.uploads.value.first().id)
        assertNull(composer.viewModel.skippedUploads.value)
    }
}
