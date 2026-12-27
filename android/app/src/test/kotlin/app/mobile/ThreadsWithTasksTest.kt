package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.ThreadFailure
import app.mobile.chats.ThreadRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.WorkspaceTasks
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** One connection and one sign-in under an open thread (UL-600) and the Tasks tab (UL-635), as the app wires them. */
class ThreadsWithTasksTest {
    private inner class App(scope: CoroutineScope) {
        val tokens = signedInStore()
        val api = FakeMessagesApi()
        val threadsApi = FakeThreadsApi(api)
        val taskApi = FakeTasksApi()
        val channelsApi = FakeChannelsApi()
        val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team")) } }
        private val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
        val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns,
        )
        val tasks = TaskRepository(SessionApi(taskApi), SessionApi(taskApi), tokens.signIns, scope)
        val projects = ProjectRepository()
        val messages = MessageRepository(FakeMessageDao(), SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1L }, tokens.signIns)
        val conversations = ConversationRepository(
            FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
            projects = projects, tasks = tasks,
        )
        val threads = ThreadRepository(messages, conversations, SessionApi(threadsApi), tokens.signIns, scope)
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, tasks = tasks, threads = threads)
        val signIn = tokens.current.signIn

        suspend fun signOut() = tokens.signIns.change {
            listOf(sync, threads, conversations, messages, tasks, projects).forEach { it.onSignOut() }
            tokens.save(null)
        }

        val shown get() = tasks.current(signIn, "team")
    }

    /** The channel "general" of WEB with an open thread, and the card of a task made from one of its messages. */
    private fun together(test: suspend TestScope.(App) -> Unit) = runTest {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        try {
            val app = App(scope)
            app.sync.onState(ConnectionState.CONNECTED)
            app.workspaces.refresh()
            app.workspaceApi.projects = { listOf(project("WEB")) }
            app.channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
            app.taskApi.list = { _, _ -> listOf(task()) }
            app.taskApi.byKey = { _, _, _ -> task(source = taskSource().copy(channelId = CHANNEL)) }
            app.conversations.refresh("team")
            app.api.seed(1)
            app.messages.refreshLatest("$CHANNEL")
            app.threadsApi.put(serverReply(1))
            app.tasks.readList("team", "WEB")
            app.tasks.show("team", TaskRoute("WEB", "WEB-1"))
            app.tasks.readCard("team", TaskRoute("WEB", "WEB-1"))
            runCurrent()
            test(app)
        } finally {
            scope.cancel()
        }
    }

    private fun App.thread() = threads.open("$CHANNEL", "${idOf("message:1")}")!!

    @Test
    fun aReconnectReadsBothAlsoWhenTheListOfChatsFails() = together { app ->
        val thread = app.thread()
        runCurrent()
        val lists = app.taskApi.listCalls.size
        val cards = app.taskApi.cardCalls.size
        app.sync.onState(ConnectionState.RECONNECTING)
        app.threadsApi.put(serverReply(2))
        app.taskApi.list = { _, _ -> listOf(task(), task(number = 2)) }
        app.channelsApi.channels = { throw IOException("chats") }

        app.sync.onState(ConnectionState.SYNCING)
        app.sync.onConnected()
        app.sync.onState(ConnectionState.CONNECTED)
        runCurrent()

        assertEquals(replyBodies(1..2), thread.state.value.bodies())
        assertEquals(2, app.shown.lists["WEB"]?.items?.size)
        assertTrue(app.taskApi.listCalls.size > lists && app.taskApi.cardCalls.size > cards)
        app.threads.close(thread)
    }

    /** The card loses its way back to the message in the same event that empties the thread; the task itself stays. */
    @Test
    fun aLostChannelTakesTheThreadAndTheSourceOfTheTask() = together { app ->
        val thread = app.thread()
        runCurrent()
        assertEquals(replyBodies(1..1), thread.state.value.bodies())
        assertNotNull(app.shown.cards["WEB-1"]?.source)
        app.channelsApi.channels = { emptyList() }
        app.taskApi.byKey = { _, _, _ -> task() }

        app.sync.onEvent("channel:removed", buildJsonObject { put("channelIds", buildJsonArray { add(JsonPrimitive("$CHANNEL")) }) })
        runCurrent()

        assertNull(thread.state.value.root)
        assertEquals(emptyList<String>(), thread.state.value.bodies())
        assertNull(app.shown.cards["WEB-1"]?.source)
        assertNotNull(app.shown.cards["WEB-1"]?.item)
        assertTrue(app.conversations.observe("team").first().isEmpty())
        app.threads.close(thread)
    }

    /** The answers of both are still on their way when the account goes. */
    @Test
    fun aSignOutLeavesNothingOfEither() = together { app ->
        val gate = CompletableDeferred<Unit>()
        app.threadsApi.held = gate
        app.taskApi.list = { _, _ -> gate.await(); listOf(task(title = "late")) }
        val thread = app.thread()
        app.tasks.readList("team", "WEB")
        runCurrent()

        val store = app.tasks.store(app.signIn, "team")
        assertNotNull(store.state.value.lists["WEB"]?.items)

        app.signOut()
        gate.complete(Unit)
        runCurrent()

        assertEquals(ThreadFailure.NOT_AVAILABLE, thread.state.value.failure)
        assertEquals(emptyList<String>(), thread.state.value.bodies())
        assertNull(app.projects.current(app.signIn, "team"))
        assertEquals(WorkspaceTasks(), store.state.value)
        assertTrue(app.conversations.observe("team").first().isEmpty())
    }
}
