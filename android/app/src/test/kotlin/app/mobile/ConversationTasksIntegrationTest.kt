package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ConversationTasksIntegrationTest {
    private class Fixture(scheduler: TestCoroutineScheduler) {
        val tokens = signedInStore()
        val workspaceApi = FakeWorkspaceApi()
        val channelsApi = FakeChannelsApi()
        val tasksApi = FakeTasksApi()
        val tasks = TaskRepository(
            SessionApi(tasksApi),
            SessionApi(tasksApi),
            tokens.signIns,
            CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler)),
        )
        val projects = ProjectRepository()
        val dao = FakeConversationDao()
        val conversations = ConversationRepository(
            dao,
            SessionApi(channelsApi),
            SessionApi(workspaceApi),
            FakeCurrentUserDao(),
            SessionApi(FakeReadStateApi()),
            tokens.signIns,
            projects = projects,
            tasks = tasks,
        )
        val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(),
            MemoryCurrentWorkspaceStore(),
            PendingInvite(),
            SessionApi(workspaceApi),
            SessionApi(FakeInviteApi()),
            tokens.signIns,
        )
        val signIn: Int get() = tokens.current.signIn
    }

    @Test
    fun aProjectListWithoutTheProjectDropsItsTasks() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.workspaceApi.projects = { listOf(project("WEB")) }
        fixture.conversations.refresh("team")
        fixture.tasksApi.list = { _, _ -> listOf(task()) }
        fixture.tasksApi.byKey = { _, _, _ -> task() }
        fixture.tasks.readList("team", "WEB")
        fixture.tasks.show("team", TaskRoute("WEB", "WEB-1"))
        fixture.tasks.readCard("team", TaskRoute("WEB", "WEB-1"))
        runCurrent()
        assertNotNull(fixture.tasks.current(fixture.signIn, "team").lists["WEB"]?.items)
        assertNotNull(fixture.tasks.current(fixture.signIn, "team").cards["WEB-1"]?.item)

        fixture.workspaceApi.projects = { emptyList() }
        fixture.tasksApi.list = { _, _ -> throw httpError(403) }
        fixture.tasksApi.byKey = { _, _, _ -> throw httpError(403) }
        fixture.conversations.refresh("team")
        runCurrent()

        val state = fixture.tasks.current(fixture.signIn, "team")
        assertNull(state.lists["WEB"]?.items)
        assertNull(state.cards["WEB-1"]?.item)
    }

    @Test
    fun aChannelMissingFromTheListLosesItsTaskSource() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.workspaceApi.projects = { listOf(project("WEB")) }
        fixture.channelsApi.channels = { listOf(channel("general")) }
        fixture.conversations.refresh("team")
        fixture.tasksApi.byKey = { _, _, _ -> task(source = taskSource()) }
        fixture.tasks.show("team", TaskRoute("WEB", "WEB-1"))
        fixture.tasks.readCard("team", TaskRoute("WEB", "WEB-1"))
        runCurrent()
        assertNotNull(fixture.tasks.current(fixture.signIn, "team").cards["WEB-1"]?.source)

        fixture.channelsApi.channels = { emptyList() }
        fixture.tasksApi.byKey = { _, _, _ -> task() }
        fixture.conversations.refresh("team")
        runCurrent()

        assertNull(fixture.tasks.current(fixture.signIn, "team").cards["WEB-1"]?.source)
    }

    @Test
    fun aRemovedChannelLosesItsTaskSource() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.workspaceApi.projects = { listOf(project("WEB")) }
        fixture.channelsApi.channels = { listOf(channel("general")) }
        fixture.conversations.refresh("team")
        fixture.tasksApi.byKey = { _, _, _ -> task(source = taskSource()) }
        fixture.tasks.show("team", TaskRoute("WEB", "WEB-1"))
        fixture.tasks.readCard("team", TaskRoute("WEB", "WEB-1"))
        runCurrent()
        assertNotNull(fixture.tasks.current(fixture.signIn, "team").cards["WEB-1"]?.source)

        fixture.tasksApi.byKey = { _, _, _ -> task() }
        fixture.conversations.removeChannels(listOf(idOf("general").toString()))
        runCurrent()

        assertNull(fixture.tasks.current(fixture.signIn, "team").cards["WEB-1"]?.source)
    }

    /** What the server took from the reader goes from the card at once, whatever becomes of the rows on the device. */
    @Test
    fun aLostChannelLosesItsTaskSourceAlsoWhenRoomFails() = runTest {
        for (byList in listOf(false, true)) {
            val fixture = Fixture(testScheduler)
            fixture.workspaceApi.projects = { listOf(project("WEB")) }
            fixture.channelsApi.channels = { listOf(channel("general")) }
            fixture.conversations.refresh("team")
            fixture.tasksApi.byKey = { _, _, _ -> task(source = taskSource()) }
            fixture.tasks.show("team", TaskRoute("WEB", "WEB-1"))
            fixture.tasks.readCard("team", TaskRoute("WEB", "WEB-1"))
            runCurrent()
            assertNotNull(fixture.tasks.current(fixture.signIn, "team").cards["WEB-1"]?.source)

            fixture.tasksApi.byKey = { _, _, _ -> task() }
            fixture.channelsApi.channels = { emptyList() }
            fixture.dao.beforeDelete = { throw IOException("disk") }
            fixture.dao.beforeReplace = { throw IOException("disk") }
            val result = runCatching {
                if (byList) fixture.conversations.refresh("team") else fixture.conversations.removeChannels(listOf(idOf("general").toString()))
            }
            assertTrue(result.isFailure)
            assertNull(fixture.tasks.current(fixture.signIn, "team").cards["WEB-1"]?.source)
            runCurrent()
            assertNotNull(fixture.tasks.current(fixture.signIn, "team").cards["WEB-1"]?.item)
        }
    }

    @Test
    fun signOutEmptiesBothTaskStores() = runTest {
        val fixture = Fixture(testScheduler)
        fixture.workspaceApi.projects = { listOf(project("WEB")) }
        fixture.conversations.refresh("team")
        fixture.tasksApi.list = { _, _ -> listOf(task()) }
        fixture.tasks.readList("team", "WEB")
        runCurrent()
        assertNotNull(fixture.tasks.current(fixture.signIn, "team").lists["WEB"]?.items)
        assertNotNull(fixture.projects.current(fixture.signIn, "team"))

        fixture.tasks.onSignOut()
        fixture.projects.onSignOut()

        assertFalse(fixture.tasks.isLive(fixture.signIn, "team"))
        assertNull(fixture.projects.current(fixture.signIn, "team"))
    }
}
