package app.mobile

import android.app.Application
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.CurrentUserEntity
import app.mobile.ui.feed.FeedViewModel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.ExecutorService

/** The atomic handover of a window join, with Room really emitting its rows (UL-780). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class UnreadWindowRoomJoinTest {
    private val tokens = signedInStore()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Me")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val api = FakeMessagesApi(pageSize = 50)
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val channelsApi = FakeChannelsApi()
    private val channel = CHANNEL.toString()
    private var database: AppDatabase? = null
    private var collector: Job? = null
    private var roomExecutor: ExecutorService? = null

    @After
    fun closeDatabase() {
        collector?.cancel()
        database?.close()
        roomExecutor?.shutdown()
    }

    private fun pumpUntil(description: String, condition: () -> Boolean) {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (!condition() && System.nanoTime() < deadline) {
            ShadowLooper.idleMainLooper()
            Thread.sleep(0, 200_000)
        }
        assertTrue(description, condition())
    }

    @Test
    fun aJoinNeverShowsTheStaleRunItIsJoining() {
        val worker = Executors.newSingleThreadExecutor()
        roomExecutor = worker
        // Room's joined rows arrive after the write, as they do on a device; the handover must wait for them.
        val asynchronous = Executor { command ->
            worker.execute {
                Thread.sleep(2)
                command.run()
            }
        }
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
            .setQueryExecutor(asynchronous)
            .setTransactionExecutor(asynchronous)
            .build()
        database = db
        api.seed(200)
        val messages = MessageRepository(db.messageDao(), SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1L }, tokens.signIns)
        val conversations = ConversationRepository(
            FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
        )
        runBlocking {
            workspaces.refresh()
            workspaceApi.projects = { listOf(project("CORE")) }
            channelsApi.channels = {
                listOf(channel("general").copy(id = CHANNEL, lastReadSeq = "40", unreadCount = 160))
            }
            conversations.refresh("team")
            messages.refreshLatest(channel)
        }
        val viewModel = FeedViewModel(messages, workspaces, FakeRealtime(onState = messages::noteConnection), conversations, tokens, Clock { 1L })
        val ranges = mutableListOf<LongRange>()
        val scope = CoroutineScope(Dispatchers.Main.immediate)
        collector = scope.launch {
            viewModel.items.collect { rows ->
                if (!rows.isNullOrEmpty()) ranges += rows.first().seq!!..rows.last().seq!!
            }
        }

        viewModel.open(channel)
        pumpUntil("the opening window") { ranges.lastOrNull() == 1L..90L }
        val windowAt = ranges.size
        viewModel.loadNewer()
        // It overlaps the stored run now, but nothing has shown that run to be current.
        pumpUntil("the window's next page") { ranges.lastOrNull() == 1L..190L && !viewModel.loadingNewer.value }
        assertTrue(viewModel.hasMoreAfter.value)
        viewModel.loadNewer()
        pumpUntil("the joined live end, shown by Room") { ranges.lastOrNull() == 1L..200L && !viewModel.windowActive.value }
        ShadowLooper.idleMainLooper()

        assertEquals(1L..200L, ranges.last())
        assertFalse(viewModel.windowActive.value)
        assertTrue(
            "after the window appeared, Room's stale 151..200 run must never replace it: $ranges",
            ranges.drop(windowAt).none { it.first > 1L },
        )
        scope.cancel()
    }
}
