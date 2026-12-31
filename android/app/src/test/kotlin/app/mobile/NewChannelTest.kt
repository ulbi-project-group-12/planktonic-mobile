package app.mobile

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.mobile.api.models.ChannelCreateRequest
import app.mobile.api.models.ChannelList200ResponseInner
import app.mobile.api.models.ChannelUpdate200Response
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.NewGroups
import app.mobile.tasks.TaskRepository
import app.mobile.chats.NewChannels
import app.mobile.push.PendingPushOpen
import app.mobile.push.PushTarget
import app.mobile.tasks.ProjectRepository
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.ui.chats.NewChannelDrafts
import app.mobile.ui.chats.NewChannelFailure
import app.mobile.ui.chats.NewChannelViewModel
import app.mobile.ui.chats.ProjectAccess
import app.mobile.ui.feed.SavedTexts
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.UnknownHostException

/** One process of the app, with two workspaces the user is in. */
internal class NewChannelProcess(
    val tokens: MemoryTokenStore = signedInStore(),
    val saved: SavedStateHandle = SavedStateHandle(),
    val currentWorkspace: MemoryCurrentWorkspaceStore = MemoryCurrentWorkspaceStore(),
    /** The server's channels of the project, and its project list. */
    val server: MutableList<ChannelList200ResponseInner> = mutableListOf(),
    tasks: TaskRepository? = null,
) {
    val workspaceApi = FakeWorkspaceApi()
    val channelsApi = FakeChannelsApi()
    var projectList = listOf(project("CORE"))
    var listReads = 0
    val workspaces = WorkspaceRepository(FakeWorkspaceDao(), currentWorkspace, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    val projects = ProjectRepository()
    val access = ChannelAccess()
    val dao = FakeConversationDao()
    val conversations = ConversationRepository(
        dao, SessionApi(channelsApi), SessionApi(workspaceApi), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns,
        projects = projects, tasks = tasks, access = access,
    )
    val pushOpen = PendingPushOpen()

    /** The chats tab, which holds what is opened; made only when a test asks for it. */
    val chats by lazy {
        ChatsViewModel(workspaces, conversations, FakeRealtime(), pushOpen, tokens.signIns, NewGroups(SessionApi(channelsApi), tokens.signIns), DepartedChats(), projects)
    }
    val viewModel = NewChannelViewModel(
        workspaces, conversations, projects, NewChannels(SessionApi(channelsApi), tokens.signIns), pushOpen, tokens.signIns, saved, SavedTexts(),
    )
    val sheet get() = viewModel.state.value
    val opened get() = pushOpen.openings.waiting.value?.channelId
    val posts get() = channelsApi.createdChannels
    val listed get() = dao.rows.value.map { it.name }

    suspend fun start() {
        workspaceApi.list = { listOf(workspace("team"), workspace("other")) }
        workspaceApi.projects = { listReads++; projectList }
        channelsApi.channels = { server.toList() }
        workspaces.refresh()
        currentWorkspace.set("team")
        conversations.refresh("team")
    }

    fun answersWith(name: String, type: String = "PUBLIC") {
        channelsApi.createChannel = {
            server += channel(name, type)
            ChannelUpdate200Response(archivedAt = null, description = "", id = idOf(name), name = name, type = type)
        }
    }

    fun fails(error: Exception) {
        channelsApi.createChannel = { throw error }
    }

    /** What the system would hand to the next process now. */
    fun reborn() = NewChannelProcess(tokens, SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }), currentWorkspace, server)
}

/** "New channel" (UL-619) over the real repositories: the table of its states against what reaches it. */
@OptIn(ExperimentalCoroutinesApi::class)
class NewChannelTest {
    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun TestScope.process(): NewChannelProcess = NewChannelProcess().also {
        it.start()
        advanceUntilIdle()
    }

    private fun TestScope.typed(process: NewChannelProcess, name: String = "design"): NewChannelProcess {
        process.viewModel.start("CORE")
        process.viewModel.updateName(name)
        runCurrent()
        return process
    }

    private fun TestScope.press(process: NewChannelProcess) {
        process.viewModel.submit()
        advanceUntilIdle()
    }

    @Test
    fun createsAndOpensAlsoWhenTheListCannotBeRead() = runTest {
        val process = typed(process(), "  Design  ")
        process.viewModel.updateDescription(" drafts ")
        process.viewModel.updatePrivate(true)
        process.answersWith("Design", "PRIVATE")
        process.channelsApi.channels = { throw IOException("down") }

        press(process)

        assertEquals(listOf("team/CORE" to ChannelCreateRequest("Design", "drafts", ChannelCreateRequest.Type.PRIVATE)), process.posts)
        assertNull(process.sheet)
        assertEquals(idOf("Design").toString(), process.opened)
        val row = process.dao.rows.value.single()
        assertEquals(listOf("CORE", "Core", "true"), listOf(row.projectKey, row.projectName, row.isPrivate.toString()))
        assertNull("nothing is left to send", process.saved.get<String>(NewChannelDrafts.SAVED))
    }

    @Test
    fun publicIsSentToo() = runTest {
        val process = typed(process())
        process.answersWith("design")
        press(process)
        assertEquals(ChannelCreateRequest.Type.PUBLIC, process.posts.single().second.type)
    }

    @Test
    fun aChannelTheListHasBeforeTheAnswerHasOneRow() = runTest {
        val process = typed(process())
        process.channelsApi.createChannel = {
            process.server += channel("design")
            process.conversations.refresh("team")
            ChannelUpdate200Response(archivedAt = null, description = "", id = idOf("design"), name = "design", type = "PUBLIC")
        }
        press(process)
        assertEquals(listOf("design"), process.listed)
        assertEquals(idOf("design").toString(), process.opened)
    }

    @Test
    fun doublePressSendsOneAndTheSheetStaysShut() = runTest {
        val process = typed(process())
        val held = CompletableDeferred<Unit>()
        process.channelsApi.createChannel = { held.await(); throw httpError(400) }

        process.viewModel.submit()
        process.viewModel.submit()
        process.viewModel.updateName("another")
        process.viewModel.dismiss()
        runCurrent()

        assertEquals(1, process.posts.size)
        assertEquals("design", process.sheet?.name)
        assertEquals(true, process.sheet?.submitting)
        held.complete(Unit)
    }

    @Test
    fun namesAreCountedAsTheServerCounts() = runTest {
        val process = typed(process(), "\u00A0\uFEFF ")
        press(process)
        assertEquals(NewChannelFailure.NAME_REQUIRED, process.sheet?.failure)
        process.viewModel.updateName("x".repeat(81))
        press(process)
        assertEquals(NewChannelFailure.NAME_TOO_LONG, process.sheet?.failure)
        process.viewModel.updateName("a\u0000b")
        press(process)
        assertEquals(NewChannelFailure.NAME_NULL, process.sheet?.failure)
        process.viewModel.updateName("ok")
        process.viewModel.updateDescription("x".repeat(1001))
        press(process)
        assertEquals(NewChannelFailure.DESCRIPTION_TOO_LONG, process.sheet?.failure)
        process.viewModel.updateDescription("\u0000")
        press(process)
        assertEquals(NewChannelFailure.DESCRIPTION_NULL, process.sheet?.failure)
        assertEquals(0, process.posts.size)

        process.viewModel.updateName("  " + "x".repeat(80) + "  ")
        process.viewModel.updateDescription("y".repeat(1000))
        process.answersWith("design")
        press(process)
        assertEquals(1, process.posts.size)
    }

    @Test
    fun aTakenNameIsSaidAndNothingIsRead() = runTest {
        val process = typed(process())
        process.fails(httpError(409, """{"code":"channel.name_taken"}"""))
        val reads = process.listReads

        press(process)

        assertEquals(NewChannelFailure.NAME_TAKEN, process.sheet?.failure)
        assertEquals("design", process.sheet?.name)
        assertEquals(reads, process.listReads)
        process.viewModel.updateName("design2")
        assertNull(process.sheet?.failure)
    }

    @Test
    fun theServersRefusalsGoToTheirFields() = runTest {
        val process = typed(process())
        val cases = listOf(
            httpError(400, """{"issues":[{"path":"name"}]}""") to NewChannelFailure.NAME_REFUSED,
            httpError(400, """{"issues":[{"path":"description"}]}""") to NewChannelFailure.DESCRIPTION_REFUSED,
            httpError(400, "not json") to NewChannelFailure.REFUSED,
            httpError(422) to NewChannelFailure.REFUSED,
        )
        for ((error, expected) in cases) {
            process.fails(error)
            press(process)
            assertEquals(expected, process.sheet?.failure)
            assertEquals(false, process.sheet?.mayExist)
        }
    }

    @Test
    fun aLostAnswerClaimsNothingAndNamesWhatTheListThenHas() = runTest {
        val process = process()
        process.server += channel("old")
        process.conversations.refresh("team")
        typed(process, "Design")
        // The server made it and the answer was lost.
        process.channelsApi.createChannel = {
            process.server += channel("design")
            throw IOException("broken")
        }
        val reads = process.listReads

        press(process)

        assertEquals("one read", reads + 1, process.listReads)
        assertEquals(1, process.posts.size)
        assertEquals(NewChannelFailure.UNKNOWN, process.sheet?.failure)
        assertEquals(true, process.sheet?.mayExist)
        assertEquals("design", process.sheet?.found?.name)
        assertNull("nothing is opened by itself", process.opened)

        process.viewModel.openFound()
        advanceUntilIdle()
        assertEquals(idOf("design").toString(), process.opened)
        assertNull(process.sheet)
        assertNull(process.saved.get<String>(NewChannelDrafts.SAVED))
    }

    @Test
    fun aChannelThatWasThereBeforeIsNotNamed() = runTest {
        val process = process()
        process.server += channel("design")
        process.conversations.refresh("team")
        typed(process)
        process.fails(IOException("broken"))

        press(process)

        assertEquals(true, process.sheet?.mayExist)
        assertNull(process.sheet?.found)
    }

    @Test
    fun aNameTakenAfterALostAnswerReadsTheListAndNamesTheNewChannel() = runTest {
        val process = typed(process())
        process.fails(IOException("broken"))
        process.channelsApi.channels = { throw IOException("down") }
        press(process)
        assertNull(process.sheet?.found)
        assertEquals(true, process.sheet?.mayExist)

        process.server += channel("design")
        process.channelsApi.channels = { process.server.toList() }
        process.fails(httpError(409))
        press(process)

        assertEquals(2, process.posts.size)
        assertEquals(NewChannelFailure.NAME_TAKEN, process.sheet?.failure)
        assertEquals("design", process.sheet?.found?.name)
    }

    @Test
    fun noAnswerAtAllIsALostOne() = runTest {
        for (error in listOf(httpError(500), httpError(503), httpError(408), bareError(403), bareError(404), null)) {
            val process = typed(process())
            if (error != null) process.fails(error) else process.channelsApi.createChannel = { CompletableDeferred<ChannelUpdate200Response>().await() }
            press(process)
            assertEquals("$error", true, process.sheet?.mayExist)
            assertEquals(false, process.sheet?.submitting)
            assertEquals(1, process.posts.size)
        }
    }

    @Test
    fun aRequestThatNeverLeftLeavesNoDoubt() = runTest {
        val process = typed(process())
        process.fails(UnknownHostException())
        val reads = process.listReads
        press(process)
        assertEquals(NewChannelFailure.OFFLINE, process.sheet?.failure)
        assertEquals(false, process.sheet?.mayExist)
        assertEquals(reads, process.listReads)
    }

    @Test
    fun aRefusalOfTheRightHidesItUntilALaterListGivesItBack() = runTest {
        val process = typed(process())
        process.fails(httpError(403))
        val reads = process.listReads
        process.projectList = listOf(project("CORE").copy(canCreateChannel = false))

        press(process)

        assertEquals(ProjectAccess.FORBIDDEN, process.sheet?.access)
        assertEquals("the list is read after it", reads + 1, process.listReads)
        assertEquals("design", process.sheet?.name)
        press(process)
        assertEquals("nothing more is sent", 1, process.posts.size)
        process.projectList = listOf(project("CORE"))
        process.conversations.refresh("team")
        advanceUntilIdle()
        assertEquals(ProjectAccess.OPEN, process.sheet?.access)
        assertNull("nothing says any more that it is forbidden", process.sheet?.failure)
    }

    @Test
    fun anOlderListDoesNotBringTheRightBack() = runTest {
        val process = typed(process())
        val held = CompletableDeferred<Unit>()
        var first = true
        process.workspaceApi.projects = {
            if (first) {
                first = false
                held.await()
                listOf(project("CORE"))
            } else {
                throw IOException("down")
            }
        }
        launch { process.conversations.refresh("team") }
        runCurrent()
        process.fails(httpError(403))
        press(process)

        held.complete(Unit)
        advanceUntilIdle()

        assertEquals(ProjectAccess.FORBIDDEN, process.sheet?.access)
    }

    @Test
    fun aProjectThatIsGoneShowsNothingOfItAndKeepsTheText() = runTest {
        val process = process()
        process.server += channel("design")
        process.conversations.refresh("team")
        typed(process)
        process.fails(httpError(404))
        // The list after it fails: the refusal alone takes the project away.
        process.workspaceApi.projects = { throw IOException("down") }

        press(process)

        assertEquals(ProjectAccess.GONE, process.sheet?.access)
        assertNull(process.sheet?.projectName)
        assertNull(process.sheet?.found)
        assertEquals("design", process.sheet?.name)
        assertEquals(emptyList<Any>(), process.projects.currentForChannels(process.tokens.current.signIn, "team"))
    }

    @Test
    fun aChannelNamedBeforeIsNotShownOnceTheProjectIsGone() = runTest {
        val process = typed(process())
        process.channelsApi.createChannel = {
            process.server += channel("design")
            throw IOException("broken")
        }
        press(process)
        assertEquals("design", process.sheet?.found?.name)

        process.workspaceApi.projects = { throw IOException("down") }
        process.fails(httpError(404))
        press(process)

        assertEquals(ProjectAccess.GONE, process.sheet?.access)
        assertNull(process.sheet?.found)
        process.viewModel.openFound()
        advanceUntilIdle()
        assertNull(process.opened)
    }

    @Test
    fun nothingIsSentBeforeTheStoredListIsRead() = runTest {
        val process = process()
        process.server += channel("design")
        process.conversations.refresh("team")
        val held = CompletableDeferred<Unit>()
        process.dao.beforeObserve = { held.await() }
        typed(process)
        process.fails(IOException("broken"))

        assertEquals(false, process.sheet?.isListRead)
        assertEquals("the button does not offer what a press would not do", false, process.sheet?.canSubmit)
        press(process)
        assertEquals(0, process.posts.size)

        held.complete(Unit)
        advanceUntilIdle()
        assertEquals(true, process.sheet?.canSubmit)
        press(process)
        assertEquals(1, process.posts.size)
        assertNull("it was there before", process.sheet?.found)
    }

    @Test
    fun tooManyRequestsWaitsOutRetryAfter() = runTest {
        val process = typed(process())
        process.fails(httpError(429, """{"retryAfterSeconds":30}"""))
        val reads = process.listReads

        process.viewModel.submit()
        runCurrent()

        assertEquals(NewChannelFailure.RATE_LIMITED, process.sheet?.failure)
        assertEquals(true, process.sheet?.resting)
        process.viewModel.dismiss()
        typed(process)
        advanceTimeBy(29_000)
        process.viewModel.submit()
        runCurrent()
        assertEquals("not before the wait is over, also from a new sheet", 1, process.posts.size)
        assertEquals(reads, process.listReads)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(false, process.sheet?.resting)
        press(process)
        assertEquals(2, process.posts.size)
    }

    @Test
    fun noSheetWithoutTheRight() = runTest {
        val process = process()
        process.projectList = listOf(project("CORE").copy(canCreateChannel = false))
        process.conversations.refresh("team")
        process.viewModel.start("CORE")
        process.viewModel.start("NONE")
        assertNull(process.sheet)
    }

    @Test
    fun dismissThrowsTheTextAway() = runTest {
        val process = typed(process())
        process.viewModel.dismiss()
        assertNull(process.sheet)
        process.viewModel.start("CORE")
        assertEquals("", process.sheet?.name)
    }

    @Test
    fun aParkedDraftComesBack() = runTest {
        val process = typed(process())
        process.currentWorkspace.set("other")
        advanceUntilIdle()
        assertNull(process.sheet)
        process.currentWorkspace.set("team")
        advanceUntilIdle()
        assertNull("not by itself", process.sheet)
        process.viewModel.start("CORE")
        assertEquals("design", process.sheet?.name)
    }

    @Test
    fun anAnswerWhileAnotherWorkspaceIsShownOpensNothing() = runTest {
        val process = typed(process())
        val held = CompletableDeferred<Unit>()
        process.channelsApi.createChannel = {
            held.await()
            ChannelUpdate200Response(archivedAt = null, description = "", id = idOf("design"), name = "design", type = "PUBLIC")
        }
        process.viewModel.submit()
        runCurrent()
        process.currentWorkspace.set("other")
        runCurrent()
        // The answer's own list read fails: the row below is the one stored from the answer.
        process.channelsApi.channels = { throw IOException("down") }
        held.complete(Unit)
        advanceUntilIdle()

        assertNull(process.opened)
        assertEquals(listOf("design" to "team"), process.dao.rows.value.map { it.name to it.workspaceSlug })
        assertNull(process.saved.get<String>(NewChannelDrafts.SAVED))
    }

    @Test
    fun backWhileTheRequestIsStillOutNoSecondOneCanBeSent() = runTest {
        val process = typed(process())
        val held = CompletableDeferred<Unit>()
        process.channelsApi.createChannel = { held.await(); throw httpError(409) }
        process.viewModel.submit()
        runCurrent()
        process.currentWorkspace.set("other")
        runCurrent()
        process.currentWorkspace.set("team")
        runCurrent()

        process.viewModel.start("CORE")
        process.viewModel.submit()
        runCurrent()

        assertEquals(true, process.sheet?.submitting)
        assertEquals(1, process.posts.size)
        held.complete(Unit)
        advanceUntilIdle()
        assertEquals(NewChannelFailure.NAME_TAKEN, process.sheet?.failure)
    }

    @Test
    fun aTappedNotificationWinsOverTheNewChannel() = runTest {
        val process = typed(process())
        process.channelsApi.createChannel = {
            process.pushOpen.set(PushTarget(idOf("team").toString(), idOf("general").toString()))
            ChannelUpdate200Response(archivedAt = null, description = "", id = idOf("design"), name = "design", type = "PUBLIC")
        }
        press(process)
        assertNull(process.opened)
        assertNull(process.sheet)
    }

    @Test
    fun anotherSignInOpensNothingAndErasesTheTexts() = runTest {
        val process = typed(process())
        val held = CompletableDeferred<Unit>()
        process.channelsApi.createChannel = {
            held.await()
            ChannelUpdate200Response(archivedAt = null, description = "", id = idOf("design"), name = "design", type = "PUBLIC")
        }
        process.viewModel.submit()
        runCurrent()

        process.tokens.save(null)
        process.tokens.save(Tokens("other-access", "other-refresh"))
        runCurrent()
        held.complete(Unit)
        advanceUntilIdle()

        assertNull(process.sheet)
        assertNull(process.opened)
        assertEquals(emptyList<String>(), process.listed)
        assertNull(process.saved.get<String>(NewChannelDrafts.SAVED))
    }

    @Test
    fun aRestoredSheetSendsNothingByItself() = runTest {
        val process = typed(process())
        process.viewModel.updatePrivate(true)
        process.viewModel.viewModelScope.cancel()

        val next = process.reborn()
        next.start()
        advanceUntilIdle()

        assertEquals("design", next.sheet?.name)
        assertEquals(true, next.sheet?.isPrivate)
        assertEquals(ProjectAccess.OPEN, next.sheet?.access)
        assertEquals(0, next.posts.size)
    }

    @Test
    fun aProcessThatEndedWhileOutLeavesADoubt() = runTest {
        val process = typed(process())
        process.channelsApi.createChannel = { CompletableDeferred<ChannelUpdate200Response>().await() }
        process.viewModel.submit()
        runCurrent()
        val next = process.reborn()
        process.viewModel.viewModelScope.cancel()
        process.server += channel("design")

        next.start()
        advanceUntilIdle()

        assertEquals(true, next.sheet?.mayExist)
        assertEquals("design", next.sheet?.found?.name)
        assertEquals(false, next.sheet?.submitting)
        assertEquals(0, next.posts.size)
    }

    @Test
    fun aVeryLongTextIsKeptByItsBeginningAndSaidSo() = runTest {
        val process = typed(process())
        process.viewModel.updateDescription("d".repeat(20_000))
        assertEquals(false, process.sheet?.keptInFull)
        process.viewModel.viewModelScope.cancel()

        val next = process.reborn()
        next.start()
        advanceUntilIdle()

        assertEquals("d".repeat(1_000), next.sheet?.description)
        assertNotNull(next.sheet?.name)
        assertEquals(true, next.sheet?.cut)
        next.viewModel.updatePrivate(true)
        next.viewModel.updateName("another")
        assertEquals("the lost end was of the description", true, next.sheet?.cut)
        next.viewModel.viewModelScope.cancel()
        val third = next.reborn()
        third.start()
        advanceUntilIdle()
        assertEquals(true, third.sheet?.cut)
        next.viewModel.updateDescription("short")
        assertFalse(next.sheet!!.cut)
        assertTrue(next.sheet!!.keptInFull)
    }
}
