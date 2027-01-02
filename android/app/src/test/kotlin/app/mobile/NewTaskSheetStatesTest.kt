package app.mobile

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.tasks.NewTaskController
import app.mobile.tasks.NewTaskFailure
import app.mobile.tasks.NewTaskNotice
import app.mobile.tasks.NewTaskState
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskAttempts
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.ui.feed.SavedTexts
import app.mobile.ui.tasks.NewTaskDrafts
import app.mobile.ui.tasks.NewTaskKey
import app.mobile.ui.tasks.TasksViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** One process of the app: the view model over the real repositories, with two workspaces the user is in. */
class TasksProcess(
    private val scheduler: TestCoroutineScheduler,
    val tokens: MemoryTokenStore = signedInStore(),
    val saved: SavedStateHandle = SavedStateHandle(),
    val currentWorkspace: MemoryCurrentWorkspaceStore = MemoryCurrentWorkspaceStore(),
    val savedTexts: SavedTexts = SavedTexts(),
    val taskApi: FakeTasksApi = FakeTasksApi(),
    clock: Clock = Clock { 0L },
    val conversationDao: FakeConversationDao = FakeConversationDao(),
    val messageDao: FakeMessageDao = FakeMessageDao(conversationDao),
) {
    val workspaceApi = FakeWorkspaceApi()
    val channelsApi = FakeChannelsApi()
    val workspaces = WorkspaceRepository(
        FakeWorkspaceDao(), currentWorkspace, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns,
    )
    private val appScope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
    val tasks = TaskRepository(SessionApi(taskApi), SessionApi(taskApi), tokens.signIns, appScope, attempts = TaskAttempts { scheduler.currentTime })
    val projects = ProjectRepository()
    val conversations = ConversationRepository(
        conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), FakeCurrentUserDao(),
        SessionApi(FakeReadStateApi()), tokens.signIns, projects = projects, tasks = tasks,
    )
    val messagesApi = FakeMessagesApi()
    val messages = MessageRepository(messageDao, SessionApi(messagesApi), SessionApi(workspaceApi), FakeCurrentUserDao(), FakeSendScheduler(), clock, tokens.signIns, plaques = tasks.plaques)
    val realtime = FakeRealtime()
    private val clock = clock
    private val screens = mutableMapOf<TasksViewModel, Job>()
    private val windows = mutableListOf<TasksViewModel>()
    val viewModel = window(saved)

    /** Another window of the app in this process, with its own view model. */
    fun window(saved: SavedStateHandle) = TasksViewModel(workspaces, conversations, projects, tasks, tokens.signIns, realtime, saved, SavedTexts().takeIf { saved !== this.saved } ?: savedTexts, clock, messages).also {
        windows += it
        show(it)
    }

    /** The window is on screen, as each is at first, or the app goes to the background with it. */
    fun show(viewModel: TasksViewModel = this.viewModel) {
        screens[viewModel] = appScope.launch(UnconfinedTestDispatcher(scheduler)) { viewModel.newTask.collect {} }
    }

    fun hide() = screens.remove(viewModel)?.cancel()

    val sheet get() = viewModel.newTask.value
    val signIn get() = tokens.current.signIn

    suspend fun signedInto(vararg slugs: String) {
        workspaceApi.list = { slugs.map { workspace(it) } }
        workspaces.refresh()
    }

    suspend fun loadProjects(slug: String, vararg keys: String) {
        workspaceApi.projects = { keys.map { project(it) } }
        conversations.refresh(slug)
    }

    /** What the system would hand to the next process now. */
    fun savedNow() = SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) })

    fun savedText() = saved.get<String>(NewTaskDrafts.SAVED).orEmpty()

    /** The shell shows the task it was asked to open, and the word of a made one; false when there is none to open. */
    fun shell(viewModel: TasksViewModel = this.viewModel): Boolean {
        if (viewModel.madeTask.value != null) viewModel.madeTaskShown()
        return viewModel.openedTask.value?.let(viewModel::takeOpenedTask) == true
    }

    /** Nothing of this process runs any more. */
    fun end() {
        windows.forEach { it.viewModelScope.cancel() }
        appScope.cancel()
    }

    /** The process ended; the account, the chosen workspace and the saved state are still on the device. */
    fun reborn() = TasksProcess(scheduler, tokens, savedNow(), currentWorkspace, conversationDao = conversationDao, messageDao = messageDao)
}

private object NewTaskProbe {
    /** Title and description of each saved text, in characters. */
    fun lengths(json: String): List<Int> = TEXT.findAll(json).map { it.groupValues[1].length + it.groupValues[2].length }.toList()

    private val TEXT = Regex(""""title":"([^"]*)","details":"([^"]*)"""")
}

/** The table of the "New task" sheet (UL-635): its states against every event that reaches it. */
@OptIn(ExperimentalCoroutinesApi::class)
class NewTaskSheetStatesTest {
    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun TestScope.process(vararg projects: String = arrayOf("WEB", "CORE")): TasksProcess {
        val process = TasksProcess(testScheduler)
        process.signedInto("team", "other")
        process.currentWorkspace.set("team")
        process.loadProjects("team", *projects)
        process.loadProjects("other", "SHOP")
        advanceUntilIdle()
        return process
    }

    private fun TestScope.typed(process: TasksProcess, project: String = "WEB", title: String = "typed") {
        process.viewModel.pickProject(project)
        advanceUntilIdle()
        process.viewModel.startNewTask()
        process.viewModel.updateNewTaskTitle(title)
        runCurrent()
        assertEquals(title, process.sheet?.title)
    }

    private fun TestScope.to(process: TasksProcess, slug: String) {
        process.currentWorkspace.set(slug)
        advanceUntilIdle()
    }

    private suspend fun TestScope.reborn(process: TasksProcess, vararg projects: String = arrayOf("WEB", "CORE")): TasksProcess {
        val next = process.reborn()
        next.signedInto("team", "other")
        next.loadProjects("team", *projects)
        next.loadProjects("other", "SHOP")
        advanceUntilIdle()
        return next
    }

    private fun assertDoubt(process: TasksProcess) {
        val sheet = checkNotNull(process.sheet)
        assertTrue("$sheet", sheet.hasDoubt || sheet.mayExist)
        if (!sheet.mayExist && !sheet.isCreating) assertTrue("$sheet", sheet.notice == NewTaskNotice.MayExist || sheet.notice == NewTaskNotice.EarlierMayExist)
    }

    // The place

    @Test
    fun backFromAWorkspaceWhoseProjectsAreNotHereTheListIsReadAgain() = runTest {
        val process = TasksProcess(testScheduler)
        process.taskApi.list = { _, _ -> listOf(task()) }
        process.signedInto("team", "other")
        process.currentWorkspace.set("team")
        process.loadProjects("team", "WEB")
        advanceUntilIdle()
        assertEquals(1, process.viewModel.ui.value.tasks.lists["WEB"]?.items?.size)

        to(process, "other")
        to(process, "team")

        assertEquals(1, process.viewModel.ui.value.tasks.lists["WEB"]?.items?.size)
    }

    /** However the steps of a quick switch there and back fall between those of the view model. */
    @Test
    fun aQuickSwitchThereAndBackAlwaysReadsTheList() {
        for (steps in 0..12) {
            Dispatchers.resetMain()
            val scheduler = TestCoroutineScheduler()
            Dispatchers.setMain(StandardTestDispatcher(scheduler))
            runTest(scheduler) {
                val process = TasksProcess(testScheduler)
                process.taskApi.list = { _, _ -> listOf(task()) }
                process.signedInto("team", "other")
                process.currentWorkspace.set("team")
                process.loadProjects("team", "WEB")
                advanceUntilIdle()
                process.currentWorkspace.set("other")
                repeat(steps) { yield() }
                process.currentWorkspace.set("team")
                advanceUntilIdle()
                assertEquals("after $steps steps", 1, process.viewModel.ui.value.tasks.lists["WEB"]?.items?.size)
                assertTrue(process.tasks.isLive(process.signIn, "team"))
            }
        }
    }

    @Test
    fun nothingOfTheOldWorkspaceIsShownOrOpenedInTheNewOne() = runTest {
        val process = process()
        process.taskApi.list = { _, _ -> listOf(task()) }
        val wrong = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            process.viewModel.placeKey.collect { place ->
                if (place?.contains("/other/") != true) return@collect
                // The first moment of the new place: a press must not take the project of the old one.
                process.viewModel.startNewTask()
                process.sheet?.let { wrong += "sheet" }
            }
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            process.viewModel.ui.collect { ui ->
                val here = process.viewModel.placeKey.value?.contains("/other/") == true
                if (here && ui.projects.orEmpty().any { it.key == "SHOP" } && ui.tasks.lists.keys.any { it != "SHOP" }) wrong += "tasks"
                if (here && ui.projects.orEmpty().any { it.key == "SHOP" } && ui.projects.orEmpty().any { it.key == "WEB" }) wrong += "projects"
            }
        }
        to(process, "other")
        assertEquals(emptyList<String>(), wrong)
        assertEquals(listOf("SHOP"), process.viewModel.ui.value.projects?.map { it.key })
        assertFalse(process.taskApi.listCalls.any { (slug, key) -> slug == "other" && key != "SHOP" })
    }

    // Open

    @Test
    fun aDismissWipesTheText() = runTest {
        val process = process()
        typed(process)
        assertTrue(process.savedText().contains("typed"))

        process.viewModel.dismissNewTask()
        advanceUntilIdle()

        assertNull(process.sheet)
        assertEquals("", process.savedText())
        process.viewModel.startNewTask()
        assertEquals("", process.sheet?.title)
    }

    @Test
    fun aSignOutWipesTheTextOfEveryWorkspace() = runTest {
        val process = process()
        typed(process, title = "private in team")
        to(process, "other")
        typed(process, "SHOP", "private in other")
        assertTrue(process.savedText().contains("private in team"))

        process.tokens.save(null)
        advanceUntilIdle()

        assertNull(process.sheet)
        assertEquals("", process.savedText())
    }

    @Test
    fun anotherAccountStartsWithAnEmptySheet() = runTest {
        val process = process()
        typed(process)
        to(process, "other")

        process.tokens.save(Tokens("other-access", "other-refresh"))
        advanceUntilIdle()
        assertEquals("", process.savedText())
        process.tasks.onSignOut()
        process.signedInto("team", "other")
        to(process, "team")
        process.loadProjects("team", "WEB")
        advanceUntilIdle()

        process.viewModel.startNewTask()
        assertEquals("", process.sheet?.title)
    }

    @Test
    fun whatAnotherSignInSavedIsWipedAtTheStart() = runTest {
        val process = process()
        typed(process)
        process.tokens.save(Tokens("other-access", "other-refresh"))
        val before = process.savedNow()
        before[NewTaskDrafts.SAVED] = """[{"owner":"former","slug":"team","projectKey":"WEB","title":"private","details":"","mayExist":false,"open":true,"cut":false}]"""

        val next = TasksProcess(testScheduler, process.tokens, before)
        assertEquals("", next.savedText())
        next.signedInto("team")
        next.loadProjects("team", "WEB")
        advanceUntilIdle()
        assertNull(next.sheet)
    }

    @Test
    fun aSheetComesBackOnlyToTheSignInThatOpenedIt() {
        val drafts = NewTaskDrafts(SavedStateHandle(), SavedTexts())
        val key = NewTaskKey("one", "team", "WEB")
        drafts.put(key, NewTaskState(title = "private"), open = true)
        assertNull(drafts.openIn("two", "team"))
        assertEquals(key, drafts.openIn("one", "team"))
    }

    /** A text that is in a task by the word of the server takes no room from those that are in none. */
    @Test
    fun aMadeTextIsTheFirstToGo() {
        val drafts = NewTaskDrafts(SavedStateHandle(), SavedTexts())
        fun key(number: Int) = NewTaskKey("one", "team", "P$number")
        repeat(NewTaskDrafts.MAX_DRAFTS) { drafts.put(key(it), NewTaskState("text $it"), open = false) }
        drafts.made(key(5), NewTaskState("text 5"))
        drafts.put(key(10), NewTaskState("text 10"), open = true)
        assertEquals((0..10) - 5, (0..10).filter { drafts.find(key(it)) != null })
        drafts.put(key(11), NewTaskState("text 11"), open = true)
        assertEquals("then the oldest", (1..11) - 5, (0..11).filter { drafts.find(key(it)) != null })
    }

    @Test
    fun savedStateThatCannotBeReadIsAnEmptyOne() = runTest {
        val next = TasksProcess(testScheduler, saved = SavedStateHandle(mapOf(NewTaskDrafts.SAVED to "{broken")))
        next.signedInto("team")
        next.loadProjects("team", "WEB")
        advanceUntilIdle()
        next.viewModel.startNewTask()
        assertEquals("", next.sheet?.title)
    }

    @Test
    fun aSheetOpenedAndClosedElsewhereLeavesTheTextOfThisWorkspace() = runTest {
        val process = process()
        typed(process, title = "typed in team")
        to(process, "other")
        assertNull(process.sheet)
        process.viewModel.startNewTask()
        assertEquals("", process.sheet?.title)
        process.viewModel.dismissNewTask()
        to(process, "team")

        assertNull(process.sheet)
        process.viewModel.startNewTask()
        assertEquals("typed in team", process.sheet?.title)
    }

    @Test
    fun everyProjectKeepsItsOwnText() = runTest {
        val process = process()
        typed(process, "WEB", "for web")
        to(process, "other")
        to(process, "team")
        typed(process, "CORE", "for core")
        to(process, "other")
        to(process, "team")

        val next = reborn(process)
        assertNull(next.sheet)
        next.viewModel.startNewTask()
        assertEquals("for web", next.sheet?.title)
        to(next, "other")
        to(next, "team")
        next.viewModel.pickProject("CORE")
        advanceUntilIdle()
        next.viewModel.startNewTask()
        assertEquals("for core", next.sheet?.title)
    }

    @Test
    fun theTextChangedLongestAgoGoesWhenThereAreTooMany() = runTest {
        val keys = (0..NewTaskDrafts.MAX_DRAFTS).map { "P$it" }
        val process = process(*keys.toTypedArray())
        keys.forEach { key ->
            typed(process, key, "text of $key.")
            to(process, "other")
            to(process, "team")
        }

        assertFalse(process.savedText().contains("text of P0."))
        keys.drop(1).forEach { assertTrue(it, process.savedText().contains("text of $it.")) }
    }

    @Test
    fun aSecondPressOnNewTaskKeepsTheSheet() = runTest {
        val process = process()
        typed(process)
        process.viewModel.startNewTask()
        assertEquals("typed", process.sheet?.title)
    }

    // After the process ended

    @Test
    fun aRestoredSheetOfAnotherProjectCanBeSent() = runTest {
        val process = process()
        typed(process, "CORE")

        val next = reborn(process)
        assertEquals("typed", next.sheet?.title)
        assertEquals("CORE", next.viewModel.ui.value.selectedProject)
        assertTrue(next.taskApi.listCalls.contains("team" to "CORE"))
        assertEquals(0, next.taskApi.createCalls.size)
        next.viewModel.submitNewTask()
        advanceUntilIdle()

        assertEquals(listOf("CORE"), next.taskApi.createCalls.map { it.second })
        assertNull(next.sheet)
        next.shell()
        assertEquals("", next.savedText())
    }

    @Test
    fun aRestoredSheetWaitsForItsListInsteadOfRefusing() = runTest {
        val process = process()
        typed(process, "CORE")
        val next = process.reborn()
        val list = CompletableDeferred<Unit>()
        next.taskApi.list = { _, _ -> list.await(); emptyList() }
        next.signedInto("team", "other")
        runCurrent()
        assertEquals("typed", next.sheet?.title)

        // The project list is not here either: the press asks for the tasks itself.
        next.viewModel.submitNewTask()
        runCurrent()
        assertEquals(true, next.sheet?.waiting)
        assertNull(next.sheet?.failure)
        assertEquals(0, next.taskApi.createCalls.size)
        // Pressed again meanwhile, and changed: one request, with the text of the moment it is sent.
        next.viewModel.submitNewTask()
        next.viewModel.updateNewTaskTitle("typed on")
        list.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("typed on"), next.taskApi.createCalls.map { it.third.title })
        assertNull(next.sheet)
    }

    /** The form stays open for typing while the press waits. */
    @Test
    fun aTitleTakenAwayWhileTheListIsWaitedForSendsNothing() = runTest {
        val process = process()
        typed(process, "CORE")
        val next = process.reborn()
        val list = CompletableDeferred<Unit>()
        next.taskApi.list = { _, _ -> list.await(); emptyList() }
        next.signedInto("team", "other")
        next.viewModel.submitNewTask()
        runCurrent()
        next.viewModel.updateNewTaskTitle(" ")
        list.complete(Unit)
        advanceUntilIdle()

        assertEquals(0, next.taskApi.createCalls.size)
        assertEquals(NewTaskFailure.TITLE_REQUIRED, next.sheet?.failure)
    }

    @Test
    fun whileTheListIsWaitedForNothingIsSentOnceTheSheetIsGone() = runTest {
        for (leave in listOf("dismiss", "switch", "end")) {
            val process = process()
            typed(process, "CORE")
            val next = process.reborn()
            val list = CompletableDeferred<Unit>()
            next.taskApi.list = { _, _ -> list.await(); emptyList() }
            next.signedInto("team", "other")
            next.viewModel.submitNewTask()
            runCurrent()
            assertEquals(true, next.sheet?.waiting)
            // Nothing was sent, so nothing may have been made.
            val last = next.reborn()
            when (leave) {
                "dismiss" -> next.viewModel.dismissNewTask()
                "switch" -> next.currentWorkspace.set("other")
            }
            list.complete(Unit)
            if (leave != "end") {
                advanceUntilIdle()
                assertEquals(leave, 0, next.taskApi.createCalls.size)
            }
            if (leave == "dismiss") assertEquals("", next.savedText())
            next.currentWorkspace.set("team")
            last.signedInto("team", "other")
            runCurrent()
            assertEquals("typed", last.sheet?.title)
            assertEquals(false, last.sheet?.mayExist)
            assertEquals(false, last.sheet?.waiting)
            assertEquals(0, last.taskApi.createCalls.size)
        }
    }

    @Test
    fun aListThatCannotBeReadIsToldAndThePressCanBeRepeated() = runTest {
        val failures = listOf(
            UnknownHostException() to NewTaskFailure.OFFLINE,
            IOException("reset") to NewTaskFailure.REFUSED,
            httpError(403) to NewTaskFailure.FORBIDDEN,
            httpError(404) to NewTaskFailure.PROJECT_GONE,
        )
        for ((error, told) in failures) {
            val process = process()
            typed(process, "CORE")
            val next = process.reborn()
            next.taskApi.list = { _, _ -> throw error }
            next.signedInto("team", "other")
            next.viewModel.submitNewTask()
            advanceUntilIdle()
            assertEquals(told, next.sheet?.failure)
            assertEquals("typed", next.sheet?.title)
            assertEquals(false, next.sheet?.waiting)
            assertEquals(false, next.sheet?.mayExist)
            assertEquals(0, next.taskApi.createCalls.size)

            next.taskApi.list = { _, _ -> emptyList() }
            next.viewModel.submitNewTask()
            advanceUntilIdle()
            assertEquals(1, next.taskApi.createCalls.size)
        }
    }

    @Test
    fun aListThatNeverAnswersFreesThePress() = runTest {
        val process = process()
        typed(process, "CORE")
        val next = process.reborn()
        next.taskApi.list = { _, _ -> awaitCancellation() }
        next.signedInto("team", "other")
        next.viewModel.submitNewTask()
        advanceUntilIdle()
        assertEquals(false, next.sheet?.waiting)
        assertEquals(NewTaskFailure.REFUSED, next.sheet?.failure)
        assertEquals(0, next.taskApi.createCalls.size)
    }

    @Test
    fun theSheetOfOneWorkspaceIsNotRestoredInAnother() = runTest {
        val process = process()
        typed(process)
        val next = process.reborn()
        next.currentWorkspace.set("other")
        next.signedInto("team", "other")
        next.loadProjects("team", "WEB")
        next.loadProjects("other", "SHOP")
        advanceUntilIdle()
        assertNull(next.sheet)

        to(next, "team")
        assertEquals("typed", next.sheet?.title)
    }

    @Test
    fun aRestoredSheetStillSaysThatTheTaskMayExist() = runTest {
        val process = process()
        process.taskApi.create = { _, _, _ -> throw IOException("timeout") }
        typed(process)
        process.viewModel.submitNewTask()
        advanceUntilIdle()
        assertDoubt(process)

        val next = reborn(process)
        assertDoubt(next)
        assertEquals("typed", next.sheet?.title)
        // Also twice, and after an edit.
        next.viewModel.updateNewTaskDetails("more")
        runCurrent()
        assertDoubt(next)
        assertDoubt(reborn(next))
        assertEquals(0, next.taskApi.createCalls.size)
    }

    @Test
    fun aProcessThatEndsWhileTheRequestIsOutLeavesTheDoubt() = runTest {
        val process = process()
        process.taskApi.create = { _, _, _ -> awaitCancellation() }
        typed(process)
        process.viewModel.submitNewTask()
        runCurrent()
        assertEquals(true, process.sheet?.submitting)

        val next = reborn(process)
        assertDoubt(next)
        assertEquals(false, next.sheet?.submitting)
        assertEquals(0, next.taskApi.createCalls.size)
    }

    // A request is out, or its answer was not clear

    @Test
    fun aWorkspaceSwitchDoesNotForgetThatTheTaskMayExist() = runTest {
        for (answered in listOf(true, false)) {
            val process = process()
            process.taskApi.create = { _, _, _ -> if (answered) throw IOException("timeout") else awaitCancellation() }
            typed(process)
            process.viewModel.submitNewTask()
            if (answered) advanceUntilIdle() else runCurrent()
            process.currentWorkspace.set("other")
            runCurrent()
            process.currentWorkspace.set("team")
            runCurrent()
            assertNull(process.sheet)
            process.viewModel.startNewTask()
            assertEquals("typed", process.sheet?.title)
            assertDoubt(process)
        }
    }

    @Test
    fun aLaterRefusalDoesNotTakeTheDoubtBack() = runTest {
        for (error in listOf(httpError(403), httpError(422), UnknownHostException())) {
            val process = process()
            process.taskApi.create = { _, _, _ -> throw IOException("timeout") }
            typed(process)
            process.viewModel.submitNewTask()
            advanceUntilIdle()
            val answer = CompletableDeferred<Unit>()
            process.taskApi.create = { _, _, _ -> answer.await(); throw error }
            process.viewModel.submitNewTask()
            runCurrent()
            assertEquals(true, process.sheet?.submitting)
            assertDoubt(process)
            answer.complete(Unit)
            advanceUntilIdle()
            assertNotNull(process.sheet?.failure)
            assertDoubt(process)
            assertDoubt(reborn(process))
        }
    }

    @Test
    fun aRefusalAloneLeavesNoDoubt() = runTest {
        val process = process()
        process.taskApi.create = { _, _, _ -> throw httpError(403) }
        typed(process)
        process.viewModel.submitNewTask()
        advanceUntilIdle()
        assertEquals(NewTaskFailure.FORBIDDEN, process.sheet?.failure)
        val next = reborn(process)
        assertEquals("typed", next.sheet?.title)
        assertNull(next.sheet?.failure)
        assertEquals(false, next.sheet?.mayExist)
    }

    /** A gesture that began before the press may still end the sheet. */
    @Test
    fun aSheetDismissedWhileItsRequestIsOutKeepsTheTextAndTheDoubt() = runTest {
        for (outcome in listOf("made", "refused", "unclear", "typed on")) {
            val process = process()
            val answer = CompletableDeferred<Unit>()
            process.taskApi.create = { _, key, request ->
                answer.await()
                when (outcome) {
                    "refused" -> throw httpError(403)
                    "unclear" -> throw IOException("reset")
                }
                task(project = key, number = 9, title = request.title, description = request.description.orEmpty())
            }
            typed(process)
            process.viewModel.submitNewTask()
            runCurrent()
            if (outcome == "typed on") process.viewModel.updateNewTaskTitle("typed on")
            process.viewModel.dismissNewTask()
            assertNull(process.sheet)
            assertTrue(outcome, process.savedText().contains(""""mayExist":true"""))
            answer.complete(Unit)
            advanceUntilIdle()

            assertNull(outcome, process.sheet)
            assertNull("a closed sheet opens nothing", process.viewModel.openedTask.value)
            process.viewModel.startNewTask()
            // Nobody was told of the answer, whatever it was: the next press asks again.
            assertEquals(outcome, if (outcome == "typed on") "typed on" else "typed", process.sheet?.title)
            assertDoubt(process)
            assertEquals(1, process.taskApi.createCalls.size)
        }
    }

    @Test
    fun aLateAnswerOfTheFirstSheetLeavesTheSecondAlone() = runTest {
        val process = process()
        val answer = CompletableDeferred<Unit>()
        process.taskApi.create = { _, key, request -> answer.await(); task(project = key, number = 9, title = request.title, description = "") }
        typed(process)
        process.viewModel.submitNewTask()
        runCurrent()
        process.viewModel.dismissNewTask()
        process.viewModel.startNewTask()
        assertDoubt(process)
        process.viewModel.updateNewTaskTitle("another")
        answer.complete(Unit)
        advanceUntilIdle()

        assertEquals("another", process.sheet?.title)
        assertTrue(process.savedText().contains("another"))
        assertNull(process.viewModel.openedTask.value)
    }

    @Test
    fun aTaskMadeAfterTheWorkspaceWasLeftIsWarnedAbout() = runTest {
        val process = process()
        val answer = CompletableDeferred<Unit>()
        process.taskApi.create = { _, key, request -> answer.await(); task(project = key, number = 9, title = request.title, description = "") }
        typed(process)
        process.viewModel.submitNewTask()
        runCurrent()
        to(process, "other")
        answer.complete(Unit)
        advanceUntilIdle()
        assertNull(process.sheet)
        assertNull(process.viewModel.openedTask.value)
        to(process, "team")
        process.viewModel.startNewTask()
        assertEquals("typed", process.sheet?.title)
        assertDoubt(process)
    }

    /** The same sign-in and workspace, but another visit: what the first one asked for is not put into the second. */
    @Test
    fun aTaskMadeInAnEarlierVisitIsNotPutIntoTheNext() = runTest {
        val process = process()
        val answer = CompletableDeferred<Unit>()
        process.taskApi.create = { _, key, request -> answer.await(); task(project = key, number = 9, title = request.title, description = "") }
        typed(process)
        process.viewModel.submitNewTask()
        runCurrent()
        // No time passes: the request is still waited for.
        process.currentWorkspace.set("other")
        runCurrent()
        process.currentWorkspace.set("team")
        runCurrent()
        val reads = process.taskApi.listCalls.size
        assertEquals(0, process.viewModel.ui.value.tasks.lists["WEB"]?.items?.size)
        answer.complete(Unit)
        advanceUntilIdle()

        assertNull(process.viewModel.ui.value.tasks.cards["WEB-9"])
        assertEquals(0, process.viewModel.ui.value.tasks.lists["WEB"]?.items?.size)
        assertEquals(reads, process.taskApi.listCalls.size)
        process.viewModel.startNewTask()
        assertEquals("typed", process.sheet?.title)
        assertDoubt(process)
    }

    /** Nothing in the list says which request made a task: one that looks the same may be from the user's other device. */
    @Test
    fun aTaskThatLooksTheSameDoesNotEndTheSheet() = runTest {
        for (found in listOf(1, 2)) {
            val process = process()
            process.taskApi.create = { _, _, _ -> throw IOException("timeout") }
            typed(process)
            process.taskApi.list = { _, _ -> (7 until 7 + found).map { task(number = it, title = "typed", description = "") } }
            process.viewModel.submitNewTask()
            advanceUntilIdle()

            assertEquals("typed", process.sheet?.title)
            assertDoubt(process)
            assertNull(process.viewModel.openedTask.value)
            assertTrue(process.savedText().contains("typed"))
        }
    }

    @Test
    fun aSignOutWhileTheRequestIsOutLeavesNothing() = runTest {
        for (parked in listOf(false, true)) {
            val process = process()
            val answer = CompletableDeferred<Unit>()
            process.taskApi.create = { _, _, _ -> answer.await(); throw IOException("reset") }
            typed(process, title = "private")
            process.viewModel.submitNewTask()
            runCurrent()
            if (parked) to(process, "other")
            process.tokens.save(null)
            answer.complete(Unit)
            advanceUntilIdle()
            assertNull(process.sheet)
            assertEquals("", process.savedText())
        }
    }

    // The project of the sheet

    @Test
    fun aProjectLostUnderTheSheetKeepsTheTextAndSendsNothing() = runTest {
        val process = process()
        typed(process)
        process.taskApi.list = { _, _ -> throw httpError(403) }
        process.tasks.projectRemoved("team", "WEB")
        advanceUntilIdle()
        assertEquals("typed", process.sheet?.title)
        process.viewModel.submitNewTask()
        advanceUntilIdle()
        assertEquals(NewTaskFailure.FORBIDDEN, process.sheet?.failure)
        assertEquals(0, process.taskApi.createCalls.size)

        // Back in the project the same press works: it reads the list first.
        process.taskApi.list = { _, _ -> emptyList() }
        process.viewModel.submitNewTask()
        advanceUntilIdle()
        assertEquals(1, process.taskApi.createCalls.size)
        assertNull(process.sheet)
    }

    /** The answer waits for the write lock behind a project list that no longer has the project. */
    @Test
    fun aTaskWhoseProjectIsLostBeforeItIsStoredIsNotShownAndTheSheetStays() = runTest {
        val process = process()
        val answer = CompletableDeferred<Unit>()
        process.taskApi.create = { _, key, request -> answer.await(); task(project = key, number = 9, title = request.title, description = "") }
        typed(process)
        process.viewModel.submitNewTask()
        runCurrent()
        val storing = CompletableDeferred<Unit>()
        // Not in the scope of the test: a check that fails before the release would wait for it for ever.
        backgroundScope.launch { process.tokens.signIns.bound { write { storing.await(); process.tasks.projectRemoved("team", "WEB") } } }
        runCurrent()
        answer.complete(Unit)
        runCurrent()
        process.taskApi.list = { _, _ -> throw httpError(403) }
        storing.complete(Unit)
        advanceUntilIdle()

        assertNull(process.tasks.current(process.signIn, "team").item(TaskRoute("WEB", "WEB-9")))
        assertNull(process.viewModel.openedTask.value)
        assertEquals("typed", process.sheet?.title)
        assertDoubt(process)
    }

    @Test
    fun aReloadedListLeavesTheOpenSheetAlone() = runTest {
        val process = process()
        typed(process)
        process.taskApi.list = { _, _ -> listOf(task()) }
        process.viewModel.refresh()
        advanceUntilIdle()
        assertEquals("typed", process.sheet?.title)
        assertNull(process.sheet?.failure)
    }

    // The size of what is saved

    @Test
    fun aTextTooLongToBeSavedIsToldAndItsBeginningKept() = runTest {
        val process = process()
        typed(process)
        assertEquals(true, process.sheet?.keptInFull)
        // Ends the beginning in the middle of an emoji, which must not be torn.
        val huge = "a".repeat(NewTaskDrafts.DETAILS_BEGINNING - 1) + "\uD83D\uDE00" + "b".repeat(500_000)
        process.viewModel.updateNewTaskDetails(huge)
        runCurrent()

        assertEquals(huge, process.sheet?.details)
        assertEquals(false, process.sheet?.keptInFull)
        assertTrue(process.savedText().length < 3_000)
        // In this process nothing is lost, also over a workspace switch.
        to(process, "other")
        to(process, "team")
        process.viewModel.startNewTask()
        assertEquals(huge, process.sheet?.details)

        val next = reborn(process)
        assertEquals("typed", next.sheet?.title)
        assertEquals("a".repeat(NewTaskDrafts.DETAILS_BEGINNING - 1), next.sheet?.details)
        assertEquals(true, next.sheet?.cut)
        assertEquals(true, next.sheet?.keptInFull)
        assertEquals(true, reborn(next).sheet?.cut)

        next.viewModel.updateNewTaskDetails("short")
        runCurrent()
        assertEquals(false, next.sheet?.cut)
    }

    @Test
    fun theDoubtIsSavedAlsoWithATextTooLong() = runTest {
        val process = process()
        process.taskApi.create = { _, _, _ -> throw IOException("timeout") }
        typed(process)
        process.viewModel.submitNewTask()
        advanceUntilIdle()
        process.viewModel.updateNewTaskDetails("x".repeat(NewTaskDrafts.MAX_LENGTH))
        runCurrent()
        // Also where the app has room for more: one text does not take it from the unsent messages.
        assertEquals(false, process.sheet?.keptInFull)
        assertDoubt(reborn(process))
    }

    @Test
    fun allTextsTogetherShareTheRoomOfTheUnsentMessages() = runTest {
        val keys = (0 until NewTaskDrafts.MAX_DRAFTS).map { "P$it" }
        val process = process(*keys.toTypedArray())
        // A message being written took most of the room that the app has for unsent texts.
        process.savedTexts.put("composer", "text", SavedTexts.MAX_LENGTH - 15_000) {}
        keys.forEach { key ->
            typed(process, key, "text of $key.")
            process.viewModel.updateNewTaskDetails("x".repeat(9_000))
            runCurrent()
            assertEquals(true, process.sheet?.keptInFull)
            to(process, "other")
            to(process, "team")
        }
        assertTrue("${process.savedText().length}", process.savedText().length < 60_000)
        keys.forEach { assertTrue(it, process.savedText().contains("text of $it.")) }
    }

    @Test
    fun parkedTextsPushNoMessageOutOfTheSavedState() = runTest {
        val keys = (0 until NewTaskDrafts.MAX_DRAFTS).map { "P$it" }
        val process = process(*keys.toTypedArray())
        var messageFits = true
        process.savedTexts.put("composer", "message", SavedTexts.MAX_LENGTH - NewTaskDrafts.MAX_TOTAL) { messageFits = it }
        keys.forEach { key ->
            typed(process, key, "text of $key.")
            process.viewModel.updateNewTaskDetails("x".repeat(9_000))
            runCurrent()
            assertEquals(true, process.sheet?.keptInFull)
            assertTrue(key, messageFits)
            to(process, "other")
            to(process, "team")
        }
        assertEquals("the one changed last is saved in full, the others by their beginning", 1, "x".repeat(9_000).toRegex().findAll(process.savedText()).count())

        // One of them goes: the next one has room again.
        process.viewModel.startNewTask()
        process.viewModel.dismissNewTask()
        runCurrent()
        assertEquals(1, "x".repeat(9_000).toRegex().findAll(process.savedText()).count())
        assertTrue(messageFits)
    }

    @Test
    fun aViewModelThatIsGoneGivesItsRoomBackAndSavesNoMore() {
        val saved = SavedStateHandle()
        val room = SavedTexts()
        var fits = true
        room.put("composer", "message", SavedTexts.MAX_LENGTH) { fits = it }
        val drafts = NewTaskDrafts(saved, room)
        val key = NewTaskKey("owner", "team", "WEB")
        drafts.put(key, NewTaskState(title = "typed", details = "x".repeat(9_000)), open = true)
        assertFalse(fits)
        val before = saved.get<String>(NewTaskDrafts.SAVED)

        drafts.release()
        assertTrue(fits)
        assertTrue(drafts.put(key, NewTaskState(title = "later", details = "x".repeat(9_000)), open = true))
        assertTrue("it takes no room any more", fits)
        drafts.remove(key)
        assertEquals("what is saved stays for the next process", before, saved.get<String>(NewTaskDrafts.SAVED))
        assertTrue(fits)
    }

    @Test
    fun aTextOpenedAgainIsNoNewerThanTheOthers() = runTest {
        val keys = (0..NewTaskDrafts.MAX_DRAFTS).map { "P$it" }
        val process = process(*keys.toTypedArray())
        keys.dropLast(1).forEach { key ->
            typed(process, key, "text of $key.")
            to(process, "other")
            to(process, "team")
        }
        // Looked at, not changed.
        process.viewModel.pickProject("P0")
        advanceUntilIdle()
        process.viewModel.startNewTask()
        runCurrent()
        to(process, "other")
        to(process, "team")
        typed(process, keys.last(), "text of ${keys.last()}.")

        assertFalse(process.savedText().contains("text of P0."))
        keys.drop(1).forEach { assertTrue(it, process.savedText().contains("text of $it.")) }
    }

    /** What is saved of a text without room is saved too, and counts. */
    @Test
    fun whatIsSavedNeverTakesMoreThanItsShare() {
        val saved = SavedStateHandle()
        val room = SavedTexts()
        val drafts = NewTaskDrafts(saved, room)
        val beginning = NewTaskDrafts.TITLE_BEGINNING + NewTaskDrafts.DETAILS_BEGINNING
        val full = NewTaskDrafts.MAX_LENGTH - NewTaskDrafts.TITLE_BEGINNING
        var message = true
        room.put("composer", "message", SavedTexts.MAX_LENGTH - NewTaskDrafts.MAX_TOTAL) { message = it }
        fun texts() = NewTaskProbe.lengths(saved.get<String>(NewTaskDrafts.SAVED).orEmpty())
        repeat(NewTaskDrafts.MAX_DRAFTS) { index ->
            drafts.put(NewTaskKey("owner", "team", "P$index"), NewTaskState("t".repeat(NewTaskDrafts.TITLE_BEGINNING), "$index".repeat(full)), open = false)
            assertTrue("${index + 1} texts: ${texts()}", texts().sum() <= NewTaskDrafts.MAX_TOTAL)
            assertEquals("each has its beginning", index + 1, texts().count { it >= beginning })
            assertTrue(message)
        }
        // A message takes what is left of the whole room, not the part of the beginnings.
        var fits = true
        room.put("other", "message", SavedTexts.MAX_LENGTH - texts().size * beginning + 1) { fits = it }
        assertFalse(fits)
    }

    /** All of it is saved, so nothing was cut. */
    @Test
    fun aShortTextWithoutRoomIsNotSaidToBeCut() = runTest {
        val process = process()
        typed(process)
        process.viewModel.updateNewTaskDetails("d".repeat(900))
        process.savedTexts.put("composer", "text", SavedTexts.MAX_LENGTH - 500) {}
        runCurrent()
        assertEquals(true, process.sheet?.keptInFull)
        val next = reborn(process)
        assertEquals("d".repeat(900), next.sheet?.details)
        assertEquals(false, next.sheet?.cut)
    }

    @Test
    fun aLongTextWithoutRoomIsSavedByItsBeginningUntilThereIsRoom() {
        val saved = SavedStateHandle()
        val room = SavedTexts()
        val drafts = NewTaskDrafts(saved, room)
        val details = "d".repeat(5_000)
        fun whole() = saved.get<String>(NewTaskDrafts.SAVED).orEmpty().contains(details)
        assertTrue(drafts.put(NewTaskKey("owner", "team", "WEB"), NewTaskState("typed", details), open = true))
        assertTrue(whole())
        // A newer message takes the room, and gives it back when it is sent.
        room.put("composer", "message", SavedTexts.MAX_LENGTH - 2_000) {}
        assertFalse(whole())
        assertTrue(saved.get<String>(NewTaskDrafts.SAVED).orEmpty().contains("d".repeat(NewTaskDrafts.DETAILS_BEGINNING)))
        room.remove("composer")
        assertTrue(whole())
    }

    @Test
    fun aTextThatGrewTooLongGivesItsRoomBack() {
        val saved = SavedStateHandle()
        val drafts = NewTaskDrafts(saved, SavedTexts())
        fun put(project: String, length: Int) = drafts.put(NewTaskKey("owner", "team", project), NewTaskState(project, project.take(1).repeat(length)), open = false)
        assertTrue(put("A", 9_900))
        assertTrue(put("B", 9_900))
        assertTrue(put("C", 9_900))
        val whole = { project: String -> saved.get<String>(NewTaskDrafts.SAVED).orEmpty().contains(project.repeat(9_900)) }
        assertFalse(whole("B"))
        assertFalse(put("C", 10_001))
        assertTrue(whole("B"))
    }

    // The project list

    @Test
    fun aFailureOfAnOlderReadDoesNotCoverANewerSuccess() = runTest {
        val process = process()
        val older = CompletableDeferred<Unit>()
        process.workspaceApi.projects = { older.await(); throw IOException("old") }
        val first = launch { runCatching { process.conversations.refresh("team") } }
        runCurrent()
        process.loadProjects("team", "WEB")
        older.complete(Unit)
        first.join()
        advanceUntilIdle()
        assertFalse(process.viewModel.ui.value.projectsFailed)
        assertEquals(listOf("WEB"), process.viewModel.ui.value.projects?.map { it.key })
    }

    @Test
    fun anOlderAnswerDoesNotReplaceANewerOneNorHideItsFailure() = runTest {
        val process = process()
        val older = CompletableDeferred<Unit>()
        process.workspaceApi.projects = { older.await(); listOf(project("OLD")) }
        val first = launch { process.conversations.refresh("team") }
        runCurrent()
        process.loadProjects("team", "WEB")
        process.workspaceApi.projects = { throw IOException("new") }
        assertTrue(runCatching { process.conversations.refresh("team") }.isFailure)
        advanceUntilIdle()
        val reads = process.taskApi.listCalls.size
        older.complete(Unit)
        first.join()
        advanceUntilIdle()
        assertEquals("the older answer does not say that WEB is lost", reads, process.taskApi.listCalls.size)
        assertTrue(process.viewModel.ui.value.projectsFailed)
        assertEquals(listOf("WEB"), process.viewModel.ui.value.projects?.map { it.key })
    }

    @Test
    fun aSuccessTakesTheFailureBack() = runTest {
        val process = process()
        process.workspaceApi.projects = { throw IOException("500") }
        assertTrue(runCatching { process.conversations.refresh("team") }.isFailure)
        runCurrent()
        assertTrue(process.viewModel.ui.value.projectsFailed)
        process.loadProjects("team", "WEB")
        runCurrent()
        assertFalse(process.viewModel.ui.value.projectsFailed)
    }

    @Test
    fun chatsThatCannotBeReadSayNothingAboutTheProjects() = runTest {
        suspend fun fail(): Nothing { yield(); throw IOException("chats") }
        val breaks = listOf<(FakeChannelsApi) -> Unit>(
            { it.channels = { fail() } }, { it.directMessages = { fail() } }, { it.groups = { fail() } },
        )
        for (break_ in breaks) {
            val process = TasksProcess(testScheduler)
            process.signedInto("team")
            break_(process.channelsApi)
            process.workspaceApi.projects = { yield(); yield(); listOf(project("WEB")) }
            assertTrue(runCatching { process.conversations.refresh("team") }.isFailure)
            advanceUntilIdle()
            assertFalse(process.viewModel.ui.value.projectsFailed)
            assertEquals(listOf("WEB"), process.viewModel.ui.value.projects?.map { it.key })
        }
    }

    @Test
    fun aListOfChatsThatHasFailedAlreadySparesTheChannelReads() = runTest {
        val breaks = listOf<(FakeChannelsApi) -> Unit>(
            { it.directMessages = { throw IOException("chats") } }, { it.groups = { throw IOException("chats") } },
        )
        for (break_ in breaks) {
            val process = process()
            val asked = mutableListOf<String>()
            process.channelsApi.channels = { key -> asked += key; emptyList() }
            break_(process.channelsApi)
            process.workspaceApi.projects = { yield(); yield(); listOf(project("WEB")) }
            assertTrue(runCatching { process.conversations.refresh("team") }.isFailure)
            assertEquals(emptyList<String>(), asked)
        }
    }

    @Test
    fun aFailureOfAnotherSignInIsNobodys() = runTest {
        val process = process()
        val former = process.signIn
        val answer = CompletableDeferred<Unit>()
        process.workspaceApi.projects = { answer.await(); throw IOException("old") }
        val read = launch { runCatching { process.conversations.refresh("team") } }
        runCurrent()
        process.tokens.save(Tokens("other-access", "other-refresh"))
        process.projects.onSignOut()
        answer.complete(Unit)
        read.join()
        var failed: Boolean? = null
        for (signIn in listOf(former, process.signIn)) {
            backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { process.projects.observeFailure(signIn, "team").collect { failed = it } }
            assertEquals(false, failed)
        }
    }

    // The controller alone

    @Test
    fun theLimitsAreCheckedBeforeAnythingIsAsked() = runTest {
        val process = process()
        typed(process, title = "x".repeat(NewTaskController.TITLE_MAX + 1))
        val reads = process.taskApi.listCalls.size
        process.viewModel.submitNewTask()
        advanceUntilIdle()
        assertEquals(NewTaskFailure.TITLE_TOO_LONG, process.sheet?.failure)
        assertEquals(0, process.taskApi.createCalls.size)
        assertEquals(reads, process.taskApi.listCalls.size)
        assertNotNull(process.sheet)
    }

    /** A field of a later version, UL-993 for one, takes no text away. */
    @Test
    fun aDraftOfALaterVersionIsRead() {
        val key = NewTaskKey("account-1", "team", "WEB")
        val saved = SavedStateHandle()
        NewTaskDrafts(saved, SavedTexts()).put(key, NewTaskState("typed"), open = true)
        saved[NewTaskDrafts.SAVED] = checkNotNull(saved.get<String>(NewTaskDrafts.SAVED)).replace("{", """{"later":["x"],""")
        assertEquals("typed", NewTaskDrafts(saved, SavedTexts()).find(key)?.title)
    }
}
