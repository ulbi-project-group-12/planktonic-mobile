package app.mobile

import app.mobile.api.models.NotificationList200ResponseItemsInnerActor
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.api.models.TaskUpdateRequest
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.tasks.Place
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskSaveFailure
import app.mobile.tasks.TaskTrouble
import app.mobile.tasks.UnsavedTasks
import app.mobile.tasks.WorkspaceTasks
import app.mobile.tasks.base
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The saves of a card's fields against the repository (UL-637). A = LOW, the base; B = HIGH, mine; X = URGENT, somebody else's. */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskEditingTest {
    private val api = FakeTasksApi()
    private val tokens = signedInStore()
    private val signIn = tokens.current.signIn
    private val route = TaskRoute("WEB", "WEB-1")
    private val high = TaskFieldValue.Priority("HIGH")

    /** What a read says, and what the PATCHes answer one after another; the last one stays. */
    private var server = on(3)
    private var answers = ArrayDeque<suspend (TaskUpdateRequest) -> TaskList200ResponseInner>()

    private fun on(version: Int, priority: String = "LOW", title: String = "A", assignee: String? = null) = task(
        version = version, priority = priority, title = title,
        assignee = assignee?.let { NotificationList200ResponseItemsInnerActor(idOf("person:$it"), it) },
    )

    private fun answer(vararg next: suspend (TaskUpdateRequest) -> TaskList200ResponseInner) { answers = ArrayDeque(next.toList()) }
    private fun conflict(task: TaskList200ResponseInner): Nothing = throw httpError(409, conflictBody(task))
    private fun refuse(status: Int, code: String): Nothing = throw httpError(status, """{"code":"$code"}""")

    private val TaskRepository.state: WorkspaceTasks get() = current(signIn, "team")
    private val TaskRepository.mine: UnsavedTasks get() = unsaved(Place(signIn, "team"))!!
    private val TaskRepository.item: TaskItem? get() = state.item(route)
    private val TaskRepository.row: TaskItem? get() = state.rows("WEB")?.firstOrNull { it.key == "WEB-1" }
    private fun TaskRepository.edit(field: TaskField = TaskField.PRIORITY) = state.edits["WEB-1"]?.get(field)
    private fun TaskRepository.pick(value: TaskFieldValue = high) = mine.save(route, value, item!!.base(value.field))
    private fun TaskRepository.failure(field: TaskField = TaskField.PRIORITY) = (edit(field)?.trouble as? TaskTrouble.Failed)?.failure
    private fun TaskRepository.retry() = mine.retry(route, TaskField.PRIORITY, item!!.base(TaskField.PRIORITY))

    private fun test(body: suspend TestScope.(TaskRepository) -> Unit) = runTest {
        val tasks = TaskRepository(SessionApi(api), SessionApi(api), tokens.signIns, CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)))
        server = on(3)
        left.clear()
        api.list = { _, _ -> listOf(server) }
        api.byKey = { _, _, _ -> server }
        api.update = { _, _, request -> (if (answers.size > 1) answers.removeFirst() else answers.first())(request) }
        tasks.activate(signIn, "team")
        open(tasks)
        body(tasks)
        runCurrent()
        assertFalse(tasks.store(signIn, "team").isReading)
    }

    private fun TestScope.open(tasks: TaskRepository) {
        tasks.show("team", route)
        tasks.readList("team", "WEB")
        tasks.readCard("team", route)
        tasks.readChoices("team", "WEB")
        runCurrent()
    }

    /** The PATCH waits for the result. */
    private fun hold(): CompletableDeferred<suspend () -> TaskList200ResponseInner> {
        val held = CompletableDeferred<suspend () -> TaskList200ResponseInner>()
        answer({ held.await()() })
        return held
    }

    // An answer

    /** No read of the task answers: the plaques under messages know it from the save alone (UL-643). */
    @Test
    fun theAnswerToASaveTellsThePlaques() = test { tasks ->
        val row = reactionRow().copy(id = "m", channelId = "general")
        fun shown() = tasks.plaques.shown(row).map { it.title }
        tasks.plaques.place("team", listOf("general"))
        tasks.plaques.hearCreated("team", app.mobile.tasks.MessageRef("general", "m"), app.mobile.data.local.MessageTask("WEB-1", "WEB", "first", "TODO"), 3)
        assertEquals(listOf("first"), shown())
        val reads = CompletableDeferred<Unit>()
        api.byKey = { _, _, _ -> reads.await(); refuse(404, "task.not_found") }
        api.list = { _, _ -> reads.await(); emptyList() }
        answer({ on(4, "HIGH").copy(title = "from the save") })
        tasks.pick()
        runCurrent()
        assertEquals(listOf("from the save"), shown())
        answer({ refuse(404, "task.not_found") })
        tasks.mine.save(route, TaskFieldValue.Priority("URGENT"), tasks.item!!.base(TaskField.PRIORITY))
        runCurrent()
        assertEquals(emptyList<String>(), shown())
        reads.complete(Unit)
    }

    /** Its workspace was left meanwhile: no list and no card is there to tell of the loss. */
    @Test
    fun theRefusalOfASaveInAWorkspaceThatWasLeftTellsThePlaques() = test { tasks ->
        val row = reactionRow().copy(id = "m", channelId = "general")
        tasks.plaques.place("team", listOf("general"))
        tasks.plaques.hearCreated("team", app.mobile.tasks.MessageRef("general", "m"), app.mobile.data.local.MessageTask("WEB-1", "WEB", "t", "TODO"), 3)
        val held = hold()
        tasks.pick()
        runCurrent()
        tasks.activate(signIn, "other")
        assertEquals(1, tasks.plaques.shown(row).size)
        held.complete { refuse(404, "task.not_found") }
        runCurrent()
        assertEquals(0, tasks.plaques.shown(row).size)
    }

    @Test
    fun aValueIsShownAtOnceOnCardAndRowAndTheAnswerReplacesIt() = test { tasks ->
        val held = hold()
        tasks.pick()
        runCurrent()
        assertEquals("HIGH", tasks.item?.priority)
        assertEquals("HIGH", tasks.row?.priority)
        assertEquals("the server's copy stays as it was", "LOW", tasks.state.server(route)?.priority)
        assertTrue(tasks.edit()!!.isSaving)
        assertEquals(listOf(TaskUpdateRequest(3, priority = TaskUpdateRequest.Priority.HIGH)), api.updates.toList())
        val reads = api.cardCalls.size
        server = on(4, "HIGH")
        held.complete { on(4, "HIGH") }
        runCurrent()
        assertNull(tasks.edit())
        assertEquals(4, tasks.item?.version)
        assertEquals(4, tasks.row?.version)
        assertEquals("the card is read once more", reads + 1, api.cardCalls.size)
    }

    @Test
    fun oneFieldHasOneSaveAtATimeAndTwoFieldsKeepEachOthersValue() = test { tasks ->
        val first = CompletableDeferred<Unit>()
        val second = CompletableDeferred<Unit>()
        answer({ first.await(); on(4, "HIGH") }, { second.await(); conflict(on(4, "HIGH")) }, { on(5, "HIGH", assignee = "Ada") })
        val ada = tasks.state.people["WEB"]!!.items!!.first()
        assertTrue(tasks.pick())
        assertFalse(tasks.pick(TaskFieldValue.Priority("URGENT")))
        assertTrue(tasks.pick(TaskFieldValue.Assignee(ada)))
        runCurrent()
        assertEquals(2, api.updates.size)
        server = on(4, "HIGH")
        first.complete(Unit)
        runCurrent()
        assertEquals("HIGH" to "Ada", tasks.item!!.priority to tasks.item!!.assignee?.name)
        server = on(5, "HIGH", assignee = "Ada")
        second.complete(Unit)
        runCurrent()
        assertEquals("sent again at the newer version", listOf(3, 3, 4), api.updates.map { it.version })
        assertEquals("HIGH" to "Ada", tasks.item!!.priority to tasks.item!!.assignee?.name)
        assertTrue(tasks.state.edits.isEmpty())
    }

    @Test
    fun theValueAlreadyShownSendsNothingAndSettlesAFailure() = test { tasks ->
        answer({ throw UnknownHostException() })
        tasks.pick()
        runCurrent()
        assertEquals(TaskSaveFailure.OFFLINE, tasks.failure())
        tasks.pick(TaskFieldValue.Priority("LOW"))
        runCurrent()
        assertNull(tasks.edit())
        assertEquals(1, api.updates.size)
    }

    // A conflict

    /** The answers to a save carry the source as a read does: without ids when its channel cannot be read. */
    @Test
    fun anAnswerWhoseSourceIsHiddenIsReadLikeAnyOther() = test { tasks ->
        val hidden = on(5, "URGENT").copy(sourceMessage = hiddenTaskSource())
        assertTrue(conflictBody(hidden).contains("\"channelId\":null"))
        server = hidden
        answer({ conflict(hidden) }, { on(6, "HIGH").copy(sourceMessage = hiddenTaskSource()) })
        tasks.pick()
        runCurrent()
        assertEquals(TaskTrouble.Conflict, tasks.edit()?.trouble)
        assertEquals("URGENT", tasks.item?.priority)
        server = on(6, "HIGH").copy(sourceMessage = hiddenTaskSource())
        tasks.retry()
        runCurrent()
        assertNull(tasks.edit())
        assertEquals(listOf(6, "HIGH"), tasks.item?.run { listOf(version, priority) })
        assertNull(tasks.state.cards["WEB-1"]?.source?.openChannelId)
    }

    @Test
    fun aConflictShowsTheirsAndRetrySavesMineOverIt() = test { tasks ->
        server = on(5, "URGENT")
        answer({ conflict(on(5, "URGENT")) }, { on(6, "HIGH") })
        tasks.pick()
        runCurrent()
        assertEquals(TaskTrouble.Conflict, tasks.edit()?.trouble)
        assertEquals(high, tasks.edit()?.value)
        assertEquals("URGENT", tasks.item?.priority)
        assertEquals("URGENT", tasks.row?.priority)
        assertTrue(tasks.state.hasUnsaved("WEB-1"))
        server = on(6, "HIGH")
        tasks.retry()
        runCurrent()
        assertEquals(listOf(3, 5), api.updates.map { it.version })
        assertNull(tasks.edit())
        assertEquals("HIGH", tasks.item?.priority)
    }

    @Test
    fun aLateConflictWithMyValueIsNoSuccessOnceItWasSeenReplaced() = test { tasks ->
        val held = hold()
        tasks.pick()
        runCurrent()
        server = on(5, "URGENT")
        tasks.readCard("team", route)
        runCurrent()
        held.complete { conflict(on(4, "HIGH")) }
        runCurrent()
        assertEquals(TaskTrouble.Conflict, tasks.edit()?.trouble)
        assertEquals(high, tasks.edit()?.value)
        assertEquals("URGENT", tasks.item?.priority)
    }

    /** The old value does not flash between the reader's and the server's. */
    @Test
    fun theOldValueIsNotShownBetweenTheSaveAndItsAnswer() {
        val ends = mapOf<() -> TaskList200ResponseInner, List<String?>>(
            { on(4, "HIGH").also { server = it } } to listOf("LOW", "HIGH"),
            { on(5, "URGENT").let { server = it; conflict(it) } } to listOf("LOW", "HIGH", "URGENT"),
            { api.byKey = { _, _, _ -> refuse(404, "task.not_found") }; api.list = { _, _ -> emptyList() }; refuse(404, "task.not_found") }
                to listOf("LOW", "HIGH", null),
        )
        for ((end, expected) in ends) test { tasks ->
            val shown = mutableListOf<String?>()
            val watch = CoroutineScope(UnconfinedTestDispatcher(testScheduler)).launch {
                tasks.state(signIn, "team").collect { state -> state.item(route)?.priority.let { if (shown.isEmpty() || shown.last() != it) shown += it } }
            }
            answer({ end() })
            tasks.pick()
            runCurrent()
            watch.cancel()
            assertEquals(expected, shown)
        }
    }

    @Test
    fun aRetryThatIsOutIsNotSentTwice() = test { tasks ->
        server = on(5, "URGENT")
        answer({ conflict(on(5, "URGENT")) })
        tasks.pick()
        runCurrent()
        val held = hold()
        repeat(2) {
            tasks.retry()
            runCurrent()
        }
        assertEquals(2, api.updates.size)
        server = on(6, "HIGH")
        held.complete { on(6, "HIGH") }
        runCurrent()
        assertNull(tasks.edit())
    }

    @Test
    fun dismissKeepsTheirs() = test { tasks ->
        server = on(5, "URGENT")
        answer({ conflict(on(5, "URGENT")) })
        tasks.pick()
        tasks.mine.dismiss(route, TaskField.PRIORITY)
        assertNotNull("a save that is out is not dismissed", tasks.edit())
        runCurrent()
        tasks.mine.dismiss(route, TaskField.PRIORITY)
        assertNull(tasks.edit())
        assertEquals("URGENT", tasks.item?.priority)
        assertEquals(1, api.updates.size)
    }

    @Test
    fun sendingAgainAfterAConflictHasALimit() = test { tasks ->
        var version = 3
        answer({ conflict(on(++version)) })
        tasks.pick()
        server = on(7)
        runCurrent()
        assertEquals(listOf(3, 4, 5, 6), api.updates.map { it.version })
        assertEquals(TaskSaveFailure.TASK_CHANGED, tasks.failure())
        assertEquals("LOW", tasks.item?.priority)
    }

    @Test
    fun aConflictWithoutThisTaskIsAFailure() = test { tasks ->
        answer({ conflict(task(number = 2, version = 9, priority = "HIGH")) }, { throw httpError(409, "{}") })
        repeat(2) {
            if (it == 0) tasks.pick() else tasks.retry()
            runCurrent()
            assertEquals(TaskSaveFailure.UNAVAILABLE, tasks.failure())
            assertEquals(on(3).title, tasks.item?.title)
        }
    }

    @Test
    fun theAnswerOfAnotherTaskIsNotTaken() = test { tasks ->
        answer({ task(number = 2, version = 9, priority = "HIGH") })
        tasks.pick()
        runCurrent()
        assertEquals(3, tasks.item?.version)
        assertEquals(TaskSaveFailure.NO_ANSWER, tasks.failure())
        api.byKey = { _, _, _ -> task(number = 2, version = 9) }
        tasks.readCard("team", route)
        runCurrent()
        assertEquals("WEB-1", tasks.item?.key)
        assertEquals(TaskFailure.UNAVAILABLE, tasks.state.cards["WEB-1"]?.failure)
    }

    // No clear answer

    @Test
    fun aLostAnswerIsSettledByAReadThatShowsTheValue() = test { tasks ->
        server = on(4, "HIGH")
        answer({ throw SocketTimeoutException() })
        tasks.pick()
        runCurrent()
        assertNull(tasks.edit())
        assertEquals("HIGH", tasks.item?.priority)
    }

    @Test
    fun aListThatShowsTheValueSettlesItToo() = test { tasks ->
        answer({ throw SocketTimeoutException() })
        tasks.pick()
        runCurrent()
        server = on(4, "HIGH")
        tasks.readList("team", "WEB")
        runCurrent()
        assertNull(tasks.edit())
    }

    @Test
    fun aRetryAfterALostAnswerUsesTheSameBase() = test { tasks ->
        answer({ throw SocketTimeoutException() }, { conflict(on(4, "URGENT")) })
        tasks.pick()
        runCurrent()
        assertTrue(tasks.edit()!!.mayBeSaved)
        assertEquals("LOW", tasks.item?.priority)
        server = on(4, "URGENT")
        tasks.taskUpdated("team", "WEB", "WEB-1")
        runCurrent()
        assertFalse("version 4 is somebody else's", tasks.edit()!!.mayBeSaved)
        tasks.retry()
        runCurrent()
        assertEquals(listOf(3, 3), api.updates.map { it.version })
        assertEquals("what was changed meanwhile shows as a conflict", TaskTrouble.Conflict, tasks.edit()?.trouble)
    }

    @Test
    fun myOwnLostValueIsNoConflictWithMyself() = test { tasks ->
        answer({ throw httpError(503) }, { conflict(on(4, "HIGH")) }, { on(5, "MEDIUM") })
        tasks.pick()
        runCurrent()
        tasks.pick(TaskFieldValue.Priority("MEDIUM"))
        server = on(5, "MEDIUM")
        runCurrent()
        assertEquals(listOf(3, 3, 4), api.updates.map { it.version })
        assertNull(tasks.edit())
    }

    @Test
    fun anAttemptThatNeverLeftProvesNothingAndIsNotReadAfter() = test { tasks ->
        answer({ throw UnknownHostException() }, { conflict(on(4, "HIGH")) })
        val reads = api.cardCalls.size
        tasks.pick()
        runCurrent()
        assertEquals(TaskSaveFailure.OFFLINE, tasks.failure())
        assertFalse(tasks.edit()!!.mayBeSaved)
        assertEquals(reads, api.cardCalls.size)
        server = on(4, "HIGH")
        tasks.pick(TaskFieldValue.Priority("MEDIUM"))
        runCurrent()
        assertEquals("HIGH came from somebody else", TaskTrouble.Conflict, tasks.edit()?.trouble)
    }

    @Test
    fun aLaterFailureDoesNotTakeBackThatTheValueMayBeSaved() = test { tasks ->
        answer({ throw IOException("lost") }, { throw UnknownHostException() }, { throw httpError(429) })
        tasks.pick()
        for (failure in listOf(TaskSaveFailure.NO_ANSWER, TaskSaveFailure.OFFLINE, TaskSaveFailure.TOO_MANY)) {
            runCurrent()
            assertEquals(failure, tasks.failure())
            assertTrue("$failure", tasks.edit()!!.mayBeSaved)
            tasks.retry()
        }
        runCurrent()
    }

    @Test
    fun tooManyRequestsAreNotAnsweredByAnother() = test { tasks ->
        answer({ throw httpError(429) })
        val reads = api.cardCalls.size
        tasks.pick()
        runCurrent()
        assertEquals(TaskSaveFailure.TOO_MANY, tasks.failure())
        assertEquals(reads, api.cardCalls.size)
        assertEquals(1, api.updates.size)
    }

    // A refused value

    @Test
    fun aRefusedValueHasNoRetryAndItsChoicesAreReadAgain() = test { tasks ->
        val (columns, people) = api.columnCalls.size to api.peopleCalls.size
        answer({ refuse(400, "task.assignee_not_member") }, { refuse(400, "task.column_not_in_project") }, { refuse(403, "task.write_forbidden") })
        tasks.pick(TaskFieldValue.Assignee(tasks.state.people["WEB"]!!.items!!.last()))
        runCurrent()
        assertEquals(TaskSaveFailure.NOT_A_MEMBER, tasks.failure(TaskField.ASSIGNEE))
        assertEquals(people + 1, api.peopleCalls.size)
        tasks.pick(TaskFieldValue.Status(tasks.state.columns["WEB"]!!.items!!.last()))
        runCurrent()
        assertEquals(TaskSaveFailure.NO_SUCH_COLUMN, tasks.failure(TaskField.STATUS))
        assertEquals(columns + 1, api.columnCalls.size)
        tasks.pick()
        runCurrent()
        assertEquals(TaskSaveFailure.FORBIDDEN, tasks.failure())
        assertEquals("the card stays readable", "LOW", tasks.item?.priority)
        tasks.retry()
        runCurrent()
        assertEquals("nothing to repeat", 3, api.updates.size)
    }

    @Test
    fun aTaskGoneByASaveIsOffTheScreenUntilAReadAskedLater() = test { tasks ->
        val held = hold()
        val read = CompletableDeferred<Unit>()
        tasks.pick()
        runCurrent()
        api.byKey = { _, _, _ -> read.await(); on(3) }
        tasks.readCard("team", route)
        runCurrent()
        val later = CompletableDeferred<Unit>()
        api.list = { _, _ -> later.await(); listOf(on(3)) }
        held.complete { refuse(404, "task.not_found") }
        runCurrent()
        assertNull(tasks.item)
        assertNull(tasks.row)
        assertNull(tasks.edit())
        assertEquals(TaskFailure.TASK_GONE, tasks.state.cards["WEB-1"]?.failure)
        api.byKey = { _, _, _ -> later.await(); on(3) }
        read.complete(Unit)
        runCurrent()
        assertNull("asked before the refusal", tasks.item)
        later.complete(Unit)
        runCurrent()
        assertEquals("LOW", tasks.item?.priority)
        assertEquals("the row is read again too", "LOW", tasks.row?.priority)
    }

    @Test
    fun aRefusedSaveTakesTheOtherFieldsWithItAlsoWhileAway() {
        for (code in listOf("task.not_found", "project.not_found")) test { tasks ->
            answer({ throw UnknownHostException() })
            tasks.pick()
            runCurrent()
            val held = hold()
            tasks.pick(TaskFieldValue.Assignee(tasks.state.people["WEB"]!!.items!!.first()))
            runCurrent()
            tasks.activate(signIn, "other")
            held.complete { refuse(404, code) }
            runCurrent()
            tasks.activate(signIn, "team")
            assertTrue(code, tasks.state.edits.isEmpty())
        }
    }

    @Test
    fun aProjectGoneByASaveTakesAllOfIt() = test { tasks ->
        answer({ refuse(404, "project.not_found") })
        api.byKey = { _, _, _ -> refuse(404, "project.not_found") }
        tasks.pick()
        runCurrent()
        assertNull(tasks.item)
        assertNull(tasks.state.rows("WEB"))
        assertNull(tasks.state.columns["WEB"]?.items)
        assertTrue(tasks.state.edits.isEmpty())
    }

    // Reads and events meanwhile

    @Test
    fun anEventDuringASaveBringsTheOtherFieldsAndLeavesTheSave() = test { tasks ->
        val held = hold()
        tasks.pick()
        runCurrent()
        server = on(4, title = "theirs")
        tasks.taskUpdated("team", "WEB", "WEB-1")
        runCurrent()
        assertEquals("theirs" to "HIGH", tasks.item!!.title to tasks.item!!.priority)
        assertTrue(tasks.edit()!!.isSaving)
        server = on(5, "HIGH", "theirs")
        answer({ on(5, "HIGH", "theirs") })
        held.complete { conflict(on(4, title = "theirs")) }
        runCurrent()
        assertNull(tasks.edit())
        assertEquals(5, tasks.item?.version)
    }

    @Test
    fun anOlderCardOrListDoesNotTakeTheAnswerBack() = test { tasks ->
        val card = CompletableDeferred<Unit>()
        val list = CompletableDeferred<Unit>()
        api.byKey = { _, _, _ -> card.await(); on(3) }
        api.list = { _, _ -> list.await(); listOf(on(3)) }
        tasks.readCard("team", route)
        tasks.readList("team", "WEB")
        runCurrent()
        answer({ on(4, "HIGH") })
        tasks.pick()
        runCurrent()
        card.complete(Unit)
        list.complete(Unit)
        runCurrent()
        assertEquals(4, tasks.state.cards["WEB-1"]?.item?.version)
        assertEquals(4, tasks.state.lists["WEB"]?.items?.single()?.version)
        assertEquals("HIGH", tasks.item?.priority)
    }

    @Test
    fun whatIsNewerThanTheAnswerStays() = test { tasks ->
        val held = hold()
        tasks.pick()
        runCurrent()
        server = on(6, "URGENT")
        tasks.readCard("team", route)
        runCurrent()
        api.byKey = { _, _, _ -> throw IOException("no later read") }
        held.complete { on(4, "HIGH") }
        runCurrent()
        assertNull(tasks.edit())
        assertEquals("URGENT", tasks.item?.priority)
        assertEquals("URGENT", tasks.row?.priority)
    }

    // The task or the project is taken away

    @Test
    fun aLateAnswerDoesNotBringARefusedTaskBackAndTheFieldStaysLocked() {
        for (loss in listOf("removed", "forbidden", "gone")) test { tasks ->
            val held = hold()
            tasks.pick()
            runCurrent()
            val refuse: suspend () -> TaskList200ResponseInner = { if (loss == "gone") refuse(404, "task.not_found") else refuse(403, "task.read_forbidden") }
            api.byKey = { _, _, _ -> refuse() }
            api.list = { _, _ -> if (loss == "gone") emptyList() else listOf(refuse()) }
            if (loss == "removed") tasks.projectRemoved("team", "WEB") else tasks.readCard("team", route)
            runCurrent()
            assertNull(loss, tasks.item)
            // Back again while the save is still out.
            api.byKey = { _, _, _ -> server }
            api.list = { _, _ -> listOf(server) }
            open(tasks)
            assertEquals("$loss: the refused value is not laid over", "LOW", tasks.item?.priority)
            assertFalse("$loss: the old save has not answered", tasks.pick(TaskFieldValue.Priority("MEDIUM")))
            api.byKey = { _, _, _ -> refuse() }
            tasks.readCard("team", route)
            runCurrent()
            held.complete { on(4, "HIGH") }
            runCurrent()
            assertNull("$loss: the late answer shows nothing", tasks.item)
            assertTrue(tasks.state.edits.isEmpty())
        }
    }

    @Test
    fun aConflictOfARefusedSaveIsNotAnsweredAndAPickedValueGoes() = test { tasks ->
        val held = hold()
        tasks.pick()
        runCurrent()
        tasks.projectRemoved("team", "WEB")
        runCurrent()
        assertEquals("LOW", tasks.item?.priority)
        held.complete { conflict(on(4)) }
        runCurrent()
        assertEquals(1, api.updates.size)
        assertNull(tasks.edit())
        answer({ throw UnknownHostException() })
        tasks.pick()
        runCurrent()
        assertNotNull(tasks.edit())
        tasks.projectRemoved("team", "WEB")
        assertNull("a kept value goes with the task", tasks.edit())
        runCurrent()
    }

    /** The project was removed and is back, read anew, while the old save was out: only what is read later counts. */
    @Test
    fun aLateAnswerOfARefusedSaveIsNoEvidenceOfTheTask() {
        val late = mapOf<String, () -> TaskList200ResponseInner>(
            "200" to { on(9, "HIGH", "late") },
            "409" to { conflict(on(9, "URGENT", "late")) },
            "409 with mine" to { conflict(on(9, "HIGH", "late")) },
            "404" to { refuse(404, "task.not_found") },
            "404 of the project" to { refuse(404, "project.not_found") },
        )
        for ((name, end) in late) test { tasks ->
            val held = hold()
            tasks.pick()
            runCurrent()
            tasks.projectRemoved("team", "WEB")
            runCurrent()
            assertEquals(name, 3, tasks.item?.version)
            val second = hold()
            tasks.pick(TaskFieldValue.Assignee(tasks.state.people["WEB"]!!.items!!.first()))
            runCurrent()
            val read = CompletableDeferred<Unit>()
            api.byKey = { _, _, _ -> read.await(); server }
            api.list = { _, _ -> read.await(); listOf(server) }
            val (lists, cards) = api.listCalls.size to api.cardCalls.size

            held.complete { end() }
            runCurrent()
            for (state in listOf("before the reads", "after them")) {
                assertEquals("$name, $state", 3 to "LOW", tasks.item?.let { it.version to it.priority })
                assertEquals("$name, $state", 3 to "LOW", tasks.row?.let { it.version to it.priority })
                read.complete(Unit)
                runCurrent()
            }
            assertEquals("$name: both are read again", lists + 1 to cards + 1, api.listCalls.size to api.cardCalls.size)
            assertNull(name, tasks.edit())
            assertEquals("$name: a pick made after the return stays", "Ada", tasks.item?.assignee?.name)
            server = on(4, assignee = "Ada")
            second.complete { server }
            runCurrent()
            assertEquals("Ada", tasks.item?.assignee?.name)
            answer({ on(5, "HIGH", assignee = "Ada").also { server = it } })
            assertTrue("$name: the field is free", tasks.pick())
            runCurrent()
            assertEquals("HIGH", tasks.item?.priority)
        }
    }

    /** My own value, stored after I was refused the task, is still mine. */
    @Test
    fun aRefusedSaveThatWasStoredIsNoConflictWithMyself() = test { tasks ->
        val held = hold()
        tasks.pick()
        runCurrent()
        tasks.projectRemoved("team", "WEB")
        runCurrent()
        held.complete { throw SocketTimeoutException() }
        runCurrent()
        assertNull(tasks.edit())
        server = on(5, "MEDIUM")
        answer({ conflict(on(4, "HIGH")) }, { server })
        tasks.pick(TaskFieldValue.Priority("MEDIUM"))
        runCurrent()
        assertEquals(listOf(3, 3, 4), api.updates.map { it.version })
        assertNull(tasks.edit())
    }

    // A place in the queue

    private val left = mutableListOf<Int>()

    /** The request waits for a connection, and is written only if it still may, as in LeavingInterceptor. */
    private fun queued(turn: CompletableDeferred<Unit>, then: () -> TaskList200ResponseInner): suspend (TaskUpdateRequest) -> TaskList200ResponseInner = { request ->
        val asked = askedNow()
        turn.await()
        asked.ensureMayLeave()
        left += request.version
        then()
    }

    @Test
    fun aRepeatThatWaitsDoesNotLeaveAfterASwitch() = test { tasks ->
        val turn = CompletableDeferred<Unit>()
        answer({ conflict(on(4)) }, queued(turn) { on(5, "HIGH") })
        tasks.pick()
        runCurrent()
        assertEquals(2, api.updates.size)
        tasks.activate(signIn, "other")
        turn.complete(Unit)
        runCurrent()
        assertTrue(left.isEmpty())
        server = on(4)
        tasks.activate(signIn, "team")
        open(tasks)
        assertEquals(TaskSaveFailure.TASK_CHANGED, tasks.failure())
        assertFalse(tasks.edit()!!.isSaving)
        assertEquals("LOW", tasks.item?.priority)
    }

    @Test
    fun aRepeatThatWaitsLeavesWhileItsWorkspaceIsShown() = test { tasks ->
        val turn = CompletableDeferred<Unit>()
        answer({ conflict(on(4)) }, queued(turn) { on(5, "HIGH").also { server = it } })
        tasks.pick()
        runCurrent()
        turn.complete(Unit)
        runCurrent()
        assertEquals(listOf(4), left)
        assertNull(tasks.edit())
    }

    @Test
    fun nothingThatWaitsLeavesAfterARefusal() {
        for (first in listOf(true, false)) test { tasks ->
            val turn = CompletableDeferred<Unit>()
            val waits = queued(turn) { on(9, "HIGH") }
            if (first) answer(waits) else answer({ conflict(on(3)) }, waits)
            tasks.pick()
            runCurrent()
            tasks.projectRemoved("team", "WEB")
            runCurrent()
            turn.complete(Unit)
            runCurrent()
            assertTrue("first $first", left.isEmpty())
            assertNull(tasks.edit())
            assertEquals("LOW", tasks.item?.priority)
        }
    }

    /** The reader pressed it: leaving the workspace does not take that back. */
    @Test
    fun aFirstSaveThatWaitsLeavesAfterASwitch() = test { tasks ->
        val turn = CompletableDeferred<Unit>()
        answer(queued(turn) { on(4, "HIGH").also { server = it } })
        tasks.pick()
        runCurrent()
        tasks.activate(signIn, "other")
        turn.complete(Unit)
        runCurrent()
        assertEquals(listOf(3), left)
        tasks.activate(signIn, "team")
        open(tasks)
        assertNull(tasks.edit())
        assertEquals("HIGH", tasks.item?.priority)
    }

    @Test
    fun aRefusedSaveThatFindsNoTaskHidesItAgain() = test { tasks ->
        val held = hold()
        tasks.pick()
        runCurrent()
        tasks.projectRemoved("team", "WEB")
        runCurrent()
        assertNotNull(tasks.item)
        api.byKey = { _, _, _ -> refuse(404, "task.not_found") }
        held.complete { refuse(404, "task.not_found") }
        runCurrent()
        assertNull(tasks.item)
        assertNull(tasks.row)
    }

    @Test
    fun aProjectMissingFromTheListsTakesAnEditOfAnEarlierVisit() = test { tasks ->
        answer({ throw UnknownHostException() })
        tasks.pick()
        runCurrent()
        tasks.activate(signIn, "other")
        tasks.activate(signIn, "team")
        assertNotNull(tasks.edit())
        tasks.keepProjects("team", emptySet())
        assertNull(tasks.edit())
    }

    // Another workspace, another account

    @Test
    fun aSaveThatIsOutOverASwitchEndsWithItsAnswer() = test { tasks ->
        val held = hold()
        tasks.pick()
        runCurrent()
        tasks.activate(signIn, "other")
        assertTrue(tasks.current(signIn, "other").edits.isEmpty())
        assertFalse("not on screen", tasks.mine.save(route, TaskFieldValue.Priority("MEDIUM"), TaskItem(server).base(TaskField.PRIORITY)))
        tasks.activate(signIn, "team")
        assertNull("nothing shows before it was read", tasks.item)
        open(tasks)
        assertEquals("HIGH", tasks.item?.priority)
        assertFalse("still one save at a time", tasks.pick(TaskFieldValue.Priority("MEDIUM")))
        server = on(4, "HIGH")
        held.complete { on(4, "HIGH") }
        runCurrent()
        assertNull(tasks.edit())
        assertEquals(4, tasks.item?.version)
    }

    @Test
    fun awayFromTheWorkspaceNothingIsSentAgainAndTheFailureWaits() = test { tasks ->
        val held = hold()
        tasks.pick()
        runCurrent()
        tasks.activate(signIn, "other")
        held.complete { conflict(on(4)) }
        runCurrent()
        assertEquals(1, api.updates.size)
        server = on(4)
        tasks.activate(signIn, "team")
        open(tasks)
        assertEquals(TaskSaveFailure.TASK_CHANGED, tasks.failure())
        assertEquals("LOW", tasks.item?.priority)
    }

    @Test
    fun anAnswerWhileAwayOutlivesAnOlderFirstRead() = test { tasks ->
        val held = hold()
        tasks.pick()
        runCurrent()
        tasks.activate(signIn, "other")
        tasks.activate(signIn, "team")
        val read = CompletableDeferred<Unit>()
        api.byKey = { _, _, _ -> on(3).also { read.await() } }
        api.list = { _, _ -> on(3).also { read.await() }.let(::listOf) }
        open(tasks)
        held.complete { on(4, "HIGH") }
        runCurrent()
        read.complete(Unit)
        runCurrent()
        assertEquals("HIGH", tasks.item?.priority)
        assertEquals("HIGH", tasks.row?.priority)
    }

    @Test
    fun afterASignOutNothingIsSentStoredOrShown() = test { tasks ->
        val held = hold()
        tasks.pick()
        runCurrent()
        val former = tasks.mine
        tokens.signIns.change {
            tasks.onSignOut()
            tokens.save(Tokens("other", "other"))
        }
        assertNull(tasks.unsaved(Place(signIn, "team")))
        held.complete { conflict(on(4)) }
        runCurrent()
        assertEquals(1, api.updates.size)
        former.retry(route, TaskField.PRIORITY, TaskItem(server).base(TaskField.PRIORITY))
        assertFalse(former.save(route, high, TaskItem(server).base(TaskField.PRIORITY)))
        runCurrent()
        assertEquals(1, api.updates.size)
        assertTrue(tasks.current(tokens.current.signIn, "team").edits.isEmpty())
        assertTrue("nothing of the former reader is kept", former.edits.isEmpty())
    }

    // What the pickers offer

    @Test
    fun choicesThatFailedKeepTheOldOnesAndAreAskedAgain() = test { tasks ->
        assertEquals(listOf("To do", "Done"), tasks.state.columns["WEB"]?.items?.map { it.name })
        api.columns = { throw IOException("x") }
        tasks.readChoices("team", "WEB")
        runCurrent()
        assertEquals(TaskFailure.UNAVAILABLE, tasks.state.columns["WEB"]?.failure)
        assertEquals(2, tasks.state.columns["WEB"]?.items?.size)
        api.columns = { refuse(403, "task.read_forbidden") }
        tasks.readChoices("team", "WEB")
        runCurrent()
        assertNull("refused", tasks.state.columns["WEB"]?.items)
        assertEquals("the task's own read says whether it is shown", "LOW", tasks.item?.priority)
        api.columns = { listOf(column("QA", "REVIEW")) }
        tasks.readCard("team", route)
        runCurrent()
        assertEquals(listOf("QA"), tasks.state.columns["WEB"]?.items?.map { it.name })
        tasks.projectRemoved("team", "WEB")
        assertNull(tasks.state.columns["WEB"])
        assertNull(tasks.state.people["WEB"])
        runCurrent()
        assertEquals("back with the project", 1, tasks.state.columns["WEB"]?.items?.size)
    }

    @Test
    fun choicesAskedBeforeALossAreDropped() = test { tasks ->
        val held = CompletableDeferred<Unit>()
        api.people = { held.await(); listOf(person("Stale")) }
        tasks.readChoices("team", "WEB")
        runCurrent()
        api.byKey = { _, _, _ -> refuse(403, "task.read_forbidden") }
        api.list = { _, _ -> refuse(403, "task.read_forbidden") }
        tasks.projectRemoved("team", "WEB")
        held.complete(Unit)
        runCurrent()
        assertNull(tasks.state.people["WEB"]?.items)
    }
}
