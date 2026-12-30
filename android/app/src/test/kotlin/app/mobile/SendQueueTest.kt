package app.mobile

import android.app.Application
import android.content.Context
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.SendResult
import app.mobile.chats.WorkManagerSendScheduler
import app.mobile.data.Clock
import app.mobile.data.local.AppDatabase
import app.mobile.data.local.CurrentUserDao
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageDao
import app.mobile.realtime.RealtimeSync
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import androidx.work.ListenableWorker
import androidx.work.ListenableWorker.Result
import androidx.work.WorkInfo
import androidx.work.WorkerFactory
import androidx.work.WorkerParameters
import androidx.work.impl.utils.taskexecutor.WorkManagerTaskExecutor
import androidx.work.workDataOf
import app.mobile.chats.DrainResult
import app.mobile.chats.SendMessagesWorker
import app.mobile.chats.SendRepliesWorker
import app.mobile.chats.ThreadItems
import app.mobile.chats.ThreadWork
import kotlinx.coroutines.flow.MutableStateFlow
import app.mobile.data.local.MessageStatus
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.SerializationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** A message the user sent always has a worker, whatever ends around it (UL-795). With the real Room. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class SendQueueTest {
    private val context: Context = ApplicationProvider.getApplicationContext()
    private val channel = CHANNEL.toString()
    private val api = FakeMessagesApi()
    private val tokens = signedInStore()
    private val users = FakeCurrentUserDao().apply { user.value = user("Me") }

    private fun user(name: String) = CurrentUserEntity(idOf("user:$name").toString(), "$name@example.com", name, true, null, "UTC")

    private fun repository(dao: MessageDao, scheduler: FakeSendScheduler) =
        MessageRepository(dao, SessionApi(api), SessionApi(FakeWorkspaceApi()), users, scheduler, Clock { 1_765_000_000_000L }, tokens.signIns)

    private fun withRoom(dispatcher: CoroutineDispatcher, test: (MessageDao) -> Unit) {
        val db = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).setQueryCoroutineContext(dispatcher).build()
        try {
            test(db.messageDao())
        } finally {
            db.close()
        }
    }

    /** Runs everything on the test's scheduler and calls [onStep] after each step. */
    private class Stepping(private val inner: CoroutineDispatcher, private val onStep: (Int) -> Unit) : CoroutineDispatcher() {
        var steps = 0
        override fun dispatch(context: CoroutineContext, block: Runnable) = inner.dispatch(context) {
            block.run()
            onStep(++steps)
        }
    }

    /** [act] cut after each of its steps in turn: what is left PENDING has been given to the queue. */
    private fun TestScope.cutEverywhere(prepare: suspend (MessageRepository) -> Unit, act: suspend (MessageRepository, MessageDao) -> Unit) {
        var cut = 0
        var stored = 0
        while (true) {
            cut += 1
            var armed = false
            var steps = 0
            val scope = CoroutineScope(SupervisorJob())
            val dispatcher = Stepping(StandardTestDispatcher(testScheduler)) { if (armed && ++steps == cut) scope.cancel() }
            withRoom(dispatcher) { dao ->
                val scheduler = FakeSendScheduler()
                val messages = repository(dao, scheduler)
                launch(dispatcher) { prepare(messages) }
                runCurrent()
                scheduler.scheduled.clear()
                armed = true
                scope.launch(dispatcher) { act(messages, dao) }
                runCurrent()
                armed = false
                var pending = emptyList<String>()
                launch(dispatcher) { pending = dao.pendingChannels(ME.toString()) }
                runCurrent()
                assertEquals("cut after step $cut", pending, scheduler.scheduled)
                stored += pending.size
            }
            if (steps < cut) break
        }
        assertTrue("cut in the middle, and stored in some: $cut, $stored", cut > 3 && stored > 0)
    }

    @Test
    fun aMessageIsStoredOnlyTogetherWithItsWorker() = runTest {
        cutEverywhere({}) { messages, _ -> messages.send(channel, "hello") }
    }

    @Test
    fun aMessageSentAgainHasItsWorkerToo() = runTest {
        cutEverywhere({
            it.send(channel, "hello")
            api.createFailure = { httpError(400) }
            it.drain(channel)
        }) { messages, dao ->
            val failed = dao.observe(channel).first().single()
            messages.retry(failed.authorId, failed.clientMsgId)
        }
    }

    @Test
    fun aMessageLeftWithoutAWorkerGetsOneAtTheNextStartAndConnect() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        withRoom(dispatcher) { dao ->
            // The process ended between the two, as nothing but a start can make good.
            launch { repository(dao, FakeSendScheduler()).send(channel, "hello") }
            runCurrent()

            users.user.value = null
            val scheduler = FakeSendScheduler()
            val messages = repository(dao, scheduler)
            val process = SupervisorJob()
            val workspaceApi = FakeWorkspaceApi()
            val sync = RealtimeSync(
                messages,
                ConversationRepository(FakeConversationDao(), SessionApi(FakeChannelsApi()), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns),
                WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns), tokens.signIns,
                CoroutineScope(process + dispatcher),
            )
            runCurrent()
            assertTrue("nobody is signed in yet", scheduler.resumed.isEmpty())
            users.user.value = user("Ada")
            runCurrent()
            assertTrue("not this user's", scheduler.resumed.isEmpty())
            users.user.value = user("Me")
            runCurrent()
            assertEquals(listOf(channel), scheduler.resumed)
            launch { sync.onConnected() }
            runCurrent()
            assertEquals(listOf(channel, channel), scheduler.resumed)
            launch { messages.drain(channel) }
            runCurrent()
            launch { sync.onConnected() }
            runCurrent()
            assertEquals("nothing waits any more", 2, scheduler.resumed.size)
            process.cancel()
        }
    }

    @Test
    fun aSignOutDuringAPassEndsIt() = runTest {
        val messages = repository(FakeMessageDao(), FakeSendScheduler())
        messages.send(channel, "first")
        messages.send(channel, "second")
        api.createFailure = {
            launch(start = CoroutineStart.UNDISPATCHED) {
                tokens.signIns.change {
                    tokens.save(null)
                    messages.onSignOut()
                }
            }
            null
        }
        messages.drain(channel)
        assertEquals(listOf("first"), api.createRequests.map { it.body })
    }

    private val noFactory = object : WorkerFactory() {
        override fun createWorker(appContext: Context, workerClassName: String, workerParameters: WorkerParameters): ListenableWorker? = null
    }

    private val replies = object : ThreadWork {
        override val items = MutableStateFlow<Map<String, ThreadItems>>(emptyMap())
        val passes = mutableListOf<Boolean>()
        var result: DrainResult = DrainResult.Done

        override suspend fun removeChannel(channelId: String, only: Set<String>?) = Unit

        override suspend fun sendReplies(channelId: String, last: Boolean): DrainResult = result.also { passes += last }
    }

    private fun worker(messages: MessageRepository, attempt: Int) = SendMessagesWorker(context, parameters(attempt), messages)

    private fun parameters(attempt: Int): WorkerParameters {
        val tasks = WorkManagerTaskExecutor(Runnable::run)
        return WorkerParameters(
            UUID.randomUUID(), workDataOf(SendMessagesWorker.CHANNEL_ID to channel), emptySet(), WorkerParameters.RuntimeExtras(),
            attempt, 0, Runnable::run, EmptyCoroutineContext, tasks, noFactory,
            { _, _, _ -> error("no progress") }, { _, _, _ -> error("not in the foreground") },
        )
    }

    /** Nothing that becomes of the messages keeps the replies from their attempt, nor the other way round. */
    @Test
    fun theRepliesHaveAWorkerOfTheirOwn() = runTest {
        for (result in DrainResult.entries) {
            replies.result = result
            for (attempt in listOf(0, SendMessagesWorker.MAX_ATTEMPTS - 2, SendMessagesWorker.MAX_ATTEMPTS - 1)) {
                assertEquals(if (result == DrainResult.Retry) Result.retry() else Result.success(), SendRepliesWorker(context, parameters(attempt), replies).doWork())
            }
        }
        assertEquals(listOf(false, false, true, false, false, true), replies.passes)
        assertEquals(Result.success(), worker(repository(FakeMessageDao(), FakeSendScheduler()), attempt = 0).doWork())
        assertEquals("a message's worker asks for none", 6, replies.passes.size)
    }

    @Test
    fun aMessageWhoseAnswerCannotBeReadIsTriedAgainAndGivenUpInTheEnd() = runTest {
        val messages = repository(FakeMessageDao(), FakeSendScheduler())
        messages.send(channel, "bad")
        messages.send(channel, "behind it")
        api.createFailure = { SerializationException("malformed") }
        assertEquals(Result.retry(), worker(messages, attempt = 0).doWork())
        assertEquals(listOf(MessageStatus.PENDING, MessageStatus.PENDING), messages.observe(channel).first().map { it.status })
        assertEquals("the order stays", listOf("bad"), api.createRequests.map { it.body })
        // Success, so what waits behind this worker runs.
        assertEquals(Result.success(), worker(messages, SendMessagesWorker.MAX_ATTEMPTS - 1).doWork())
        assertEquals(listOf(MessageStatus.FAILED, MessageStatus.FAILED), messages.observe(channel).first().map { it.status })

        api.createFailure = null
        messages.send(channel, "later")
        assertEquals(Result.success(), worker(messages, attempt = 0).doWork())
        assertEquals(listOf("later"), api.server.map { it.body })
    }

    /** The send route's 400 is a union (a failed contract, or a code of its own): the status refuses, whichever it is. */
    @Test
    fun everyShapeOfA400RefusesTheMessageAndKeepsItsText() = runTest {
        val bodies = listOf(
            """{"statusCode":400,"code":"validation.failed","message":"Validation failed","issues":[{"path":"body","code":"validation.too_long"}]}""",
            """{"statusCode":400,"code":"message.something_new","message":"x"}""",
        )
        val messages = repository(FakeMessageDao(), FakeSendScheduler())
        for ((index, body) in bodies.withIndex()) {
            api.createFailure = { httpError(400, body) }
            messages.send(channel, "text $index")
            assertEquals(Result.success(), worker(messages, attempt = 0).doWork())
        }
        val stored = messages.observe(channel).first()
        assertEquals(listOf("text 0", "text 1"), stored.map { it.body })
        assertEquals(listOf(MessageStatus.FAILED, MessageStatus.FAILED), stored.map { it.status })
        assertEquals("each is asked for once", listOf("text 0", "text 1"), api.createRequests.map { it.body })
    }

    @Test
    fun aFailureOfRoomDuringAPassIsTriedAgain() = runTest {
        val dao = FakeMessageDao()
        val messages = repository(dao, FakeSendScheduler())
        messages.send(channel, "hello")
        for (refusal in listOf(null, httpError(400))) {
            api.createFailure = { refusal }
            dao.afterFind = { if (refusal == null) throw IllegalStateException("disk") }
            dao.afterUpsert = { if (refusal != null) throw IllegalStateException("disk") }
            assertEquals(Result.retry(), worker(messages, attempt = 0).doWork())
        }
    }

    @Test
    fun aPassThatIsStoppedSaysSo() = runTest {
        val messages = repository(FakeMessageDao(), FakeSendScheduler())
        messages.send(channel, "hello")
        api.createFailure = { CancellationException("stopped") }
        val stopped = runCatching { messages.drain(channel) }.exceptionOrNull()
        assertTrue("$stopped", stopped is CancellationException)
    }

    @Test
    fun resumingLeavesTheWorkerThatIsThere() {
        // No worker runs: what counts is how many are queued.
        val tasks = Executors.newSingleThreadExecutor()
        WorkManager.initialize(context, Configuration.Builder().setExecutor { }.setTaskExecutor(tasks).build())
        val scheduler = WorkManagerSendScheduler(context)
        fun queued(chain: String = "send") = WorkManager.getInstance(context).getWorkInfosForUniqueWork("$chain:$channel").get(5, TimeUnit.SECONDS).size
        scheduler.resume(channel)
        assertEquals(1, queued())
        repeat(3) { scheduler.resume(channel) }
        assertEquals(1, queued())
        scheduler.schedule(channel)
        assertEquals("a new message waits behind it", 2, queued())
        repeat(2) { scheduler.resumeReplies(channel) }
        assertEquals(1, queued("replies"))
        scheduler.scheduleReplies(channel)
        assertEquals("no message waits for a reply", listOf(2, 2), listOf(queued(), queued("replies")))
        scheduler.cancelAll()
        val left = listOf("send", "replies").flatMap { WorkManager.getInstance(context).getWorkInfosForUniqueWork("$it:$channel").get(5, TimeUnit.SECONDS) }
        assertTrue("$left", left.all { it.state == WorkInfo.State.CANCELLED })
        tasks.shutdown()
    }
}
