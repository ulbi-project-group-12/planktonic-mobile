package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.ui.tasks.TasksViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
        val viewModel = TasksViewModel(workspaces, conversations, projects, tasks, tokens.signIns, FakeRealtime())
        return Fixture(tokens, workspaceApi, currentWorkspace, workspaces, conversations, taskApi, tasks, viewModel)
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
        viewModel.consumeOpenedTask()
        assertNull(viewModel.openedTask.value)

        fixture.loadProjects("team", listOf("WEB", "CORE"))
        backgroundScope.launch { viewModel.ui.collect {} }
        advanceUntilIdle()
        viewModel.openTask("core", "core-4")
        advanceUntilIdle()
        assertEquals("CORE", viewModel.ui.value.selectedProject)
    }

    @Test
    fun newTaskWaitsForTheList() = runTest {
        val fixture = fixture()
        fixture.signedInto("team")
        fixture.loadProjects("team", listOf("WEB"))
        val viewModel = fixture.viewModel
        fixture.taskApi.list = { _, _ -> throw java.net.UnknownHostException() }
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
}
