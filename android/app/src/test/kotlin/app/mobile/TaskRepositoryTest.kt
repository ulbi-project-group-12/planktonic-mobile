package app.mobile

import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.auth.SessionApi
import org.junit.Assert.assertNotNull
import app.mobile.tasks.ProjectTasks
import app.mobile.tasks.TaskCardState
import app.mobile.tasks.NewTaskController
import app.mobile.tasks.NewTaskFailure
import app.mobile.tasks.NewTaskNotice
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskPriorityKind
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskSource
import app.mobile.tasks.TaskStatusKind
import java.io.IOException
import java.net.UnknownHostException
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class TaskRepositoryTest {
    private val api = FakeTasksApi()
    private val tokens = signedInStore()
    private val signIn: Int get() = tokens.current.signIn
    private val slug = "team"

    private fun TestScope.repository(): TaskRepository =
        TaskRepository(SessionApi(api), SessionApi(api), tokens.signIns, CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)))

    private suspend fun TestScope.readList(tasks: TaskRepository, project: String = "WEB") {
        tasks.readList(slug, project)
        runCurrent()
    }

    private suspend fun TestScope.readCard(tasks: TaskRepository, route: TaskRoute = TaskRoute("WEB", "WEB-1")) {
        tasks.readCard(slug, route)
        runCurrent()
    }

    private fun state(tasks: TaskRepository) = tasks.current(signIn, slug)

    @Test
    fun taskRowsAreListed() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task(number = 1), task(number = 2, title = "second")) }
        readList(tasks)
        assertEquals(listOf("WEB-1", "WEB-2"), state(tasks).lists["WEB"]?.items?.map { it.key })
        assertNull(state(tasks).lists["WEB"]?.failure)
    }

    @Test
    fun valuesOfALaterVersionAreNeutral() {
        val item = TaskItem(task(category = "SOMETHING_NEW", columnName = "QA", priority = "NEXT"))
        assertEquals(TaskStatusKind.UNKNOWN, item.statusKind)
        assertEquals(TaskPriorityKind.UNKNOWN, item.priorityKind)
        assertFalse(item.column.hasBaseName)
    }

    @Test
    fun aDeadlineIsAnInstant() {
        val now = OffsetDateTime.parse("2026-01-02T10:00:00Z")
        val past = now.minusSeconds(1)
        assertTrue(TaskItem(task(dueAt = past, category = "TODO")).isOverdue(now))
        assertFalse(TaskItem(task(dueAt = past, category = "DONE", columnName = "Done")).isOverdue(now))
        assertFalse(TaskItem(task(dueAt = null)).isOverdue(now))
        assertFalse(TaskItem(task(dueAt = now)).isOverdue(now))
    }

    @Test
    fun aHandMadeTaskWithoutTheOptionalPartsDecodes() {
        val raw = """
            [{
              "id":"${idOf("task:WEB:1")}","key":"WEB-1","number":1,"title":"one","description":"",
              "status":"NEW_STATUS","column":{"id":"${idOf("column")}","name":"QA","category":"NEW_CATEGORY"},
              "author":{"id":"$ME","name":"Me"},"assignee":null,"version":1,
              "createdAt":"2026-01-01T10:00:00Z","priority":"NEW_PRIORITY","dueAt":null,"blockedReason":null
            }]
        """.trimIndent()
        val decoded = Serializer.kotlinxSerializationJson.decodeFromString(ListSerializer(TaskList200ResponseInner.serializer()), raw)
        assertEquals("NEW_CATEGORY", decoded.single().column.category)
        assertNull(decoded.single().checklist)
        assertNull(decoded.single().sourceMessage)
    }

    @Test
    fun twoThousandTasksDecode() = runTest {
        val tasks = repository()
        api.list = { _, _ -> (1..2_000).map { task(number = it) } }
        readList(tasks)
        assertEquals(2_000, state(tasks).lists["WEB"]?.items?.size)
    }

    @Test
    fun aListNeverPutsAnOlderVersionOverANewerRow() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task(number = 1, version = 3), task(number = 2, version = 1)) }
        readList(tasks)
        api.list = { _, _ -> listOf(task(number = 1, version = 1), task(number = 3, version = 1)) }
        readList(tasks)
        val rows = state(tasks).lists["WEB"]?.items.orEmpty()
        assertEquals(listOf("WEB-1", "WEB-3"), rows.map { it.key })
        assertEquals(3, rows.first { it.key == "WEB-1" }.version)
    }

    @Test
    fun aFailedFirstReadHasNone() = runTest {
        val tasks = repository()
        api.list = { _, _ -> throw UnknownHostException() }
        readList(tasks)
        val list = state(tasks).lists["WEB"]
        assertNull(list?.items)
        assertEquals(TaskFailure.OFFLINE, list?.failure)
    }

    @Test
    fun aFailedRefreshKeepsTheRows() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task()) }
        readList(tasks)
        api.list = { _, _ -> throw IOException("500") }
        readList(tasks)
        assertEquals(listOf("WEB-1"), state(tasks).lists["WEB"]?.items?.map { it.key })
        assertEquals(TaskFailure.UNAVAILABLE, state(tasks).lists["WEB"]?.failure)
    }

    @Test
    fun aRefusedListShowsNothingUntilAReadSucceeds() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task()) }
        readList(tasks)
        api.list = { _, _ -> throw httpError(403, """{"code":"task.read_forbidden"}""") }
        readList(tasks)
        assertNull(state(tasks).lists["WEB"]?.items)
        assertEquals(TaskFailure.FORBIDDEN, state(tasks).lists["WEB"]?.failure)
        api.list = { _, _ -> throw UnknownHostException() }
        readList(tasks)
        assertEquals(TaskFailure.FORBIDDEN, state(tasks).lists["WEB"]?.failure)
        api.list = { _, _ -> listOf(task(number = 2)) }
        readList(tasks)
        assertNull(state(tasks).lists["WEB"]?.failure)
        assertEquals(listOf("WEB-2"), state(tasks).lists["WEB"]?.items?.map { it.key })
    }

    @Test
    fun aFailedRetryDoesNotTakeBackARefusedList() = runTest {
        val tasks = repository()
        api.list = { _, _ -> throw httpError(404, """{"code":"project.not_found"}""") }
        readList(tasks)
        assertEquals(TaskFailure.PROJECT_GONE, state(tasks).lists["WEB"]?.failure)
        api.list = { _, _ -> throw IOException("still down") }
        readList(tasks)
        assertEquals(TaskFailure.PROJECT_GONE, state(tasks).lists["WEB"]?.failure)
    }

    @Test
    fun aMissingProjectIsToldAndProjectsReload() = runTest {
        val tasks = repository()
        var reloads = 0
        val collect = launch {
            tasks.projectListReloads.collect { reloads++ }
        }
        api.list = { _, _ -> throw httpError(404, """{"code":"project.not_found"}""") }
        readList(tasks)
        runCurrent()
        assertEquals(TaskFailure.PROJECT_GONE, state(tasks).lists["WEB"]?.failure)
        assertEquals(1, reloads)
        collect.cancel()
    }

    @Test
    fun aCardKeepsItsSourceAndItsNewerHeadOverAList() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task(version = 1, title = "old")) }
        api.byKey = { _, _, _ -> task(version = 4, title = "new", source = taskSource()) }
        readList(tasks)
        readCard(tasks)
        assertEquals("new", state(tasks).item(TaskRoute("WEB", "WEB-1"))?.title)
        assertEquals("words", state(tasks).cards["WEB-1"]?.source?.preview)
    }

    @Test
    fun aFailedCardRefreshKeepsTheLoadedCard() = runTest {
        val tasks = repository()
        api.byKey = { _, _, _ -> task(source = taskSource()) }
        readCard(tasks)
        api.byKey = { _, _, _ -> throw IOException("down") }
        readCard(tasks)
        assertEquals("task 1", state(tasks).item(TaskRoute("WEB", "WEB-1"))?.title)
        assertEquals(TaskFailure.UNAVAILABLE, state(tasks).cards["WEB-1"]?.failure)
    }

    @Test
    fun aMissingTaskIsTold() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task()) }
        api.byKey = { _, _, _ -> task() }
        readList(tasks)
        readCard(tasks)
        api.byKey = { _, _, _ -> throw httpError(404, """{"code":"task.not_found"}""") }
        readCard(tasks)
        assertEquals(TaskFailure.TASK_GONE, state(tasks).cards["WEB-1"]?.failure)
        assertEquals(emptyList<TaskItem>(), state(tasks).lists["WEB"]?.items)
    }

    @Test
    fun aTaskNotFoundStaysAwayThoughAListStillHasIt() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task()) }
        api.byKey = { _, _, _ -> throw httpError(404, """{"code":"task.not_found"}""") }
        readList(tasks)
        readCard(tasks)
        assertNull(state(tasks).item(TaskRoute("WEB", "WEB-1")))
        readList(tasks)
        assertNull(state(tasks).item(TaskRoute("WEB", "WEB-1")))
    }

    @Test
    fun aFailedRetryDoesNotTakeBackARefusal() = runTest {
        val tasks = repository()
        api.byKey = { _, _, _ -> throw httpError(403) }
        readCard(tasks)
        assertEquals(TaskFailure.FORBIDDEN, state(tasks).cards["WEB-1"]?.failure)
        api.byKey = { _, _, _ -> throw UnknownHostException() }
        readCard(tasks)
        assertEquals(TaskFailure.FORBIDDEN, state(tasks).cards["WEB-1"]?.failure)
    }

    @Test
    fun eventsDuringAReadCauseOneMore() = runTest {
        val tasks = repository()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.list = { _, _ ->
            if (!entered.isCompleted) entered.complete(Unit)
            release.await()
            listOf(task())
        }
        tasks.readList(slug, "WEB")
        runCurrent()
        entered.await()
        repeat(3) { tasks.taskUpdated(slug, "WEB", "WEB-1") }
        runCurrent()
        release.complete(Unit)
        runCurrent()
        assertEquals(2, api.listCalls.size)
    }

    @Test
    fun anEventReadsOnlyWhatIsHere() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task()) }
        tasks.taskUpdated(slug, "WEB", "WEB-1")
        runCurrent()
        assertEquals(0, api.listCalls.size)
        readList(tasks)
        tasks.taskUpdated(slug, "OTHER", "OTHER-1")
        runCurrent()
        assertEquals(1, api.listCalls.size)
        tasks.taskUpdated(slug, "WEB", "WEB-1")
        runCurrent()
        assertEquals(2, api.listCalls.size)
        assertEquals(0, api.cardCalls.size)
        tasks.show(slug, TaskRoute("WEB", "WEB-1"))
        tasks.taskUpdated(slug, "WEB", "WEB-1")
        runCurrent()
        assertEquals(1, api.cardCalls.size)
    }

    @Test
    fun aReconnectReadsTheListsAndTheShownCardsAgain() = runTest {
        val tasks = repository()
        api.list = { _, key -> listOf(task(project = key, number = 1)) }
        readList(tasks, "WEB")
        readList(tasks, "CORE")
        tasks.show(slug, TaskRoute("WEB", "WEB-1"))
        tasks.refresh(slug)
        runCurrent()
        assertEquals(4, api.listCalls.size)
        assertEquals(1, api.cardCalls.size)
    }

    @Test
    fun hidingAnOldCardLeavesTheNewOneShown() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task()) }
        readList(tasks)
        val first = TaskRoute("WEB", "WEB-1")
        val second = TaskRoute("WEB", "WEB-2")
        api.listCalls.clear()
        api.cardCalls.clear()
        tasks.show(slug, first)
        tasks.show(slug, second)
        tasks.hide(slug, first)
        tasks.refresh(slug)
        runCurrent()
        assertEquals(listOf(Triple(slug, "WEB", "WEB-2")), api.cardCalls)
    }

    @Test
    fun aReconnectReadsOnlyWhatIsHere() = runTest {
        val tasks = repository()
        tasks.refresh(slug)
        runCurrent()
        assertEquals(0, api.listCalls.size)
        assertEquals(0, api.cardCalls.size)
    }

    @Test
    fun theSourceOfALostChannelWaitsForALaterRead() = runTest {
        val tasks = repository()
        api.byKey = { _, _, _ -> task(source = taskSource()) }
        tasks.show(slug, TaskRoute("WEB", "WEB-1"))
        readCard(tasks)
        assertEquals("words", state(tasks).cards["WEB-1"]?.source?.preview)
        tasks.channelsLost(setOf(idOf("general").toString()), slug)
        assertNull(state(tasks).cards["WEB-1"]?.source)
        runCurrent()
        assertEquals(2, api.cardCalls.size)
        assertEquals("words", state(tasks).cards["WEB-1"]?.source?.preview)
    }

    @Test
    fun anAnswerAskedBeforeTheChannelWasLostBringsNoWords() = runTest {
        val tasks = repository()
        val entered = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val secondEntered = CompletableDeferred<Unit>()
        val releaseSecond = CompletableDeferred<Unit>()
        var calls = 0
        api.byKey = { _, _, _ ->
            calls += 1
            if (calls == 1) {
                if (!entered.isCompleted) entered.complete(Unit)
                releaseFirst.await()
            } else {
                if (!secondEntered.isCompleted) secondEntered.complete(Unit)
                releaseSecond.await()
            }
            task(source = taskSource())
        }
        tasks.readCard(slug, TaskRoute("WEB", "WEB-1"))
        runCurrent()
        entered.await()
        tasks.show(slug, TaskRoute("WEB", "WEB-1"))
        tasks.channelsLost(setOf(idOf("general").toString()), slug)
        releaseFirst.complete(Unit)
        runCurrent()
        secondEntered.await()
        assertNull(state(tasks).cards["WEB-1"]?.source)
        releaseSecond.complete(Unit)
        runCurrent()
        assertEquals("words", state(tasks).cards["WEB-1"]?.source?.preview)
        assertTrue(api.cardCalls.size >= 2)
    }

    @Test
    fun aSourceWithoutIdsDecodesAndHasNoChannelToOpen() = runTest {
        val tasks = repository()
        val raw = Serializer.kotlinxSerializationJson.encodeToString(TaskList200ResponseInner.serializer(), task(title = "hidden", source = hiddenTaskSource()))
        assertTrue(raw, raw.contains("\"channelId\":null") && raw.contains("\"messageId\":null"))
        api.byKey = { _, _, _ -> Serializer.kotlinxSerializationJson.decodeFromString(TaskList200ResponseInner.serializer(), raw) }
        readCard(tasks)
        assertEquals("hidden", state(tasks).item(TaskRoute("WEB", "WEB-1"))?.title)
        assertEquals(TaskSource(null, null, readable = false, deleted = false, authorName = null, preview = null), state(tasks).cards["WEB-1"]?.source)
        assertNull(state(tasks).cards["WEB-1"]?.source?.openChannelId)

        // An older server still sends the ids.
        api.byKey = { _, _, _ -> task(source = taskSource(preview = null).copy(channelReadable = false)) }
        readCard(tasks)
        assertEquals(idOf("general").toString(), state(tasks).cards["WEB-1"]?.source?.channelId)
        assertNull(state(tasks).cards["WEB-1"]?.source?.openChannelId)
    }

    /** The answer asked before the loss has the ids, the one asked after it has none. */
    @Test
    fun idsThatWentWithTheChannelAreNotBroughtBackByAnOlderAnswer() = runTest {
        val tasks = repository()
        val older = CompletableDeferred<TaskList200ResponseInner>()
        val newer = CompletableDeferred<TaskList200ResponseInner>()
        val answers = ArrayDeque(listOf(older, newer))
        api.byKey = { _, _, _ -> answers.removeFirst().await() }
        readCard(tasks)
        tasks.channelsLost(setOf(idOf("general").toString()), slug)
        older.complete(task(source = taskSource()))
        runCurrent()
        assertEquals("task 1", state(tasks).item(TaskRoute("WEB", "WEB-1"))?.title)
        assertNull(state(tasks).cards["WEB-1"]?.source)
        newer.complete(task(source = hiddenTaskSource()))
        runCurrent()
        val hidden = TaskSource(null, null, readable = false, deleted = false, authorName = null, preview = null)
        assertEquals(hidden, state(tasks).cards["WEB-1"]?.source)
        assertEquals(2, api.cardCalls.size)

        // Losing a channel says nothing of a source that names none.
        tasks.channelsLost(setOf(idOf("general").toString()), slug)
        runCurrent()
        assertEquals(hidden, state(tasks).cards["WEB-1"]?.source)
    }

    @Test
    fun aShownCardIsReadAgainAfterItsChannelWasLost() = runTest {
        val tasks = repository()
        api.byKey = { _, _, _ -> task(source = taskSource()) }
        tasks.show(slug, TaskRoute("WEB", "WEB-1"))
        readCard(tasks)
        val calls = api.cardCalls.size
        tasks.channelsLost(setOf(idOf("general").toString()), slug)
        runCurrent()
        assertEquals(calls + 1, api.cardCalls.size)
    }

    @Test
    fun aProjectTheListNoLongerHasLeavesTheCard() = runTest {
        val tasks = repository()
        api.byKey = { _, _, _ -> task() }
        tasks.show(slug, TaskRoute("WEB", "WEB-1"))
        readCard(tasks)
        assertTrue(state(tasks).item(TaskRoute("WEB", "WEB-1")) != null)
        tasks.keepProjects(slug, emptySet())
        assertNull(state(tasks).cards["WEB-1"]?.item)
        runCurrent()
        assertTrue(api.cardCalls.size >= 2)
        assertTrue(state(tasks).cards["WEB-1"]?.item != null)
    }

    @Test
    fun aCardAskedBeforeTheProjectLeftTheListIsDropped() = runTest {
        val tasks = repository()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        api.byKey = { _, _, _ ->
            calls += 1
            if (calls == 1) {
                if (!entered.isCompleted) entered.complete(Unit)
                release.await()
                task(title = "stale")
            } else {
                task(title = "current")
            }
        }
        tasks.show(slug, TaskRoute("WEB", "WEB-1"))
        tasks.readCard(slug, TaskRoute("WEB", "WEB-1"))
        runCurrent()
        entered.await()
        tasks.keepProjects(slug, emptySet())
        release.complete(Unit)
        runCurrent()
        assertEquals("current", state(tasks).cards["WEB-1"]?.item?.title)
        assertTrue(api.cardCalls.size >= 2)
    }

    @Test
    fun aRemovalFromTheProjectHidesItUntilTheServerAnswers() = runTest {
        val tasks = repository()
        var refused = false
        api.list = { _, _ -> if (refused) throw httpError(403) else listOf(task()) }
        readList(tasks)
        tasks.projectRemoved(slug, "WEB")
        assertNull(state(tasks).lists["WEB"]?.items)
        refused = true
        runCurrent()
        assertNull(state(tasks).lists["WEB"]?.items)
        assertEquals(2, api.listCalls.size)
        refused = false
        readList(tasks)
        assertEquals(listOf("WEB-1"), state(tasks).lists["WEB"]?.items?.map { it.key })
    }

    @Test
    fun aLateAnswerChangesNothing() = runTest {
        val tasks = repository()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.list = { _, _ ->
            if (!entered.isCompleted) entered.complete(Unit)
            release.await()
            listOf(task())
        }
        tasks.readList(slug, "WEB")
        runCurrent()
        entered.await()
        val oldSignIn = signIn
        tokens.signIns.change { tokens.save(null) }
        release.complete(Unit)
        runCurrent()
        assertNull(tasks.current(oldSignIn, slug).lists["WEB"]?.items)
    }

    @Test
    fun aLateAnswerAfterWorkspaceSwitchChangesNothing() = runTest {
        val tasks = repository()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.list = { _, _ ->
            if (!entered.isCompleted) entered.complete(Unit)
            release.await()
            listOf(task())
        }
        tasks.readList(slug, "WEB")
        runCurrent()
        entered.await()
        tasks.activate(signIn, "other")
        release.complete(Unit)
        runCurrent()
        assertNull(state(tasks).lists["WEB"]?.items)
    }

    @Test
    fun createTrimsAndChecksTheLengthsBeforeSending() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        readList(tasks)
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("   ")
        assertFalse(controller.submit { _, _ -> })
        assertEquals(NewTaskFailure.TITLE_REQUIRED, controller.state.value.failure)
        controller.updateTitle("x".repeat(81))
        assertFalse(controller.submit { _, _ -> })
        assertEquals(NewTaskFailure.TITLE_TOO_LONG, controller.state.value.failure)
        controller.updateTitle(" x ")
        controller.updateDetails("y".repeat(1001))
        assertFalse(controller.submit { _, _ -> })
        assertEquals(NewTaskFailure.DESCRIPTION_TOO_LONG, controller.state.value.failure)
        assertEquals(0, api.createCalls.size)
    }

    @Test
    fun theLimitsCountUtf16Units() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        readList(tasks)
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("x".repeat(79) + "😀")
        assertFalse(controller.submit { _, _ -> })
        assertEquals(NewTaskFailure.TITLE_TOO_LONG, controller.state.value.failure)
    }

    @Test
    fun aMadeTaskIsAddedAndOpened() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task(number = 1)) }
        api.create = { _, key, request -> task(project = key, number = 2, title = request.title, description = request.description.orEmpty()) }
        readList(tasks)
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("  new  ")
        controller.updateDetails(" details ")
        var opened: TaskRoute? = null
        assertTrue(controller.submit { route, _ -> opened = route })
        runCurrent()
        assertEquals(TaskRoute("WEB", "WEB-2"), opened)
        assertEquals(listOf("WEB-1", "WEB-2"), state(tasks).lists["WEB"]?.items?.map { it.key })
        assertEquals("new", api.createCalls.single().third.title)
    }

    @Test
    fun tasksMadeInEitherOrderAreListedByNumber() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        readList(tasks)
        tasks.add(tasks.store(signIn, slug), TaskItem(task(number = 3)), "WEB", tasks.store(signIn, slug).losses("WEB"))
        tasks.add(tasks.store(signIn, slug), TaskItem(task(number = 2)), "WEB", tasks.store(signIn, slug).losses("WEB"))
        assertEquals(listOf("WEB-2", "WEB-3"), state(tasks).lists["WEB"]?.items?.map { it.key })
    }

    /** The answer to a repeat is the task as it is now, and it may be here already. */
    @Test
    fun aMadeTaskThatIsHereIsRenewedInItsRow() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task(number = 1), task(number = 2), task(number = 3)) }
        api.byKey = { _, _, _ -> task(number = 2, source = taskSource()) }
        readList(tasks)
        tasks.readCard(slug, TaskRoute("WEB", "WEB-2"))
        runCurrent()
        val source = checkNotNull(state(tasks).cards["WEB-2"]?.source)
        val store = tasks.store(signIn, slug)
        assertTrue(tasks.add(store, TaskItem(task(number = 2, version = 2, title = "renamed")), "WEB", store.losses("WEB")))
        assertEquals(listOf("task 1", "renamed", "task 3"), state(tasks).lists["WEB"]?.items?.map { it.title })
        assertEquals("renamed" to source, state(tasks).cards["WEB-2"]?.run { item?.title to this.source })
        // And never by an older one.
        assertTrue(tasks.add(store, TaskItem(task(number = 2)), "WEB", store.losses("WEB")))
        assertEquals("renamed", state(tasks).item(TaskRoute("WEB", "WEB-2"))?.title)
    }

    /** The task was found gone after the press: the answer is the older news. */
    @Test
    fun aMadeTaskThatWasLostSinceIsNotKept() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task(number = 1), task(number = 2)) }
        readList(tasks)
        val store = tasks.store(signIn, slug)
        val before = store.losses("WEB")
        api.byKey = { _, _, _ -> throw httpError(404, """{"code":"task.not_found"}""") }
        readCard(tasks)
        assertFalse(tasks.add(store, TaskItem(task(number = 1)), "WEB", before))
        assertNull(state(tasks).item(TaskRoute("WEB", "WEB-1")))
        assertTrue(tasks.add(store, TaskItem(task(number = 2)), "WEB", before))
        assertTrue("asked for after the loss", tasks.add(store, TaskItem(task(number = 1)), "WEB", store.losses("WEB")))
    }

    @Test
    fun aListAskedBeforeTheTaskWasMadeIsReadAgain() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        api.create = { _, key, request -> task(project = key, number = 2, title = request.title, description = request.description.orEmpty()) }
        readList(tasks)
        val listEntered = CompletableDeferred<Unit>()
        val releaseList = CompletableDeferred<Unit>()
        var first = true
        api.list = { _, _ ->
            if (first) {
                first = false
                if (!listEntered.isCompleted) listEntered.complete(Unit)
                releaseList.await()
                emptyList()
            } else {
                listOf(task(number = 2, title = "new", description = ""))
            }
        }
        val read = tasks.readList(slug, "WEB")
        runCurrent()
        listEntered.await()
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("new")
        val submit = async { controller.submit { _, _ -> } }
        runCurrent()
        assertTrue(submit.await())
        releaseList.complete(Unit)
        runCurrent()
        read?.join()
        assertTrue(api.listCalls.size >= 2)
        assertEquals(listOf("WEB-2"), state(tasks).lists["WEB"]?.items?.map { it.key })
    }

    @Test
    fun aRefusedCreateSaysSoAndReadsNothing() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        api.create = { _, _, _ -> throw httpError(403) }
        readList(tasks)
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("new")
        assertFalse(controller.submit { _, _ -> })
        assertEquals(NewTaskFailure.FORBIDDEN, controller.state.value.failure)
        assertEquals(1, api.createCalls.size)
        assertEquals(1, api.listCalls.size)
    }

    @Test
    fun aRequestThatCouldNotLeaveMayNotHaveMadeATask() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        api.create = { _, _, _ -> throw UnknownHostException() }
        readList(tasks)
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("new")
        assertFalse(controller.submit { _, _ -> })
        assertEquals(NewTaskFailure.OFFLINE, controller.state.value.failure)
        assertEquals(1, api.listCalls.size)
    }

    @Test
    fun withoutAnAnswerTheListIsReadOnceAndNoTaskIsTakenForIt() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        readList(tasks)
        val holdCreate = CompletableDeferred<Unit>()
        api.create = { _, _, _ ->
            holdCreate.await()
            task(number = 2, title = "new", description = "")
        }
        val controller = NewTaskController(tasks, signIn, slug, "WEB", deadlineMs = 30_000)
        controller.updateTitle("new")
        var opened: TaskRoute? = null
        val submit = async { controller.submit { route, _ -> opened = route } }
        runCurrent()
        api.create = { _, _, _ -> error("must not post twice") }
        api.list = { _, _ -> listOf(task(number = 2, title = "new", description = "")) }
        advanceTimeBy(30_001)
        runCurrent()
        assertFalse(submit.await())
        assertTrue(state(tasks).lists["WEB"]?.items?.any { it.key == "WEB-2" } == true)
        assertNull("the list does not say whose request made it", opened)
        assertEquals("new", controller.state.value.title)
        assertEquals(NewTaskNotice.MayExist, controller.state.value.notice)
        assertEquals(1, api.createCalls.size)
        assertEquals(2, api.listCalls.size)
    }

    @Test
    fun whatWasTypedWhileThePostWasOutStays() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        readList(tasks)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.create = { _, key, request ->
            if (!entered.isCompleted) entered.complete(Unit)
            release.await()
            task(project = key, number = 1, title = request.title, description = request.description.orEmpty())
        }
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("new")
        val submit = async { controller.submit { _, _ -> } }
        runCurrent()
        entered.await()
        controller.updateTitle("changed")
        release.complete(Unit)
        assertFalse(submit.await())
        assertEquals("changed", controller.state.value.title)
        assertEquals(NewTaskNotice.EarlierExists("WEB-1"), controller.state.value.notice)
    }

    @Test
    fun aClosedSheetOpensNothing() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        api.create = { _, key, request -> task(project = key, number = 1, title = request.title, description = request.description.orEmpty()) }
        readList(tasks)
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("new")
        controller.close()
        var opened = false
        assertFalse(controller.submit { _, _ -> opened = true })
        assertFalse(opened)
        assertEquals(0, api.createCalls.size)
    }

    @Test
    fun aTaskMadeAsTheProjectWasLostIsNotKept() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        readList(tasks)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.create = { _, key, request ->
            if (!entered.isCompleted) entered.complete(Unit)
            release.await()
            task(project = key, number = 1, title = request.title, description = request.description.orEmpty())
        }
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("new")
        val submit = async { controller.submit { _, _ -> } }
        runCurrent()
        entered.await()
        tasks.projectRemoved(slug, "WEB")
        assertNotEquals(0, tasks.store(signIn, slug).epoch("WEB"))
        release.complete(Unit)
        assertFalse(submit.await())
        runCurrent()
        assertNull(state(tasks).cards["WEB-1"]?.item)
    }

    @Test
    fun aTaskMadeAfterTheWorkspaceWasLeftIsNotKept() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        readList(tasks)
        val before = tasks.state(signIn, slug)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        api.create = { _, key, request ->
            if (!entered.isCompleted) entered.complete(Unit)
            release.await()
            task(project = key, number = 1, title = request.title, description = request.description.orEmpty())
        }
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("new")
        var opened = false
        val submit = async { controller.submit { _, _ -> opened = true } }
        runCurrent()
        entered.await()
        tasks.activate(signIn, "other")
        release.complete(Unit)
        assertFalse(submit.await())
        assertFalse(opened)
        assertNull(before.value.cards["WEB-1"]?.item)
    }

    @Test
    fun anEarlierPressHasNoSayOnceThereIsALaterOne() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        readList(tasks)
        val holdCreate = CompletableDeferred<Unit>()
        api.create = { _, key, request ->
            holdCreate.await()
            task(project = key, number = 1, title = request.title, description = request.description.orEmpty())
        }
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("new")
        val first = async { controller.submit { _, _ -> } }
        runCurrent()
        advanceTimeBy(30_001)
        runCurrent()
        // The first was given up: the sheet is free for a repeat.
        api.create = { _, key, request -> task(project = key, number = 1, title = request.title, description = request.description.orEmpty()) }
        val second = async { controller.submit { _, _ -> } }
        runCurrent()
        assertFalse(first.await())
        assertTrue(second.await())
        assertEquals(2, api.createCalls.size)
        assertEquals("the same request", 1, api.createCalls.map { it.third.clientRequestId }.distinct().size)
    }

    @Test
    fun aListThatReadsAgainTakesTheRefusalOffItsCards() = runTest {
        val tasks = repository()
        api.byKey = { _, _, _ -> throw httpError(403) }
        tasks.show(slug, TaskRoute("WEB", "WEB-1"))
        readCard(tasks)
        assertEquals(TaskFailure.FORBIDDEN, state(tasks).cards["WEB-1"]?.failure)
        api.list = { _, _ -> listOf(task()) }
        api.byKey = { _, _, _ -> task() }
        readList(tasks)
        runCurrent()
        assertNull(state(tasks).cards["WEB-1"]?.failure)
        assertTrue(api.cardCalls.size >= 2)
    }

    @Test
    fun anAnswerAskedBeforeTheLossIsDropped() = runTest {
        val tasks = repository()
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        api.list = { _, _ ->
            calls += 1
            if (calls == 1) {
                if (!entered.isCompleted) entered.complete(Unit)
                release.await()
                listOf(task(title = "stale"))
            } else {
                emptyList()
            }
        }
        tasks.readList(slug, "WEB")
        runCurrent()
        entered.await()
        tasks.projectRemoved(slug, "WEB")
        release.complete(Unit)
        runCurrent()
        assertEquals(emptyList<TaskItem>(), state(tasks).lists["WEB"]?.items)
        assertTrue(api.listCalls.size >= 2)
    }

    @Test
    fun aSilentPostFreesTheSheetBeforeTheListIsRead() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        readList(tasks)
        val holdCreate = CompletableDeferred<Unit>()
        val listEntered = CompletableDeferred<Unit>()
        val releaseList = CompletableDeferred<Unit>()
        api.create = { _, _, _ ->
            holdCreate.await()
            task(number = 1, title = "new", description = "")
        }
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("new")
        val submit = async { controller.submit { _, _ -> } }
        runCurrent()
        api.list = { _, _ ->
            if (!listEntered.isCompleted) listEntered.complete(Unit)
            releaseList.await()
            emptyList()
        }
        advanceTimeBy(30_001)
        runCurrent()
        listEntered.await()
        assertFalse(controller.state.value.submitting)
        assertEquals("new", controller.state.value.title)
        assertEquals(NewTaskNotice.MayExist, controller.state.value.notice)
        releaseList.complete(Unit)
        assertFalse(submit.await())
    }

    @Test
    fun aProxyThatGaveUpIsNoRefusal() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        api.create = { _, _, _ -> throw httpError(408) }
        readList(tasks)
        val controller = NewTaskController(tasks, signIn, slug, "WEB")
        controller.updateTitle("new")
        assertFalse(controller.submit { _, _ -> })
        runCurrent()
        assertEquals(NewTaskNotice.MayExist, controller.state.value.notice)
        assertEquals(1, api.createCalls.size)
        assertEquals(2, api.listCalls.size)
    }

    @Test
    fun aRetiredStoreIsNotMadeAgainByAProjectsAnswer() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task()) }
        tasks.activate(signIn, slug)
        readList(tasks)
        tasks.activate(signIn, "other")
        assertFalse(tasks.isLive(signIn, slug))

        tasks.keepProjects(slug, setOf("WEB"))
        tasks.refresh(slug)

        assertFalse(tasks.isLive(signIn, slug))
    }

    private suspend fun TestScope.anAnswerWaitsBehindTheProjectLoss(card: Boolean) {
        val tasks = repository()
        api.list = { _, _ -> listOf(task()) }
        api.byKey = { _, _, _ -> task() }
        readList(tasks)
        tasks.show(slug, TaskRoute("WEB", "WEB-1"))
        val answer = CompletableDeferred<Unit>()
        api.list = { _, _ ->
            answer.await()
            listOf(task(title = "stale"))
        }
        api.byKey = { _, _, _ ->
            answer.await()
            task(title = "stale")
        }
        if (card) tasks.readCard(slug, TaskRoute("WEB", "WEB-1")) else tasks.readList(slug, "WEB")
        runCurrent()
        val store = CompletableDeferred<Unit>()
        val writer = launch {
            tokens.signIns.bound {
                write {
                    store.await()
                    tasks.projectRemoved(slug, "WEB")
                }
            }
        }
        runCurrent()
        answer.complete(Unit)
        runCurrent()
        api.list = { _, _ -> throw UnknownHostException() }
        api.byKey = { _, _, _ -> throw UnknownHostException() }
        store.complete(Unit)
        writer.join()
        runCurrent()

        val state = state(tasks)
        assertNull(state.lists["WEB"]?.items)
        assertNull(state.cards["WEB-1"]?.item)
    }

    @Test
    fun aListAnswerWaitingForTheWriteLockIsNotStoredAfterTheLoss() = runTest {
        anAnswerWaitsBehindTheProjectLoss(card = false)
    }

    @Test
    fun aCardAnswerWaitingForTheWriteLockIsNotStoredAfterTheLoss() = runTest {
        anAnswerWaitsBehindTheProjectLoss(card = true)
    }

    @Test
    fun aListAnswerMadeTooOldByACardLossIsAskedAgain() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task()) }
        readList(tasks)
        val releaseList = CompletableDeferred<Unit>()
        var refresh = true
        api.list = { _, _ ->
            if (refresh) {
                refresh = false
                releaseList.await()
                listOf(task(title = "stale"))
            } else {
                emptyList()
            }
        }
        tasks.readList(slug, "WEB")
        runCurrent()
        api.byKey = { _, _, _ -> throw httpError(404, """{"code":"project.not_found"}""") }
        tasks.readCard(slug, TaskRoute("WEB", "WEB-1"))
        runCurrent()
        assertNotEquals(0, tasks.store(signIn, slug).epoch("WEB"))
        val calls = api.listCalls.size

        releaseList.complete(Unit)
        runCurrent()

        assertTrue(api.listCalls.size > calls)
    }

    /** A read was asked, the project was lost, and only then the read failed: the failure is about nothing any more. */
    private suspend fun TestScope.aFailureComesAfterTheLoss(card: Boolean) {
        for (error in listOf(httpError(500), httpError(403), httpError(404), UnknownHostException())) {
            val tasks = repository()
            api.list = { _, _ -> listOf(task()) }
            api.byKey = { _, _, _ -> task() }
            readList(tasks)
            tasks.show(slug, TaskRoute("WEB", "WEB-1"))
            readCard(tasks)
            val answer = CompletableDeferred<Unit>()
            val later = CompletableDeferred<Unit>()
            var asked = 0
            suspend fun <T> late(value: T): T {
                if (++asked > 1) later.await() else { answer.await(); throw error }
                return value
            }
            if (card) {
                api.list = { _, _ -> later.await(); listOf(task()) }
                api.byKey = { _, _, _ -> late(task()) }
                tasks.readCard(slug, TaskRoute("WEB", "WEB-1"))
            } else {
                api.byKey = { _, _, _ -> later.await(); task() }
                api.list = { _, _ -> late(listOf(task())) }
                tasks.readList(slug, "WEB")
            }
            runCurrent()
            tasks.projectRemoved(slug, "WEB")
            val epoch = tasks.store(signIn, slug).epoch("WEB")
            answer.complete(Unit)
            runCurrent()

            // Asked again: nothing is shown. A refusal is one more, whenever it was asked for; anything else says nothing (UL-1095).
            val loss = TaskFailure.of(error).takeIf { it.isLoss }
            assertEquals(if (loss == null) epoch else epoch + 1, tasks.store(signIn, slug).epoch("WEB"))
            assertEquals(ProjectTasks(failure = loss?.let { TaskFailure.PROJECT_GONE }), state(tasks).lists["WEB"])
            assertEquals(TaskCardState(failure = loss?.let { TaskFailure.PROJECT_GONE }), state(tasks).cards["WEB-1"])
            later.complete(Unit)
            runCurrent()
            assertEquals(1, state(tasks).lists["WEB"]?.items?.size)
            assertNotNull(state(tasks).cards["WEB-1"]?.item)
        }
    }

    @Test
    fun aListFailureAfterTheLossSaysNothing() = runTest { aFailureComesAfterTheLoss(card = false) }

    @Test
    fun aCardFailureAfterTheLossSaysNothing() = runTest { aFailureComesAfterTheLoss(card = true) }

    @Test
    fun aMadeTaskIsNotStoredAfterTheLoss() = runTest {
        val tasks = repository()
        api.list = { _, _ -> emptyList() }
        readList(tasks)
        val since = tasks.store(signIn, slug).losses("WEB")
        assertTrue(tasks.add(tasks.store(signIn, slug), TaskItem(task(number = 1)), "WEB", since))
        api.list = { _, _ -> throw httpError(403) }
        tasks.projectRemoved(slug, "WEB")
        runCurrent()

        assertFalse(tasks.add(tasks.store(signIn, slug), TaskItem(task(number = 2)), "WEB", since))
        assertNull(state(tasks).item(TaskRoute("WEB", "WEB-2")))
    }

    @Test
    fun aListAskedBeforeTheTaskWasGoneDoesNotBringItsRowBack() = runTest {
        val tasks = repository()
        api.list = { _, _ -> listOf(task(number = 1), task(number = 2)) }
        readList(tasks)
        val answer = CompletableDeferred<Unit>()
        val later = CompletableDeferred<Unit>()
        var asked = 0
        api.list = { _, _ ->
            if (++asked == 1) {
                answer.await()
                listOf(task(number = 1), task(number = 2, version = 2))
            } else {
                later.await()
                // It is back: only a read asked after the refusal can say so.
                listOf(task(number = 1), task(number = 2, version = 3))
            }
        }
        tasks.readList(slug, "WEB")
        runCurrent()
        api.byKey = { _, _, _ -> throw httpError(404, """{"code":"task.not_found"}""") }
        readCard(tasks)
        assertEquals(listOf("WEB-2"), state(tasks).lists["WEB"]?.items?.map { it.key })

        answer.complete(Unit)
        runCurrent()
        assertEquals("the rest of the answer counts", listOf("WEB-2" to 2), state(tasks).lists["WEB"]?.items?.map { it.key to it.version })
        later.complete(Unit)
        runCurrent()
        assertEquals(listOf("WEB-1", "WEB-2"), state(tasks).lists["WEB"]?.items?.map { it.key })
        assertEquals(2, asked)
    }

    /** On real threads: a call may come at the very moment the read before it ends. */
    @Test
    fun theJobOfAReadCoversTheAnswerThatWasAskedFor() = runBlocking(Dispatchers.Default) {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val asked = AtomicInteger()
        val stressed = FakeTasksApi()
        val counted = object : app.mobile.api.apis.TasksApi by stressed {
            override suspend fun taskList(slug: String, key: String): List<TaskList200ResponseInner> {
                asked.incrementAndGet()
                return emptyList()
            }
        }
        val tasks = TaskRepository(SessionApi(counted), SessionApi(counted), tokens.signIns, scope)
        val missed = (1..4).map {
            async {
                var missed = 0
                repeat(5_000) {
                    val before = asked.get()
                    tasks.readList(slug, "WEB")?.join()
                    if (asked.get() == before) missed += 1
                }
                missed
            }
        }.sumOf { it.await() }
        scope.cancel()
        assertEquals(0, missed)
    }
}
