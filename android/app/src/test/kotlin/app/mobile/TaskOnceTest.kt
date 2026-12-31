package app.mobile

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModelStore
import app.mobile.api.models.TaskCreateRequest
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.auth.Tokens
import app.mobile.data.local.MessageTask
import app.mobile.tasks.MessageRef
import app.mobile.tasks.NewTaskFailure
import app.mobile.tasks.NewTaskNotice
import app.mobile.tasks.TaskSourceState
import app.mobile.ui.tasks.TasksViewModel
import java.io.IOException
import java.net.UnknownHostException
import java.util.UUID
import kotlin.math.abs
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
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
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** The api of UL-1022: one key of one author makes one task, whatever it is asked for later. */
private class KeyedTasks {
    data class Post(val key: UUID, val project: String, val title: String, val details: String, val message: UUID?)
    data class Made(val taskKey: String, val post: Post)

    enum class Fate { ANSWERED, ANSWER_LOST, GATEWAY, NEVER_ARRIVED, FORBIDDEN, BUSY, NEVER_LEFT }

    val made = mutableListOf<Made>()
    val posts = mutableListOf<Post>()
    val fates = ArrayDeque<Fate>()
    var gate: CompletableDeferred<Unit>? = null

    /** The reader cannot read what was made. */
    var isHidden = false

    /** The message is gone: no new task from it. */
    var isMessageGone = false

    val keys get() = posts.map { it.key }.distinct()

    fun serve(api: FakeTasksApi) {
        api.create = { _, project, request -> create(project, request) }
        api.list = { _, project -> made.filter { it.post.project == project && !isHidden }.map(::answer) }
        api.byKey = { _, _, taskKey -> made.firstOrNull { it.taskKey == taskKey && !isHidden }?.let(::answer) ?: throw httpError(404) }
    }

    private suspend fun create(project: String, request: TaskCreateRequest): TaskList200ResponseInner {
        val post = Post(checkNotNull(request.clientRequestId?.value), project, request.title, request.description.orEmpty(), request.sourceMessageId)
        posts += post
        gate?.await()
        return when (fates.removeFirstOrNull() ?: Fate.ANSWERED) {
            Fate.ANSWERED -> handle(post)
            Fate.ANSWER_LOST -> { runCatching { handle(post) }; throw IOException("reset") }
            Fate.GATEWAY -> { runCatching { handle(post) }; throw httpError(503) }
            Fate.NEVER_ARRIVED -> throw IOException("reset")
            Fate.FORBIDDEN -> throw httpError(403)
            Fate.BUSY -> throw httpError(429)
            Fate.NEVER_LEFT -> throw UnknownHostException()
        }
    }

    private fun handle(post: Post): TaskList200ResponseInner {
        val earlier = made.firstOrNull { it.post.key == post.key }
        if (earlier != null) {
            if (earlier.post == post && !isHidden) return answer(earlier)
            val name = if (isHidden) "null" else "\"${earlier.taskKey}\""
            throw httpError(409, """{"code":"task.client_request_id_reused","taskKey":$name}""")
        }
        if (isMessageGone && post.message != null) throw httpError(403, """{"code":"task.source_message_forbidden"}""")
        return answer(Made("${post.project}-${made.count { it.post.project == post.project } + 1}", post).also { made += it })
    }

    private fun answer(made: Made) = task(project = made.post.project, number = made.taskKey.substringAfter('-').toInt(), title = made.post.title, description = made.post.details)
}

/** A task is created once, also when an answer is lost (UL-1063). */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskOnceTest {
    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private val source = MessageRef("$CHANNEL", "${idOf("message:1")}")

    /** The one from the list, or from a message. */
    private enum class Form { LIST, MESSAGE }

    private inner class World(val scope: TestScope, val process: TasksProcess, val form: Form, val server: KeyedTasks = KeyedTasks()) {
        val model get() = process.viewModel
        val sheet get() = process.sheet
        val notice get() = sheet?.notice

        fun open(model: TasksViewModel = this.model) {
            if (form == Form.LIST) model.startNewTask() else model.startTaskFromMessage(source.channelId, source.messageId, "of the message")
            scope.runCurrent()
        }

        fun type(title: String, details: String = "") {
            model.updateNewTaskTitle(title)
            model.updateNewTaskDetails(details)
            scope.runCurrent()
        }

        fun press() {
            model.submitNewTask()
            scope.runCurrent()
        }

        /** The task that the reader was brought to or told of just now. */
        fun shown(): String? {
            val key = if (form == Form.LIST) model.openedTask.value?.taskKey else model.madeTask.value?.taskKey
            process.shell()
            model.forgetMadeTask()
            return key
        }

        fun waitForGuard() = scope.advanceTimeBy(500)

        fun to(slug: String) {
            process.currentWorkspace.set(slug)
            scope.advanceUntilIdle()
        }
    }

    private suspend fun TestScope.arrive(process: TasksProcess) {
        process.channelsApi.channels = { key -> if (key == "WEB") listOf(channel("general").copy(id = CHANNEL)) else emptyList() }
        process.signedInto("team", "other")
        process.loadProjects("other", "SHOP")
        process.loadProjects("team", "WEB", "CORE")
        if (process.messagesApi.server.isEmpty()) process.messagesApi.seed(2)
        process.messages.refreshLatest("$CHANNEL")
        advanceUntilIdle()
    }

    private suspend fun TestScope.world(form: Form): World {
        val world = World(this, TasksProcess(testScheduler), form)
        world.server.serve(world.process.taskApi)
        world.process.currentWorkspace.set("team")
        arrive(world.process)
        world.open()
        return world
    }

    private fun once(vararg forms: Form = Form.entries.toTypedArray(), test: suspend World.() -> Unit) = forms.forEach { form ->
        runTest {
            val world = world(form)
            try {
                world.test()
            } catch (error: AssertionError) {
                throw AssertionError("$form: ${error.message}", error)
            } finally {
                world.process.end()
            }
        }
    }

    // A lost answer and a repeat

    @Test
    fun aRepeatAfterALostAnswerShowsTheTaskThatWasMade() {
        for (fate in listOf(KeyedTasks.Fate.ANSWER_LOST, KeyedTasks.Fate.GATEWAY, KeyedTasks.Fate.NEVER_ARRIVED)) once {
            server.fates += fate
            type("one", "words")
            press()
            assertEquals("$fate", listOf("one", NewTaskNotice.MayExist, null, true), sheet?.run { listOf(title, notice, failure, canSubmit) })
            assertNull(shown())
            assertEquals(1, server.posts.size)

            press()
            assertEquals("$fate", 1, server.made.size)
            assertEquals(1, server.keys.size)
            assertEquals(2, server.posts.size)
            assertNull(sheet)
            assertEquals("WEB-1", shown())
            assertEquals("", process.savedText())
            assertEquals("one row", listOf("WEB-1"), model.ui.value.tasks.lists["WEB"]?.items?.map { it.key })

            open()
            assertEquals(false, sheet?.hasDoubt)
            assertNull(notice)
            type("one", "words")
            press()
            assertEquals("a new sheet makes a new task", 2, server.made.size)
            assertEquals(2, server.keys.size)
        }
    }

    @Test
    fun noAnswerInTimeIsALostOne() = once {
        val out = CompletableDeferred<Unit>()
        server.gate = out
        type("one")
        press()
        scope.advanceTimeBy(30_001)
        scope.runCurrent()
        assertEquals(listOf(NewTaskNotice.MayExist, false), sheet?.run { listOf(notice, submitting) })
        server.gate = null
        press()
        assertEquals(1, server.keys.size)
        assertEquals("WEB-1", shown())
    }

    @Test
    fun aChangedTextAfterALostAnswerSaysWhatIsThere() = once {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        type("two")
        assertEquals(NewTaskNotice.EarlierMayExist, notice)
        type("one")
        assertEquals("as it was sent", NewTaskNotice.MayExist, notice)
        type("two")

        press()
        assertEquals(1, server.keys.size)
        assertEquals(listOf("two", NewTaskNotice.EarlierExists("WEB-1"), "WEB-1", false), sheet?.run { listOf(title, notice, earlierKey, hasDoubt) })
        assertNull(shown())
        type("one")
        assertEquals(NewTaskNotice.SameExists("WEB-1"), notice)
        type("two")
        // The second tap of a double one makes nothing.
        press()
        assertEquals(2, server.posts.size)

        waitForGuard()
        press()
        assertEquals(listOf("one", "two"), server.made.map { it.post.title })
        assertEquals(2, server.keys.size)
        assertEquals("WEB-2", shown())
    }

    @Test
    fun aChangedTextIsMadeWhenNothingWas() = once {
        server.fates += KeyedTasks.Fate.NEVER_ARRIVED
        type("one")
        press()
        type("two")
        press()
        assertEquals(listOf("two"), server.made.map { it.post.title })
        assertEquals(1, server.keys.size)
        assertEquals("WEB-1", shown())
    }

    /** The list is not here, so the press would wait for it, longer than a double tap takes. */
    @Test
    fun theSecondTapOfADoubleOneCountsAsSuchAlsoWhenItWouldWait() = once {
        reused()
        val list = CompletableDeferred<Unit>()
        process.taskApi.list = { _, _ -> list.await(); emptyList() }
        process.tasks.projectRemoved("team", "WEB")
        press()
        assertEquals(false, sheet?.waiting)
        scope.advanceTimeBy(600)
        list.complete(Unit)
        scope.runCurrent()
        assertEquals(2, server.posts.size)
        press()
        assertEquals(3, server.posts.size)
    }

    @Test
    fun theSheetComesBackWithWhatWasSentLast() = once {
        for (text in listOf("one", "two", "one")) {
            server.fates += KeyedTasks.Fate.NEVER_ARRIVED
            type(text)
            press()
        }
        model.dismissNewTask()
        open()
        assertEquals(listOf("one", NewTaskNotice.EarlierMayExist), sheet?.run { listOf(title, notice) })
    }

    @Test
    fun anotherProjectKeepsTheKey() = once(Form.MESSAGE) {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        model.pickNewTaskProject("CORE")
        scope.runCurrent()
        assertEquals(NewTaskNotice.EarlierMayExist, notice)
        press()
        scope.advanceUntilIdle()
        assertEquals(listOf("WEB", "CORE"), server.posts.map { it.project })
        assertEquals(1, server.keys.size)
        assertEquals(1, server.made.size)
        assertEquals(NewTaskNotice.EarlierExists("WEB-1"), notice)
        model.pickNewTaskProject("WEB")
        assertEquals(NewTaskNotice.SameExists("WEB-1"), notice)
    }

    @Test
    fun aTaskThatCannotBeReadIsSaidToBeUnavailable() = once {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        server.isHidden = true
        press()
        assertEquals(listOf("one", NewTaskNotice.EarlierHidden, null), sheet?.run { listOf(title, notice, earlierKey) })
        press()
        assertEquals("no new key without a press after the word", 2, server.posts.size)
        server.isHidden = false
        waitForGuard()
        press()
        assertEquals(2, server.keys.size)
        assertEquals("WEB-2", shown())
    }

    @Test
    fun spacesThatTheServerTakesAwayAreNoChange() = once {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one", "words")
        press()
        type(" one\uFEFF", "words\n")
        assertEquals(NewTaskNotice.MayExist, notice)
        press()
        assertEquals("WEB-1", shown())
        assertEquals(1, server.made.size)
    }

    // Refusals

    @Test
    fun aRefusalFreesTheKeyOnlyWhenNothingIsInDoubt() {
        val table = mapOf(
            KeyedTasks.Fate.FORBIDDEN to NewTaskFailure.FORBIDDEN, KeyedTasks.Fate.BUSY to NewTaskFailure.REFUSED, KeyedTasks.Fate.NEVER_LEFT to NewTaskFailure.OFFLINE,
        )
        for ((fate, failure) in table) once {
            server.fates += fate
            type("one")
            press()
            scope.advanceTimeBy(120_000)
            scope.runCurrent()
            assertEquals("nothing repeats itself", 1, server.posts.size)
            assertEquals(listOf(failure, null, false), sheet?.run { listOf(this.failure, notice, hasDoubt) })

            server.fates += listOf(KeyedTasks.Fate.ANSWER_LOST, fate)
            press()
            assertEquals("a new key", 2, server.keys.size)
            press()
            assertEquals(2, server.keys.size)
            assertEquals(listOf(failure, NewTaskNotice.MayExist), sheet?.run { listOf(this.failure, notice) })
            press()
            assertEquals(2, server.keys.size)
            assertEquals(1, server.made.size)
            assertEquals("WEB-1", shown())
        }
    }

    // The sheet goes

    @Test
    fun aClosedSheetComesBackWithWhatWasSentAndItsKey() {
        for (isOut in listOf(false, true)) once {
            if (isOut) server.gate = CompletableDeferred() else server.fates += KeyedTasks.Fate.ANSWER_LOST
            type("one", "words")
            if (form == Form.MESSAGE) model.pickNewTaskProject("CORE")
            press()
            model.dismissNewTask()
            assertNull(sheet)
            server.gate?.complete(Unit)
            scope.advanceUntilIdle()
            assertNull("a closed sheet tells nothing", shown())
            assertEquals(1, server.made.size)

            open()
            val project = if (form == Form.MESSAGE) "CORE" else "WEB"
            assertEquals(listOf("one", "words", project, NewTaskNotice.MayExist), sheet?.run { listOf(title, details, projectKey, notice) })
            press()
            assertEquals(1, server.made.size)
            assertEquals(1, server.keys.size)
            assertEquals("$project-1", shown())
        }
    }

    @Test
    fun aWindowThatIsGoneLeavesTheKeyToTheNext() {
        for (isOut in listOf(false, true)) once {
            val store = ViewModelStore()
            val first = process.window(SavedStateHandle())
            store.put("tasks", first)
            scope.advanceUntilIdle()
            open(first)
            first.updateNewTaskTitle("one")
            if (isOut) server.gate = CompletableDeferred() else server.fates += KeyedTasks.Fate.ANSWER_LOST
            first.submitNewTask()
            scope.runCurrent()
            store.clear()
            server.gate?.complete(Unit)
            scope.advanceUntilIdle()
            // The window that was there all the time has another text.
            type("two")
            assertEquals(listOf("two", NewTaskNotice.EarlierMayExist), sheet?.run { listOf(title, notice) })
            model.dismissNewTask()
            open()
            assertEquals(listOf("one", NewTaskNotice.MayExist), sheet?.run { listOf(title, notice) })
            press()
            assertEquals(1, server.keys.size)
            assertEquals(1, server.made.size)
            assertEquals("WEB-1", shown())
        }
    }

    @Test
    fun aWorkspaceLeftAndBackKeepsTheKey() = once {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        type("two")
        to("other")
        to("team")
        open()
        assertEquals(listOf("two", NewTaskNotice.EarlierMayExist), sheet?.run { listOf(title, notice) })
        press()
        scope.runCurrent()
        assertEquals(1, server.keys.size)
        assertEquals(NewTaskNotice.EarlierExists("WEB-1"), notice)
    }

    @Test
    fun theSignOutForgetsTheTextAndTheKey() {
        for (isOut in listOf(false, true)) once {
            if (isOut) server.gate = CompletableDeferred() else server.fates += KeyedTasks.Fate.ANSWER_LOST
            type("private")
            press()
            val signIn = process.signIn
            process.tokens.save(null)
            process.tasks.onSignOut()
            process.messages.onSignOut()
            process.projects.onSignOut()
            server.gate?.complete(Unit)
            scope.advanceUntilIdle()
            assertNull(sheet)
            assertEquals("", process.savedText())
            val name = if (form == Form.LIST) "project:WEB" else "message:${source.messageId}"
            assertEquals("not kept in memory either", emptyList<Any>(), process.tasks.attempt(signIn, "team", name).state.value.unanswered)

            process.tokens.save(Tokens("another", "account"))
            scope.arrive(process)
            open()
            assertNotEquals("private", sheet?.title)
            assertEquals(listOf(null, false), sheet?.run { listOf(notice, hasDoubt) })
            type("mine")
            press()
            assertEquals(2, server.keys.size)
        }
    }

    /** The key ends with the process: the sheet says that another press can make a second task. */
    @Test
    fun theNextProcessSaysThatItDoesNotKnow() = once {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        process.end()
        val next = process.reborn()
        server.serve(next.taskApi)
        scope.arrive(next)
        assertEquals(listOf("one", true, false, null), next.sheet?.run { listOf(title, mayExist, hasDoubt, notice) })
        next.viewModel.updateNewTaskTitle("two")
        scope.runCurrent()
        assertEquals("no edit takes it back", true, next.sheet?.mayExist)
        val window = next.window(next.savedNow())
        scope.advanceUntilIdle()
        assertEquals("nor does another window", listOf("two", true), window.newTask.value?.run { listOf(title, mayExist) })
        next.end()
    }

    /** The system took the window only: this process still has the key. */
    @Test
    fun aRestoredWindowOfTheSameProcessHasTheKey() = once {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        val next = process.window(process.savedNow())
        scope.advanceUntilIdle()
        assertEquals(listOf("one", false, NewTaskNotice.MayExist), next.newTask.value?.run { listOf(title, mayExist, notice) })
    }

    /** What the next process says of the text, once its sheet is opened; the saved state is that of [window]. */
    private suspend fun World.afterTheProcess(window: SavedStateHandle = process.saved): List<Any?>? {
        val saved = SavedStateHandle(window.keys().associateWith { window.get<Any?>(it) })
        process.end()
        val next = TasksProcess(scope.testScheduler, process.tokens, saved, process.currentWorkspace, conversationDao = process.conversationDao, messageDao = process.messageDao)
        server.serve(next.taskApi)
        next.currentWorkspace.set("team")
        scope.arrive(next)
        assertNull("nothing comes up by itself", next.sheet)
        open(next.viewModel)
        return next.sheet?.run { listOf(title, mayExist) }.also { next.end() }
    }

    /** The one of a message that is opened without a word typed. */
    private val World.untouched get() = if (form == Form.LIST) "" else "of the message"

    /** The system took the window only, and the new one is in another workspace: the closed text there is still in doubt. */
    @Test
    fun aRestoredWindowKeepsTheDoubtOfAClosedText() = once {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        to("other")
        val saved = process.savedNow()
        val next = process.window(saved)
        scope.advanceUntilIdle()
        assertNull(next.newTask.value)
        assertEquals(listOf("one", true), afterTheProcess(saved))
    }

    /** The sheet was on its way, and the reader went elsewhere. */
    @Test
    fun aSheetThatIsGivenUpKeepsTheDoubt() {
        for (isOut in listOf(false, true)) once(Form.MESSAGE) {
            if (isOut) server.gate = CompletableDeferred() else server.fates += KeyedTasks.Fate.ANSWER_LOST
            type("one")
            press()
            to("other")
            to("team")
            process.conversationDao.beforeObserveChannel = { awaitCancellation() }
            open()
            assertNull(sheet)
            model.leaveMessages()
            process.conversationDao.beforeObserveChannel = {}
            assertEquals(listOf("one", true), afterTheProcess())
        }
    }

    @Test
    fun aTaskThatNobodySawIsInDoubtInTheNextProcess() = once {
        type("one")
        press()
        assertNull(sheet)
        assertEquals(1, server.made.size)
        assertEquals(listOf("one", true), afterTheProcess())
    }

    @Test
    fun aTaskThatWasSeenLeavesNothingBehind() = once {
        type("one")
        press()
        assertEquals("WEB-1", shown())
        assertEquals("", process.savedText())
        assertEquals(listOf(untouched, false), afterTheProcess())
    }

    /** The sheet was opened again before the shell came to the task: it stays, and says which task there is. */
    @Test
    fun anOpenSheetStaysWhenItsTaskIsSeen() = once {
        type("one")
        press()
        open()
        process.shell()
        scope.runCurrent()
        assertEquals(listOf("one", false), sheet?.run { listOf(title, hasDoubt) })
        assertTrue("it is saved", "one" in process.savedText())
    }

    /** What was typed since is in no task: it stays, and only its doubt goes with that of the key. */
    @Test
    fun aTextTypedSinceStaysWhenTheTaskIsSeen() = once {
        type("one")
        press()
        open()
        type("two")
        server.gate = CompletableDeferred()
        press()
        model.dismissNewTask()
        assertNull(sheet)
        process.shell()
        assertEquals(listOf("two", false), afterTheProcess())
    }

    /** A newer request has its own key: that the first task was seen says nothing of it. */
    @Test
    fun theDoubtOfANewerRequestStaysWhenTheFirstTaskIsSeen() = once {
        type("one")
        press()
        open()
        type("two")
        press()
        assertEquals(NewTaskNotice.EarlierExists("WEB-1"), notice)
        waitForGuard()
        server.gate = CompletableDeferred()
        press()
        assertEquals(2, server.keys.size)
        model.dismissNewTask()
        process.shell()
        assertEquals(listOf("two", true), afterTheProcess())
    }

    // What the reader has not seen is in doubt

    /** The answer and the change come together: whichever is first by a few steps, a task nobody was shown is found by the next press. */
    private fun atAnyMoment(change: suspend World.() -> Unit, back: suspend World.() -> Unit, isReused: Boolean = false) {
        val outcomes = mutableSetOf<Boolean>()
        for (form in Form.entries) for (moment in -14..14) {
            Dispatchers.setMain(StandardTestDispatcher())
            runTest {
                val world = world(form)
                var isShown = false
                val shell: Job = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
                    // In another workspace the reader sees nothing of it, whatever is on its way there. The app hears of a switch a few steps later.
                    var heard: String? = "team"
                    launch(StandardTestDispatcher(testScheduler)) { world.process.workspaces.current.collect { heard = it?.slug } }
                    fun isHere() = heard == "team"
                    launch { world.model.openedTask.collect { if (it != null) { isShown = isHere(); world.process.shell() } } }
                    launch { world.model.madeTask.collect { if (it != null) { isShown = isHere(); world.process.shell() } } }
                    launch { world.model.newTask.collect { if (it?.earlierKey != null && isHere()) isShown = true } }
                }
                if (isReused) {
                    world.server.fates += KeyedTasks.Fate.ANSWER_LOST
                    world.type("zero")
                    world.press()
                }
                world.type("one")
                val gate = CompletableDeferred<Unit>()
                world.server.gate = gate
                world.press()
                launch(StandardTestDispatcher(testScheduler)) {
                    if (moment < 0) world.change() else gate.complete(Unit)
                    repeat(abs(moment)) { yield() }
                    if (moment < 0) gate.complete(Unit) else world.change()
                }
                advanceUntilIdle()
                shell.cancel()
                world.server.gate = null
                world.back()
                advanceUntilIdle()
                if (world.sheet == null) world.open()
                val isInDoubt = world.sheet?.hasDoubt == true
                assertTrue("$form $moment: ${world.sheet}", isShown || isInDoubt)
                if (isInDoubt) {
                    assertEquals("one", world.sheet?.title)
                    world.press()
                    advanceUntilIdle()
                    assertEquals("$form $moment", 1, world.server.made.size)
                    assertEquals("$form $moment", 1, world.server.keys.size)
                }
                outcomes += !isInDoubt
                world.process.end()
            }
            Dispatchers.resetMain()
        }
        assertEquals("both ways are met", setOf(true, false), outcomes)
    }

    @Test
    fun aSwitchAroundTheAnswerLosesNoTask() = atAnyMoment({ process.currentWorkspace.set("other") }, { process.currentWorkspace.set("team") })

    @Test
    fun aSheetPutAwayAroundTheAnswerLosesNoTask() = atAnyMoment({ model.dismissNewTask() }, {})

    @Test
    fun aSwitchAroundAUsedKeyLosesNoTask() = atAnyMoment({ process.currentWorkspace.set("other") }, { process.currentWorkspace.set("team") }, isReused = true)

    @Test
    fun aTaskThatNeverGotOnScreenIsInDoubt() = once(Form.LIST) {
        type("one")
        press()
        assertNull(sheet)
        assertEquals("WEB-1", model.openedTask.value?.taskKey)
        // The shell was not quick enough: the workspace is another one.
        to("other")
        assertNull(model.openedTask.value)
        to("team")
        open()
        assertEquals(listOf("one", NewTaskNotice.MayExist), sheet?.run { listOf(title, notice) })
        press()
        assertEquals(1, server.made.size)
        assertEquals("WEB-1", shown())
    }

    /** The shell takes the task a moment after the workspace was left. */
    @Test
    fun aShellThatIsLateShowsNothing() {
        var late = 0
        for (steps in 0..14) {
            Dispatchers.setMain(StandardTestDispatcher())
            runTest {
                val world = world(Form.LIST)
                var heard: String? = "team"
                backgroundScope.launch(StandardTestDispatcher(testScheduler)) { world.process.workspaces.current.collect { heard = it?.slug } }
                world.type("one")
                world.press()
                assertEquals("WEB-1", world.model.openedTask.value?.taskKey)
                world.process.currentWorkspace.set("other")
                repeat(steps) { yield() }
                val isLate = heard == "other"
                if (world.process.shell() && isLate) late++
                world.to("team")
                world.open()
                if (isLate) assertEquals("$steps", listOf("one", NewTaskNotice.MayExist), world.sheet?.run { listOf(title, notice) })
                world.process.end()
            }
            Dispatchers.resetMain()
        }
        assertTrue("it is met", late > 0)
    }

    @Test
    fun aProjectLostMeanwhileLeavesTheDoubt() = once {
        server.gate = CompletableDeferred()
        type("one")
        press()
        server.isHidden = true
        process.tasks.projectRemoved("team", "WEB")
        server.gate?.complete(Unit)
        server.gate = null
        scope.advanceUntilIdle()
        assertNull(shown())
        assertEquals(listOf("one", NewTaskNotice.MayExist), sheet?.run { listOf(title, notice) })
        assertNull(model.ui.value.tasks.cards["WEB-1"]?.item)
    }

    @Test
    fun whatWasTypedMeanwhileStaysBesideTheTask() = once {
        server.gate = CompletableDeferred()
        type("one")
        press()
        model.updateNewTaskTitle("one and more")
        server.gate?.complete(Unit)
        server.gate = null
        scope.runCurrent()
        assertEquals(listOf("one and more", NewTaskNotice.EarlierExists("WEB-1"), false), sheet?.run { listOf(title, notice, hasDoubt) })
        assertNull(shown())
        press()
        assertEquals("a double tap", 1, server.posts.size)
        waitForGuard()
        press()
        assertEquals(2, server.keys.size)
        assertEquals("WEB-2", shown())
    }

    /** Two windows of one process, as while one activity replaces another. */
    @Test
    fun twoSheetsOfTheSameSendOneRequest() = once {
        val other = process.window(SavedStateHandle())
        scope.advanceUntilIdle()
        open(other)
        type("one")
        other.updateNewTaskTitle("one")
        other.updateNewTaskDetails("")
        server.gate = CompletableDeferred()
        press()
        assertEquals(listOf(true, false, false), other.newTask.value?.run { listOf(isCreating, canSubmit, submitting) })
        other.submitNewTask()
        scope.runCurrent()
        assertEquals(1, server.posts.size)
        server.gate?.complete(Unit)
        scope.runCurrent()
        assertEquals("WEB-1", shown())
        assertEquals(NewTaskNotice.SameExists("WEB-1"), other.newTask.value?.notice)
        other.dismissNewTask()
    }

    /** The system may take a window in the background: what came up there was not seen, and the next one asks again. */
    @Test
    fun whatCameUpInTheBackgroundIsInDoubt() {
        for (way in listOf("made", "reused", "typed on")) once {
            if (way == "reused") {
                server.fates += KeyedTasks.Fate.ANSWER_LOST
                type("zero")
                press()
            }
            type("one")
            val gate = CompletableDeferred<Unit>()
            server.gate = gate
            press()
            if (way == "typed on") model.updateNewTaskTitle("one and more")
            process.hide()
            gate.complete(Unit)
            server.gate = null
            scope.advanceUntilIdle()

            val next = process.window(process.savedNow())
            scope.advanceUntilIdle()
            if (next.newTask.value == null) open(next)
            assertEquals(way, if (way == "typed on") "one and more" else "one", next.newTask.value?.title)
            assertEquals(way, true, next.newTask.value?.hasDoubt)
            next.submitNewTask()
            scope.runCurrent()
            assertEquals(way, 1, server.made.size)
            assertEquals(way, 1, server.keys.size)
            assertEquals(way, if (way == "made") null else NewTaskNotice.EarlierExists("WEB-1"), next.newTask.value?.notice)
        }
    }

    /** The app comes back with its window: the task opens, or is told of, as if it had been there. */
    @Test
    fun aTaskMadeInTheBackgroundIsShownOnTheReturn() = once {
        type("one")
        val gate = CompletableDeferred<Unit>()
        server.gate = gate
        press()
        process.hide()
        gate.complete(Unit)
        scope.advanceUntilIdle()
        assertNull(sheet)
        process.show()
        assertEquals("WEB-1", shown())
        open()
        assertEquals(false, sheet?.hasDoubt)
    }

    /** Both workspaces have a project WEB. */
    @Test
    fun aTextAndItsKeyStayInTheirWorkspace() = once(Form.LIST) {
        process.loadProjects("other", "WEB")
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("private")
        press()
        // Nothing but the attempt keeps the text now.
        model.dismissNewTask()
        to("other")
        open()
        assertEquals(listOf("WEB", "", null, false), sheet?.run { listOf(projectKey, title, notice, hasDoubt) })
        type("mine")
        press()
        assertEquals(2, server.keys.size)
        shown()
        to("team")
        open()
        assertEquals(listOf("private", NewTaskNotice.MayExist), sheet?.run { listOf(title, notice) })
    }

    @Test
    fun eachMessageHasItsOwnKey() = once(Form.MESSAGE) {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        model.dismissNewTask()
        model.startTaskFromMessage(source.channelId, "${idOf("message:2")}", "of the second")
        scope.runCurrent()
        assertEquals(listOf("of the second", null, false), sheet?.run { listOf(title, notice, hasDoubt) })
        press()
        assertEquals(2, server.keys.size)
        assertEquals(2, server.made.size)
        assertEquals("WEB-2", shown())
        open()
        assertEquals(listOf("one", NewTaskNotice.MayExist), sheet?.run { listOf(title, notice) })
    }

    @Test
    fun eachFormHasItsOwnKey() = once(Form.LIST) {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        model.dismissNewTask()
        model.startTaskFromMessage(source.channelId, source.messageId, "of the message")
        scope.runCurrent()
        assertEquals(listOf("of the message", null), sheet?.run { listOf(title, notice) })
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        press()
        model.dismissNewTask()
        model.pickProject("CORE")
        scope.advanceUntilIdle()
        open()
        assertEquals(listOf("", null), sheet?.run { listOf(title, notice) })
        assertEquals(2, server.keys.size)
    }

    // "Open WEB-1"

    /** WEB-1 was made of "one", and the sheet holds "two". */
    private fun World.reused() {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        type("two")
        press()
        assertEquals(NewTaskNotice.EarlierExists("WEB-1"), notice)
    }

    @Test
    fun theEarlierTaskOpensAndTheOtherTextWaits() = once {
        reused()
        val cards = process.taskApi.cardCalls.size
        model.openEarlierTask()
        scope.runCurrent()
        assertNull(sheet)
        assertEquals("WEB-1", model.openedTask.value?.taskKey)
        assertEquals("the list has it", cards, process.taskApi.cardCalls.size)
        process.shell()
        open()
        assertEquals(listOf("two", null, false, false), sheet?.run { listOf(title, notice, hasDoubt, mayExist) })
    }

    @Test
    fun theSameTextGoesWithTheOpenedTask() = once {
        reused()
        type("one")
        model.openEarlierTask()
        scope.runCurrent()
        assertEquals("WEB-1", model.openedTask.value?.taskKey)
        process.shell()
        assertEquals("", process.savedText())
        open()
        assertNotEquals("one", sheet?.title)
    }

    /** The list was read before the task was made and could not be read again: the task is asked for itself. */
    private fun World.reusedAndNotHere() {
        process.taskApi.list = { _, _ -> throw httpError(503) }
        reused()
        assertNull(model.ui.value.tasks.lists["WEB"]?.items?.firstOrNull())
    }

    @Test
    fun anEarlierTaskThatIsNotHereIsAskedFor() = once {
        reusedAndNotHere()
        model.openEarlierTask()
        scope.runCurrent()
        assertEquals("WEB-1", model.openedTask.value?.taskKey)
        assertEquals(1, process.taskApi.cardCalls.size)
        assertEquals("nothing is created by it", 2, server.posts.size)
    }

    /** The project comes from the task, not from the form, and nothing is created while it is asked for. */
    @Test
    fun theEarlierTaskOpensInItsOwnProjectAndNothingIsSentMeanwhile() = once(Form.MESSAGE) {
        process.taskApi.list = { _, project -> if (project == "WEB") throw httpError(503) else emptyList() }
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        model.pickNewTaskProject("CORE")
        press()
        assertEquals(listOf("CORE", NewTaskNotice.EarlierExists("WEB-1")), sheet?.run { listOf(projectKey, notice) })
        val gate = CompletableDeferred<Unit>()
        val byKey = process.taskApi.byKey
        process.taskApi.byKey = { slug, project, taskKey -> gate.await(); byKey(slug, project, taskKey) }
        model.openEarlierTask()
        waitForGuard()
        press()
        assertEquals(2, server.posts.size)
        gate.complete(Unit)
        scope.runCurrent()
        assertEquals(listOf(Triple("team", "WEB", "WEB-1")), process.taskApi.cardCalls)
        assertEquals("WEB" to "WEB-1", model.openedTask.value?.run { projectKey to taskKey })
    }

    @Test
    fun onlyARefusalSaysThatTheEarlierTaskIsUnavailable() {
        val table = listOf(
            httpError(404) to null, httpError(403) to null,
            httpError(503) to NewTaskFailure.NOT_OPENED, httpError(429) to NewTaskFailure.NOT_OPENED,
            UnknownHostException() to NewTaskFailure.NOT_OPENED_OFFLINE, null to NewTaskFailure.NOT_OPENED,
        )
        for ((error, failure) in table) once {
            reusedAndNotHere()
            process.taskApi.byKey = { _, _, _ -> throw error ?: awaitCancellation() }
            model.openEarlierTask()
            scope.runCurrent()
            if (error == null) {
                assertEquals(listOf(true, false), sheet?.run { listOf(finding, canSubmit) })
                scope.advanceTimeBy(30_001)
                scope.runCurrent()
            }
            assertEquals("$error", listOf("two", failure, if (failure == null) NewTaskNotice.EarlierHidden else NewTaskNotice.EarlierExists("WEB-1"), true), sheet?.run { listOf(title, this.failure, notice, canSubmit) })
            assertNull(model.openedTask.value)
        }
    }

    /** An older refusal of the card says nothing now, and is not taken for the answer. */
    @Test
    fun aRefusalFromBeforeThePressSaysNothing() = once {
        reusedAndNotHere()
        val route = app.mobile.tasks.TaskRoute("WEB", "WEB-1")
        process.taskApi.byKey = { _, _, _ -> throw httpError(404) }
        process.tasks.readCard("team", route)
        scope.runCurrent()
        assertEquals(true, model.ui.value.tasks.cards["WEB-1"]?.failure?.isLoss)
        process.taskApi.byKey = { _, _, _ -> throw UnknownHostException() }
        model.openEarlierTask()
        scope.runCurrent()
        assertEquals(listOf(NewTaskNotice.EarlierExists("WEB-1"), NewTaskFailure.NOT_OPENED_OFFLINE), sheet?.run { listOf(notice, failure) })
    }

    /** The same while that read is still out: the order of asking decides, not that of the answers, nor what else is asked meanwhile. */
    @Test
    fun aRefusalAskedForBeforeThePressSaysNothing() {
        val table = listOf(
            httpError(404) to listOf(NewTaskNotice.EarlierHidden, null),
            UnknownHostException() to listOf(NewTaskNotice.EarlierExists("WEB-1"), NewTaskFailure.NOT_OPENED_OFFLINE),
            null to listOf(NewTaskNotice.EarlierExists("WEB-1"), NewTaskFailure.NOT_OPENED),
        )
        for ((second, expected) in table) once {
            reusedAndNotHere()
            val gates = List(2) { CompletableDeferred<Unit>() }
            var asked = 0
            process.taskApi.byKey = { _, _, taskKey ->
                if (taskKey != "WEB-1") awaitCancellation()
                val number = asked++
                gates[number].await()
                throw if (number == 0) httpError(404) else checkNotNull(second)
            }
            process.tasks.readCard("team", app.mobile.tasks.TaskRoute("WEB", "WEB-1"))
            scope.runCurrent()
            model.openEarlierTask()
            scope.runCurrent()
            process.tasks.readCard("team", app.mobile.tasks.TaskRoute("CORE", "CORE-9"))
            scope.runCurrent()
            gates[0].complete(Unit)
            scope.runCurrent()
            assertEquals(2, asked)
            assertEquals(true, model.ui.value.tasks.cards["WEB-1"]?.failure?.isLoss)
            if (second != null) gates[1].complete(Unit) else scope.advanceTimeBy(30_001)
            scope.runCurrent()
            assertEquals("$second", expected, sheet?.run { listOf(notice, failure) })
        }
    }

    /** Only a read of this press says that the device is offline: not that of the last one, and not one that was out already. */
    @Test
    fun aPressThatGetsNoAnswerDoesNotRepeatAnOlderFailure() {
        for (isOut in listOf(false, true)) once {
            reusedAndNotHere()
            val gate = CompletableDeferred<Unit>()
            var asked = 0
            process.taskApi.byKey = { _, _, taskKey ->
                if (taskKey != "WEB-1" || asked++ > 0) awaitCancellation()
                if (isOut) gate.await()
                throw UnknownHostException()
            }
            if (isOut) process.tasks.readCard("team", app.mobile.tasks.TaskRoute("WEB", "WEB-1")) else model.openEarlierTask()
            scope.runCurrent()
            if (!isOut) assertEquals(NewTaskFailure.NOT_OPENED_OFFLINE, sheet?.failure)
            model.openEarlierTask()
            scope.runCurrent()
            process.tasks.readCard("team", app.mobile.tasks.TaskRoute("CORE", "CORE-9"))
            scope.runCurrent()
            gate.complete(Unit)
            scope.advanceTimeBy(30_001)
            scope.runCurrent()
            assertEquals(2, asked)
            assertEquals("out $isOut", listOf(NewTaskNotice.EarlierExists("WEB-1"), NewTaskFailure.NOT_OPENED), sheet?.run { listOf(notice, failure) })
        }
    }

    /** The refusal can be from before the reader was let in again. */
    @Test
    fun aRefusalFromBeforeAReturnSaysNothing() = once {
        reusedAndNotHere()
        val gate = CompletableDeferred<Unit>()
        process.taskApi.byKey = { _, _, _ -> gate.await(); throw httpError(404) }
        model.openEarlierTask()
        scope.runCurrent()
        process.tasks.projectAdded("team", "WEB")
        gate.complete(Unit)
        scope.runCurrent()
        assertEquals(listOf(NewTaskNotice.EarlierExists("WEB-1"), NewTaskFailure.NOT_OPENED), sheet?.run { listOf(notice, failure) })
        server.serve(process.taskApi)
        model.openEarlierTask()
        scope.runCurrent()
        assertEquals("WEB-1", model.openedTask.value?.taskKey)
    }

    @Test
    fun anOpeningThatWasOvertakenOpensNothing() {
        for (way in listOf("closed", "switched", "signed out")) once {
            reusedAndNotHere()
            val gate = CompletableDeferred<Unit>()
            val byKey = process.taskApi.byKey
            process.taskApi.byKey = { slug, key, taskKey -> gate.await(); byKey(slug, key, taskKey) }
            model.openEarlierTask()
            scope.runCurrent()
            when (way) {
                "closed" -> model.dismissNewTask()
                "switched" -> process.currentWorkspace.set("other")
                else -> process.tokens.save(null)
            }
            gate.complete(Unit)
            scope.advanceUntilIdle()
            assertNull(way, model.openedTask.value)
            assertNull(way, sheet)
        }
    }

    // The message

    @Test
    fun aRepeatFindsTheTaskOfAMessageThatIsGone() = once(Form.MESSAGE) {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        process.tasks.plaques.noteDeleted(source.messageId)
        server.isMessageGone = true
        scope.runCurrent()
        assertEquals(listOf(TaskSourceState.GONE, false, true), sheet?.run { listOf(source, isBlocked, canSubmit) })
        press()
        assertEquals("WEB-1", shown())
        assertEquals(1, server.made.size)

        open()
        assertEquals(listOf(true, false), sheet?.run { listOf(isBlocked, canSubmit) })
        press()
        assertEquals(NewTaskFailure.SOURCE_GONE, sheet?.failure)
        assertEquals(2, server.posts.size)
    }

    /** Nobody sends a text that they do not see. */
    @Test
    fun aRepeatWaitsWhileTheTextIsHidden() = once(Form.MESSAGE) {
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        type("one")
        press()
        val listed = process.channelsApi.channels
        process.channelsApi.channels = { emptyList() }
        process.conversations.refresh("team")
        scope.runCurrent()
        assertEquals(listOf(TaskSourceState.LOST, true, true), sheet?.run { listOf(source, isBlocked, isHidden) })
        press()
        assertEquals(1, server.posts.size)
        process.channelsApi.channels = listed
        process.conversations.refresh("team")
        process.messages.refreshLatest("$CHANNEL")
        scope.advanceUntilIdle()
        assertEquals(NewTaskNotice.MayExist, notice)
        press()
        assertEquals("WEB-1", shown())
    }

    /** Its event may have been missed: the channel is read again for the plaque. */
    @Test
    fun aLostAnswerHasTheChannelReadAgain() = once(Form.MESSAGE) {
        val doubted = mutableListOf<String>()
        process.tasks.plaques.onDoubt = { doubted += it }
        server.fates += KeyedTasks.Fate.ANSWER_LOST
        press()
        assertEquals(listOf(source.channelId), doubted)
    }

    /** The event of the task says nothing of whose request made it: only the answer to the key does. */
    @Test
    fun theEventOfTheTaskChangesNothingInTheSheet() {
        for (isBefore in listOf(true, false)) once(Form.MESSAGE) {
            fun event() = process.tasks.plaques.hearCreated("team", source, MessageTask("WEB-1", "WEB", "one", "TODO"), 1)
            val gate = CompletableDeferred<Unit>()
            server.gate = gate
            server.fates += KeyedTasks.Fate.ANSWER_LOST
            type("one")
            press()
            if (isBefore) event()
            gate.complete(Unit)
            scope.runCurrent()
            if (!isBefore) event()
            scope.runCurrent()
            assertEquals(listOf("one", NewTaskNotice.MayExist), sheet?.run { listOf(title, notice) })
            press()
            assertEquals("WEB-1", shown())
            assertEquals(1, server.made.size)
            val row = process.messageDao.messages.value.first { it.id == source.messageId }
            assertEquals(listOf("WEB-1"), process.tasks.plaques.shown(row).map { it.key })
        }
    }

    // In random order

    private var repeats = 0
    private var reuses = 0
    private var finds = 0

    private fun scenario(seed: Int) = runTest {
        val random = Random(seed)
        val form = Form.entries.random(random)
        val world = world(form)
        val server = world.server
        val process = world.process
        val log = mutableListOf<String>()
        fun why(what: String) = "seed $seed $form: $what\n" + log.joinToString("\n")
        var presses = 0
        var typed = 0
        var accounts = 0
        /** Tasks that the reader was shown, or told of in the sheet. */
        val told = mutableSetOf<String>()
        val seen = mutableSetOf<String>()
        val former = mutableSetOf<String>()
        var firstOfAccount = 0

        fun look() {
            world.model.openedTask.value?.let { told += it.taskKey }
            world.model.madeTask.value?.let { told += it.taskKey }
            // A shell that is late, or never comes.
            if (random.nextInt(3) > 0) {
                process.shell()
                seen += told
            } else {
                listOfNotNull(world.model.openedTask.value, world.model.madeTask.value).forEach { if (it.taskKey !in seen) told -= it.taskKey }
            }
            val sheet = world.sheet
            sheet?.earlierKey?.let { told += it; reuses++ }
            if (sheet?.notice == NewTaskNotice.EarlierHidden) told += server.made.map { it.taskKey }
            assertTrue(why("posts ${server.posts.size} of $presses presses"), server.posts.size <= presses)
            if (sheet != null) assertFalse(why("text of another account"), sheet.title in former)
            val untold = server.made.drop(firstOfAccount).map { it.taskKey } - told
            if (sheet != null && !sheet.submitting && untold.isNotEmpty()) {
                assertTrue(why("$untold and nothing says so: $sheet"), sheet.hasDoubt)
                finds++
            }
            assertTrue(why("two tasks nobody was told of: $untold"), untold.size <= 1)
        }

        repeat(60) {
            val step = random.nextInt(18)
            log += "${testScheduler.currentTime} step $step ${world.sheet} made=${server.made.map { it.taskKey to it.post.title }} told=$told"
            when (step) {
                0, 1, 2 -> if (world.sheet == null && process.currentWorkspace.slug.value == "team") world.open()
                3, 4 -> if (world.sheet?.isLocked == false) world.type("text ${++typed}.")
                5, 6, 7, 8 -> if (world.sheet != null) {
                    server.fates.clear()
                    server.fates += KeyedTasks.Fate.entries.random(random).takeIf { random.nextBoolean() } ?: KeyedTasks.Fate.ANSWERED
                    if (random.nextInt(3) == 0) server.gate = CompletableDeferred()
                    val before = server.posts.size
                    presses++
                    world.press()
                    if (server.posts.size > before && server.posts.dropLast(1).any { it.key == server.posts.last().key }) repeats++
                }
                9 -> server.gate?.complete(Unit).also { server.gate = null }
                10 -> world.model.dismissNewTask()
                11, 12 -> process.currentWorkspace.set(if (process.currentWorkspace.slug.value == "team") "other" else "team")
                13 -> world.model.openEarlierTask()
                14 -> server.isHidden = random.nextInt(3) == 0
                15 -> world.model.pickNewTaskProject(listOf("WEB", "CORE").random(random))
                16 -> process.tasks.projectRemoved("team", "WEB").also { process.tasks.projectAdded("team", "WEB") }
                17 -> if (random.nextInt(4) == 0) {
                    former += server.posts.map { it.title }.filter { it != "of the message" }
                    server.gate?.complete(Unit)
                    server.gate = null
                    process.tokens.save(null)
                    process.tasks.onSignOut()
                    process.messages.onSignOut()
                    process.projects.onSignOut()
                    advanceUntilIdle()
                    assertEquals(why("saved after the sign-out"), "", process.savedText())
                    firstOfAccount = server.made.size
                    process.tokens.save(Tokens("access ${++accounts}", "refresh $accounts"))
                    process.currentWorkspace.set("team")
                    arrive(process)
                }
            }
            runCurrent()
            look()
            advanceTimeBy(random.nextLong(0, if (random.nextInt(8) == 0) 35_000 else 700))
            runCurrent()
            look()
        }
        process.end()
    }

    @Test
    fun inAnyOrderNoTaskIsMadeTwiceUnseen() {
        for (seed in 1..300) scenario(seed)
        println("random once repeats=$repeats reuses=$reuses finds=$finds")
        assertTrue("$repeats $reuses $finds", repeats > 50 && reuses > 20 && finds > 200)
    }
}
