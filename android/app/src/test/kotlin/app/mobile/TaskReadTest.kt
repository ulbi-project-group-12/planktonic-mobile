package app.mobile

import app.mobile.api.apis.TasksApi
import app.mobile.auth.SessionApi
import app.mobile.tasks.NewTaskController
import app.mobile.tasks.TaskRepository
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.coroutines.CoroutineContext
import kotlin.random.Random
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.InternalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who does a read of the tasks, and who waits for it, when a connect puts another in its place (UL-1122). */
@OptIn(ExperimentalCoroutinesApi::class, InternalCoroutinesApi::class)
class TaskReadTest {
    private val api = FakeTasksApi()
    private val tokens = signedInStore()
    private val scope = CoroutineScope(SupervisorJob())

    private fun TestScope.repository() = TaskRepository(SessionApi(api), SessionApi(api), tokens.signIns, scopeOf())
    private fun TestScope.scopeOf() = CoroutineScope(scope.coroutineContext + StandardTestDispatcher(testScheduler))
    private fun TaskRepository.rows() = current(tokens.current.signIn, "team").lists["WEB"]?.items?.map { it.key }

    /**
     * On real threads: a connect meets reads at any point of their way, and after it each list is asked for once more. Whoever
     * loses one of them waits until the time runs out, which nothing else does.
     */
    @Test
    fun aConnectOnAnotherThreadLeavesNoListWithoutARead() {
        val asked = ConcurrentHashMap<String, Long>()
        val news = Object()
        suspend fun answer(list: String) {
            synchronized(news) {
                asked[list] = System.nanoTime()
                news.notifyAll()
            }
            if (Random.nextBoolean()) delay(1)
        }
        val real = object : TasksApi by api {
            override suspend fun taskList(slug: String, key: String) = run { answer(key); listOf(task(project = key)) }
            override suspend fun taskListMine(slug: String) = run { answer("mine"); listOf(myTask("A", 1)) }
        }
        val threads = CoroutineScope(scope.coroutineContext + Dispatchers.Default)
        val tasks = TaskRepository(SessionApi(real), SessionApi(real), tokens.signIns, threads)
        val keys = listOf("A", "B", "C")
        fun spin(most: Long) { val end = System.nanoTime() + Random.nextLong(most); while (System.nanoTime() < end) Unit }
        fun left(since: Long): List<String> = synchronized(news) {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (true) {
                val left = (keys + "mine").filter { (asked[it] ?: 0) < since }
                val rest = TimeUnit.NANOSECONDS.toMillis(end - System.nanoTime())
                if (left.isEmpty() || rest <= 0) return@synchronized left
                news.wait(rest)
            }
            @Suppress("UNREACHABLE_CODE") emptyList()
        }
        tasks.activate(tokens.current.signIn, "team")
        tasks.showMine("team", true)
        keys.forEach { tasks.readList("team", it) }
        val meeting = CyclicBarrier(2)
        var isOver = false
        val reader = thread(isDaemon = true) {
            while (true) {
                meeting.await()
                if (isOver) break
                spin(40_000)
                val reads = keys.map { tasks.readList("team", it) } + tasks.readMine("team")
                meeting.await()
                runBlocking { reads.forEach { it?.join() } }
                meeting.await()
            }
        }
        try {
            repeat(CONNECTS) { round ->
                meeting.await()
                spin(80_000)
                tasks.connected()
                val since = System.nanoTime()
                tasks.refresh("team")
                meeting.await()
                assertEquals("connect $round: not read after it", emptyList<String>(), left(since))
                // Whoever waited for a read is let go.
                meeting.await(10, TimeUnit.SECONDS)
            }
            isOver = true
            meeting.await()
            reader.join()
        } finally {
            scope.cancel()
        }
    }

    /**
     * The same one moment at a time: before each step of a read and each time it looks at the sign-in, a connect takes the lock of the store, and the read,
     * on a thread of its own, goes on until it needs that lock. So the connect meets it before it has begun, before its answer is stored, and after that.
     * Its answer, rows or a failure, changes none of those that wait to be confirmed. [isPulled]: the reader also asks, once the new job [isOut] or before.
     */
    @Test
    fun aConnectAtAnyMomentOfAReadTakesItOver() {
        val both = listOf(false, true)
        for (isMine in both) for (isFailure in both) for (isPulled in both) for (isOut in both) {
            var moment = 1
            while (meets(moment, isMine, isFailure, isPulled, isOut)) moment++
            assertTrue("only $moment moments", moment > 5)
        }
    }

    /** False when the read ends before its [moment]. */
    private fun meets(moment: Int, isMine: Boolean, isFailure: Boolean, isPulled: Boolean, isOut: Boolean): Boolean {
        val case = "moment $moment, mine=$isMine, failure=$isFailure, pulled=$isPulled, out=$isOut"
        val reader = Executors.newSingleThreadExecutor()
        val its = reader.submit<Thread> { Thread.currentThread() }.get()
        val isHere = Semaphore(0)
        val goesOn = Semaphore(0)
        val isGoing = AtomicBoolean(false)
        val isHeld = AtomicBoolean(false)
        val isConnected = AtomicBoolean(false)
        val isFirst = AtomicBoolean(true)
        var steps = 0
        fun step() {
            if (isFirst.get() || Thread.currentThread() !== its || ++steps != moment) return
            isHere.release()
            goesOn.acquire()
            isGoing.set(true)
        }

        /** The thread of the read needs the lock, or has nothing to do. */
        fun rest() {
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
            while (!isGoing.get() || its.state != Thread.State.BLOCKED && its.state != Thread.State.WAITING) check(System.nanoTime() < end) { "$case: ${its.state}" }
        }
        val threads = object : CoroutineDispatcher(), Delay {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                if (isHeld.get()) block.run() else reader.execute { step(); block.run() }
            }

            /** No time passes, so the rows wait to be confirmed for as long as the test likes. */
            override fun scheduleResumeAfterDelay(timeMillis: Long, continuation: CancellableContinuation<Unit>) = Unit
        }
        val scope = CoroutineScope(SupervisorJob() + threads)
        val tokens = signedInStore()
        val signIn = tokens.current.signIn
        val answer = CompletableDeferred<Unit>()
        val asked = AtomicInteger()
        val api = object : TasksApi by FakeTasksApi() {
            /** The number of the one row. */
            private suspend fun next(): Int {
                // What a replaced job still sends is nobody's.
                if (isFirst.get() || !currentCoroutineContext().job.isActive) return 1
                if (!isConnected.get()) return if (isFailure) throw httpError(500) else 9
                val number = asked.incrementAndGet()
                answer.await()
                return 1 + number
            }

            override suspend fun taskList(slug: String, key: String) = if (key == "WEB") listOf(task(number = next())) else emptyList()
            override suspend fun taskListMine(slug: String) = listOf(myTask(number = next()))
        }
        val tasks = TaskRepository(SessionApi(api), SessionApi(api), tokens.signIns, scope)
        tasks.activate(signIn, "team")
        fun ask() = if (isMine) tasks.readMine("team")!! else tasks.readList("team", "WEB")!!
        fun rows() = tasks.current(signIn, "team").let { now -> if (isMine) now.mine?.items?.map { it.key } else now.lists["WEB"]?.items?.map { it.key } }
        tokens.onSessionRead = ::step
        try {
            tasks.showMine("team", isMine)
            runBlocking { assertNotNull(case, withTimeoutOrNull(10_000) { ask().join() }) }
            isFirst.set(false)
            val read = ask()
            read.invokeOnCompletion { isHere.release() }
            assertTrue(case, isHere.tryAcquire(10, TimeUnit.SECONDS))
            if (!read.isActive) return false
            // The new list of another project is told under the lock: whoever follows the state runs in it.
            var before: List<String>? = null
            val inLock = scope.launch(Dispatchers.Unconfined) {
                tasks.state(signIn, "team").first { "CORE" in it.lists }
                goesOn.release()
                rest()
                isHeld.set(isOut)
                before = rows()
                isConnected.set(true)
                tasks.connected()
                if (isPulled) ask()
                isHeld.set(false)
            }
            tasks.readList("team", "CORE")
            assertTrue(case, inLock.isCompleted)
            val isDone = CountDownLatch(1)
            reader.execute(isDone::countDown)
            assertTrue(case, isDone.await(10, TimeUnit.SECONDS))
            rest()
            assertEquals("$case: one request after the connect", 1, asked.get())
            assertTrue("$case: whoever waits goes on waiting", read.isActive)
            assertEquals("$case: the rows from before it wait", before, rows())
            assertNotNull(case, before)
            answer.complete(Unit)
            runBlocking { assertNotNull("$case: it ends", withTimeoutOrNull(10_000) { read.join() }) }
            val requests = if (isPulled && isOut) 2 else 1
            assertEquals(case, requests to listOf("WEB-${1 + requests}"), asked.get() to rows())
            return true
        } finally {
            goesOn.release()
            scope.cancel()
            reader.shutdownNow()
        }
    }

    /** The project was refused, so "Create" waits for a new read of it: a connect puts another in its place, and that one's answer counts. */
    @Test
    fun aCreateWaitsForTheReadThatAConnectPutsInPlace() = runTest {
        val tasks = repository()
        tasks.activate(tokens.current.signIn, "team")
        api.list = { _, _ -> throw httpError(404, """{"code":"project.not_found"}""") }
        tasks.readList("team", "WEB")
        runCurrent()
        val controller = NewTaskController(tasks, tokens.current.signIn, "team", "WEB", deadlineMs = 30_000)
        controller.updateTitle("new")
        for (isAnswered in listOf(false, true)) {
            val gate = CompletableDeferred<Unit>()
            var cut = 0
            api.list = { _, _ ->
                try {
                    gate.await()
                } catch (cancelled: CancellationException) {
                    cut++
                    throw cancelled
                }
                emptyList()
            }
            val before = api.listCalls.size
            val press = async { controller.submit { _, _ -> } }
            runCurrent()
            tasks.connected()
            runCurrent()
            assertEquals("the request from before the connect is cut off", listOf(before + 2, 1), listOf(api.listCalls.size, cut))
            assertTrue("it waits", press.isActive && controller.state.value.waiting)
            // Not longer than for any other.
            advanceTimeBy(29_999)
            runCurrent()
            assertTrue(press.isActive)
            if (isAnswered) gate.complete(Unit)
            advanceTimeBy(1)
            runCurrent()
            assertEquals(isAnswered, press.await())
            assertEquals(if (isAnswered) 1 else 0, api.createCalls.size)
            // The one that hung is over before the next press.
            gate.complete(Unit)
            runCurrent()
            if (!isAnswered) {
                api.list = { _, _ -> throw httpError(404, """{"code":"project.not_found"}""") }
                tasks.readList("team", "WEB")
                runCurrent()
            }
        }
        scope.cancel()
    }

    /** The same when the project was being read already as "Create" was pressed. */
    @Test
    fun aCreateThatJoinsAReadWaitsForItsNextJobToo() = runTest {
        val tasks = repository()
        tasks.activate(tokens.current.signIn, "team")
        api.list = { _, _ -> throw httpError(404, """{"code":"project.not_found"}""") }
        tasks.readList("team", "WEB")
        runCurrent()
        val gate = CompletableDeferred<Unit>()
        api.list = { _, _ -> gate.await(); emptyList() }
        tasks.readList("team", "WEB")
        runCurrent()
        val before = api.listCalls.size
        val controller = NewTaskController(tasks, tokens.current.signIn, "team", "WEB", deadlineMs = 30_000)
        controller.updateTitle("new")
        val press = async { controller.submit { _, _ -> } }
        runCurrent()
        assertEquals("it joins the one that is out", before, api.listCalls.size)
        tasks.connected()
        runCurrent()
        assertTrue("it waits", press.isActive && controller.state.value.waiting)
        gate.complete(Unit)
        runCurrent()
        assertTrue(press.await())
        assertEquals(1, api.createCalls.size)
        scope.cancel()
    }

    /** A request that no cancel stops: what is asked for after the connect does not wait for it, and its end is not that of the new one. */
    @Test
    fun theEndOfAReplacedReadEndsNothing() = runTest {
        val tasks = repository()
        tasks.activate(tokens.current.signIn, "team")
        val old = CompletableDeferred<Unit>()
        val new = CompletableDeferred<Unit>()
        api.list = { _, _ -> withContext(NonCancellable) { old.await() }; listOf(task(number = 1)) }
        val read = tasks.readList("team", "WEB")!!
        runCurrent()
        api.list = { _, _ -> new.await(); listOf(task(number = 2)) }
        tasks.connected()
        runCurrent()
        assertEquals(2, api.listCalls.size)
        old.complete(Unit)
        runCurrent()
        assertNull("from before the connect", tasks.rows())
        assertTrue("whoever waits goes on waiting", read.isActive)
        tasks.readList("team", "WEB")
        runCurrent()
        assertEquals("the new one is still out, one more waits", 2, api.listCalls.size)
        new.complete(Unit)
        runCurrent()
        assertEquals(listOf("WEB-2"), tasks.rows())
        assertEquals(3, api.listCalls.size)
        assertFalse(read.isActive)
        scope.cancel()
    }

    /** Neither a request that ends like a cancelled one nor the end of the app keeps anybody waiting or a list from being read. */
    @Test
    fun aReadThatIsCutOffIsOver() = runTest {
        val tasks = repository()
        tasks.activate(tokens.current.signIn, "team")
        api.list = { _, _ -> throw CancellationException("cut off") }
        val first = tasks.readList("team", "WEB")!!
        runCurrent()
        assertFalse(first.isActive)
        api.list = { _, _ -> listOf(task(number = 1)) }
        tasks.readList("team", "WEB")
        runCurrent()
        assertEquals(listOf("WEB-1"), tasks.rows())
        api.list = { _, _ -> CompletableDeferred<Unit>().await(); emptyList() }
        val out = tasks.readList("team", "WEB")!!
        runCurrent()
        val notBegun = tasks.readList("team", "CORE")!!
        scope.cancel()
        runCurrent()
        assertNotNull(withTimeoutOrNull(1) { out.join(); notBegun.join() })
        // Nothing goes round after that.
        tasks.readList("team", "WEB")?.join()
        tasks.connected()
        tasks.refresh("team")
    }

    /** A sign-out meets a read that a connect has just put in place. */
    @Test
    fun aSignOutEndsTheReadThatAConnectPutInPlace() = runTest {
        val tasks = repository()
        tasks.activate(tokens.current.signIn, "team")
        api.list = { _, _ -> CompletableDeferred<Unit>().await(); emptyList() }
        val store = tasks.store(tokens.current.signIn, "team")
        val read = store.readList("WEB")!!
        runCurrent()
        tasks.connected()
        tokens.signIns.change {
            tasks.onSignOut()
            tokens.save(null)
        }
        runCurrent()
        tasks.connected()
        runCurrent()
        assertNull("nothing more is read for who is gone", store.readList("WEB"))
        assertEquals("only the one from before the connect went out", 1, api.listCalls.size)
        assertFalse(read.isActive)
        scope.cancel()
    }

    private companion object {
        /** With a mark that the replaced read could take, about one in nine left a list without a read. */
        const val CONNECTS = 300
    }
}
