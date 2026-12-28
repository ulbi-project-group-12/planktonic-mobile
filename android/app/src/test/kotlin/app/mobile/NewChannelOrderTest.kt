package app.mobile

import androidx.lifecycle.viewModelScope
import app.mobile.api.models.ChannelUpdate200Response
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.push.PushTarget
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.ui.chats.MadeChannel
import app.mobile.ui.chats.NewChannelDrafts
import app.mobile.ui.chats.ProjectAccess
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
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
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

/** What comes between the press of "Create channel" and the shell (UL-619): the order of asking decides. */
@OptIn(ExperimentalCoroutinesApi::class)
class NewChannelOrderTest {
    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private val design = idOf("design").toString()
    private val held = CompletableDeferred<Unit>()
    private val made = ChannelUpdate200Response(archivedAt = null, description = "", id = idOf("design"), name = "design", type = "PUBLIC")

    /** A sheet of CORE with "design" sent, whose 201 waits for [held]. */
    private suspend fun TestScope.sent(tasks: TaskRepository? = null): NewChannelProcess {
        val process = NewChannelProcess(tasks = tasks)
        process.projectList = listOf(project("CORE"), project("WEB"))
        process.start()
        process.chats
        advanceUntilIdle()
        process.viewModel.start("CORE")
        process.viewModel.updateName("design")
        process.channelsApi.createChannel = { process.server += channel("design"); held.await(); made }
        process.viewModel.submit()
        runCurrent()
        return process
    }

    /** Room takes the row only when the returned gate opens; the sheet is closed by then. */
    private fun TestScope.answeredButNotStored(process: NewChannelProcess): CompletableDeferred<Unit> {
        val room = CompletableDeferred<Unit>()
        process.dao.beforeRows = { room.await() }
        held.complete(Unit)
        runCurrent()
        assertNull(process.sheet)
        return room
    }

    private fun target(name: String, slug: String = "team") = PushTarget(workspace(slug).id.toString(), idOf(name).toString())

    @Test
    fun anotherSheetStaysAndTheChannelIsToldWithAWayToIt() = runTest {
        val process = sent()
        val room = answeredButNotStored(process)
        process.viewModel.start("WEB")
        process.viewModel.updateName("plans")
        room.complete(Unit)
        advanceUntilIdle()

        assertNull(process.opened)
        assertEquals("WEB", process.sheet?.projectKey)
        assertEquals("plans", process.sheet?.name)
        assertEquals(MadeChannel(design, "design"), process.viewModel.made.value)

        process.viewModel.openMade()
        assertEquals(design, process.opened)
        assertNull(process.viewModel.made.value)
        assertTrue(process.chats.showOpened())
    }

    @Test
    fun aSheetOpenedBeforeTheShellTookTheChannelStaysToo() = runTest {
        val process = sent()
        held.complete(Unit)
        advanceUntilIdle()
        assertEquals(design, process.opened)

        process.chats.startNewMessage()
        assertFalse(process.chats.showOpened())
        runCurrent()
        assertEquals("design", process.viewModel.made.value?.name)
    }

    @Test
    fun whenTheRowCannotBeStoredItOpensAllTheSame() = runTest {
        val process = sent()
        process.dao.beforeRows = { throw IOException("disk") }
        held.complete(Unit)
        runCurrent()
        assertEquals(design, process.opened)
        assertTrue(process.chats.showOpened())
    }

    @Test
    fun aRowThatCouldNotBeStoredIsToldOnceTheListHasIt() = runTest {
        val process = sent()
        process.dao.beforeRows = { throw IOException("disk") }
        process.pushOpen.openings.ask()
        held.complete(Unit)
        advanceUntilIdle()
        assertNull(process.viewModel.made.value)

        process.dao.beforeRows = {}
        process.conversations.refresh("team")
        advanceUntilIdle()
        assertEquals("design", process.viewModel.made.value?.name)
    }

    @Test
    fun aRemovalNoticedAfterTheRequestIsNotUndoneByItsAnswer() = runTest {
        val process = sent()
        process.server.clear()
        process.conversations.removeChannels(listOf(design))
        held.complete(Unit)
        advanceUntilIdle()

        assertEquals(emptyList<String>(), process.listed)
        assertTrue(process.access.isRemoved(design))
        assertNull(process.sheet)
        assertNull(process.opened)
        assertNull(process.viewModel.made.value)

        process.server += channel("design")
        process.conversations.refresh("team")
        assertEquals("a read brings it back", listOf("design"), process.listed)
        assertFalse(process.access.isRemoved(design))
    }

    @Test
    fun aListThatLacksItAgainIsNewerThanTheAnswerToo() = runTest {
        val process = sent()
        process.conversations.refresh("team")
        assertEquals(listOf("design"), process.listed)
        process.server.clear()
        process.conversations.refresh("team")
        held.complete(Unit)
        advanceUntilIdle()

        assertEquals(emptyList<String>(), process.listed)
        assertNull(process.opened)
    }

    /** The marker of a removal goes only with an answer that was asked later. */
    @Test
    fun aRemovalBeforeTheRequestDoesNotHideWhatItMakes() = runTest {
        val process = NewChannelProcess()
        process.start()
        process.conversations.removeChannels(listOf(design))
        process.viewModel.start("CORE")
        process.viewModel.updateName("design")
        process.channelsApi.createChannel = { process.server += channel("design"); made }
        process.viewModel.submit()
        advanceUntilIdle()
        assertEquals(listOf("design"), process.listed)
        assertFalse(process.access.isRemoved(design))
        assertEquals(design, process.opened)
    }

    @Test
    fun aChannelLostBeforeTheShellTookItIsNeitherOpenedNorTold() = runTest {
        for (way in listOf("channel", "list", "project")) {
            val process = sent()
            held.complete(Unit)
            runCurrent()
            assertEquals(design, process.opened)
            if (way == "channel") {
                process.conversations.removeChannels(listOf(design))
            } else {
                if (way == "list") process.server.clear() else process.projectList = listOf(project("WEB"))
                process.conversations.refresh("team")
            }

            assertFalse(way, process.chats.showOpened())
            advanceUntilIdle()
            assertNull(way, process.viewModel.made.value)
        }
    }

    /** Dropped, and listed again before the shell took it. */
    @Test
    fun aChannelThatIsListedAgainIsOpened() = runTest {
        val process = sent()
        held.complete(Unit)
        runCurrent()
        for (rows in listOf(emptyList(), listOf(channel("design")))) {
            process.server.clear()
            process.server += rows
            process.conversations.refresh("team")
        }
        assertTrue(process.chats.showOpened())
    }

    /** Two requests of two workspaces are out: whichever wait ends first, the longer one counts. */
    @Test
    fun theLongestWaitCounts() = runTest {
        for ((first, second) in listOf(10 to 30, 30 to 10)) {
            val process = NewChannelProcess()
            process.start()
            process.conversations.refresh("other")
            val answers = listOf(CompletableDeferred<Unit>(), CompletableDeferred())
            process.channelsApi.createChannel = {
                val n = process.posts.size - 1
                answers[n].await()
                throw httpError(429, """{"retryAfterSeconds":${listOf(first, second)[n]}}""")
            }
            for (slug in listOf("team", "other")) {
                process.currentWorkspace.set(slug)
                runCurrent()
                process.viewModel.start("CORE")
                process.viewModel.updateName("design")
                process.viewModel.submit()
                runCurrent()
            }
            assertEquals(2, process.posts.size)
            answers.forEach { it.complete(Unit) }
            runCurrent()
            for ((after, resting) in listOf(11_000L to true, 18_000L to true, 2_000L to false)) {
                advanceTimeBy(after)
                runCurrent()
                assertEquals("$first $second", resting, process.sheet?.resting)
                assertEquals("$first $second", !resting, process.sheet?.canSubmit)
            }
        }
    }

    /** The answer of one route: which projects take a task is said by the list alone. */
    @Test
    fun aRefusedCreationLeavesTheProjectsOfTheTasks() = runTest {
        for ((code, access) in listOf(403 to ProjectAccess.FORBIDDEN, 404 to ProjectAccess.GONE)) {
            val process = NewChannelProcess()
            process.start()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { process.chats.list.collect {} }
            process.viewModel.start("CORE")
            process.viewModel.updateName("design")
            process.fails(httpError(code))
            process.workspaceApi.projects = { throw IOException("down") }
            process.viewModel.submit()
            advanceUntilIdle()
            val signIn = process.tokens.current.signIn
            assertEquals(access, process.sheet?.access)
            assertEquals("$code", listOf("CORE" to true), process.projects.current(signIn, "team")?.map { it.key to it.canCreateChannel })
            assertEquals("$code", true, process.projects.observe(signIn, "team").first()?.single()?.canCreateChannel)
            val shown = process.chats.list.value!!.sections.map { it.key to it.newChannelIn }
            assertEquals(if (code == 403) listOf("project:CORE" to null) else emptyList(), shown)

            process.workspaceApi.projects = { emptyList() }
            process.conversations.refresh("team")
            assertEquals(emptyList<Any>(), process.projects.current(signIn, "team"))
        }
    }

    @Test
    fun whatIsToldGoesWithTheChannel() = runTest {
        val process = sent()
        process.pushOpen.openings.ask()
        held.complete(Unit)
        advanceUntilIdle()
        assertNotNull(process.viewModel.made.value)
        process.conversations.removeChannels(listOf(design))
        advanceUntilIdle()
        assertNull(process.viewModel.made.value)

        process.conversations.refresh("team")
        advanceUntilIdle()
        assertNull("it is no news any more", process.viewModel.made.value)
        process.viewModel.openMade()
        assertNull(process.opened)
    }

    @Test
    fun aNotificationOrAWorkspaceThatCameAfterTheOfferWins() = runTest {
        val process = sent()
        held.complete(Unit)
        advanceUntilIdle()
        val offered = process.chats.opened.value!!
        val tapped = process.pushOpen.set(target("general"))
        runCurrent()
        assertFalse(process.chats.take(offered))
        assertTrue(process.chats.showOpened())
        assertTrue(tapped.isOpen.await())
        advanceUntilIdle()
        assertEquals("design", process.viewModel.made.value?.name)

        val other = sent()
        held.complete(Unit)
        advanceUntilIdle()
        other.currentWorkspace.set("other")
        runCurrent()
        assertFalse(other.chats.showOpened())
        advanceUntilIdle()
        assertNull(other.opened)
        assertNull("not in another workspace", other.viewModel.made.value)
    }

    @Test
    fun aNotificationThatLedToTheChannelLeavesNothingToTell() = runTest {
        val process = sent()
        process.pushOpen.set(target("design"))
        runCurrent()
        assertTrue(process.chats.showOpened())
        held.complete(Unit)
        advanceUntilIdle()

        assertNull(process.opened)
        assertNull(process.viewModel.made.value)
    }

    /** The one asked first is ready last: the chats were not there yet when it was tapped. */
    @Test
    fun anOlderNotificationDoesNotTakeTheUserFromTheNewChannel() = runTest {
        val process = NewChannelProcess()
        process.start()
        val older = process.pushOpen.set(target("general", "other"))
        process.viewModel.start("CORE")
        process.viewModel.updateName("design")
        process.channelsApi.createChannel = { process.server += channel("design"); made }
        process.viewModel.submit()
        advanceUntilIdle()
        val offered = process.pushOpen.openings.waiting.value!!
        assertTrue(process.pushOpen.openings.take(offered, process.tokens.current.signIn, "team"))

        val slugs = mutableListOf<String?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { process.currentWorkspace.slug.collect { slugs += it } }
        process.chats
        advanceUntilIdle()
        assertFalse(older.isOpen.await())
        assertNull(process.opened)
        assertEquals("nor to its workspace, not even for a moment", listOf<String?>("team"), slugs)
    }

    /** The switch waited for another write, and the user pressed something meanwhile: it is taken back. */
    @Test
    fun aNotificationOvertakenWhileItSwitchesTakesTheUserNowhere() = runTest {
        for (chosen in listOf(null, "other")) {
            val process = NewChannelProcess()
            process.start()
            process.chats
            advanceUntilIdle()
            val busy = CompletableDeferred<Unit>()
            backgroundScope.launch { process.tokens.signIns.bound { write { busy.await() } } }
            runCurrent()
            val older = process.pushOpen.set(target("general", "other"))
            runCurrent()
            process.pushOpen.openings.go("team")
            // Their own choice of the same workspace stands.
            chosen?.let { backgroundScope.launch { process.workspaces.switchTo(it) } }
            runCurrent()
            assertEquals("team", process.currentWorkspace.slug.value)
            busy.complete(Unit)
            advanceUntilIdle()
            assertFalse(older.isOpen.await())
            assertNull(process.opened)
            assertEquals(chosen ?: "team", process.currentWorkspace.slug.value)
        }
    }

    /** The switch is on screen, and the user opens a conversation there before the notification goes on: they stay. */
    @Test
    fun aWorkspaceInWhichTheUserOpenedSomethingIsNotTakenBack() = runTest {
        val process = switching { chats.go() }
        val older = process.pushOpen.set(target("general", "other"))
        advanceUntilIdle()
        assertFalse(older.isOpen.await())
        assertNull(process.opened)
        assertEquals("other", process.currentWorkspace.slug.value)
    }

    /**
     * Taking it back waits for its turn too, and the user opens something in the workspace that is still shown. A change of the
     * tab opens nothing, also when a conversation was open there.
     */
    @Test
    fun aWorkspaceThatIsUsedWhileItWaitsToBeTakenBackStays() = runTest {
        val uses = listOf<NewChannelProcess.() -> Unit>({ chats.go() }, { chats.pick("other") }, { chats.pick("team") }, { chats.show(null, isWish = true) }, { chats.show("$CHANNEL", isWish = true) })
        for ((index, use) in uses.withIndex()) {
            val busy = CompletableDeferred<Unit>()
            val process = switching {
                // Asked for before the switch showed.
                pushOpen.openings.go("team")
                backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { tokens.signIns.bound { write { busy.await() } } }
            }
            val older = process.pushOpen.set(target("general", "other"))
            runCurrent()
            assertEquals("other", process.currentWorkspace.slug.value)
            process.use()
            busy.complete(Unit)
            advanceUntilIdle()
            assertFalse(older.isOpen.await())
            assertEquals(if (index < 2) "other" else "team", process.currentWorkspace.slug.value)
        }
    }

    /** [then] runs in the moment in which another workspace shows (the open sheet closes), before a notification goes on. */
    private suspend fun TestScope.switching(then: NewChannelProcess.() -> Unit): NewChannelProcess {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val process = NewChannelProcess()
        process.start()
        process.chats
        advanceUntilIdle()
        process.chats.startNewMessage()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            process.chats.newMessage.first { it == null }
            process.then()
        }
        return process
    }

    /** The Tasks tab reads the same lists: it got the projects, and not the channels of the new one. */
    @Test
    fun aProjectIsReadOnlyWithItsChannels() = runTest {
        val process = NewChannelProcess()
        process.start()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { process.chats.list.collect {} }
        advanceUntilIdle()
        fun read() = process.chats.list.value!!.sections.associate { it.key to it.isRead }
        assertEquals(mapOf("project:CORE" to true), read())

        process.projectList = listOf(project("CORE"), project("WEB"))
        process.channelsApi.channels = { throw IOException("down") }
        runCatching { process.conversations.refresh("team") }
        advanceUntilIdle()
        assertEquals(mapOf("project:CORE" to true, "project:WEB" to false), read())
    }

    @Test
    fun whatANotificationLeadsToIsNotTold() = runTest {
        val process = sent()
        process.pushOpen.openings.ask()
        held.complete(Unit)
        advanceUntilIdle()
        assertNotNull(process.viewModel.made.value)
        process.pushOpen.set(target("design"))
        runCurrent()
        assertTrue(process.chats.showOpened())
        assertNull("told before", process.viewModel.made.value)

        val away = CompletableDeferred<Unit>()
        process.viewModel.start("CORE")
        process.viewModel.updateName("plans")
        process.channelsApi.createChannel = {
            process.server += channel("plans")
            away.await()
            made.copy(id = idOf("plans"), name = "plans")
        }
        process.viewModel.submit()
        process.currentWorkspace.set("other")
        runCurrent()
        process.pushOpen.set(target("plans"))
        // Not until idle: the request would run out of time.
        runCurrent()
        assertTrue(process.chats.showOpened())
        away.complete(Unit)
        advanceUntilIdle()
        assertNull("the answer came", process.saved.get<String>(NewChannelDrafts.SAVED))
        assertNull("the user is there already", process.viewModel.made.value)
    }

    /** Not even for a moment, while the sheet's own look at the projects is still on its way. */
    @Test
    fun aRefusedSheetIsNeverOpenForAnotherPress() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        for (code in listOf(403, 404)) {
            val process = NewChannelProcess()
            process.start()
            advanceUntilIdle()
            process.viewModel.start("CORE")
            process.viewModel.updateName("design")
            advanceUntilIdle()
            process.fails(httpError(code))
            process.workspaceApi.projects = { throw IOException("down") }
            process.viewModel.submit()
            val offered = mutableListOf<Boolean?>()
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { process.viewModel.state.collect { offered += it?.canSubmit } }
            advanceUntilIdle()
            assertFalse("$code", process.sheet!!.submitting)
            assertFalse("$code", true in offered)
        }
    }

    @Test
    fun awayAndBackWithoutTheSheetTheChannelIsToldNotOpened() = runTest {
        val process = sent()
        process.currentWorkspace.set("other")
        runCurrent()
        process.currentWorkspace.set("team")
        runCurrent()
        held.complete(Unit)
        advanceUntilIdle()

        assertNull(process.opened)
        assertEquals("design", process.viewModel.made.value?.name)
        process.currentWorkspace.set("other")
        runCurrent()
        assertNull(process.viewModel.made.value)
    }

    @Test
    fun theSheetThatCameBackStillOpensItsChannel() = runTest {
        val process = sent()
        process.currentWorkspace.set("other")
        runCurrent()
        process.currentWorkspace.set("team")
        runCurrent()
        process.viewModel.start("CORE")
        assertEquals(true, process.sheet?.submitting)
        held.complete(Unit)
        advanceUntilIdle()
        assertEquals(design, process.opened)
    }

    @Test
    fun anotherAccountGetsNeitherAnOpeningNorANoticeNorTheWait() = runTest {
        val process = sent()
        held.complete(Unit)
        advanceUntilIdle()
        assertEquals(design, process.opened)
        process.tokens.save(null)
        process.tokens.save(Tokens("other-access", "other-refresh"))
        advanceUntilIdle()
        assertNull(process.opened)
        assertNull(process.viewModel.made.value)

        val told = sent()
        told.pushOpen.openings.ask()
        assertFalse(told.chats.showOpened())
        advanceUntilIdle()
        assertNotNull(told.viewModel.made.value)
        told.tokens.save(null)
        runCurrent()
        assertNull(told.viewModel.made.value)

        val limited = NewChannelProcess()
        limited.start()
        limited.viewModel.start("CORE")
        limited.viewModel.updateName("design")
        limited.fails(httpError(429, """{"retryAfterSeconds":30}"""))
        limited.viewModel.submit()
        runCurrent()
        limited.tokens.save(null)
        limited.tokens.save(Tokens("other-access", "other-refresh"))
        limited.conversations.refresh("team")
        runCurrent()
        limited.viewModel.start("CORE")
        assertEquals("the wait was the last account's", false, limited.sheet?.resting)
        limited.viewModel.viewModelScope.cancel()
    }

    @Test
    fun theListsAreReadAfterACreationAndAfterARefusal() = runTest {
        val process = sent()
        val reads = process.listReads
        held.complete(Unit)
        advanceUntilIdle()
        assertEquals(reads + 1, process.listReads)

        process.viewModel.start("CORE")
        process.viewModel.updateName("plans")
        process.fails(httpError(404))
        process.viewModel.submit()
        advanceUntilIdle()
        assertEquals(reads + 2, process.listReads)
        assertEquals("the list still has the project", ProjectAccess.OPEN, process.sheet?.access)
    }

    /** The project goes from the chats; its tasks go only by a list that lacks it. */
    @Test
    fun aRefusedProjectIsNoListForTheTasks() = runTest {
        val api = FakeTasksApi().apply { byKey = { _, _, _ -> task() } }
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val tokens = signedInStore()
        val tasks = TaskRepository(SessionApi(api), SessionApi(api), tokens.signIns, scope)
        val process = NewChannelProcess(tokens, tasks = tasks)
        process.projectList = listOf(project("WEB"))
        process.start()
        val route = TaskRoute("WEB", "WEB-1")
        tasks.show("team", route)
        tasks.readCard("team", route)
        runCurrent()
        fun card() = tasks.current(tokens.current.signIn, "team").cards["WEB-1"]?.item
        assertNotNull(card())

        process.viewModel.start("WEB")
        process.viewModel.updateName("design")
        process.fails(httpError(404))
        process.workspaceApi.projects = { throw IOException("down") }
        // A card thrown away could not be read again.
        api.byKey = { _, _, _ -> throw httpError(404) }
        process.viewModel.submit()
        runCurrent()
        assertEquals(ProjectAccess.GONE, process.sheet?.access)
        assertNotNull("the refusal says nothing of the tasks", card())

        process.workspaceApi.projects = { emptyList() }
        process.conversations.refresh("team")
        assertNull("a list does", card())
        scope.cancel()
    }
}
