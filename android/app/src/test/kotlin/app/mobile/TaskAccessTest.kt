package app.mobile

import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.MessageRepository
import app.mobile.chats.NewChannels
import app.mobile.chats.NewGroups
import app.mobile.chats.PresenceRepository
import app.mobile.chats.SavedRepository
import app.mobile.data.Clock
import app.mobile.data.local.MessageTask
import app.mobile.data.local.encodeTasks
import app.mobile.tasks.MessageRef
import app.mobile.tasks.NewTaskContent
import app.mobile.tasks.NewTaskFailure
import app.mobile.tasks.Place
import app.mobile.tasks.TaskAccess
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskPlaques
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskSaveFailure
import app.mobile.tasks.TaskTrouble
import app.mobile.tasks.WorkspaceTasks
import app.mobile.tasks.base
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import java.net.UnknownHostException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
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
import kotlinx.serialization.SerializationException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/** What a refusal of a workspace or a project takes off "Projects", and what brings it back (UL-1095). */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskAccessTest {
    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private val web = TaskRoute("WEB", "WEB-1")
    private val core = TaskRoute("CORE", "CORE-1")

    private fun refuse(status: Int, code: String): Nothing = throw httpError(status, """{"code":"$code"}""")

    /** Two projects are open, with a card of the first on screen, and the reader is in both. */
    private suspend fun TestScope.process(): TasksProcess {
        val process = TasksProcess(testScheduler)
        process.signedInto("team", "other")
        process.currentWorkspace.set("team")
        process.taskApi.list = { _, key -> listOf(task(project = key)) }
        process.taskApi.byKey = { _, key, _ -> task(project = key) }
        process.loadProjects("team", "WEB", "CORE")
        advanceUntilIdle()
        process.tasks.readList("team", "WEB")
        process.tasks.readList("team", "CORE")
        process.tasks.show("team", web)
        process.tasks.readCard("team", web)
        process.tasks.readChoices("team", "WEB")
        advanceUntilIdle()
        assertShown(process, web, core)
        assertNotNull(process.now.columns["WEB"]?.items)
        return process
    }

    private val TasksProcess.now: WorkspaceTasks get() = tasks.current(signIn, "team")
    private val TasksProcess.mine get() = tasks.unsaved(Place(signIn, "team"))!!

    private fun assertShown(process: TasksProcess, vararg routes: TaskRoute) {
        for (route in listOf(web, core)) {
            if (route in routes) assertNotNull("$route", process.now.item(route)) else assertHidden(process, route)
        }
    }

    private fun assertHidden(process: TasksProcess, route: TaskRoute) {
        assertNull("$route", process.now.item(route))
        assertNull("$route", process.now.rows(route.projectKey))
        assertNull("$route", process.now.columns[route.projectKey]?.items)
        assertNull("$route", process.now.people[route.projectKey]?.items)
    }

    /** No answer about tasks comes from now on. */
    private fun hold(process: TasksProcess): CompletableDeferred<Unit> {
        val held = CompletableDeferred<Unit>()
        val (list, card) = process.taskApi.list to process.taskApi.byKey
        process.taskApi.list = { slug, key -> held.await(); list(slug, key) }
        process.taskApi.byKey = { slug, key, task -> held.await(); card(slug, key, task) }
        return held
    }

    private suspend fun refresh(process: TasksProcess) = runCatching { process.conversations.refresh("team") }

    @Test
    fun aWorkspaceRefusedToAnyListHidesTheTasksOfAllProjects() = runTest {
        val gone: suspend (String) -> Nothing = { refuse(404, "workspace.not_found") }
        for (by in listOf<(TasksProcess) -> Unit>({ it.workspaceApi.projects = gone }, { it.channelsApi.directMessages = gone }, { it.channelsApi.groups = gone })) {
            val process = process()
            hold(process)
            by(process)
            refresh(process)
            runCurrent()
            assertShown(process)
        }
    }

    @Test
    fun aRefusedChannelListHidesThatProjectOnly() = runTest {
        val process = process()
        hold(process)
        process.channelsApi.channels = { if (it == "WEB") refuse(404, "project.not_found") else emptyList() }
        refresh(process)
        runCurrent()
        assertShown(process, core)
    }

    @Test
    fun aProjectTheReaderIsNoLongerInIsHiddenAlsoWhenTheListHasIt() = runTest {
        val process = process()
        hold(process)
        process.workspaceApi.projects = { listOf(project("WEB").copy(canCreateChannel = false), project("CORE")) }
        refresh(process)
        runCurrent()
        assertShown(process, core)
    }

    @Test
    fun refusedPickersHideTheProject() = runTest {
        val process = process()
        hold(process)
        process.taskApi.columns = { refuse(403, "task.read_forbidden") }
        process.tasks.readChoices("team", "WEB")
        runCurrent()
        assertShown(process, core)
    }

    private fun save(process: TasksProcess, value: TaskFieldValue = TaskFieldValue.Priority("HIGH")) =
        assertTrue(process.mine.save(web, value, process.now.item(web)!!.base(value.field)))

    @Test
    fun aRefusedSaveHidesTheProjectAndKeepsItsReason() = runTest {
        val process = process()
        hold(process)
        process.taskApi.update = { _, _, _ -> refuse(403, "task.write_forbidden") }
        save(process)
        runCurrent()
        assertShown(process, core)
        assertEquals(TaskTrouble.Failed(TaskSaveFailure.FORBIDDEN), process.now.edits["WEB-1"]?.get(TaskField.PRIORITY)?.trouble)
    }

    @Test
    fun aRefusedNewTaskHidesTheProjectAndKeepsTheText() = runTest {
        for ((status, code) in listOf(403 to "task.write_forbidden", 404 to "project.not_found")) {
            val process = process()
            process.viewModel.pickProject("WEB")
            advanceUntilIdle()
            process.viewModel.startNewTask()
            process.viewModel.updateNewTaskTitle("typed")
            hold(process)
            process.taskApi.create = { _, _, _ -> refuse(status, code) }
            process.viewModel.submitNewTask()
            runCurrent()
            assertShown(process, core)
            assertEquals("typed", process.sheet?.title)
        }
    }

    /** A proxy or a deploy answers in place of the api: that is no word on the project. */
    @Test
    fun aRefusalWithoutACodeHidesNoProject() = runTest {
        for (status in listOf(403, 404)) {
            val by = { bareError(status) }
            val requests = mapOf<String, suspend (TasksProcess) -> Unit>(
                "tasks" to { it.taskApi.list = { _, _ -> throw by() }; it.tasks.readList("team", "WEB") },
                "card" to { it.taskApi.byKey = { _, _, _ -> throw by() }; it.tasks.readCard("team", web) },
                "channels" to { it.channelsApi.channels = { throw by() }; refresh(it) },
                "save" to { it.taskApi.update = { _, _, _ -> throw by() }; save(it) },
                "new task" to {
                    it.taskApi.create = { _, _, _ -> throw by() }
                    it.viewModel.pickProject("WEB")
                    it.viewModel.startNewTask()
                    it.viewModel.updateNewTaskTitle("typed")
                    it.viewModel.submitNewTask()
                },
            )
            for ((name, ask) in requests) {
                val process = process()
                ask(process)
                runCurrent()
                assertShown(process, web, core)
                assertFalse("$name $status", process.now.isRefused)
                process.tasks.onSignOut()
            }
        }
    }

    // Whoever else hears it

    /** The other repositories that ask about the workspace, told to the same [TasksProcess.tasks]. */
    private inner class Others(val process: TasksProcess, val test: TestScope) {
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(test.testScheduler))
        val signIns = process.tokens.signIns
        val messages = MessageRepository(
            process.messageDao, SessionApi(process.messagesApi), SessionApi(process.workspaceApi), FakeCurrentUserDao(), FakeSendScheduler(), Clock { 0L }, signIns,
            plaques = process.tasks.plaques, tasks = process.tasks,
        )
        val savedApi = FakeSavedApi(process.messagesApi.server)
        val saved = SavedRepository(messages, process.conversations, SessionApi(savedApi), signIns, scope, process.tasks)
        val presence = PresenceRepository(SessionApi(process.workspaceApi), signIns, scope, process.tasks)
        val groups = NewGroups(SessionApi(process.channelsApi), signIns, tasks = process.tasks)
        val channels = NewChannels(SessionApi(process.channelsApi), signIns, process.tasks)
        val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(process.workspaceApi), SessionApi(FakeInviteApi()), signIns, tasks = process.tasks,
        )
        val person = "${idOf("person:Ada")}"

        /** Every other request about the workspace, by name, with what its answer throws. */
        val asks: Map<String, suspend (() -> Throwable) -> Unit> = mapOf(
            "projects" to { by -> process.workspaceApi.projects = { throw by() }; refresh(process) },
            "direct messages" to { by -> process.channelsApi.directMessages = { throw by() }; refresh(process) },
            "groups" to { by -> process.channelsApi.groups = { throw by() }; refresh(process) },
            "people" to { by -> process.workspaceApi.members = { throw by() }; runCatching { process.conversations.members("team") } },
            "people of the feed" to { by -> process.workspaceApi.members = { throw by() }; runCatching { messages.refreshMembers("team") } },
            "choice of the workspace" to { by -> process.workspaceApi.get = { throw by() }; workspaces.select("team") },
            "presence" to { by -> process.workspaceApi.presence = { throw by() }; presence.open("team"); presence.connected(); test.runCurrent() },
            "saved" to { by -> savedApi.failures += by(); saved.openList("team"); test.runCurrent() },
            "direct message to somebody" to { by -> process.channelsApi.open = { throw by() }; process.conversations.openDirectMessage("team", person) },
            "new group" to { by -> process.channelsApi.create = { throw by() }; groups.create("team", listOf(person), UUID.randomUUID()) },
        )
    }

    private fun workspaceGone() = httpError(404, """{"code":"workspace.not_found"}""")

    @Test
    fun aWorkspaceRefusedToAnyRequestHidesTheTasksOfAllProjects() = runTest {
        for (name in Others(process(), this).asks.keys) {
            val process = process()
            hold(process)
            Others(process, this).asks.getValue(name)(::workspaceGone)
            runCurrent()
            assertTrue(name, process.now.isRefused)
            assertShown(process)
            process.tasks.onSignOut()
        }
    }

    /** Neither a bad network nor a refusal of the account or of another person is about the reader's place. */
    @Test
    fun anythingElseThatFailsHidesNothing() = runTest {
        val failures = listOf<() -> Throwable>(
            { httpError(500) }, { httpError(503) }, { httpError(429) }, { httpError(408) }, { UnknownHostException() }, { IOException("reset") },
            { SerializationException("unreadable") },
            { httpError(403, """{"code":"auth.email_not_verified"}""") }, { httpError(403, """{"code":"platform.user_blocked"}""") }, { httpError(403, """{"code":"impersonation.read_only"}""") },
            { httpError(404, """{"code":"auth.session_not_found"}""") }, { bareError(403) }, { bareError(404) }, { httpError(404, "{}") }, { httpError(404, """{"code":""}""") },
        )
        for (name in Others(process(), this).asks.keys) for ((index, failure) in failures.withIndex()) {
            val process = process()
            hold(process)
            runCatching { Others(process, this).asks.getValue(name)(failure) }
            runCurrent()
            assertShown(process, web, core)
            assertNotNull("$name $index", process.now.columns["WEB"]?.items)
        }
        for (name in listOf("direct message to somebody", "new group")) for ((status, code) in listOf(403 to "channel.dm_self", 404 to "workspace.member_not_found")) {
            val process = process()
            hold(process)
            Others(process, this).asks.getValue(name).invoke { httpError(status, """{"code":"$code"}""") }
            runCurrent()
            assertShown(process, web, core)
        }
    }

    @Test
    fun aRefusedNewChannelHidesTheProject() = runTest {
        for ((status, code, isShown) in listOf(
            Triple(403, "channel.create_forbidden", false), Triple(404, "project.not_found", false), Triple(403, "auth.email_not_verified", true), Triple(500, "x", true), Triple(403, "", true), Triple(404, "", true),
        )) {
            val process = process()
            hold(process)
            process.channelsApi.createChannel = { refuse(status, code) }
            Others(process, this).channels.create(process.signIn, "team", "WEB", "name", "", isPrivate = false)
            runCurrent()
            if (isShown) assertShown(process, web, core) else assertShown(process, core)
        }
    }

    @Test
    fun aFailedRequestAboutAProjectHidesNothing() = runTest {
        for (failure in listOf<() -> Throwable>({ httpError(503) }, { UnknownHostException() }, { httpError(403, """{"code":"auth.email_not_verified"}""") })) {
            val process = process()
            hold(process)
            process.channelsApi.channels = { throw failure() }
            refresh(process)
            process.taskApi.columns = { throw failure() }
            process.tasks.readChoices("team", "WEB")
            process.taskApi.update = { _, _, _ -> throw failure() }
            save(process)
            runCurrent()
            assertShown(process, web, core)
        }
    }

    // The order

    /** Only a request asked for after the refusal was heard brings anything back, whichever of them was asked for first. */
    @Test
    fun whatWasOnItsWayAtARefusalShowsNothing() = runTest {
        for (isWorkspace in listOf(false, true)) {
            val process = process()
            val early = CompletableDeferred<Unit>()
            val late = CompletableDeferred<Unit>()
            var asked = 0
            process.taskApi.list = { _, key -> (if (asked++ < 2) early else late).await(); listOf(task(project = key, version = 2)) }
            process.taskApi.byKey = { _, _, _ -> late.await(); task() }
            process.tasks.readList("team", "WEB")
            process.tasks.readList("team", "CORE")
            runCurrent()
            tell(process, isWorkspace)
            early.complete(Unit)
            runCurrent()
            assertHidden(process, web)
            late.complete(Unit)
            advanceUntilIdle()
            assertShown(process, web, core)
            assertNotNull("the pickers are back with the card", process.now.columns["WEB"]?.items)
        }
    }

    private fun tell(process: TasksProcess, isWorkspace: Boolean, askedAt: Long = process.tasks.asking()) =
        if (isWorkspace) process.tasks.workspaceRefused("team", askedAt) else process.tasks.projectRefused("team", "WEB", TaskFailure.PROJECT_GONE, askedAt)

    /** The reader was let in by a request asked for later. Of a project nothing goes, a workspace closes for one read (UL-1100). */
    @Test
    fun aRefusalOlderThanWhatIsShownHidesAWorkspaceOnlyAndReadsOnce() = runTest {
        for (isWorkspace in listOf(false, true)) {
            val process = process()
            val before = process.tasks.asking()
            process.tasks.readList("team", "WEB")
            process.tasks.readCard("team", web)
            advanceUntilIdle()
            val (lists, cards) = process.taskApi.listCalls.size to process.taskApi.cardCalls.size
            tell(process, isWorkspace, before)
            if (isWorkspace) assertHidden(process, web) else assertShown(process, web, core)
            advanceUntilIdle()
            assertShown(process, web, core)
            assertEquals(lists + if (isWorkspace) 2 else 1, process.taskApi.listCalls.size)
            assertEquals(cards + 1, process.taskApi.cardCalls.size)
        }
    }

    /** What was on its way when it was heard, asked for before or after it, opens nothing either. */
    @Test
    fun anOlderRefusalClosesAWorkspaceUntilANewerRead() {
        var moment = 0L
        val access = TaskAccess { ++moment }
        val refused = ++moment
        val list = ++moment
        val onItsWay = ++moment
        access.admitWorkspace(list)
        access.refuseWorkspace(refused)
        assertEquals(TaskFailure.WORKSPACE_GONE, access.block("WEB"))
        assertFalse(access.admitWorkspace(onItsWay))
        assertTrue(access.isRefused)
        assertTrue(access.admitWorkspace(++moment))
        assertNull(access.block("WEB"))
    }

    /** Typed in a card and in the sheet, and not sent yet. */
    @Test
    fun aShortClosingTakesNoTypedText() = runTest {
        val process = process()
        val before = process.tasks.asking()
        process.viewModel.pickProject("WEB")
        process.tasks.readCard("team", web)
        advanceUntilIdle()
        process.viewModel.startNewTask()
        process.viewModel.updateNewTaskTitle("typed")
        val editor = process.tasks.unsaved(Place(process.signIn, "team"))!!
        editor.beginTyping(web, TaskField.TITLE, process.now.item(web)!!.base(TaskField.TITLE))
        editor.type(web, TaskField.TITLE, "in the card")
        tell(process, isWorkspace = true, before)
        advanceUntilIdle()
        assertShown(process, web, core)
        assertEquals("typed", process.sheet?.title)
        assertEquals("in the card", process.now.drafts["WEB-1"]?.get(TaskField.TITLE)?.text)
    }

    @Test
    fun aSecondRefusalHidesWhatWasAskedForBetweenTheTwo() = runTest {
        for (isWorkspace in listOf(false, true)) {
            val process = process()
            val gates = List(2) { CompletableDeferred<Unit>() }
            val asked = mutableMapOf<String, Int>()
            process.taskApi.list = { _, key -> gates[if (asked.merge(key, 1, Int::plus) == 1) 0 else 1].await(); listOf(task(project = key)) }
            process.taskApi.byKey = { _, _, _ -> gates[1].await(); task() }
            val first = process.tasks.asking()
            val second = process.tasks.asking()
            tell(process, isWorkspace, second)
            runCurrent()
            assertEquals("read again by itself", 1, asked["WEB"])
            // Heard second, though asked for first: what was asked for in between can be older than it.
            tell(process, isWorkspace, first)
            gates[0].complete(Unit)
            runCurrent()
            assertHidden(process, web)
            gates[1].complete(Unit)
            advanceUntilIdle()
            assertShown(process, web, core)
        }
    }

    @Test
    fun theReasonIsThatOfTheNewerQuestion() = runTest {
        val process = process()
        hold(process)
        val first = process.tasks.asking()
        val second = process.tasks.asking()
        process.tasks.projectRefused("team", "WEB", TaskFailure.FORBIDDEN, second)
        process.tasks.projectRefused("team", "WEB", TaskFailure.PROJECT_GONE, first)
        assertEquals(TaskFailure.FORBIDDEN, process.now.block("WEB"))
        assertEquals(TaskFailure.FORBIDDEN, process.now.lists["WEB"]?.failure)
        process.tasks.projectRefused("team", "WEB", TaskFailure.PROJECT_GONE, process.tasks.asking())
        assertEquals(TaskFailure.PROJECT_GONE, process.now.block("WEB"))
    }

    /** After an older one was heard, one in between is still older than the newest. */
    @Test
    fun anOlderRefusalDoesNotMakeTheNextOneTheNewest() = runTest {
        val process = process()
        hold(process)
        val (first, second, third) = List(3) { process.tasks.asking() }
        process.tasks.projectRefused("team", "WEB", TaskFailure.FORBIDDEN, third)
        process.tasks.projectRefused("team", "WEB", TaskFailure.PROJECT_GONE, first)
        process.tasks.projectRefused("team", "WEB", TaskFailure.PROJECT_GONE, second)
        assertEquals(TaskFailure.FORBIDDEN, process.now.block("WEB"))
    }

    @Test
    fun aProjectRefusedWhileTheWorkspaceIsRefusedStaysHiddenAfterIt() = runTest {
        val process = process()
        val asked = process.tasks.asking()
        process.taskApi.list = { _, key -> if (key == "WEB") throw UnknownHostException() else listOf(task(project = key)) }
        process.taskApi.byKey = { _, _, _ -> throw UnknownHostException() }
        process.tasks.workspaceRefused("team", process.tasks.asking())
        process.tasks.projectRefused("team", "WEB", TaskFailure.FORBIDDEN, asked)
        advanceUntilIdle()
        assertShown(process, core)
        assertEquals(TaskFailure.FORBIDDEN, process.now.block("WEB"))
        assertEquals(TaskFailure.FORBIDDEN, process.now.lists["WEB"]?.failure)
        assertEquals(TaskFailure.FORBIDDEN, process.now.cards["WEB-1"]?.failure)
    }

    // Back again, without end

    /** The shell reads the lists whenever the tasks ask for it. */
    private fun TestScope.shell(process: TasksProcess): () -> Int {
        var lists = 0
        CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)).launch {
            process.tasks.projectListReloads.collect {
                // Without end the test would never get to say so.
                if (++lists > 100) awaitCancellation()
                refresh(process)
            }
        }
        return { lists }
    }

    private val TasksProcess.requests get() = taskApi.run { listCalls.size + cardCalls.size + columnCalls.size + peopleCalls.size }

    @Test
    fun theListsAreBackByThemselvesWithTheAccess() = runTest {
        for (isWorkspace in listOf(false, true)) {
            val process = process()
            val lists = shell(process)
            val (list, card) = process.taskApi.list to process.taskApi.byKey
            process.taskApi.list = { slug, key -> if (isWorkspace || key == "WEB") refuse(404, "project.not_found") else list(slug, key) }
            process.taskApi.byKey = { _, _, _ -> refuse(404, "project.not_found") }
            process.workspaceApi.projects = { if (isWorkspace) throw workspaceGone() else listOf(project("CORE")) }
            refresh(process)
            advanceUntilIdle()
            if (isWorkspace) assertShown(process) else assertShown(process, core)
            val quiet = process.requests to lists()
            advanceTimeBy(600_000)
            assertEquals("nothing goes on by itself", quiet, process.requests to lists())

            process.taskApi.list = list
            process.taskApi.byKey = card
            process.workspaceApi.projects = { listOf(project("WEB"), project("CORE")) }
            refresh(process)
            advanceUntilIdle()
            assertShown(process, web, core)
            assertNotNull(process.now.columns["WEB"]?.items)
            assertFalse(process.now.isRefused)
        }
    }

    /** The lists go on naming what every read of it refuses, and a save or a slow read is out all the while. */
    @Test
    fun aProjectThatIsGoneMakesNoLoopWhateverIsOut() = runTest {
        for (out in listOf("nothing", "save", "card", "picker")) for (isListed in listOf(true, false)) for ((status, code) in listOf(404 to "project.not_found", 403 to "task.read_forbidden")) {
            val process = process()
            val lists = shell(process)
            val never = CompletableDeferred<Unit>()
            process.taskApi.list = { _, key -> if (process.requests > 500) awaitCancellation() else if (key == "WEB") refuse(status, code) else listOf(task(project = key)) }
            process.taskApi.byKey = { _, _, _ -> if (out == "card") never.await(); refuse(status, code) }
            process.taskApi.columns = { if (out == "picker") never.await(); refuse(status, code) }
            process.taskApi.people = { refuse(status, code) }
            process.taskApi.update = { _, _, _ -> never.await(); refuse(status, code) }
            process.workspaceApi.projects = { listOfNotNull(project("WEB").takeIf { isListed }, project("CORE")) }
            if (out == "save") save(process)
            runCurrent()
            val before = process.requests
            process.tasks.readList("team", "WEB")
            process.tasks.readCard("team", web)
            process.tasks.readChoices("team", "WEB")
            advanceTimeBy(600_000)
            assertShown(process, core)
            assertTrue("$out $isListed $status: ${process.requests - before} reads, ${lists()} lists", process.requests - before <= 24 && lists() <= 3)
            process.tasks.onSignOut()
        }
    }

    /** The list and the card can be read, and the pickers never: the project shows without them, and that is the end of it. */
    @Test
    fun pickersThatAreRefusedForeverAreNotAskedForever() = runTest {
        val process = process()
        val before = process.requests
        process.taskApi.columns = { if (process.requests - before > 200) awaitCancellation() else refuse(403, "task.read_forbidden") }
        process.tasks.readChoices("team", "WEB")
        advanceUntilIdle()
        assertTrue("${process.requests - before}", process.requests - before <= 16)
        assertNotNull(process.now.item(web))
        assertNull(process.now.columns["WEB"]?.items)
        assertEquals(TaskFailure.FORBIDDEN, process.now.columns["WEB"]?.failure)
    }

    // What the reader wrote

    @Test
    fun afterASecondRefusalByAPickerNothingShowsAndNothingIsSent() = runTest {
        for (failure in listOf<() -> Throwable>({ httpError(503) }, { UnknownHostException() })) {
            val process = process()
            process.viewModel.pickProject("WEB")
            advanceUntilIdle()
            process.viewModel.startNewTask()
            process.viewModel.updateNewTaskTitle("typed")
            var refusals = 0
            process.taskApi.update = { _, _, _ -> refuse(403, "task.write_forbidden") }
            // The reads after the save let the reader in; then a picker is refused, and nothing answers any more.
            process.taskApi.columns = { refusals++; refuse(403, "task.read_forbidden") }
            val list = process.taskApi.list
            process.taskApi.list = { slug, key -> if (refusals > 0) throw failure() else list(slug, key) }
            process.taskApi.byKey = { _, key, _ -> if (refusals > 0) throw failure() else task(project = key) }
            save(process)
            advanceUntilIdle()
            assertTrue(refusals > 0)
            assertShown(process, core)
            process.viewModel.submitNewTask()
            advanceUntilIdle()
            assertEquals(0, process.taskApi.createCalls.size)
            assertEquals("typed", process.sheet?.title)
            assertNotNull(process.sheet?.failure)

            process.taskApi.list = list
            process.viewModel.submitNewTask()
            advanceUntilIdle()
            assertEquals(1, process.taskApi.createCalls.size)
        }
    }

    /** The request waits for a new token; the reader may be in another workspace by then. */
    @Test
    fun aNewTaskThatWaitsForATokenDoesNotLeaveForALostPlace() = runTest {
        for (isWorkspace in listOf(false, true)) for (isAway in listOf(false, true)) for (isLost in listOf(false, true)) {
            val process = process()
            process.viewModel.pickProject("WEB")
            advanceUntilIdle()
            process.viewModel.startNewTask()
            process.viewModel.updateNewTaskTitle("typed")
            val token = CompletableDeferred<Unit>()
            var left = 0
            process.taskApi.create = { _, key, request ->
                val asked = askedNow()
                token.await()
                asked.ensureMayLeave()
                left++
                task(project = key, number = 9, title = request.title)
            }
            process.viewModel.submitNewTask()
            runCurrent()
            if (isAway) process.currentWorkspace.set("other")
            runCurrent()
            val held = hold(process)
            if (isLost) tell(process, isWorkspace)
            token.complete(Unit)
            runCurrent()
            assertEquals("workspace $isWorkspace away $isAway", if (isLost) 0 else 1, left)
            if (isLost) {
                if (!isAway) assertEquals(if (isWorkspace) NewTaskFailure.WORKSPACE_GONE else NewTaskFailure.PROJECT_GONE, process.sheet?.failure)
                process.currentWorkspace.set("team")
                held.complete(Unit)
                advanceUntilIdle()
                // A sheet that the switch put away is opened by its button, once the list is back.
                if (isAway) process.viewModel.startNewTask()
                assertEquals("workspace $isWorkspace away $isAway", "typed", process.sheet?.title)
            }
        }
    }

    /** The press was for the project as it was before. Another one sends. */
    @Test
    fun aNewTaskThatWaitedThroughALossIsNotSentByItself() = runTest {
        val process = process()
        process.viewModel.pickProject("WEB")
        advanceUntilIdle()
        process.viewModel.startNewTask()
        process.viewModel.updateNewTaskTitle("typed")
        val token = CompletableDeferred<Unit>()
        var left = 0
        process.taskApi.create = { _, key, request ->
            val asked = askedNow()
            token.await()
            asked.ensureMayLeave()
            left++
            task(project = key, number = 9, title = request.title)
        }
        process.viewModel.submitNewTask()
        runCurrent()
        tell(process, isWorkspace = false)
        // Not further: the press has a time limit of its own.
        runCurrent()
        assertShown(process, web, core)
        token.complete(Unit)
        advanceUntilIdle()
        assertEquals(0, left)
        assertEquals("typed", process.sheet?.title)
        assertEquals("the project is there", NewTaskFailure.NOT_SENT, process.sheet?.failure)
        process.viewModel.submitNewTask()
        advanceUntilIdle()
        assertEquals(1, left)
    }

    /** Which projects the reader was in is what the newest list says, also when an older one answers after it. */
    @Test
    fun anOlderListOfTheProjectsChangesNothing() = runTest {
        val process = process()
        val older = process.tasks.asking()
        process.tasks.keepProjects("team", setOf("WEB", "CORE"))
        val before = process.requests
        process.tasks.keepProjects("team", setOf("CORE"), older)
        advanceUntilIdle()
        assertNull(process.now.block("WEB"))
        assertEquals("nor is anything read for it", before, process.requests)
        process.tasks.keepProjects("team", setOf("CORE"))
        assertEquals(TaskFailure.PROJECT_GONE, process.now.block("WEB"))
    }

    /** The access is back by one read, and the list's own failed just then: the next list of the projects has it asked again. */
    @Test
    fun whatIsEmptyByItsOwnFailureIsReadWithTheNextProjects() = runTest {
        val process = process()
        val list = process.taskApi.list
        process.taskApi.list = { _, _ -> throw httpError(503) }
        tell(process, isWorkspace = false)
        advanceUntilIdle()
        assertNotNull("the card let the reader in", process.now.item(web))
        assertNull(process.now.rows("WEB"))
        process.taskApi.list = list
        refresh(process)
        advanceUntilIdle()
        assertNotNull(process.now.rows("WEB"))
    }

    /** An event names no reason, and the reads that would have say nothing about the reader. */
    @Test
    fun aClosedProjectSaysSoWhenItsReadsFailOtherwise() = runTest {
        val process = process()
        process.taskApi.list = { _, _ -> throw httpError(503) }
        process.taskApi.byKey = { _, _, _ -> throw httpError(503) }
        process.tasks.projectRemoved("team", "WEB")
        advanceUntilIdle()
        assertHidden(process, web)
        assertEquals(TaskFailure.PROJECT_GONE, process.now.lists["WEB"]?.failure)
        assertEquals(TaskFailure.PROJECT_GONE, process.now.cards[web.taskKey]?.failure)
    }

    /** Each save is asked for by the reader, so what a refusal takes is read again after the tenth as after the first. */
    @Test
    fun everyRefusedSaveHasTheProjectReadAgain() = runTest {
        val process = process()
        process.taskApi.update = { _, _, _ -> refuse(403, "task.write_forbidden") }
        repeat(10) {
            save(process)
            advanceUntilIdle()
            assertNotNull("save $it", process.now.rows("WEB"))
        }
    }

    @Test
    fun moreRefusalsOfAClosedProjectAskNothing() = runTest {
        val process = process()
        process.taskApi.list = { _, _ -> throw httpError(503) }
        process.taskApi.byKey = { _, _, _ -> throw httpError(503) }
        tell(process, isWorkspace = false)
        advanceUntilIdle()
        val before = process.requests
        repeat(3) { tell(process, isWorkspace = false); advanceUntilIdle() }
        assertEquals(before, process.requests)
    }

    /** The reads that go by themselves are spent, the last is out since before a refusal, and then the access is back. */
    @Test
    fun anAnswerThatIsWorthNothingIsNotWaitedFor() = runTest {
        for (refusals in 1..8) {
            val process = process()
            val answers = mutableListOf<CompletableDeferred<Unit>>()
            process.taskApi.list = { _, key -> CompletableDeferred<Unit>().also(answers::add).await(); listOf(task(project = key)) }
            process.taskApi.byKey = { _, _, _ -> throw httpError(503) }
            repeat(refusals) {
                // Asked before the refusal of the round before, so it opens nothing; the read after it goes out.
                if (it > 1) answers.last().complete(Unit)
                runCurrent()
                tell(process, isWorkspace = false)
                runCurrent()
            }
            process.tasks.keepProjects("team", setOf("WEB", "CORE"))
            repeat(3) { runCurrent(); answers.forEach { it.complete(Unit) } }
            advanceUntilIdle()
            assertNotNull("$refusals refusals", process.now.rows("WEB"))
        }
    }

    /** The save was out when the project closed: that it is refused as well is one more refusal, for what was asked meanwhile. */
    @Test
    fun aLateRefusalOfASaveCounts() = runTest {
        val process = process()
        val save = CompletableDeferred<Unit>()
        process.taskApi.update = { _, _, _ -> save.await(); refuse(403, "task.write_forbidden") }
        save(process)
        runCurrent()
        val held = hold(process)
        tell(process, isWorkspace = false)
        runCurrent()
        val never = CompletableDeferred<Unit>()
        save.complete(Unit)
        runCurrent()
        process.taskApi.list = { _, _ -> never.await(); emptyList() }
        process.taskApi.byKey = { _, _, _ -> never.await(); task() }
        held.complete(Unit)
        runCurrent()
        assertHidden(process, web)
    }

    @Test
    fun theTextOfASaveRefusedWithItsProjectStays() = runTest {
        val process = process()
        var sent = 0
        process.taskApi.update = { _, _, _ -> sent++; refuse(404, "project.not_found") }
        save(process, TaskFieldValue.Title("typed"))
        advanceUntilIdle()
        assertShown(process, web, core)
        assertEquals("typed", process.now.drafts["WEB-1"]?.get(TaskField.TITLE)?.text)
        assertEquals("only the reader sends it again", 1, sent)
    }

    /** A create waits for its token in a workspace that was left, and [lose] tells of the project there. How many left. */
    private suspend fun TestScope.leavesAway(process: TasksProcess, lose: suspend () -> Unit): Int {
        val token = CompletableDeferred<Unit>()
        var left = 0
        process.taskApi.create = { _, key, request ->
            val asked = askedNow()
            token.await()
            asked.ensureMayLeave()
            left++
            task(project = key, number = 9, title = request.title)
        }
        process.viewModel.pickProject("WEB")
        runCurrent()
        process.viewModel.startNewTask()
        process.viewModel.updateNewTaskTitle("typed")
        process.viewModel.submitNewTask()
        runCurrent()
        process.currentWorkspace.set("other")
        runCurrent()
        lose()
        token.complete(Unit)
        runCurrent()
        return left
    }

    /** A list older than what is shown lacks the project, so it stays open; the next list without it is the newest word. */
    @Test
    fun aProjectThatAnOlderListLackedIsStillWatched() = runTest {
        for (isRemoved in listOf(false, true)) {
            val process = process()
            process.tasks.hide("team", web)
            val older = process.tasks.asking()
            process.tasks.readList("team", "WEB")
            advanceUntilIdle()
            process.tasks.keepProjects("team", setOf("CORE"), older)
            advanceUntilIdle()
            assertNull(process.now.block("WEB"))
            val left = leavesAway(process) { process.tasks.keepProjects("team", if (isRemoved) setOf("CORE") else setOf("CORE", "WEB")) }
            assertEquals("removed $isRemoved", if (isRemoved) 0 else 1, left)
        }
    }

    @Test
    fun aRemovalHeardAwayHoldsBackWhatWaits() = runTest {
        val process = process()
        assertEquals(0, leavesAway(process) { process.tasks.projectRemoved("team", "web") })
        assertEquals(TaskFailure.PROJECT_GONE, process.tasks.store(process.signIn, "team").block("WEB"))
        process.currentWorkspace.set("team")
        advanceUntilIdle()
        assertNull("the read of the return lets in", process.now.block("WEB"))
        assertNotNull(process.now.rows("WEB"))
    }

    /** Refusals by others, each a stray one: the reads that go by themselves are not used up by those that let the reader in. */
    @Test
    fun strayRefusalsNeverUseUpTheReads() = runTest {
        for (isWorkspace in listOf(false, true)) {
            val process = process()
            repeat(20) {
                val before = process.requests
                tell(process, isWorkspace)
                advanceUntilIdle()
                assertShown(process, web, core)
                assertTrue("refusal $it: ${process.requests - before} requests", process.requests - before <= 6)
            }
        }
    }

    /** The list lets in and the card is refused, again and again: each return is taken back by a read of the app itself. */
    @Test
    fun aReturnThatTheAppsOwnReadTakesBackRenewsNothing() = runTest {
        val process = process()
        process.taskApi.byKey = { _, _, _ -> if (process.requests > 500) awaitCancellation() else refuse(403, "task.read_forbidden") }
        val before = process.requests
        tell(process, isWorkspace = false)
        advanceUntilIdle()
        assertTrue("${process.requests - before} requests", process.requests - before < 30)
    }

    /** Refused from the first list on: that is the reason, not a list that could not be read. */
    @Test
    fun aWorkspaceRefusedAtOnceIsNoFailedList() = runTest {
        val process = TasksProcess(testScheduler)
        process.signedInto("team")
        process.currentWorkspace.set("team")
        process.workspaceApi.projects = { throw workspaceGone() }
        refresh(process)
        advanceUntilIdle()
        assertTrue(process.viewModel.taskProjectsRefused.value)
        assertFalse(process.viewModel.taskProjectsFailed.value)
        process.workspaceApi.projects = { throw httpError(503) }
        refresh(process)
        advanceUntilIdle()
        assertTrue("still refused", process.viewModel.taskProjectsRefused.value)
    }

    /** Neither the tab nor the sheet of a message goes on naming what is in a workspace that is closed. */
    @Test
    fun aRefusedWorkspaceNamesNoProjects() = runTest {
        val process = process()
        val held = hold(process)
        assertEquals(2, process.viewModel.ui.value.projects?.size)
        tell(process, isWorkspace = true)
        runCurrent()
        assertNull(process.viewModel.ui.value.projects)
        assertNull(process.viewModel.ui.value.selectedProject)
        assertNull(process.viewModel.taskProjects.value)
        assertTrue(process.viewModel.taskProjectsRefused.value)
        assertFalse(process.viewModel.taskProjectsFailed.value)
        held.complete(Unit)
        advanceUntilIdle()
        assertEquals(2, process.viewModel.ui.value.projects?.size)
        assertEquals(2, process.viewModel.taskProjects.value?.size)
        assertFalse(process.viewModel.taskProjectsRefused.value)
    }

    /** The task was lost by itself while its save was out; the project goes with the save's refusal, and so do its other rows. */
    @Test
    fun aRefusedSaveOfALostTaskHidesTheOtherRows() = runTest {
        val process = process()
        process.taskApi.list = { _, key -> listOf(task(project = key), task(project = key, number = 2)) }
        process.tasks.readList("team", "WEB")
        advanceUntilIdle()
        val answer = CompletableDeferred<Unit>()
        process.taskApi.update = { _, _, _ -> answer.await(); refuse(403, "task.write_forbidden") }
        save(process)
        runCurrent()
        process.taskApi.byKey = { _, _, _ -> refuse(404, "task.not_found") }
        process.tasks.readCard("team", web)
        advanceUntilIdle()
        assertEquals(listOf("WEB-2"), process.now.rows("WEB")?.map { it.key })
        hold(process)
        answer.complete(Unit)
        runCurrent()
        assertShown(process, core)
    }

    /** Asked before the refusal, and failed after it: the read that has to tell goes out all the same. */
    @Test
    fun aReadThatFailsAfterALossIsFollowedByOneThatTells() = runTest {
        for (isWorkspace in listOf(false, true)) {
            val process = process()
            val pending = CompletableDeferred<Unit>()
            val (list, card) = process.taskApi.list to process.taskApi.byKey
            process.taskApi.list = { _, _ -> pending.await(); throw httpError(503) }
            process.taskApi.byKey = { _, _, _ -> pending.await(); throw httpError(503) }
            process.tasks.readList("team", "WEB")
            process.tasks.readList("team", "CORE")
            process.tasks.readCard("team", web)
            runCurrent()
            tell(process, isWorkspace)
            process.taskApi.list = list
            process.taskApi.byKey = card
            pending.complete(Unit)
            advanceUntilIdle()
            assertShown(process, web, core)
        }
    }

    /**
     * A read's answer is dropped while the project is closed, and another read lets the reader in before that one is over,
     * at each step of it: nobody waits for the dropped answer.
     */
    @Test
    fun whatWasDroppedJustBeforeTheReturnIsAskedAgain() = runTest {
        for (read in listOf("list", "card", "columns", "people")) for (step in 1..12) {
            val process = process()
            val answers = listOf("list", "columns", "people", "card").associateWith { CompletableDeferred<Unit>() }
            val api = process.taskApi
            val (list, card) = api.list to api.byKey
            val (columns, people) = api.columns to api.people
            var fails: String? = read
            fun failOnce(name: String) {
                if (fails == name) { fails = null; throw httpError(503) }
            }
            api.list = { slug, key ->
                answers.getValue("list").await()
                if (key == "WEB") failOnce("list")
                list(slug, key)
            }
            api.byKey = { slug, key, task ->
                answers.getValue("card").await()
                if (key == "WEB") failOnce("card")
                card(slug, key, task)
            }
            api.columns = { answers.getValue("columns").await(); columns(it) }
            api.people = { answers.getValue("people").await(); people(it) }
            tell(process, isWorkspace = false)
            process.tasks.readChoices("team", "WEB")
            runCurrent()
            assertHidden(process, web)
            var left = step
            process.tokens.onSessionRead = {
                if (--left == 0) {
                    answers.getValue(if (read == "card") "list" else "card").complete(Unit)
                    testScheduler.runCurrent()
                }
            }
            answers.getValue(read).complete(Unit)
            runCurrent()
            process.tokens.onSessionRead = {}
            answers.values.forEach { it.complete(Unit) }
            advanceUntilIdle()
            val of = "$read $step"
            // One whose failure came after the return says so itself.
            process.now.lists.getValue("WEB").let { assertTrue("$of: the list", it.items != null || (read == "list" && it.failure == TaskFailure.UNAVAILABLE)) }
            process.now.cards.getValue("WEB-1").let { assertTrue("$of: the card", it.item != null || (read == "card" && it.failure == TaskFailure.UNAVAILABLE)) }
            assertNotNull("$of: the columns", process.now.columns["WEB"]?.items)
            assertNotNull("$of: the people", process.now.people["WEB"]?.items)
        }
    }

    @Test
    fun aRefusalOfTheMessageATaskIsMadeFromHidesNothing() = runTest {
        val process = process()
        hold(process)
        process.taskApi.create = { _, _, _ -> refuse(403, "task.source_message_forbidden") }
        runCatching { process.tasks.create(process.signIn, "team", NewTaskContent("WEB", "t", ""), UUID.randomUUID(), MessageRef("c", "${idOf("m")}")) }
        runCurrent()
        assertShown(process, web, core)
    }

    @Test
    fun aTypedTextWaitsForTheProjectAndIsNotSent() = runTest {
        for (isWorkspace in listOf(false, true)) {
            val process = process()
            val typed = TaskFieldValue.Title("mine")
            val token = CompletableDeferred<Unit>()
            var left = 0
            process.taskApi.update = { _, _, _ ->
                val asked = askedNow()
                token.await()
                asked.ensureMayLeave()
                left++
                task()
            }
            save(process, typed)
            runCurrent()
            val held = hold(process)
            tell(process, isWorkspace)
            token.complete(Unit)
            runCurrent()
            assertEquals(0, left)
            assertHidden(process, web)
            assertTrue(process.now.hasUnsavedText("WEB-1"))
            held.complete(Unit)
            advanceUntilIdle()
            assertShown(process, web, core)
            assertEquals("mine", process.now.drafts["WEB-1"]?.get(TaskField.TITLE)?.text)
            assertEquals(0, left)
        }
    }

    // Other places

    @Test
    fun aRefusalHeardAwayIsKnownOnTheReturn() = runTest {
        for (isWorkspace in listOf(false, true)) {
            val process = process()
            process.tasks.activate(process.signIn, "other")
            tell(process, isWorkspace)
            process.tasks.activate(process.signIn, "team")
            assertEquals(if (isWorkspace) TaskFailure.WORKSPACE_GONE else TaskFailure.PROJECT_GONE, process.now.block("WEB"))
            assertNull(process.tasks.current(process.signIn, "other").block("WEB"))
            process.tasks.readList("team", "WEB")
            advanceUntilIdle()
            assertNotNull(process.now.item(web))
            assertNull(process.now.block("WEB"))
        }
    }

    @Test
    fun nothingOfOneAccountReachesTheNext() = runTest {
        val process = process()
        val signIn = process.signIn
        val gate = CompletableDeferred<Unit>()
        process.workspaceApi.projects = { gate.await(); throw workspaceGone() }
        val late = launch { refresh(process) }
        runCurrent()
        process.tasks.workspaceRefused("team", process.tasks.asking())
        process.tasks.onSignOut()
        process.tokens.save(null)
        process.tokens.save(Tokens("next", "next"))
        assertNotEquals(signIn, process.signIn)
        assertFalse(process.now.isRefused)
        process.tasks.readList("team", "WEB")
        advanceUntilIdle()
        gate.complete(Unit)
        late.join()
        advanceUntilIdle()
        assertFalse(process.now.isRefused)
        assertNotNull(process.now.item(web))
    }

    // The tasks under messages

    @Test
    fun theTasksUnderMessagesGoWithTheWorkspaceAndComeBackWithAPage() = runTest {
        val plaques = TaskPlaques()
        val row = reactionRow().copy(id = "m", channelId = "general", tasksJson = null)
        val withTask = row.copy(tasksJson = encodeTasks(listOf(MessageTask("WEB-1", "WEB", "first", "TODO"))))
        val doubts = mutableListOf<String>()
        plaques.onDoubt = { doubts += it }
        plaques.place("team", listOf("general"))
        plaques.takePage("general", listOf(withTask), plaques.asking())
        assertEquals(1, plaques.shown(row).size)
        val before = plaques.asking()
        plaques.loseAll("other")
        assertEquals(1, plaques.shown(row).size)
        plaques.loseAll("team")
        assertEquals(0, plaques.shown(row).size)
        assertEquals("read again", listOf("general"), doubts)
        plaques.takePage("general", listOf(withTask), before)
        assertEquals("asked before the refusal", 0, plaques.shown(row).size)
        plaques.takePage("general", listOf(withTask), plaques.asking())
        assertEquals(1, plaques.shown(row).size)
        plaques.loseAll("team")
        plaques.clear()
        plaques.place("team", listOf("general"))
        plaques.takePage("general", listOf(withTask), plaques.asking())
        assertEquals(1, plaques.shown(row).size)
    }

    @Test
    fun theRepositoryTellsThePlaques() = runTest {
        for (way in listOf("list of the projects", "own read")) {
            val process = process()
            val plaques = process.tasks.plaques
            val row = reactionRow().copy(id = "m", channelId = "general", tasksJson = null)
            val withTask = row.copy(tasksJson = encodeTasks(listOf(MessageTask("CORE-1", "CORE", "first", "TODO"))))
            val doubts = mutableListOf<String>()
            plaques.onDoubt = { doubts += it }
            plaques.place("team", listOf("general"))
            plaques.takePage("general", listOf(withTask), plaques.asking())
            assertEquals(1, plaques.shown(row).size)
            val held = hold(process)
            process.tasks.workspaceRefused("team", process.tasks.asking())
            assertEquals(0, plaques.shown(row).size)
            assertEquals(listOf("general"), doubts)
            doubts.clear()
            if (way == "own read") held.complete(Unit) else process.tasks.keepProjects("team", setOf("WEB", "CORE"))
            runCurrent()
            assertTrue("$way: read again with the access", "general" in doubts)
        }
    }

    /** An event is no page: what it tells of waits for one that was asked for after the refusal. */
    @Test
    fun aTaskMadeAfterARefusalWaitsForAPage() {
        val plaques = TaskPlaques()
        val row = reactionRow().copy(id = "m", channelId = "general", tasksJson = null)
        val page = listOf(row.copy(tasksJson = encodeTasks(listOf(MessageTask("WEB-1", "WEB", "first", "TODO")))))
        plaques.place("team", listOf("general"))
        plaques.takePage("general", page, plaques.asking())
        val before = plaques.asking()
        plaques.loseAll("team")
        val doubts = mutableListOf<String>()
        plaques.onDoubt = { doubts += it }
        plaques.hearCreated("team", MessageRef("general", "m"), MessageTask("WEB-2", "WEB", "second", "TODO"), 1)
        assertEquals(emptyList<MessageTask>(), plaques.shown(row))
        assertEquals("a page is asked for", listOf("general"), doubts)
        plaques.takePage("general", page, before)
        assertEquals(emptyList<MessageTask>(), plaques.shown(row))
        plaques.takePage("general", page, plaques.asking())
        assertEquals(listOf("WEB-1"), plaques.shown(row).map { it.key })
    }

    /** A row whose workspace is not known may be of the refused one. */
    @Test
    fun aRowOfAnUnknownWorkspaceShowsNothingAfterARefusal() {
        val plaques = TaskPlaques()
        val row = reactionRow().copy(id = "m", channelId = "general", tasksJson = null)
        plaques.takePage("general", listOf(row.copy(tasksJson = encodeTasks(listOf(MessageTask("WEB-1", "WEB", "first", "TODO"))))), plaques.asking())
        assertEquals(1, plaques.shown(row).size)
        plaques.loseAll("team")
        assertEquals(0, plaques.shown(row).size)
    }
}
