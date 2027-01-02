package app.mobile

import app.mobile.auth.Tokens
import app.mobile.chats.LiveMessageKind
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.tasks.MessageRef
import app.mobile.tasks.NewTaskController
import app.mobile.tasks.NewTaskFailure
import app.mobile.tasks.NewTaskNotice
import app.mobile.tasks.NewTaskState
import app.mobile.tasks.TaskSourceState
import app.mobile.ui.tasks.TasksViewModel
import java.io.IOException
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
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

/** The table of the sheet "Task from message" and of the word that the task is there (UL-643). */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskFromMessageTest {
    private val source = MessageRef("$CHANNEL", "${idOf("message:1")}")

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun TasksProcess.arrive() {
        channelsApi.channels = { key -> if (key == "WEB") listOf(channel("general").copy(id = CHANNEL)) else emptyList() }
        signedInto("team", "other")
        loadProjects("other", "SHOP")
        loadProjects("team", "WEB", "CORE")
    }

    private suspend fun TestScope.process(): TasksProcess {
        val process = TasksProcess(testScheduler)
        process.currentWorkspace.set("team")
        process.arrive()
        process.messagesApi.seed(3)
        process.messages.refreshLatest("$CHANNEL")
        advanceUntilIdle()
        return process
    }

    private fun TestScope.opened(process: TasksProcess, body: String = "**Fix** it\nplease"): TasksProcess {
        process.viewModel.startTaskFromMessage(source.channelId, source.messageId, body)
        runCurrent()
        assertNotNull(process.sheet)
        return process
    }

    private fun TasksProcess.plaques() = messageDao.messages.value.first { it.id == source.messageId }.let { row -> tasks.plaques.shown(row).map { it.key } }

    private fun TestScope.press(process: TasksProcess) {
        process.viewModel.submitNewTask()
        runCurrent()
    }

    private suspend fun TasksProcess.channelIsGone() {
        channelsApi.channels = { emptyList() }
        conversations.refresh("team")
    }

    @Test
    fun itStartsWithTheMessageAndItsProject() = runTest {
        val process = opened(process())
        assertEquals(listOf("Fix it", "**Fix** it\nplease", "WEB", TaskSourceState.HERE), process.sheet?.run { listOf(title, details, projectKey, source) })
        assertEquals(listOf("CORE", "WEB"), process.viewModel.taskProjects.value?.map { it.key }?.sorted())
    }

    /** Room is asked for the channel's project before the sheet opens. */
    @Test
    fun theSheetDoesNotOpenForAnotherWorkspaceOrReader() = runTest {
        for (way in listOf("workspace", "account")) {
            val process = process()
            val room = CompletableDeferred<Unit>()
            process.conversationDao.beforeChannelRows = { room.await() }
            process.viewModel.startTaskFromMessage(source.channelId, source.messageId, "private")
            if (way == "workspace") process.currentWorkspace.set("other") else process.tokens.save(Tokens("another", "account"))
            runCurrent()
            room.complete(Unit)
            advanceUntilIdle()
            assertNull(way, process.sheet)
            assertEquals(way, "", process.savedText())
            process.end()
        }
    }

    @Test
    fun onePressIsOnePostWithTheMessageAndTheReaderStays() = runTest {
        val process = opened(process())
        repeat(3) { process.viewModel.submitNewTask() }
        advanceUntilIdle()
        assertEquals(listOf(Triple("team", "WEB", idOf("message:1"))), process.taskApi.createCalls.map { (slug, key, request) -> Triple(slug, key, request.sourceMessageId) })
        assertNull(process.sheet)
        assertNull(process.viewModel.openedTask.value)
        assertEquals(listOf("WEB-1"), process.plaques())
        assertEquals("WEB-1", process.viewModel.madeTask.value?.taskKey)
        process.viewModel.openMadeTask()
        runCurrent()
        assertEquals("WEB-1", process.viewModel.openedTask.value?.taskKey)
        assertNull(process.viewModel.madeTask.value)
        assertEquals("", process.savedText())
    }

    /** The project went from the choices, and the message is still there: the request is held back by the project it was made for. */
    @Test
    fun aWaitingTaskDoesNotLeaveForAProjectThatIsNoLongerOffered() = runTest {
        for (isLost in listOf(false, true)) {
            val process = opened(process())
            val token = CompletableDeferred<Unit>()
            var left = 0
            process.taskApi.create = { _, key, request ->
                val asked = askedNow()
                token.await()
                asked.ensureMayLeave()
                left++
                task(project = key, title = request.title)
            }
            press(process)
            if (isLost) {
                process.taskApi.list = { _, _ -> throw httpError(503) }
                process.workspaceApi.projects = { listOf(project("CORE"), project("WEB").copy(canCreateChannel = false)) }
                process.conversations.refresh("team")
                runCurrent()
                assertEquals(listOf("CORE"), process.viewModel.taskProjects.value?.map { it.key })
            }
            token.complete(Unit)
            runCurrent()
            assertEquals(if (isLost) 0 else 1, left)
            if (isLost) assertEquals(listOf("Fix it", null), process.sheet?.run { listOf(title, projectKey) })
        }
    }

    @Test
    fun anotherProjectCanBePickedAndMustBeWhereThereIsNone() = runTest {
        val process = process()
        process.conversationDao.rows.value = process.conversationDao.rows.value.map { it.copy(projectKey = null) }
        opened(process)
        assertNull(process.sheet?.projectKey)
        press(process)
        assertEquals(NewTaskFailure.PROJECT_REQUIRED, process.sheet?.failure)
        assertEquals(0, process.taskApi.createCalls.size)
        process.viewModel.pickNewTaskProject("CORE")
        assertNull(process.sheet?.failure)
        press(process)
        advanceUntilIdle()
        assertEquals(listOf("CORE"), process.taskApi.createCalls.map { it.second })
    }

    @Test
    fun aProjectThatTakesNoTasksIsNotPicked() = runTest {
        val process = opened(process())
        process.workspaceApi.projects = { listOf(project("WEB").copy(canCreateChannel = false), project("CORE")) }
        process.conversations.refresh("team")
        runCurrent()
        assertEquals("Fix it" to null, process.sheet?.let { it.title to it.projectKey })
        process.viewModel.dismissNewTask()
        opened(process)
        assertNull(process.sheet?.projectKey)
    }

    @Test
    fun theProjectAndTheMessageStayWhileTheTaskIsMade() = runTest {
        val process = opened(process())
        val gate = CompletableDeferred<Unit>()
        process.taskApi.create = { _, key, request -> gate.await(); task(project = key, title = request.title) }
        press(process)
        assertTrue(process.sheet!!.isLocked)
        process.viewModel.pickNewTaskProject("CORE")
        assertEquals("WEB", process.sheet?.projectKey)
        // A letter that comes anyway is not lost: the sheet stays with it, and says that the task is there.
        process.viewModel.updateNewTaskTitle("Fix it!")
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("Fix it!", NewTaskNotice.EarlierExists("WEB-1")), process.sheet?.run { listOf(title, notice) })
        assertEquals(listOf("WEB-1"), process.plaques())
        assertNull(process.viewModel.madeTask.value)
    }

    @Test
    fun nothingIsMadeFromAMessageThatIsGone() = runTest {
        for (way in listOf("deleted", "archived", "lost")) {
            val process = opened(process())
            process.viewModel.updateNewTaskTitle("mine")
            when (way) {
                "deleted" -> process.messages.receiveLive(LiveMessageKind.DELETED, serverMessage(1).copy(body = "", version = 2, deletedAt = java.time.OffsetDateTime.parse("2026-12-10T10:00:00Z")))
                "archived" -> process.conversationDao.rows.value = process.conversationDao.rows.value.map { it.copy(archived = true) }
                else -> process.channelIsGone()
            }
            runCurrent()
            val source = mapOf("deleted" to TaskSourceState.GONE, "archived" to TaskSourceState.ARCHIVED, "lost" to TaskSourceState.LOST)[way]
            assertEquals(way, source, process.sheet?.source)
            press(process)
            assertEquals(way, listOf("mine", NewTaskFailure.SOURCE_GONE), process.sheet?.run { listOf(title, failure) })
            assertEquals(way, 0, process.taskApi.createCalls.size)
            process.end()
        }
    }

    @Test
    fun aChannelThatIsBackShowsTheTextAgain() = runTest {
        val process = opened(process())
        process.channelIsGone()
        press(process)
        process.channelsApi.channels = { key -> if (key == "WEB") listOf(channel("general").copy(id = CHANNEL)) else emptyList() }
        process.conversations.refresh("team")
        process.messages.refreshLatest("$CHANNEL")
        advanceUntilIdle()
        assertEquals(listOf("Fix it", TaskSourceState.HERE, null), process.sheet?.run { listOf(title, source, failure) })
    }

    /** Nobody has the channel open: the sheet asks for it, once each time, and on a new connection when that failed. */
    @Test
    fun aChannelThatIsListedAgainIsAskedForByTheSheet() = runTest {
        val process = opened(process())
        val listed = process.channelsApi.channels
        process.viewModel.updateNewTaskTitle("mine")
        process.channelIsGone()
        runCurrent()
        assertEquals(TaskSourceState.LOST, process.sheet?.source)
        val before = process.messagesApi.listArgs.size
        process.messagesApi.listFailure = { httpError(503) }
        process.channelsApi.channels = listed
        repeat(3) { process.conversations.refresh("team") }
        advanceUntilIdle()
        assertEquals("one read", 1, process.messagesApi.listArgs.size - before)
        assertEquals(TaskSourceState.LOST, process.sheet?.source)
        process.messagesApi.listFailure = null
        process.realtime.state.value = app.mobile.realtime.ConnectionState.RECONNECTING
        runCurrent()
        process.realtime.state.value = app.mobile.realtime.ConnectionState.CONNECTED
        advanceUntilIdle()
        assertEquals(listOf("mine", TaskSourceState.HERE), process.sheet?.run { listOf(title, source) })
    }

    /** Nobody throws away a text that they do not see. */
    @Test
    fun aSheetClosedWhileItsTextIsHiddenKeepsIt() = runTest {
        val process = opened(process())
        val listed = process.channelsApi.channels
        process.viewModel.updateNewTaskTitle("mine")
        process.channelIsGone()
        runCurrent()
        process.viewModel.dismissNewTask()
        assertNull(process.sheet)
        process.channelsApi.channels = listed
        process.conversations.refresh("team")
        process.messages.refreshLatest("$CHANNEL")
        advanceUntilIdle()
        assertNull(process.sheet)
        assertEquals("mine", opened(process).sheet?.title)
        process.viewModel.dismissNewTask()
        assertEquals("one that is seen is thrown away", "", process.savedText())
    }

    @Test
    fun projectsThatCouldNotBeReadAreNoLackOfProjects() = runTest {
        val process = TasksProcess(testScheduler)
        process.currentWorkspace.set("team")
        process.channelsApi.channels = { key -> if (key == "WEB") listOf(channel("general").copy(id = CHANNEL)) else emptyList() }
        process.signedInto("team")
        process.conversationDao.rows.value = listOf(ConversationEntity("team", "$CHANNEL", ConversationKind.CHANNEL, "general", false, true, null, null, 0, null, null, null).copy(projectKey = "WEB"))
        process.workspaceApi.projects = { throw httpError(503) }
        runCatching { process.conversations.refresh("team") }
        runCurrent()
        opened(process)
        assertEquals(listOf(null, true, "WEB"), listOf(process.viewModel.taskProjects.value, process.viewModel.taskProjectsFailed.value, process.sheet?.projectKey))
        process.workspaceApi.projects = { listOf(project("WEB"), project("CORE")) }
        process.viewModel.refresh()
        advanceUntilIdle()
        assertEquals(listOf(2, false, "WEB"), listOf(process.viewModel.taskProjects.value?.size, process.viewModel.taskProjectsFailed.value, process.sheet?.projectKey))
    }

    /** The lists say whose workspace a channel is of, before any of its messages is read. */
    @Test
    fun aListOfChannelsTellsWhereTheyAre() = runTest {
        val process = TasksProcess(testScheduler)
        process.currentWorkspace.set("team")
        process.arrive()
        assertTrue(process.tasks.plaques.knowsPlace("$CHANNEL"))
    }

    /** The list of projects went out first, and comes in last: the page knows better. */
    @Test
    fun aListOfProjectsAskedForBeforeAPageHidesNothingOfIt() = runTest {
        val process = process()
        val gate = CompletableDeferred<Unit>()
        process.workspaceApi.projects = { gate.await(); listOf(project("WEB")) }
        process.channelsApi.channels = { listOf(channel("general").copy(id = CHANNEL)) }
        val reading = async { process.conversations.refresh("team") }
        runCurrent()
        process.messagesApi.server[0] = process.messagesApi.server[0].copy(tasks = listOf(app.mobile.api.models.MessagesList200ResponseMessagesInnerTasksInner("CORE-1", "CORE", "TODO", "t")))
        process.messages.refreshLatest("$CHANNEL")
        assertEquals(listOf("CORE-1"), process.plaques())
        gate.complete(Unit)
        reading.await()
        assertEquals(listOf("CORE-1"), process.plaques())
    }

    /** The press waits for the list, and the message goes meanwhile. */
    @Test
    fun aPressThatWaitedAsksForTheMessageAgain() = runTest {
        val process = process()
        val gate = CompletableDeferred<Unit>()
        process.taskApi.list = { _, _ -> gate.await(); emptyList() }
        process.viewModel.pickProject("CORE")
        opened(process)
        process.viewModel.pickNewTaskProject("CORE")
        press(process)
        assertTrue(process.sheet!!.waiting)
        process.tasks.plaques.noteDeleted(source.messageId)
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(NewTaskFailure.SOURCE_GONE, process.sheet?.failure)
        assertEquals(0, process.taskApi.createCalls.size)
    }

    /** The request waits for a new token, and is written again only if it still may, as in `LeavingInterceptor`. */
    @Test
    fun aRepeatAfterA401AsksForTheMessageTheProjectAndTheReaderAgain() = runTest {
        val table = listOf(
            "nothing" to null,
            "deleted" to NewTaskFailure.SOURCE_GONE,
            "archived" to NewTaskFailure.SOURCE_GONE,
            "lost" to NewTaskFailure.SOURCE_GONE,
            "project" to NewTaskFailure.PROJECT_GONE,
            "account" to null,
            "archived behind another workspace" to null,
        )
        for ((way, failure) in table) {
            val process = opened(process())
            val token = CompletableDeferred<Unit>()
            var left = 0
            process.taskApi.create = { _, key, request ->
                val asked = askedNow()
                token.await()
                asked.ensureMayLeave()
                left++
                task(project = key, title = request.title)
            }
            press(process)
            when (way) {
                "deleted" -> process.tasks.plaques.noteDeleted(source.messageId)
                "archived", "archived behind another workspace" -> {
                    if (way != "archived") process.currentWorkspace.set("other")
                    runCurrent()
                    process.conversationDao.rows.value = process.conversationDao.rows.value.map { it.copy(archived = true) }
                }
                "lost" -> process.channelIsGone()
                "project" -> process.tasks.projectRemoved("team", "WEB")
                "account" -> process.tokens.save(null)
            }
            token.complete(Unit)
            advanceUntilIdle()
            assertEquals(way, if (way == "nothing") 1 else 0, left)
            assertEquals(way, failure, process.sheet?.failure)
            if (failure != null) assertEquals(way, listOf("Fix it", false), process.sheet?.run { listOf(title, submitting) })
            process.end()
        }
    }

    /** A repeat may find the task of a message that is gone, but a text that nobody sees is not sent at all (UL-1063). */
    @Test
    fun aRepeatThatWaitsForATokenDoesNotLeaveWithAHiddenText() = runTest {
        val hidden = listOf("lost", "lost for Room only", "lost while Room fails")
        for (way in listOf("nothing", "deleted", "archived") + hidden) {
            val process = opened(process())
            process.taskApi.create = { _, _, _ -> throw IOException("reset") }
            press(process)
            assertEquals(way, true, process.sheet?.hasDoubt)
            val token = CompletableDeferred<Unit>()
            var left = 0
            process.taskApi.create = { _, key, request ->
                val asked = askedNow()
                token.await()
                asked.ensureMayLeave()
                left++
                task(project = key, title = request.title)
            }
            press(process)
            assertEquals(way, true, process.sheet?.submitting)
            when (way) {
                "deleted" -> process.tasks.plaques.noteDeleted(source.messageId)
                "archived" -> process.conversationDao.rows.value = process.conversationDao.rows.value.map { it.copy(archived = true) }
                "lost" -> process.channelIsGone()
                "lost for Room only" -> process.conversationDao.rows.value = process.conversationDao.rows.value.filter { it.id != source.channelId }
                "lost while Room fails" -> {
                    // The sheet is gone, and hears nothing more itself.
                    process.currentWorkspace.set("other")
                    runCurrent()
                    process.conversationDao.beforeObserveChannel = { throw IOException("disk") }
                    process.tasks.plaques.refuse(listOf(source.channelId))
                }
            }
            token.complete(Unit)
            advanceUntilIdle()
            assertEquals(way, if (way in hidden) 0 else 1, left)
            if (process.currentWorkspace.slug.value == "team" && way in hidden) {
                assertEquals(way, listOf("Fix it", NewTaskFailure.SOURCE_GONE, true, false), process.sheet?.run { listOf(title, failure, hasDoubt, submitting) })
            }
            process.end()
        }
    }

    @Test
    fun aRefusalKeepsTheTextAndSaysWhy() = runTest {
        val table = listOf(
            httpError(403, """{"code":"task.source_message_forbidden"}""") to NewTaskFailure.SOURCE_GONE,
            httpError(403, """{"code":"task.write_forbidden"}""") to NewTaskFailure.FORBIDDEN,
            httpError(404) to NewTaskFailure.PROJECT_GONE,
            httpError(422) to NewTaskFailure.REFUSED,
            httpError(429) to NewTaskFailure.REFUSED,
            UnknownHostException() to NewTaskFailure.OFFLINE,
        )
        for ((error, failure) in table) {
            val process = opened(process())
            val reads = process.messagesApi.listArgs.size
            process.taskApi.create = { _, _, _ -> throw error }
            press(process)
            advanceUntilIdle()
            assertEquals("$failure", listOf("Fix it", failure, false), process.sheet?.run { listOf(title, this.failure, mayExist || hasDoubt || notice != null) })
            assertEquals(1, process.taskApi.createCalls.size)
            assertNull(process.viewModel.madeTask.value)
            assertTrue(process.messagesApi.listArgs.size >= reads)
            process.end()
        }
    }

    @Test
    fun withoutAnAnswerTheSheetStaysInDoubtAndThePlaqueShows() = runTest {
        for (error in listOf(IOException("reset"), httpError(503), null)) {
            val process = opened(process())
            process.taskApi.create = { _, key, request ->
                val made = task(project = key, number = 4, title = request.title, description = request.description.orEmpty())
                process.taskApi.list = { _, _ -> listOf(made) }
                throw error ?: awaitCancellation()
            }
            press(process)
            // Its event comes, or the channel's page has it.
            process.tasks.plaques.hearCreated("team", source, app.mobile.data.local.MessageTask("WEB-4", "WEB", "Fix it", "TODO"), 1)
            advanceTimeBy(31_000)
            runCurrent()
            assertEquals("$error", listOf("Fix it", null, NewTaskNotice.MayExist, false), process.sheet?.run { listOf(title, failure, notice, submitting) })
            assertEquals(1, process.taskApi.createCalls.size)
            assertEquals(listOf("WEB-4"), process.plaques())
            assertNull(process.viewModel.madeTask.value)
            process.end()
        }
    }

    @Test
    fun theTaskIsNotToldOfInAnotherWorkspace() = runTest {
        val process = opened(process())
        val gate = CompletableDeferred<Unit>()
        process.taskApi.create = { _, key, request -> gate.await(); task(project = key, title = request.title) }
        press(process)
        process.currentWorkspace.set("other")
        runCurrent()
        gate.complete(Unit)
        advanceUntilIdle()
        assertNull(process.viewModel.madeTask.value)
        assertNull(process.sheet)
        assertEquals(listOf("WEB-1"), process.plaques())
        process.currentWorkspace.set("team")
        advanceUntilIdle()
        assertNull(process.viewModel.madeTask.value)
        // Nobody was told: the text waits with its message, and the next press finds the task.
        assertEquals(listOf("Fix it", NewTaskNotice.MayExist), opened(process).sheet?.run { listOf(title, notice) })
    }

    @Test
    fun theWordOfTheTaskGoesWithItsProjectTheWorkspaceAndTheReader() = runTest {
        for (way in listOf("project", "workspace", "account", "closed")) {
            val process = opened(process())
            press(process)
            assertEquals(way, "WEB-1", process.viewModel.madeTask.value?.taskKey)
            when (way) {
                "project" -> process.tasks.projectRemoved("team", "WEB")
                "workspace" -> process.currentWorkspace.set("other")
                "account" -> process.tokens.save(null)
                else -> process.viewModel.forgetMadeTask()
            }
            runCurrent()
            assertNull(way, process.viewModel.madeTask.value)
            process.currentWorkspace.set("team")
            runCurrent()
            assertNull(way, process.viewModel.madeTask.value)
            process.end()
        }
    }

    /** The project closed before the word of the task came on screen: nobody was told, so what was typed waits. */
    @Test
    fun aWordThatWentUnseenIsNotTakenForSeen() = runTest {
        val process = opened(process())
        press(process)
        process.tasks.projectRemoved("team", "WEB")
        runCurrent()
        assertNull(process.viewModel.madeTask.value)
        val kept = process.savedText()
        assertTrue(kept, "Fix it" in kept)
        process.viewModel.madeTaskShown()
        runCurrent()
        assertEquals(kept, process.savedText())
        process.end()
    }

    /** The list of the project does not answer: that is not waited for. */
    @Test
    fun aMessageThatIsGoneIsSaidAtOnce() = runTest {
        val process = process()
        process.taskApi.list = { _, _ -> awaitCancellation() }
        opened(process)
        process.viewModel.pickNewTaskProject("CORE")
        process.tasks.plaques.noteDeleted(source.messageId)
        press(process)
        assertEquals(listOf(false, NewTaskFailure.SOURCE_GONE), process.sheet?.run { listOf(waiting, failure) })
    }

    @Test
    fun aTaskThatCannotBeShownIsNotToldOf() = runTest {
        val process = process()
        val gate = CompletableDeferred<Unit>()
        process.taskApi.create = { _, key, _ -> gate.await(); task(project = key) }
        val told = mutableListOf<String>()
        val controller = NewTaskController(process.tasks, process.signIn, "team", null, initialState = NewTaskState("title", projectKey = "WEB", source = TaskSourceState.HERE), source = source)
        val pressed = async { controller.submit { route, _ -> told += route.taskKey } }
        runCurrent()
        process.tasks.projectRemoved("team", "WEB")
        gate.complete(Unit)
        assertFalse("the sheet stays, in doubt", pressed.await())
        assertEquals(NewTaskNotice.MayExist, controller.state.value.notice)
        assertEquals(emptyList<String>(), told)
    }

    /** Its project is lost while the task is being made: it exists, and nothing of it is for the reader. */
    @Test
    fun aTaskOfAProjectThatWasLostMeanwhileIsNotToldOf() = runTest {
        val process = opened(process())
        val gate = CompletableDeferred<Unit>()
        process.taskApi.create = { _, key, request -> gate.await(); task(project = key, title = request.title) }
        press(process)
        process.taskApi.list = { _, _ -> throw httpError(404) }
        process.tasks.projectRemoved("team", "WEB")
        gate.complete(Unit)
        advanceUntilIdle()
        assertEquals(listOf("Fix it", true), process.sheet?.run { listOf(title, hasDoubt) })
        assertNull(process.viewModel.madeTask.value)
        assertEquals(emptyList<String>(), process.plaques())
    }

    @Test
    fun theProcessEndsAndTheSheetIsBackWithItsProjectAndMessage() = runTest {
        val process = opened(process())
        process.viewModel.updateNewTaskTitle("mine")
        process.viewModel.pickNewTaskProject("CORE")
        runCurrent()
        // The sheet is there, not on its way: what is done beside it does not end it.
        process.viewModel.pickProject("WEB")
        runCurrent()
        process.end()
        val next = process.reborn()
        next.arrive()
        advanceUntilIdle()
        assertEquals(listOf("mine", "CORE", TaskSourceState.HERE), next.sheet?.run { listOf(title, projectKey, source) })
        assertEquals(0, next.taskApi.createCalls.size)
        press(next)
        advanceUntilIdle()
        assertEquals(listOf("CORE" to idOf("message:1")), next.taskApi.createCalls.map { it.second to it.third.sourceMessageId })
    }

    /** Room says whether the reader may still see the message: until then nothing of the text is there, and then it is at once. */
    @Test
    fun theTextOfARestoredSheetWaitsForTheWordOnItsChannel() = runTest {
        for (way in listOf("here", "lost", "gone on")) {
            val process = opened(process())
            process.viewModel.updateNewTaskTitle("mine")
            runCurrent()
            process.end()
            if (way == "lost") process.conversationDao.rows.value = emptyList()
            val room = CompletableDeferred<Unit>()
            process.conversationDao.beforeObserveChannel = { room.await() }
            val next = process.reborn()
            val seen = mutableListOf<NewTaskState?>()
            val watching = launch(UnconfinedTestDispatcher(testScheduler)) { next.viewModel.newTask.collect { seen += it } }
            next.signedInto("team", "other")
            runCurrent()
            assertEquals(way, listOf<NewTaskState?>(null), seen)
            assertTrue(way, next.savedText().contains("mine"))
            if (way == "gone on") {
                next.currentWorkspace.set("other")
                runCurrent()
            }
            room.complete(Unit)
            runCurrent()
            when (way) {
                "here" -> assertEquals(listOf("mine" to TaskSourceState.HERE), seen.drop(1).map { it?.title to it?.source }.distinct())
                "lost" -> assertEquals(listOf(TaskSourceState.LOST), seen.drop(1).map { it?.source }.distinct())
                else -> {
                    next.currentWorkspace.set("team")
                    runCurrent()
                    assertNull("it is opened from its message", next.sheet)
                    assertEquals("mine", opened(next).sheet?.title)
                }
            }
            watching.cancel()
            next.end()
        }
    }

    private class Watched(val process: TasksProcess, val seen: List<NewTaskState?>, val room: CompletableDeferred<Unit>)

    /** A process whose Room does not say yet who may read the channel, with a text kept for the message. */
    private suspend fun TestScope.waiting(isOpen: Boolean): Watched {
        val process = opened(process())
        process.viewModel.updateNewTaskTitle("mine")
        runCurrent()
        if (!isOpen) {
            process.currentWorkspace.set("other")
            runCurrent()
            process.currentWorkspace.set("team")
            runCurrent()
        }
        process.end()
        val room = CompletableDeferred<Unit>()
        process.conversationDao.beforeObserveChannel = { room.await() }
        val next = process.reborn()
        next.channelsApi.channels = { key -> if (key == "WEB") listOf(channel("general").copy(id = CHANNEL)) else emptyList() }
        next.signedInto("team", "other")
        next.loadProjects("team", "WEB", "CORE")
        runCurrent()
        val seen = mutableListOf<NewTaskState?>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { next.viewModel.newTask.collect { seen += it } }
        return Watched(next, seen, room)
    }

    private fun Watched.press() = process.viewModel.startTaskFromMessage(source.channelId, source.messageId, "words")

    /** The menu is a way to a kept text as well: nothing of it shows before Room said that the reader is in the channel. */
    @Test
    fun aKeptTextOpenedFromTheMenuWaitsForTheWordOnItsChannel() = runTest {
        for (way in listOf("here", "lost")) {
            val watched = waiting(isOpen = false)
            if (way == "lost") watched.process.conversationDao.rows.value = emptyList()
            watched.press()
            runCurrent()
            assertEquals(way, listOf<NewTaskState?>(null), watched.seen)
            watched.room.complete(Unit)
            runCurrent()
            assertEquals(way, listOf("mine" to if (way == "here") TaskSourceState.HERE else TaskSourceState.LOST), watched.seen.drop(1).map { it?.title to it?.source }.distinct())
            watched.process.end()
        }
    }

    /** Whatever the reader does while the sheet is on its way, it does not come over that. */
    @Test
    fun aPressOfTheReaderEndsTheRestore() = runTest {
        val ways = mapOf<String, (TasksViewModel) -> Unit>(
            "closed" to { it.dismissNewTask() },
            "the project's sheet" to { it.startNewTask() },
            "a task" to { it.openTask("WEB", "WEB-1") },
            "a project" to { it.pickProject("CORE") },
        )
        for ((way, act) in ways) {
            val watched = waiting(isOpen = true)
            val process = watched.process
            act(process.viewModel)
            runCurrent()
            val before = process.sheet
            assertNull(way, before?.source)
            watched.room.complete(Unit)
            runCurrent()
            assertEquals(way, before, process.sheet)
            process.viewModel.dismissNewTask()
            // It does not come back by itself later either.
            process.currentWorkspace.set("other")
            runCurrent()
            process.currentWorkspace.set("team")
            runCurrent()
            assertNull(way, process.sheet)
            assertEquals(way, "mine", opened(process).sheet?.title)
            process.end()
        }
    }

    /**
     * However the answer of Room falls between the steps of a sign-out or a switch, before or after it: no sheet, and no
     * text of the last account.
     */
    @Test
    fun aSheetOnItsWayEndsWithItsPlace() {
        for (way in listOf("account", "workspace")) for (steps in -12..12) {
            Dispatchers.resetMain()
            val scheduler = kotlinx.coroutines.test.TestCoroutineScheduler()
            Dispatchers.setMain(kotlinx.coroutines.test.StandardTestDispatcher(scheduler))
            runTest(scheduler) {
                val process = process()
                val room = CompletableDeferred<Unit>()
                process.conversationDao.beforeObserveChannel = { room.await() }
                process.viewModel.startTaskFromMessage(source.channelId, source.messageId, "private")
                runCurrent()
                if (steps < 0) {
                    room.complete(Unit)
                    repeat(-steps) { kotlinx.coroutines.yield() }
                }
                if (way == "account") process.tokens.save(Tokens("another", "account")) else process.currentWorkspace.set("other")
                if (steps >= 0) {
                    repeat(steps) { kotlinx.coroutines.yield() }
                    room.complete(Unit)
                }
                advanceUntilIdle()
                assertNull("$way $steps", process.sheet)
                if (way == "account") assertEquals("$steps", "", process.savedText())
                process.end()
            }
        }
    }

    /** Room answers once with the channel, and has nothing more to say for a while: a second read would show the text of a lost one. */
    @Test
    fun theSheetGoesOnWithTheReadThatOpenedIt() = runTest {
        val process = process()
        var reads = 0
        process.conversationDao.beforeObserveChannel = { reads++ }
        val before = process.conversationDao.rows.subscriptionCount.value
        opened(process)
        assertEquals(1, reads)
        process.channelIsGone()
        runCurrent()
        assertEquals(TaskSourceState.LOST, process.sheet?.source)
        process.viewModel.dismissNewTask()
        runCurrent()
        assertEquals(before, process.conversationDao.rows.subscriptionCount.value)
    }

    /** A press is seen to be taken, and nothing of the text is there. */
    @Test
    fun aSheetThatRoomKeepsWaitingOpensWithoutItsText() = runTest {
        for (way in listOf("source", "project")) {
            val process = process()
            val room = CompletableDeferred<Unit>()
            if (way == "source") process.conversationDao.beforeObserveChannel = { room.await() } else process.conversationDao.beforeChannelRows = { room.await() }
            process.viewModel.startTaskFromMessage(source.channelId, source.messageId, "words")
            advanceTimeBy(499)
            runCurrent()
            assertNull(way, process.sheet)
            advanceTimeBy(2)
            runCurrent()
            assertEquals(way, if (way == "source") TaskSourceState.UNKNOWN to "WEB" else TaskSourceState.HERE to null, process.sheet?.let { it.source to it.projectKey })
            room.complete(Unit)
            runCurrent()
            assertEquals(way, listOf("words", "WEB", TaskSourceState.HERE), process.sheet?.run { listOf(title, projectKey, source) })
            process.end()
        }
    }

    /** What the reader picked while the channel's project was looked up stays, and so does the choice in a kept text. */
    @Test
    fun aProjectThatComesLateTakesNoChoiceAway() = runTest {
        for (way in listOf("picked", "kept")) {
            val process = process()
            if (way == "kept") {
                process.conversationDao.rows.value = process.conversationDao.rows.value.map { it.copy(projectKey = null) }
                opened(process)
                process.currentWorkspace.set("other")
                runCurrent()
                process.currentWorkspace.set("team")
                runCurrent()
                process.conversationDao.rows.value = process.conversationDao.rows.value.map { it.copy(projectKey = "WEB") }
            }
            val room = CompletableDeferred<Unit>()
            process.conversationDao.beforeChannelRows = { room.await() }
            process.viewModel.startTaskFromMessage(source.channelId, source.messageId, "words")
            runCurrent()
            assertEquals("a kept text waits for no project", way == "kept", process.sheet != null)
            advanceTimeBy(501)
            runCurrent()
            if (way == "picked") process.viewModel.pickNewTaskProject("CORE")
            room.complete(Unit)
            runCurrent()
            assertEquals(way, if (way == "picked") "CORE" else null, process.sheet?.projectKey)
            process.end()
        }
    }

    /** The lookup had not ended when the text was put away: nobody chose "no project". The next sheet looks again, also in the next process. */
    @Test
    fun aProjectThatWasNeverLookedUpIsLookedUpByTheNextSheet() = runTest {
        for (way in listOf("workspace", "process", "opened again", "closed unseen")) {
            var process = process()
            val room = CompletableDeferred<Unit>()
            process.conversationDao.beforeChannelRows = { room.await() }
            if (way == "closed unseen") process.conversationDao.beforeObserveChannel = { room.await() }
            process.viewModel.startTaskFromMessage(source.channelId, source.messageId, "words")
            advanceTimeBy(501)
            runCurrent()
            assertEquals(way, null, process.sheet!!.projectKey)
            process.viewModel.updateNewTaskTitle("mine")
            when (way) {
                "workspace" -> process.currentWorkspace.set("other")
                "closed unseen" -> process.viewModel.dismissNewTask()
                else -> {
                    val listed = process.channelsApi.channels
                    process.end()
                    process = process.reborn()
                    process.channelsApi.channels = listed
                    process.conversationDao.beforeChannelRows = {}
                    process.arrive()
                }
            }
            runCurrent()
            process.conversationDao.beforeChannelRows = {}
            process.conversationDao.beforeObserveChannel = {}
            if (way == "workspace") process.currentWorkspace.set("team")
            advanceTimeBy(501)
            runCurrent()
            if (way == "opened again") {
                process.currentWorkspace.set("other")
                runCurrent()
                process.currentWorkspace.set("team")
                runCurrent()
            }
            if (process.sheet == null) process.viewModel.startTaskFromMessage(source.channelId, source.messageId, "words")
            runCurrent()
            assertEquals(way, listOf("mine", "WEB"), process.sheet?.run { listOf(title, projectKey) })
            process.end()
        }
    }

    /** The picked project was taken away while the lookup was still out: neither that answer nor the next lookup picks another. */
    @Test
    fun aPickThatWasTakenAwayIsNotMadeUpByTheLookup() = runTest {
        val process = process()
        val room = CompletableDeferred<Unit>()
        process.conversationDao.beforeChannelRows = { room.await() }
        process.viewModel.startTaskFromMessage(source.channelId, source.messageId, "words")
        advanceTimeBy(501)
        runCurrent()
        process.viewModel.pickNewTaskProject("CORE")
        process.workspaceApi.projects = { listOf(project("WEB")) }
        process.conversations.refresh("team")
        runCurrent()
        assertEquals(null, process.sheet!!.projectKey)
        room.complete(Unit)
        runCurrent()
        assertEquals(null, process.sheet!!.projectKey)
        process.currentWorkspace.set("other")
        runCurrent()
        process.currentWorkspace.set("team")
        runCurrent()
        assertEquals(null, opened(process).sheet!!.projectKey)
    }

    /** Another tab or screen: the sheet does not come over it, neither by a press nor by the restore. One that is there stays. */
    @Test
    fun leavingTheMessagesEndsASheetOnItsWay() = runTest {
        for (isOpen in listOf(true, false)) {
            val watched = waiting(isOpen)
            if (!isOpen) watched.press()
            watched.process.viewModel.leaveMessages()
            watched.room.complete(Unit)
            advanceUntilIdle()
            assertEquals("$isOpen", emptyList<Any>(), watched.seen.filterNotNull())
            watched.press()
            runCurrent()
            assertEquals("the text waits for its message", "mine", watched.process.sheet?.title)
            watched.process.viewModel.leaveMessages()
            runCurrent()
            assertEquals("$isOpen", "mine", watched.process.sheet?.title)
            watched.process.end()
        }
    }

    /** The sheet knows the message from before: a press is not lost because Room fails now, and the server says the rest. */
    @Test
    fun aPressWhileRoomFailsGoesByWhatIsKnown() = runTest {
        val process = opened(process())
        process.conversationDao.beforeObserveChannel = { throw IOException("disk") }
        press(process)
        advanceUntilIdle()
        assertEquals(1, process.taskApi.createCalls.size)
        assertNull(process.sheet)
    }

    /** The one that the restore was about: opened by hand and closed, it stays closed. */
    @Test
    fun aSheetOpenedByHandAndClosedIsNotRestored() = runTest {
        val watched = waiting(isOpen = true)
        watched.press()
        runCurrent()
        watched.room.complete(Unit)
        runCurrent()
        assertEquals("mine", watched.process.sheet?.title)
        watched.process.viewModel.dismissNewTask()
        advanceUntilIdle()
        assertNull(watched.process.sheet)
        assertEquals("", watched.process.savedText())
        assertEquals("one sheet", 1, watched.seen.filterNotNull().map { it.title }.distinct().size)
    }

    /** Two presses before the first sheet is there: the last one counts. */
    @Test
    fun aSheetOnItsWayGivesWayToTheNextOne() = runTest {
        val watched = waiting(isOpen = false)
        watched.press()
        watched.process.viewModel.startTaskFromMessage(source.channelId, "${idOf("message:2")}", "second")
        watched.room.complete(Unit)
        runCurrent()
        assertEquals(setOf("second"), watched.seen.filterNotNull().map { it.title }.toSet())
    }

    /** The sheet is there without its text, sends nothing, and shows the text when Room answers again. */
    @Test
    fun whileRoomFailsTheTextIsHidden() = runTest {
        val process = opened(process())
        process.viewModel.updateNewTaskTitle("mine")
        process.currentWorkspace.set("other")
        runCurrent()
        process.currentWorkspace.set("team")
        runCurrent()
        try {
            process.conversationDao.beforeObserveChannel = { throw IOException("disk") }
            process.viewModel.startTaskFromMessage(source.channelId, source.messageId, "words")
            advanceTimeBy(501)
            runCurrent()
            assertEquals(listOf(TaskSourceState.UNKNOWN, true, false), process.sheet?.run { listOf(source, isHidden, isSourceGone) })
            press(process)
            assertEquals(0, process.taskApi.createCalls.size)
            process.viewModel.dismissNewTask()
            assertTrue("what is not seen is not thrown away", process.savedText().contains("mine"))
            process.viewModel.startTaskFromMessage(source.channelId, source.messageId, "words")
            advanceTimeBy(501)
            runCurrent()
            process.conversationDao.beforeObserveChannel = {}
            advanceTimeBy(1_001)
            runCurrent()
            assertEquals(listOf("mine", TaskSourceState.HERE), process.sheet?.run { listOf(title, source) })
        } finally {
            // The sheet asks Room on for as long as it is there.
            process.end()
        }
    }

    @Test
    fun aProcessThatEndsWithThePostOutWarns() = runTest {
        val process = opened(process())
        process.taskApi.create = { _, _, _ -> awaitCancellation() }
        press(process)
        process.end()
        val next = process.reborn()
        next.arrive()
        advanceUntilIdle()
        assertEquals(listOf("Fix it", true, false), next.sheet?.run { listOf(title, mayExist, submitting) })
        assertEquals(0, next.taskApi.createCalls.size)
    }

    @Test
    fun eachMessageHasItsOwnTextAndTheProjectsSheetAnother() = runTest {
        val process = opened(process())
        process.viewModel.updateNewTaskTitle("of the first")
        process.currentWorkspace.set("other")
        advanceUntilIdle()
        process.currentWorkspace.set("team")
        advanceUntilIdle()
        assertNull(process.sheet)
        assertEquals("of the first", opened(process).sheet?.title)
        // The sheet of one is open: another one does not take its place.
        process.viewModel.startTaskFromMessage(source.channelId, "${idOf("message:2")}", "second")
        runCurrent()
        assertEquals("of the first", process.sheet?.title)
        process.viewModel.dismissNewTask()
        process.viewModel.startTaskFromMessage(source.channelId, "${idOf("message:2")}", "second")
        runCurrent()
        assertEquals("second", process.sheet?.title)
        process.viewModel.dismissNewTask()
        process.viewModel.startNewTask()
        assertEquals("" to null, process.sheet?.let { it.title to it.source })
    }

    @Test
    fun theSignOutErasesTheTextAndSendsNothing() = runTest {
        val process = process()
        process.taskApi.list = { _, _ -> awaitCancellation() }
        opened(process)
        process.viewModel.pickNewTaskProject("CORE")
        press(process)
        process.tokens.save(null)
        advanceUntilIdle()
        assertNull(process.sheet)
        assertEquals("", process.savedText())
        process.tokens.save(Tokens("another", "account"))
        advanceUntilIdle()
        assertEquals(0, process.taskApi.createCalls.size)
        assertFalse(process.savedText().contains("Fix it"))
    }
}
