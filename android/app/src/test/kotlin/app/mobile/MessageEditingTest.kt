package app.mobile

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.auth.EncryptedTokenStore
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.TokenStore
import app.mobile.auth.Tokens
import app.mobile.chats.ConversationRepository
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.ui.feed.EditProblem
import app.mobile.ui.feed.FeedNotice
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.feed.LatestText
import app.mobile.ui.feed.MessageEdit
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import retrofit2.HttpException
import retrofit2.Response
import java.io.IOException
import java.time.OffsetDateTime

/** The text of an edit stays until the server has it (UL-872). */
@OptIn(ExperimentalCoroutinesApi::class)
class MessageEditingTest {
    private val now = 1_765_000_000_000L

    /** Signed in before the process started, as after its death. */
    private val tokenFile = MemorySecretFile().also { EncryptedTokenStore(FakeCipher(), it, MemorySecretFile()).save(Tokens("access", "refresh")) }
    private val tokens: TokenStore = nextProcess()

    private fun nextProcess() = EncryptedTokenStore(FakeCipher(), tokenFile, MemorySecretFile()).apply { noteUser("$ME") }
    private val signIns = SignIns(tokens)
    private val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team")) } }
    private val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
    private val api = FakeMessagesApi(pageSize = 10).apply {
        server += serverMessage(1, author = ME, body = "mine")
        server += serverMessage(2, author = ME, body = "other")
    }
    private val dao = FakeMessageDao()
    private val messages = MessageRepository(
        dao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { now }, signIns,
    )
    private val workspaces = WorkspaceRepository(
        FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), signIns,
    )
    private val conversations = ConversationRepository(
        FakeConversationDao(), SessionApi(FakeChannelsApi()), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), signIns,
    )
    private val savedState = SavedStateHandle()

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private fun TestScope.opened(saved: SavedStateHandle = savedState, tokens: TokenStore = this@MessageEditingTest.tokens): FeedViewModel {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val model = FeedViewModel(messages, workspaces, FakeRealtime(), conversations, tokens, Clock { now }, savedState = saved)
        model.open("$CHANNEL")
        backgroundScope.launch { model.items.collect {} }
        advanceUntilIdle()
        return model
    }

    private fun FeedViewModel.row(seq: Long) = items.value.orEmpty().single { it.seq == seq }

    private val FeedViewModel.edit: MessageEdit get() = editing.value ?: error("no edit is open")

    /** An edit of the first message with [text] typed, as the field reports it. */
    private fun TestScope.editing(text: String = "my text", saved: SavedStateHandle = savedState) = opened(saved).also {
        it.startEdit(it.row(1))
        it.setEditText(text)
    }

    private fun TestScope.saveNow(model: FeedViewModel, text: String = model.edit.text, reviewed: Int? = null) {
        assertTrue(model.saveEdit(text, reviewed))
        advanceUntilIdle()
    }

    private fun holdAnswer(failure: Throwable? = null) = CompletableDeferred<Unit>().also { answer ->
        api.changeFailure = {
            answer.await()
            failure
        }
    }

    /** The server stores the next edit, but its answer never comes. */
    private fun loseTheAnswer(failure: Throwable = IOException("timeout")) {
        api.changeFailure = {
            changeElsewhere(api.updates.last().body)
            failure
        }
    }

    private fun changeElsewhere(body: String): MessagesList200ResponseMessagesInner =
        api.server[0].copy(body = body, version = api.server[0].version + 1).also { api.server[0] = it }

    private suspend fun TestScope.live(message: MessagesList200ResponseMessagesInner, kind: LiveMessageKind = LiveMessageKind.UPDATED) {
        messages.receiveLive(kind, message)
        messages.applyLive(message)
        advanceUntilIdle()
    }

    private fun deleted() = api.server[0].copy(body = "", deletedAt = OffsetDateTime.parse("2026-12-02T10:00:00Z"), version = api.server[0].version + 1)

    private fun rateLimited(header: String?, body: String = "{}"): HttpException {
        val raw = okhttp3.Response.Builder().request(Request.Builder().url("http://localhost/").build())
            .protocol(Protocol.HTTP_1_1).code(429).message("Too Many Requests")
        if (header != null) raw.header("Retry-After", header)
        return HttpException(Response.error<Any>(body.toResponseBody("application/json".toMediaType()), raw.build()))
    }

    @Test
    fun theEditStaysOpenUntilTheServerAnswersAndIsSavedOnce() = runTest {
        val model = editing()
        val answer = holdAnswer()
        saveNow(model)

        assertTrue(model.edit.saving)
        assertFalse("a second Save", model.saveEdit("my text"))
        model.cancelEdit()
        model.delete(model.row(1))
        model.startEdit(model.row(2))
        advanceUntilIdle()
        assertEquals("nothing else closes or replaces it", "my text", model.edit.text)
        assertTrue(api.deletes.isEmpty())

        answer.complete(Unit)
        advanceUntilIdle()
        assertNull(model.editing.value)
        assertEquals("my text", model.row(1).body)
        assertEquals(1, api.updates.size)
    }

    @Test
    fun everyRefusalKeepsTheTextAndSaysWhy() = runTest {
        val model = editing()
        val cases = listOf(
            IOException("offline") to EditProblem.OFFLINE,
            httpError(400) to EditProblem.REFUSED,
            httpError(401) to EditProblem.UNAUTHORIZED,
            httpError(403) to EditProblem.FORBIDDEN,
            httpError(413) to EditProblem.REFUSED,
            httpError(422) to EditProblem.REFUSED,
            httpError(500) to EditProblem.UNAVAILABLE,
            httpError(503) to EditProblem.UNAVAILABLE,
            bareError(403) to EditProblem.UNAVAILABLE,
            bareError(404) to EditProblem.UNAVAILABLE,
            IllegalArgumentException("not JSON") to EditProblem.UNAVAILABLE,
            rateLimited(null) to EditProblem.RATE_LIMITED,
        )
        for ((failure, problem) in cases) {
            api.changeFailure = { failure }
            saveNow(model)
            assertEquals("$failure", problem, model.edit.problem)
            assertEquals("$failure", "my text", model.edit.text)
            assertFalse(model.edit.saving)
            assertNull(model.edit.retryAt)
            assertEquals("the row goes back", "mine", model.row(1).body)
        }
        assertNull("said at the edit", model.notice.value)

        api.changeFailure = null
        saveNow(model)
        assertNull(model.editing.value)
        assertEquals("my text", api.server[0].body)
    }

    @Test
    fun aRateLimitSaysWhenToTryAgain() = runTest {
        val model = editing()
        api.changeFailure = { rateLimited("30") }
        saveNow(model)
        assertEquals(now + 30_000, model.edit.retryAt)

        api.changeFailure = { rateLimited("30", """{"code":"request.rate_limited","retryAfterMs":4500}""") }
        saveNow(model)
        assertEquals(now + 4_500, model.edit.retryAt)

        api.changeFailure = { IOException("offline") }
        saveNow(model)
        assertNull("another reason has no wait", model.edit.retryAt)
    }

    @Test
    fun theUnchangedTextIsNotSent() = runTest {
        val model = editing("mine")
        saveNow(model)
        assertNull(model.editing.value)
        assertTrue(api.updates.isEmpty())
    }

    /** A leave of the channel that was asked for before is not about it (UL-938). */
    @Test
    fun typingInAnEditCountsAsWritingInTheChannel() = runTest {
        val model = editing("first")
        val before = messages.writings("$CHANNEL")

        model.setEditText("first")
        assertEquals(before, messages.writings("$CHANNEL"))
        model.setEditText("first and more")
        val typed = messages.writings("$CHANNEL")
        assertTrue(typed > before)
        assertTrue(model.saveEdit("first and more"))
        assertTrue(messages.writings("$CHANNEL") > typed)
    }

    /** All of them change what a leave would delete, also where no letter is typed. */
    @Test
    fun openingAndEndingAnEditAndADeletionCountAsWritingInTheChannel() = runTest {
        val model = opened(savedState)
        val taps = listOf<Pair<String, () -> Unit>>(
            "open" to { model.startEdit(model.row(1)) },
            "cancel" to { model.cancelEdit() },
            "open again" to { model.startEdit(model.row(1)) },
            "save unchanged" to { assertTrue(model.saveEdit(model.edit.text)) },
            "delete" to { model.delete(model.row(1)) },
        )
        for ((name, tap) in taps) {
            val before = messages.writings("$CHANNEL")
            tap()
            assertEquals(name, before + 1, messages.writings("$CHANNEL"))
        }
        val before = messages.writings("$CHANNEL")
        model.cancelEdit()
        assertEquals("nothing is open", before, messages.writings("$CHANNEL"))
    }

    @Test
    fun whatIsTypedDuringTheSaveIsAFurtherEdit() = runTest {
        val model = editing("first")
        val answer = holdAnswer()
        saveNow(model)
        model.setEditText("first and more")
        answer.complete(Unit)
        advanceUntilIdle()

        assertEquals("first and more", model.edit.text)
        assertFalse(model.edit.saving)
        assertEquals("first", model.edit.original)
        api.changeFailure = null
        saveNow(model)
        assertEquals(listOf(1, 2), api.updates.map { it.version })
        assertEquals("first and more", api.server[0].body)
    }

    @Test
    fun aTextFromElsewhereAfterTheSaveIsNotOverwrittenUnseen() = runTest {
        val model = editing("first")
        val answer = CompletableDeferred<Unit>()
        api.changeFailure = {
            answer.await()
            null
        }
        saveNow(model)
        model.setEditText("first and more")
        // The event of a later edit overtakes the answer.
        live(api.server[0].copy(body = "elsewhere", version = 3))
        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, model.edit.version)
        api.server[0] = api.server[0].copy(body = "elsewhere", version = 3)

        api.changeFailure = null
        saveNow(model)
        assertEquals(LatestText(3, "elsewhere"), model.edit.latest)
        assertEquals("first and more", model.edit.text)
    }

    @Test
    fun theEventOfTheSaveMayComeBeforeOrAfterItsAnswer() = runTest {
        for (eventFirst in listOf(true, false)) {
            val model = editing("text $eventFirst")
            val stored = api.server[0].let { it.copy(body = "text $eventFirst", version = it.version + 1) }
            val answer = holdAnswer()
            saveNow(model)
            if (eventFirst) live(stored)
            assertTrue("the answer decides", model.edit.saving)
            answer.complete(Unit)
            advanceUntilIdle()
            if (!eventFirst) live(stored)
            assertNull(model.editing.value)
            assertEquals("text $eventFirst", model.row(1).body)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun aLostAnswerIsSettledByTheEvent() = runTest {
        for (eventFirst in listOf(true, false)) {
            val model = editing("text $eventFirst")
            val answer = CompletableDeferred<Unit>()
            api.changeFailure = {
                changeElsewhere(api.updates.last().body)
                answer.await()
                IOException("timeout")
            }
            saveNow(model)
            if (eventFirst) live(api.server[0])
            answer.complete(Unit)
            advanceUntilIdle()
            if (!eventFirst) {
                assertEquals(EditProblem.OFFLINE, model.edit.problem)
                live(api.server[0])
            }
            assertNull("event first: $eventFirst", model.editing.value)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun theSameTextAgainAfterALostAnswerIsNoConflict() = runTest {
        val model = editing()
        loseTheAnswer()
        saveNow(model)
        assertEquals(EditProblem.OFFLINE, model.edit.problem)

        api.changeFailure = null
        saveNow(model)
        assertNull(model.editing.value)
        assertEquals("my text" to 2, api.server[0].body to api.server[0].version)
        assertEquals("my text", model.row(1).body)
    }

    @Test
    fun theOldTextTypedBackAfterALostAnswerIsSent() = runTest {
        val model = editing()
        loseTheAnswer(httpError(502))
        saveNow(model)
        api.changeFailure = null

        // Also in an edit opened again.
        model.cancelEdit()
        model.startEdit(model.row(1))
        saveNow(model, "mine")
        assertEquals(LatestText(2, "my text", sentEarlier = true), model.edit.latest)
        saveNow(model, "mine", reviewed = 2)
        assertNull(model.editing.value)
        assertEquals("mine", api.server[0].body)
    }

    @Test
    fun aRefusalAfterALostAnswerDoesNotForgetIt() = runTest {
        val model = editing()
        api.changeFailure = { IOException("timeout") }
        saveNow(model)
        api.changeFailure = { httpError(429) }
        saveNow(model, "another text")
        assertEquals(listOf("my text"), model.edit.sent)
    }

    @Test
    fun anEditFromElsewhereIsShownAndOnlyTheReviewedTextIsOverwritten() = runTest {
        val model = editing()
        // The event came while the edit was open: the save still names the version that was edited.
        live(changeElsewhere("from the phone"))
        assertNull(model.edit.problem)
        saveNow(model)
        assertEquals(1, api.updates.single().version)
        assertEquals(EditProblem.CONFLICT, model.edit.problem)
        assertEquals(LatestText(2, "from the phone"), model.edit.latest)
        assertEquals("my text", model.edit.text)
        assertFalse("only over the text shown", model.saveEdit("my text"))

        live(changeElsewhere("from the web"))
        assertEquals(LatestText(3, "from the web"), model.edit.latest)
        assertFalse("pressed over the text before", model.saveEdit("my text", reviewed = 2))
        saveNow(model, reviewed = 3)
        assertNull(model.editing.value)
        assertEquals("my text", api.server[0].body)
    }

    @Test
    fun aLateLatestTextIsNotForTheNextEdit() = runTest {
        val model = editing()
        changeElsewhere("from the web")
        api.listFailure = { IOException("offline") }
        saveNow(model)
        assertTrue(model.edit.latestFailed)

        val read = CompletableDeferred<Unit>()
        api.listFailure = null
        api.beforeList = { _, _, _ -> read.await() }
        model.readLatestText()
        advanceUntilIdle()
        assertTrue(model.edit.readingLatest)
        model.cancelEdit()
        model.startEdit(model.row(2))
        model.setEditText("other text")
        // This one has a conflict of its own, and its own read is out.
        api.server[1] = api.server[1].copy(body = "other from the web", version = 2)
        api.beforeList = null
        api.listFailure = { IOException("offline") }
        saveNow(model)
        api.listFailure = null
        api.beforeList = { _, _, _ -> CompletableDeferred<Unit>().await() }
        model.readLatestText()
        advanceUntilIdle()
        val next = model.edit
        assertTrue(next.readingLatest)
        read.complete(Unit)
        advanceUntilIdle()
        assertEquals(next, model.edit)
        assertEquals("from the web", model.row(1).body)
    }

    @Test
    fun theTextOfADeletedMessageCanBecomeANewOne() = runTest {
        for (byEvent in listOf(true, false)) {
            val model = editing("text $byEvent")
            assertFalse("only of a deleted one", model.sendEditAsNew("text $byEvent"))
            if (byEvent) {
                live(deleted(), LiveMessageKind.DELETED)
            } else {
                api.changeFailure = { httpError(404) }
                saveNow(model)
            }
            assertEquals(EditProblem.GONE, model.edit.problem)
            assertEquals("text $byEvent", model.edit.text)
            assertFalse(model.saveEdit("text $byEvent"))

            assertTrue(model.sendEditAsNew("text $byEvent"))
            advanceUntilIdle()
            assertNull(model.editing.value)
            assertEquals("text $byEvent", model.items.value?.last()?.body)
            model.viewModelScope.cancel()
            messages.onSignOut()
            tokens.save(Tokens("next", "r"))
            tokens.noteUser("$ME")
        }
    }

    @Test
    fun aDeletionDuringTheSaveKeepsTheText() = runTest {
        val model = editing()
        val answer = holdAnswer(IOException("offline"))
        saveNow(model)
        live(deleted(), LiveMessageKind.DELETED)
        assertTrue(model.edit.saving)
        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals(EditProblem.GONE, model.edit.problem)
        assertEquals("my text", model.edit.text)
    }

    @Test
    fun anUntouchedEditEndsWithItsMessage() = runTest {
        val model = editing("mine")
        live(deleted(), LiveMessageKind.DELETED)
        assertNull(model.editing.value)
        assertEquals(FeedNotice.GONE, model.notice.value)
    }

    @Test
    fun aDeletionThatOvertakesTheAnswerKeepsWhatWasTypedSince() = runTest {
        val model = editing("first")
        val answer = holdAnswer()
        saveNow(model)
        model.setEditText("second")
        live(api.server[0].copy(body = "", deletedAt = OffsetDateTime.parse("2026-12-02T10:00:00Z"), version = 3), LiveMessageKind.DELETED)
        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals(EditProblem.GONE, model.edit.problem)
        assertEquals("second", model.edit.text)
    }

    @Test
    fun theOldTextTypedBackDuringAnUncertainSaveOutlivesADeletion() = runTest {
        val model = editing("first")
        val answer = holdAnswer(IOException("offline"))
        saveNow(model)
        model.setEditText("mine")
        live(deleted(), LiveMessageKind.DELETED)
        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals(EditProblem.GONE, model.edit.problem)
        assertEquals("mine", model.edit.text)
    }

    @Test
    fun aLostAnswerIsSettledByTheEventOfAMessageThatLeftTheDevice() = runTest {
        for (eventFirst in listOf(true, false)) {
            val model = editing("text $eventFirst")
            dao.messages.value = emptyList()
            dao.history.value = emptyMap()
            advanceUntilIdle()
            val answer = CompletableDeferred<Unit>()
            api.changeFailure = {
                changeElsewhere(api.updates.last().body)
                answer.await()
                IOException("timeout")
            }
            saveNow(model)
            if (eventFirst) live(api.server[0])
            answer.complete(Unit)
            advanceUntilIdle()
            if (!eventFirst) live(api.server[0])
            assertNull("event first: $eventFirst", model.editing.value)
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun anotherTextAfterALostAnswerWaitsForAPress() = runTest {
        val model = editing("first")
        loseTheAnswer()
        saveNow(model)
        // One more that never arrived: the first may still be the one the server has.
        api.changeFailure = { IOException("offline") }
        saveNow(model, "second")
        api.changeFailure = null
        saveNow(model, "third")
        // The same text may as well be from another device.
        assertEquals(EditProblem.CONFLICT, model.edit.problem)
        assertEquals(LatestText(2, "first", sentEarlier = true), model.edit.latest)
        assertEquals("nothing goes out without a press", 3, api.updates.size)
        assertEquals("first", api.server[0].body)

        saveNow(model, "third", reviewed = 2)
        assertNull(model.editing.value)
        assertEquals("third" to 3, api.server[0].body to api.server[0].version)
    }

    @Test
    fun aNewerTextAfterALostAnswerIsShownAtOnce() = runTest {
        for (text in listOf("from the web", "first")) {
            val model = editing("first")
            api.changeFailure = { IOException("offline") }
            saveNow(model)
            model.setEditText("second")
            val opened = model.edit.version
            live(changeElsewhere(text))
            assertEquals(EditProblem.CONFLICT, model.edit.problem)
            assertEquals(LatestText(opened + 1, text, sentEarlier = text == "first"), model.edit.latest)
            assertEquals("second", model.edit.text)
            assertEquals("not moved without a press", opened, model.edit.version)
            assertEquals(text, api.server[0].body)
            model.cancelEdit()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun anEarlierSaveThatShowsUpKeepsTheRefusalOfTheLastOne() = runTest {
        val model = editing("first")
        loseTheAnswer()
        saveNow(model)
        api.changeFailure = { rateLimited("30") }
        saveNow(model, "second")
        live(api.server[0])
        assertEquals(EditProblem.RATE_LIMITED, model.edit.problem)
        assertEquals(now + 30_000, model.edit.retryAt)
        assertEquals("second", model.edit.text)

        api.changeFailure = null
        saveNow(model)
        assertEquals(LatestText(2, "first", sentEarlier = true), model.edit.latest)
        assertEquals("first", api.server[0].body)
    }

    @Test
    fun aSaveThatWasHeardIsDoneWhateverCameAfterIt() = runTest {
        for (typed in listOf(null, "and more")) {
            val model = editing("first")
            val answer = holdAnswer(IOException("timeout"))
            saveNow(model)
            typed?.let { model.setEditText(it) }
            live(changeElsewhere("first"))
            val later = changeElsewhere("from the web")
            live(later)
            assertTrue(model.edit.saving)
            answer.complete(Unit)
            advanceUntilIdle()
            if (typed == null) {
                assertNull(model.editing.value)
            } else {
                assertEquals(typed, model.edit.text)
                assertEquals(LatestText(later.version, "from the web"), model.edit.latest)
            }
            assertEquals("from the web", model.row(1).body)
            model.cancelEdit()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun aTextFromElsewhereDuringASaveThatFailsIsAConflict() = runTest {
        val model = editing()
        val answer = holdAnswer(IOException("offline"))
        saveNow(model)
        live(changeElsewhere("from the web"))
        answer.complete(Unit)
        advanceUntilIdle()
        assertEquals("my text", model.edit.text)
        assertEquals(LatestText(2, "from the web"), model.edit.latest)

        // The old text typed back is still wanted once Save was pressed.
        model.setEditText("mine")
        live(deleted(), LiveMessageKind.DELETED)
        assertEquals(EditProblem.GONE, model.edit.problem)
        assertEquals("mine", model.edit.text)
    }

    @Test
    fun aLateOlderEventDoesNotCloseAConflict() = runTest {
        val model = editing()
        loseTheAnswer()
        saveNow(model)
        val own = api.server[0]
        live(changeElsewhere("tablet"))
        val conflict = model.edit
        assertEquals(LatestText(3, "tablet"), conflict.latest)

        live(own)
        assertEquals(conflict, model.edit)
    }

    @Test
    fun aSaveHeardBeforeIsNotTheNextOne() = runTest {
        val model = editing("first")
        val answer = holdAnswer()
        saveNow(model)
        model.setEditText("second")
        live(api.server[0].copy(body = "first", version = 2))
        answer.complete(Unit)
        advanceUntilIdle()
        api.changeFailure = { IOException("offline") }
        saveNow(model)
        assertEquals(EditProblem.OFFLINE, model.edit.problem)
        assertEquals("second", model.edit.text)
    }

    @Test
    fun anUnchangedMessageWithoutTextCanBeClosedButNotSavedEmpty() = runTest {
        api.server[0] = api.server[0].copy(body = "")
        val model = editing("")
        saveNow(model)
        assertNull(model.editing.value)

        model.startEdit(model.row(2))
        assertFalse(model.saveEdit(" "))
        assertNotNull(model.editing.value)
        assertTrue(api.updates.isEmpty())
    }

    @Test
    fun aStoreThatFailsDoesNotStopTheEdit() = runTest {
        val model = opened()
        dao.observeFailure = IOException("disk")
        model.startEdit(model.row(1))
        model.setEditText("my text")
        runCurrent()
        // Observed again after a pause: a deletion that only the store has is not missed.
        dao.observeFailure = null
        dao.messages.value = dao.messages.value.map { if (it.seq == 1L) it.copy(body = "", deleted = true, version = 2) else it }
        runCurrent()
        assertNull(model.edit.problem)
        advanceTimeBy(FeedViewModel.EDITED_COPY_PAUSE_MS + 1)
        assertEquals(EditProblem.GONE, model.edit.problem)
        assertEquals("my text", model.edit.text)
    }

    @Test
    fun aStoreThatFailsAfterTheAnswerKeepsWhatTheServerSaid() = runTest {
        val model = editing()
        api.changeFailure = {
            dao.afterFind = { throw IOException("disk") }
            rateLimited("30")
        }
        saveNow(model)
        assertEquals(EditProblem.RATE_LIMITED, model.edit.problem)
        assertEquals(now + 30_000, model.edit.retryAt)

        api.changeFailure = { null }
        dao.afterFind = {}
        saveNow(model)
        assertNull(model.editing.value)
    }

    @Test
    fun aStoreThatFailsAfterAConflictInAWindowKeepsTheConflict() = runTest {
        api.server += (3L..60L).map { serverMessage(it, author = ME, body = "m$it") }
        val model = opened()
        model.jumpTo(1)
        advanceUntilIdle()
        model.startEdit(model.row(1))
        model.setEditText("my text")
        changeElsewhere("from the web")
        api.changeFailure = {
            dao.afterFind = { throw IOException("disk") }
            null
        }
        saveNow(model)
        dao.afterFind = {}
        assertEquals(EditProblem.CONFLICT, model.edit.problem)
        assertEquals(LatestText(2, "from the web"), model.edit.latest)
        assertEquals("my text", model.edit.text)
    }

    @Test
    fun aLateLatestTextIsNotForTheSameMessageOpenedAgain() = runTest {
        val model = editing()
        val between = changeElsewhere("from the tablet")
        api.listFailure = { IOException("offline") }
        saveNow(model)
        assertTrue(model.edit.latestFailed)
        val read = CompletableDeferred<Unit>()
        api.listFailure = null
        api.beforeList = { _, _, _ -> read.await() }
        model.readLatestText()
        advanceUntilIdle()

        model.cancelEdit()
        model.startEdit(model.row(1))
        model.setEditText("from the tablet")
        api.changeFailure = { httpError(409) }
        api.listFailure = { IOException("offline") }
        api.beforeList = null
        saveNow(model)
        val again = model.edit
        assertTrue(again.latestFailed)
        val kept = savedState.get<String>(FeedViewModel.SAVED_EDIT)

        // The answer of the first edit: a text that is not the latest any more.
        api.listFailure = null
        assertEquals(between, api.server[0])
        read.complete(Unit)
        advanceUntilIdle()
        assertEquals(again, model.edit)
        assertEquals(kept, savedState.get<String>(FeedViewModel.SAVED_EDIT))
    }

    /** Signs out and in again as the same person, and opens the first message with [text] once more. */
    private suspend fun TestScope.openedInTheNextSignIn(model: FeedViewModel, text: String, duringSignOut: () -> Unit = {}): MessageEdit {
        val signOut = launch {
            signIns.change {
                messages.onSignOut()
                tokens.save(null)
            }
        }
        runCurrent()
        duringSignOut()
        signOut.join()
        advanceUntilIdle()
        assertNull(model.editing.value)
        tokens.save(Tokens("again", "again"))
        model.open("$CHANNEL")
        model.refresh()
        advanceUntilIdle()
        model.startEdit(model.row(1))
        model.setEditText(text)
        return model.edit
    }

    @Test
    fun aLateAnswerOfASaveIsNotForTheSameMessageOpenedAgain() = runTest {
        for (failure in listOf(null, httpError(403))) {
            val model = editing("text $failure")
            val answer = holdAnswer(failure)
            saveNow(model)
            val again = openedInTheNextSignIn(model, "text $failure")
            answer.complete(Unit)
            advanceUntilIdle()
            assertEquals(again, model.edit)
            model.cancelEdit()
            model.viewModelScope.cancel()
        }
    }

    @Test
    fun aLateNewMessageIsNotForTheSameMessageOpenedAgain() = runTest {
        val model = gone()
        val insert = CompletableDeferred<Unit>()
        dao.afterFind = { insert.await() }
        assertTrue(model.sendEditAsNew("my text"))
        advanceUntilIdle()
        dao.afterFind = {}
        dao.upsertFailure = IOException("disk")
        // The sign-out waits for the store.
        val again = openedInTheNextSignIn(model, "my text") {
            insert.complete(Unit)
            runCurrent()
            dao.upsertFailure = null
        }
        assertEquals(again, model.edit)
        assertNull(model.notice.value)
    }

    @Test
    fun aLateRestoreDoesNotBringBackAnEditAfterAnother() = runTest {
        val model = gone()
        dao.upsertFailure = IOException("disk")
        model.sendEditAsNew("my text")
        advanceUntilIdle()
        val saved = savedNow()
        model.viewModelScope.cancel()
        dao.upsertFailure = null

        val lookup = CompletableDeferred<Unit>()
        dao.afterFind = { lookup.await() }
        val restored = opened(saved, nextProcess())
        assertNull(restored.editing.value)
        restored.startEdit(restored.row(2))
        restored.cancelEdit()
        lookup.complete(Unit)
        advanceUntilIdle()
        assertNull(restored.editing.value)
    }

    @Test
    fun onlyTheLastUnansweredSavesAreRemembered() = runTest {
        val model = editing()
        api.changeFailure = { IOException("offline") }
        repeat(15) { saveNow(model, "text $it") }
        assertEquals((5..14).map { "text $it" }, model.edit.sent)
    }

    private fun TestScope.gone(): FeedViewModel = editing().also {
        api.changeFailure = { httpError(404) }
        saveNow(it)
        assertEquals(EditProblem.GONE, it.edit.problem)
    }

    private fun newOnes() = dao.messages.value.filter { it.body.startsWith("my text") }

    @Test
    fun theEditGoesOnlyOnceTheNewMessageIsStored() = runTest {
        val model = gone()
        val insert = CompletableDeferred<Unit>()
        dao.afterFind = { insert.await() }
        assertTrue(model.sendEditAsNew("my text"))
        advanceUntilIdle()
        assertTrue(newOnes().isEmpty())
        assertTrue(model.edit.sendingNew)
        assertFalse("a second press", model.sendEditAsNew("my text"))
        model.cancelEdit()
        assertEquals("my text", model.edit.text)
        assertNotNull(savedState.get<String>(FeedViewModel.SAVED_EDIT))
        model.setEditText("my text and more")

        insert.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("my text"), newOnes().map { it.body })
        assertEquals("typed after the press", "my text and more", model.edit.text)
        assertFalse(model.edit.sendingNew)
        assertTrue(model.sendEditAsNew("my text and more"))
        advanceUntilIdle()
        assertNull(model.editing.value)
        assertNull(savedState.get<String>(FeedViewModel.SAVED_EDIT))
        assertEquals(2, newOnes().size)
    }

    @Test
    fun aNewMessageThatCannotBeStoredBringsTheEditBack() = runTest {
        val model = gone()
        dao.upsertFailure = IOException("disk")
        assertTrue(model.sendEditAsNew("my text"))
        advanceUntilIdle()
        assertEquals("my text", model.edit.text)
        assertEquals(EditProblem.GONE, model.edit.problem)
        assertFalse(model.edit.sendingNew)
        assertEquals(FeedNotice.NOT_STORED, model.notice.value)
        assertEquals("not into the draft", "", model.draftOf(CHANNEL.toString()))

        dao.upsertFailure = null
        assertTrue(model.sendEditAsNew("my text"))
        advanceUntilIdle()
        assertNull(model.editing.value)
        assertEquals(1, newOnes().size)
    }

    @Test
    fun theEndOfTheProcessBeforeTheNewMessageIsStoredKeepsTheText() = runTest {
        val model = gone()
        val insert = CompletableDeferred<Unit>()
        dao.afterFind = { insert.await() }
        model.sendEditAsNew("my text")
        advanceUntilIdle()
        val saved = savedNow()
        // It never got to the insert.
        model.viewModelScope.cancel()
        dao.upsertFailure = IOException("ended")
        insert.complete(Unit)
        advanceUntilIdle()
        dao.upsertFailure = null

        val restored = opened(saved, nextProcess())
        assertEquals("my text", restored.edit.text)
        assertEquals(EditProblem.GONE, restored.edit.problem)
        assertFalse(restored.edit.sendingNew)
        assertTrue(restored.sendEditAsNew("my text"))
        advanceUntilIdle()
        assertNull(restored.editing.value)
        assertEquals(1, newOnes().size)
    }

    @Test
    fun theEndOfTheProcessAfterTheNewMessageIsStoredDoesNotShowItTwice() = runTest {
        val model = gone()
        val insert = CompletableDeferred<Unit>()
        dao.afterFind = { insert.await() }
        model.sendEditAsNew("my text")
        advanceUntilIdle()
        val saved = savedNow()
        insert.complete(Unit)
        advanceUntilIdle()
        model.viewModelScope.cancel()
        assertEquals(1, newOnes().size)

        assertNull(opened(saved, nextProcess()).editing.value)
        assertNull(saved.get<String>(FeedViewModel.SAVED_EDIT))
    }

    @Test
    fun aStoreThatFailsAtTheStartKeepsTheEdit() = runTest {
        val model = gone()
        dao.upsertFailure = IOException("disk")
        model.sendEditAsNew("my text")
        advanceUntilIdle()
        val saved = savedNow()
        model.viewModelScope.cancel()
        dao.upsertFailure = null
        val key = model.edit.newMessage?.clientMsgId
        dao.afterFind = { throw IOException("disk") }

        val restored = opened(saved, nextProcess())
        assertEquals("my text", restored.edit.text)
        assertEquals(EditProblem.GONE, restored.edit.problem)
        assertFalse(restored.edit.sendingNew)
        dao.afterFind = {}
        assertTrue(restored.sendEditAsNew("my text"))
        advanceUntilIdle()
        assertEquals(listOf(key), newOnes().map { it.clientMsgId })
    }

    @Test
    fun theSameNewMessageIsStoredOnce() = runTest {
        val id = "00000000-0000-7000-8000-000000000001"
        repeat(2) { messages.send("$CHANNEL", "my text", clientMsgId = id) }
        messages.drain("$CHANNEL")
        val delivered = newOnes().single()
        messages.send("$CHANNEL", "my text", clientMsgId = id)
        assertEquals("not pending again", delivered, newOnes().single())
    }

    @Test
    fun aMessageThatLeftTheDeviceCanStillBeSaved() = runTest {
        val model = editing()
        messages.removeChannels(listOf("$CHANNEL"))
        advanceUntilIdle()
        saveNow(model)
        assertNull(model.editing.value)
        assertEquals("my text", api.server[0].body)
    }

    /** What the system keeps of the edit now. */
    private fun savedNow() =
        SavedStateHandle(mapOf(FeedViewModel.SAVED_EDIT to (savedState.get<String>(FeedViewModel.SAVED_EDIT) ?: error("nothing is saved"))))

    @Test
    fun theEndOfTheProcessDuringTheSaveKeepsTheText() = runTest {
        for (process in listOf(tokens, nextProcess())) {
            val text = "text ${process === tokens}"
            val model = editing(text)
            val never = CompletableDeferred<Unit>()
            api.changeFailure = { never.await(); null }
            saveNow(model)
            model.setEditText("$text and more")
            val saved = savedNow()
            model.viewModelScope.cancel()
            advanceUntilIdle()

            val restored = opened(saved, process)
            assertEquals("$text and more", restored.edit.text)
            assertEquals(EditProblem.INTERRUPTED, restored.edit.problem)
            assertFalse(restored.edit.saving)
            // It had arrived.
            val stored = changeElsewhere(text)
            live(stored)
            assertEquals(LatestText(stored.version, text, sentEarlier = true), restored.edit.latest)
            assertEquals("$text and more", restored.edit.text)
            restored.cancelEdit()
            restored.viewModelScope.cancel()
            savedState.remove<String>(FeedViewModel.SAVED_EDIT)
        }
    }

    @Test
    fun aSavedEditIsNotForAnotherSignInOrAuthor() = runTest {
        val model = editing()
        val saved = savedNow()
        val unopened = savedNow()
        val unopenedLater = savedNow()
        model.viewModelScope.cancel()

        users.user.value = CurrentUserEntity("00000000-0000-4000-8000-00000000000a", "ada@example.com", "Ada", true, null, "UTC")
        val other = SavedStateHandle(mapOf(FeedViewModel.SAVED_EDIT to saved.get<String>(FeedViewModel.SAVED_EDIT)))
        opened(other).also { assertNull("another author", it.editing.value) }.viewModelScope.cancel()
        assertNull(other.get<String>(FeedViewModel.SAVED_EDIT))

        users.user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC")
        tokens.save(null)
        tokens.save(Tokens("again", "again"))
        // Also when the channel is not opened before the process ends once more.
        for ((left, process) in listOf(unopened to tokens, unopenedLater to nextProcess())) {
            opened(left, process).also { assertNull("another sign-in", it.editing.value) }.viewModelScope.cancel()
            assertNull(left.get<String>(FeedViewModel.SAVED_EDIT))
        }
    }

    @Test
    fun nothingIsLeftAfterASignOutDuringTheSave() = runTest {
        val model = editing()
        val answer = holdAnswer(httpError(403))
        saveNow(model)
        assertNotNull(savedState.get<String>(FeedViewModel.SAVED_EDIT))

        signIns.change {
            messages.onSignOut()
            tokens.save(null)
        }
        advanceUntilIdle()
        assertNull(model.editing.value)
        assertNull(savedState.get<String>(FeedViewModel.SAVED_EDIT))
        answer.complete(Unit)
        advanceUntilIdle()
        assertNull(model.editing.value)
        assertNull(model.notice.value)
        assertNull(savedState.get<String>(FeedViewModel.SAVED_EDIT))
    }
}
