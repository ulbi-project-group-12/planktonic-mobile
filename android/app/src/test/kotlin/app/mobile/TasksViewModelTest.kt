package app.mobile

import androidx.lifecycle.SavedStateHandle
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.ui.tasks.NewTaskDrafts
import app.mobile.ui.tasks.TasksViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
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

@OptIn(ExperimentalCoroutinesApi::class)
class TasksViewModelTest {
    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private class Fixture(
        val tokens: MemoryTokenStore,
        val workspaceApi: FakeWorkspaceApi,
        val currentWorkspace: MemoryCurrentWorkspaceStore,
        val workspaces: WorkspaceRepository,
        val conversations: ConversationRepository,
        val projects: ProjectRepository,
        val savedState: SavedStateHandle,
        val taskApi: FakeTasksApi,
        val tasks: TaskRepository,
        val viewModel: TasksViewModel,
    )

    private fun TestScope.fixture(): Fixture {
        val tokens = signedInStore()
        val workspaceDao = FakeWorkspaceDao()
        val currentWorkspace = MemoryCurrentWorkspaceStore()
        val workspaceApi = FakeWorkspaceApi()
        val workspaces = WorkspaceRepository(
            workspaceDao, currentWorkspace, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns,
        )
        val taskApi = FakeTasksApi()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val tasks = TaskRepository(SessionApi(taskApi), SessionApi(taskApi), tokens.signIns, scope)
        val projects = ProjectRepository()
        val channelsApi = FakeChannelsApi()
        val conversations = ConversationRepository(
            FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), FakeCurrentUserDao(),
            SessionApi(FakeReadStateApi()), tokens.signIns, projects = projects, tasks = tasks,
        )
        val savedState = SavedStateHandle()
        val viewModel = TasksViewModel(workspaces, conversations, projects, tasks, tokens.signIns, FakeRealtime(), savedState)
        return Fixture(tokens, workspaceApi, currentWorkspace, workspaces, conversations, projects, savedState, taskApi, tasks, viewModel)
    }

    private suspend fun Fixture.signedInto(vararg slugs: String) {
        workspaceApi.list = { slugs.map { workspace(it) } }
        workspaces.refresh()
    }

    private suspend fun Fixture.loadProjects(slug: String, keys: List<String>) {
        workspaceApi.projects = { keys.map { project(it) } }
        conversations.refresh(slug)
    }

    @Test
    fun aPickedProjectCountsOnlyWhileItIsListed() = runTest {
        val fixture = fixture()
        fixture.signedInto("team", "other")
        fixture.loadProjects("team", listOf("WEB", "CORE"))
        val viewModel = fixture.viewModel
        backgroundScope.launch { viewModel.ui.collect {} }
        advanceUntilIdle()
        assertEquals("WEB", viewModel.ui.value.selectedProject)

        viewModel.pickProject("CORE")
        advanceUntilIdle()
        assertEquals("CORE", viewModel.ui.value.selectedProject)
        assertEquals(1, fixture.taskApi.listCalls.count { it.second == "CORE" })

        // The other workspace falls back to its first project; back in "team" the memory is there again.
        fixture.loadProjects("other", listOf("WEB", "CORE"))
        fixture.currentWorkspace.set("other")
        advanceUntilIdle()
        assertEquals("WEB", viewModel.ui.value.selectedProject)
        fixture.currentWorkspace.set("team")
        advanceUntilIdle()
        assertEquals("CORE", viewModel.ui.value.selectedProject)

        // A later project list without the remembered key removes the memory: the first project counts.
        fixture.loadProjects("team", listOf("WEB"))
        advanceUntilIdle()
        assertEquals("WEB", viewModel.ui.value.selectedProject)
    }

    @Test
    fun openingATaskGoesThroughTheOneRoute() = runTest {
        val fixture = fixture()
        fixture.signedInto("team")
        val viewModel = fixture.viewModel
        viewModel.openTask("web", "web-12")
        assertEquals(TaskRoute("WEB", "WEB-12"), viewModel.openedTask.value)
        assertTrue(viewModel.takeOpenedTask(viewModel.openedTask.value!!))
        assertNull(viewModel.openedTask.value)

        fixture.loadProjects("team", listOf("WEB", "CORE"))
        backgroundScope.launch { viewModel.ui.collect {} }
        advanceUntilIdle()
        viewModel.openTask("core", "core-4")
        advanceUntilIdle()
        assertEquals("CORE", viewModel.ui.value.selectedProject)
    }

    /** The back stack is saved, the choice of the picker is not. */
    @Test
    fun aCardThatCameBackBringsItsProject() = runTest {
        val fixture = fixture()
        fixture.signedInto("team")
        advanceUntilIdle()
        fixture.viewModel.showCard(TaskRoute("CORE", "CORE-4"))
        fixture.loadProjects("team", listOf("WEB", "CORE"))
        advanceUntilIdle()
        assertEquals("CORE", fixture.viewModel.ui.value.selectedProject)

        // A choice made since stays.
        fixture.viewModel.pickProject("WEB")
        fixture.viewModel.showCard(TaskRoute("CORE", "CORE-4"))
        advanceUntilIdle()
        assertEquals("WEB", fixture.viewModel.ui.value.selectedProject)
    }

    /** At a workspace switch the card of the last one can be on screen for a moment. */
    @Test
    fun aCardOfTheLastWorkspacePicksNothingInTheNext() = runTest {
        val fixture = fixture()
        fixture.signedInto("team", "other")
        advanceUntilIdle()
        fixture.currentWorkspace.set("other")
        advanceUntilIdle()
        fixture.viewModel.showCard(TaskRoute("CORE", "CORE-4"))
        fixture.loadProjects("other", listOf("WEB", "CORE"))
        advanceUntilIdle()
        assertEquals("WEB", fixture.viewModel.ui.value.selectedProject)
    }

    @Test
    fun theTimeMovesEachMinuteOnlyWhileAScreenLooks() = runTest {
        var reads = 0
        val start = 40_000L
        val process = TasksProcess(testScheduler, clock = { reads += 1; start + testScheduler.currentTime })
        val seen = mutableListOf<Long>()
        fun look() = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            process.viewModel.now.collect { seen += it.toInstant().toEpochMilli() }
        }
        val list = look()
        val card = look()
        advanceTimeBy(80_001)
        runCurrent()
        assertEquals("on the minute, for both", listOf(40_000L, 40_000L, 60_000L, 60_000L, 120_000L, 120_000L), seen.sorted())

        list.cancel()
        card.cancel()
        runCurrent()
        val before = reads
        advanceTimeBy(600_000)
        runCurrent()
        assertEquals("nothing runs in the background", before, reads)

        look()
        runCurrent()
        assertEquals("at once when it comes back", start + testScheduler.currentTime, seen.last())
    }

    @Test
    fun newTaskWaitsForTheList() = runTest {
        val fixture = fixture()
        fixture.taskApi.list = { _, _ -> throw java.net.UnknownHostException() }
        fixture.signedInto("team")
        fixture.loadProjects("team", listOf("WEB"))
        val viewModel = fixture.viewModel
        backgroundScope.launch { viewModel.ui.collect {} }
        advanceUntilIdle()
        viewModel.startNewTask()
        assertNull(viewModel.newTask.value)

        fixture.taskApi.list = { _, _ -> listOf(task()) }
        viewModel.refresh()
        advanceUntilIdle()
        viewModel.startNewTask()
        assertNotNull(viewModel.newTask.value)
    }
    @Test
    fun aSecondSheetSurvivesTheFirstAnswer() = runTest {
        val fixture = fixture()
        fixture.signedInto("team")
        fixture.loadProjects("team", listOf("WEB"))
        val viewModel = fixture.viewModel
        backgroundScope.launch { viewModel.ui.collect {} }
        advanceUntilIdle()
        val answer = CompletableDeferred<Unit>()
        fixture.taskApi.create = { _, key, request ->
            answer.await()
            task(project = key, number = 9, title = request.title, description = request.description.orEmpty())
        }
        viewModel.startNewTask()
        viewModel.updateNewTaskTitle("first")
        viewModel.submitNewTask()
        runCurrent()
        assertEquals(1, fixture.taskApi.createCalls.size)
        viewModel.dismissNewTask()
        viewModel.startNewTask()
        viewModel.updateNewTaskTitle("second, long typed text")
        runCurrent()

        answer.complete(Unit)
        advanceUntilIdle()

        assertEquals("second, long typed text", viewModel.newTask.value?.title)
    }

    @Test
    fun aWorkspaceSwitchDoesNotReadTheOldProjectKey() = runTest {
        val fixture = fixture()
        fixture.signedInto("team", "other")
        fixture.loadProjects("team", listOf("WEB"))
        fixture.loadProjects("other", listOf("SHOP"))
        val viewModel = fixture.viewModel
        backgroundScope.launch { viewModel.ui.collect {} }
        advanceUntilIdle()

        fixture.currentWorkspace.set("other")
        advanceUntilIdle()

        assertFalse(fixture.taskApi.listCalls.contains("other" to "WEB"))
    }

    @Test
    fun aWorkspaceSwitchKeepsTheSheetFromGoingDead() = runTest {
        val fixture = fixture()
        fixture.signedInto("team", "other")
        fixture.loadProjects("team", listOf("WEB"))
        fixture.loadProjects("other", listOf("SHOP"))
        fixture.currentWorkspace.set("team")
        val viewModel = fixture.viewModel
        backgroundScope.launch { viewModel.ui.collect {} }
        advanceUntilIdle()
        viewModel.startNewTask()
        viewModel.updateNewTaskTitle("typed")
        runCurrent()

        fixture.currentWorkspace.set("other")
        advanceUntilIdle()
        viewModel.submitNewTask()
        advanceUntilIdle()

        assertTrue(
            viewModel.newTask.value == null || viewModel.newTask.value?.failure != null || fixture.taskApi.createCalls.isNotEmpty(),
        )
    }

    @Test
    fun anAccountChangeClosesTheSheet() = runTest {
        val fixture = fixture()
        fixture.signedInto("team")
        fixture.loadProjects("team", listOf("WEB"))
        val viewModel = fixture.viewModel
        backgroundScope.launch { viewModel.ui.collect {} }
        advanceUntilIdle()
        viewModel.startNewTask()
        viewModel.updateNewTaskTitle("typed")
        runCurrent()
        assertNotNull(viewModel.newTask.value)

        fixture.tokens.save(null)
        advanceUntilIdle()

        assertNull(viewModel.newTask.value)
    }

    @Test
    fun aFailedProjectListLeavesAnErrorToShow() = runTest {
        val fixture = fixture()
        fixture.signedInto("team")
        fixture.workspaceApi.projects = { throw java.io.IOException("500") }
        backgroundScope.launch { fixture.viewModel.ui.collect {} }
        advanceUntilIdle()

        fixture.viewModel.refresh()
        advanceUntilIdle()

        assertNotNull(fixture.viewModel.ui.value.projects)
        assertTrue(fixture.viewModel.ui.value.projectsFailed)
    }

    @Test
    fun aWorkspaceSwitchKeepsTheTypedTextForItsOwnWorkspace() = runTest {
        val fixture = fixture()
        fixture.signedInto("team", "other")
        fixture.loadProjects("team", listOf("WEB"))
        fixture.loadProjects("other", listOf("SHOP"))
        fixture.currentWorkspace.set("team")
        val viewModel = fixture.viewModel
        backgroundScope.launch { viewModel.ui.collect {} }
        advanceUntilIdle()
        viewModel.startNewTask()
        viewModel.updateNewTaskTitle("typed in team")
        runCurrent()

        fixture.currentWorkspace.set("other")
        advanceUntilIdle()
        assertNull(viewModel.newTask.value)
        fixture.currentWorkspace.set("team")
        advanceUntilIdle()
        assertNull(viewModel.newTask.value)

        viewModel.startNewTask()
        advanceUntilIdle()

        assertEquals("typed in team", viewModel.newTask.value?.title)
    }

    @Test
    fun processDeathRestoresTheSheetTextWithoutSendingAgain() = runTest {
        val fixture = fixture()
        fixture.signedInto("team")
        fixture.loadProjects("team", listOf("WEB"))
        val viewModel = fixture.viewModel
        backgroundScope.launch { viewModel.ui.collect {} }
        advanceUntilIdle()
        val createEntered = CompletableDeferred<Unit>()
        fixture.taskApi.create = { _, key, request ->
            if (!createEntered.isCompleted) createEntered.complete(Unit)
            CompletableDeferred<Unit>().await()
            task(project = key, number = 9, title = request.title, description = request.description.orEmpty())
        }
        viewModel.startNewTask()
        viewModel.updateNewTaskTitle("restored title")
        viewModel.updateNewTaskDetails("restored details")
        viewModel.submitNewTask()
        runCurrent()
        createEntered.await()
        assertEquals(1, fixture.taskApi.createCalls.size)
        val saved = fixture.savedState.get<String>(NewTaskDrafts.SAVED)
        assertNotNull(saved)

        val restoredState = SavedStateHandle(mapOf(NewTaskDrafts.SAVED to saved))
        val restored = TasksViewModel(
            fixture.workspaces,
            fixture.conversations,
            fixture.projects,
            fixture.tasks,
            fixture.tokens.signIns,
            FakeRealtime(),
            restoredState,
        )
        backgroundScope.launch { restored.ui.collect {} }
        advanceUntilIdle()

        assertEquals("restored title", restored.newTask.value?.title)
        assertEquals("restored details", restored.newTask.value?.details)
        assertEquals(false, restored.newTask.value?.submitting)
        assertEquals(1, fixture.taskApi.createCalls.size)
    }

    @Test
    fun aRestoredSheetIsNeverShownToAnotherAccount() = runTest {
        val fixture = fixture()
        fixture.signedInto("team")
        fixture.loadProjects("team", listOf("WEB"))
        val viewModel = fixture.viewModel
        backgroundScope.launch { viewModel.ui.collect {} }
        advanceUntilIdle()
        viewModel.startNewTask()
        viewModel.updateNewTaskTitle("first account text")
        runCurrent()
        val saved = fixture.savedState.get<String>(NewTaskDrafts.SAVED)
        assertNotNull(saved)

        fixture.tokens.save(null)
        fixture.tokens.save(app.mobile.auth.Tokens("other-access", "other-refresh"))
        advanceUntilIdle()
        val restoredState = SavedStateHandle(mapOf(NewTaskDrafts.SAVED to saved))
        val restored = TasksViewModel(
            fixture.workspaces,
            fixture.conversations,
            fixture.projects,
            fixture.tasks,
            fixture.tokens.signIns,
            FakeRealtime(),
            restoredState,
        )
        backgroundScope.launch { restored.ui.collect {} }
        advanceUntilIdle()

        assertNull(restored.newTask.value)
    }

}
