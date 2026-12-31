package app.mobile

import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.api.models.WorkspaceGetPresence200Response
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.NewChannels
import app.mobile.chats.PresenceRepository
import app.mobile.tasks.NewTaskContent
import app.mobile.tasks.Place
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.base
import app.mobile.data.local.MessageTask
import app.mobile.data.local.encodeTasks
import app.mobile.tasks.MessageRef
import app.mobile.tasks.NewTaskController
import app.mobile.tasks.NewTaskState
import app.mobile.tasks.TaskSourceState
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import java.net.UnknownHostException
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/** A member and an admin of the workspace who come and go, in it and in its projects, while any request is out (UL-1095). */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskAccessRandomTest {
    /** What the answers have said of one place, by the moments of the app's own counter. */
    private class Gate {
        var admitted = 0L
        var mark = 0L
        var isClosed = false

        fun refuse(asked: Long, now: Long): Boolean {
            if (!isClosed && asked <= admitted) return false
            isClosed = true
            mark = now
            return true
        }

        fun admit(asked: Long) {
            if (asked <= mark) return
            admitted = maxOf(admitted, asked)
            isClosed = false
        }
    }

    private val seen = mutableMapOf<String, Int>()

    private fun taskGone() = object : retrofit2.HttpException(retrofit2.Response.error<Any>(404, """{"code":"task.not_found"}""".toResponseBody())) {
        override val message = "gone"
    }

    private fun scenario(seed: Int) = runTest {
        val random = Random(seed)
        val tokens = signedInStore()
        val signIn = tokens.current.signIn
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val api = FakeTasksApi()
        val workspaceApi = FakeWorkspaceApi()
        val channelsApi = FakeChannelsApi()
        val tasks = TaskRepository(SessionApi(api), SessionApi(api), tokens.signIns, scope)
        val presence = PresenceRepository(SessionApi(workspaceApi), tokens.signIns, scope, tasks)
        val conversations = ConversationRepository(
            FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns,
            projects = ProjectRepository(), tasks = tasks, presence = presence,
        )
        val channels = NewChannels(SessionApi(channelsApi), tokens.signIns, tasks)
        val keys = listOf("WEB", "CORE")

        // The server.
        val isAdmin = random.nextBoolean()
        var isIn = true
        val joined = keys.toMutableSet()
        var mode = "online"
        var requests = 0

        // What the reader's app was told.
        val workspace = Gate()
        val gates = keys.associateWith { Gate() }
        var losses = 0
        var visit = 0
        val log = mutableListOf<String>()
        fun fail(text: String): Nothing = throw AssertionError("seed $seed admin $isAdmin: $text\n${log.takeLast(60).joinToString("\n")}")
        fun closed(key: String) = workspace.isClosed || gates.getValue(key).isClosed

        /** One request: the server decides somewhere on its way. */
        suspend fun <T> call(name: String, told: (asked: Long, answer: Result<T>, isHere: Boolean) -> Unit, answer: (Long) -> T): T {
            if (++requests > 1_500) fail("requests for $name without end")
            val asked = tasks.asking()
            val here = visit
            delay(random.nextLong(0, 40))
            val result = runCatching { answer(asked) }
            delay(random.nextLong(0, 40))
            log += "$currentTime   $name asked $asked: ${if (mode == "online") result.exceptionOrNull()?.message ?: "ok" else mode}"
            when (mode) {
                "offline" -> throw UnknownHostException()
                "broken" -> throw if (random.nextBoolean()) httpError(503) else IOException("lost")
                "account" -> throw httpError(403, """{"code":"platform.user_blocked"}""")
            }
            told(asked, result, here == visit)
            return result.getOrThrow()
        }
        fun ofWorkspace(asked: Long, answer: Result<*>) {
            if (answer.isFailure && workspace.refuse(asked, tasks.asking())) losses++
        }
        fun ofProject(key: String): (Long, Result<*>, Boolean) -> Unit = { asked, answer, isHere ->
            if (answer.isFailure) {
                if (gates.getValue(key).refuse(asked, tasks.asking())) losses++
            } else if (isHere && asked > workspace.mark && asked > gates.getValue(key).mark) {
                workspace.admit(asked)
                gates.getValue(key).admit(asked)
            }
        }
        /** Of requests that only take. */
        fun refusalOf(key: String): (Long, Result<*>, Boolean) -> Unit = { asked, answer, isHere -> if (answer.isFailure) ofProject(key)(asked, answer, isHere) }
        fun enter() { if (!isIn) throw httpError(404, """{"code":"workspace.not_found"}""") }
        fun enter(key: String) {
            if (!isIn || (key !in joined && !isAdmin)) throw httpError(404, """{"code":"project.not_found"}""")
            if (key !in joined) throw httpError(403, """{"code":"task.read_forbidden"}""")
        }
        val gone = mutableSetOf<String>()
        fun json(key: String, asked: Long): TaskList200ResponseInner = task(project = key, title = "$asked")

        api.list = { _, key -> call("list $key", ofProject(key)) { enter(key); listOf(json(key, it), task(project = key, number = 2, title = "$it")).filter { one -> one.key !in gone } } }
        api.byKey = { _, key, taskKey ->
            call("card $key", { asked, answer, isHere ->
                // The task alone: its row goes, and says nothing of the project.
                if (answer.exceptionOrNull()?.message == "gone") losses++ else ofProject(key)(asked, answer, isHere)
            }) { enter(key); if (taskKey in gone) throw taskGone(); json(key, it) }
        }
        api.columns = { key -> call("columns $key", refusalOf(key)) { enter(key); listOf(column("To do", project = key)) } }
        api.people = { key -> call("people $key", refusalOf(key)) { enter(key); listOf(person("Ada")) } }
        api.update = { _, taskKey, _ ->
            val key = taskKey.substringBefore('-')
            val leaving = askedNow()
            delay(random.nextLong(0, 40))
            leaving.ensureMayLeave()
            if (closed(key)) fail("a save left for $key")
            call("save $key", refusalOf(key)) { enter(key); json(key, it) }
        }
        api.create = { _, key, _ ->
            val leaving = askedNow()
            delay(random.nextLong(0, 40))
            leaving.ensureMayLeave()
            if (closed(key)) fail("a new task left for $key")
            call("create $key", refusalOf(key)) { enter(key); json(key, it) }
        }
        var listed = 0L
        workspaceApi.projects = {
            call<List<app.mobile.api.models.ProjectList200ResponseInner>>("projects", { asked, answer, _ ->
                ofWorkspace(asked, answer)
                answer.onSuccess { list ->
                    if (asked < listed) return@onSuccess
                    listed = asked
                    workspace.admit(asked)
                    for ((key, gate) in gates) {
                        if (list.any { it.key == key && it.canCreateChannel }) gate.admit(asked)
                        // One that the reader was never let into has nothing to lose: the app may not note it.
                        else if ((gate.admitted > 0 || gate.isClosed) && gate.refuse(asked, tasks.asking())) losses++
                    }
                }
            }) { enter(); keys.filter { isAdmin || it in joined }.map { project(it).copy(canCreateChannel = it in joined) } }
        }
        channelsApi.directMessages = { call("directs", { asked, answer, _ -> ofWorkspace(asked, answer) }) { enter(); emptyList() } }
        channelsApi.groups = { call("groups", { asked, answer, _ -> ofWorkspace(asked, answer) }) { enter(); emptyList() } }
        channelsApi.channels = { key ->
            call("channels $key", refusalOf(key)) { if (!isIn || (key !in joined && !isAdmin)) throw httpError(404, """{"code":"project.not_found"}"""); emptyList() }
        }
        channelsApi.createChannel = {
            call("new channel", { asked, answer, isHere -> if ((answer.exceptionOrNull() as? retrofit2.HttpException)?.code() != 409) refusalOf("WEB")(asked, answer, isHere) }) { enter("WEB"); throw httpError(409) }
        }
        workspaceApi.presence = { call("presence", { asked, answer, _ -> ofWorkspace(asked, answer) }) { enter(); WorkspaceGetPresence200Response(emptyList()) } }

        // The app.
        suspend fun refresh() {
            try {
                conversations.refresh("team")
            } catch (_: retrofit2.HttpException) {
            } catch (_: IOException) {
            }
        }
        scope.launch { tasks.projectListReloads.collect { refresh() } }
        val shown = mutableMapOf<String, Int>()
        // A message whose channel's pages have a task of each project, and events that tell of others.
        val row = reactionRow().copy(id = "m", channelId = "general", tasksJson = null)
        var pageAsked = 0L
        tasks.plaques.place("team", listOf("general"))
        suspend fun readPage() {
            val page = keys.map { MessageTask("$it-1", it, "page", "TODO") }
            call("page", { asked, answer, _ -> if (answer.isSuccess) pageAsked = maxOf(pageAsked, asked) }) { asked -> enter(); asked }
                .let { tasks.plaques.takePage("general", listOf(row.copy(tasksJson = encodeTasks(page))), it) }
        }
        fun verify() {
            val state = tasks.current(signIn, "team")
            val plaques = tasks.plaques.shown(row)
            if (plaques.isNotEmpty() && workspace.mark > 0 && pageAsked <= workspace.mark) fail("$plaques show without a page asked for after ${workspace.mark}")
            if (plaques.isNotEmpty()) seen.merge("plaques", 1, Int::plus)
            for (key in keys) {
                val route = TaskRoute(key, "$key-1")
                val mark = maxOf(workspace.mark, gates.getValue(key).mark)
                val items = listOfNotNull(state.server(route), state.lists[key]?.items?.firstOrNull(), state.cards[route.taskKey]?.item)
                for (item in items) if (item.title.toLong() <= mark) fail("$key asked for at ${item.title} shows after the refusal heard at $mark")
                if (closed(key)) {
                    if (items.isNotEmpty() || state.columns[key]?.items != null || state.people[key]?.items != null) fail("$key shows while it is closed")
                    seen.merge("closed", 1, Int::plus)
                }
                if (items.isEmpty() && shown[key] == losses) fail("$key went without a refusal")
                if (items.isEmpty()) shown -= key else shown[key] = losses
            }
        }
        fun activate(slug: String) {
            visit++
            shown.clear()
            tasks.activate(signIn, slug)
        }

        activate("team")
        presence.open("team")
        presence.connected()
        scope.launch { refresh() }
        keys.forEach { tasks.readList("team", it) }
        repeat(60) {
            val key = keys.random(random)
            val route = TaskRoute(key, "$key-1")
            val op = random.nextInt(27)
            log += "$currentTime op$op $key in=$isIn joined=$joined $mode"
            when (op) {
                0, 1 -> tasks.readList("team", key)
                2, 3 -> { tasks.show("team", route); tasks.readCard("team", route); tasks.readChoices("team", key) }
                4 -> tasks.hide("team", route)
                5, 6 -> tasks.current(signIn, "team").item(route)?.let { item ->
                    val value = if (random.nextBoolean()) TaskFieldValue.Priority(if (item.priority == "HIGH") "LOW" else "HIGH") else TaskFieldValue.Title("mine")
                    tasks.unsaved(Place(signIn, "team"))!!.save(route, value, item.base(if (value is TaskFieldValue.Title) TaskField.TITLE else TaskField.PRIORITY))
                }
                7 -> scope.launch {
                    val store = tasks.store(signIn, "team")
                    val since = store.epoch(key)
                    runCatching { tasks.create(signIn, "team", NewTaskContent(key, "t", ""), UUID.randomUUID()) { store.block(key) == null && store.epoch(key) == since } }
                }
                8, 9 -> scope.launch { refresh() }
                10 -> { presence.disconnected(); presence.connected() }
                11 -> scope.launch { channels.create(signIn, "team", "WEB", "n", "", isPrivate = false) }
                12 -> isIn = false
                13, 14 -> isIn = true
                15 -> joined -= key
                16, 17 -> joined += key
                18 -> if (key !in joined && random.nextBoolean()) {
                    gates.getValue(key).refuse(tasks.asking(), tasks.asking())
                    losses++
                    tasks.projectRemoved("team", key)
                } else if (key in joined) {
                    tasks.projectAdded("team", key)
                }
                22 -> scope.launch { runCatching { readPage() } }
                23 -> tasks.plaques.hearCreated("team", MessageRef("general", "m"), MessageTask("$key-${random.nextInt(2, 5)}", key, "event", "TODO"), 1)
                24 -> if (!gone.remove("$key-1")) gone += "$key-1"
                25, 26 -> {
                    // The form of a message: its choice can change at any time, the request is for what was pressed.
                    val form = NewTaskController(
                        tasks, signIn, "team", key, initialState = NewTaskState("t", projectKey = key, source = TaskSourceState.HERE),
                        source = MessageRef("general", "m"), sourceNow = { TaskSourceState.HERE },
                    )
                    scope.launch { form.submit { _, _ -> } }
                    scope.launch {
                        repeat(4) {
                            delay(random.nextLong(0, 40))
                            form.pick(listOf(null, "WEB", "CORE").random(random))
                        }
                    }
                }
                19 -> mode = listOf("online", "offline", "broken", "account").random(random)
                20 -> { mode = "online"; tasks.refresh("team") }
                21 -> if (random.nextInt(3) == 0) {
                    activate("other")
                    advanceTimeBy(random.nextLong(0, 80))
                    if (key !in joined && random.nextBoolean()) {
                        gates.getValue(key).refuse(tasks.asking(), tasks.asking())
                        losses++
                        tasks.projectRemoved("team", key)
                        advanceTimeBy(random.nextLong(0, 80))
                    }
                    activate("team")
                }
            }
            advanceTimeBy(random.nextLong(0, 60))
            runCurrent()
            verify()
        }

        // Everything is quiet, and one reconnect later the app shows what there is, and only that.
        mode = "online"
        gone.clear()
        advanceUntilIdle()
        verify()
        val before = requests
        scope.launch { refresh() }
        tasks.refresh("team")
        keys.forEach { tasks.readList("team", it) }
        advanceUntilIdle()
        verify()
        val after = requests - before
        if (after > 40) fail("$after requests after one reconnect")
        seen.merge("requests after a reconnect at most", after) { old, new -> maxOf(old, new) }
        val state = tasks.current(signIn, "team")
        for (key in keys) {
            val isOpen = isIn && key in joined
            if ((state.lists[key]?.items != null) != isOpen) fail("$key is shown: ${!isOpen}; ${state.lists[key]} ${state.block(key)}")
            if (isOpen && state.block(key) != null) fail("$key is said to be closed")
            if (!isOpen && state.lists[key]?.failure?.isLoss != true) fail("nothing says why $key does not show: ${state.lists[key]}")
            if (!isIn && state.block(key) != TaskFailure.WORKSPACE_GONE) fail("the workspace is not the reason")
            seen.merge(if (isOpen) "open at the end" else "closed at the end", 1, Int::plus)
        }
        advanceTimeBy(600_000)
        assertEquals("seed $seed", before + after, requests)
        if (tasks.store(signIn, "team").isReading) fail("a read never ends")
        scope.cancel()
    }

    @Test
    fun inAnyOrderNothingShowsAfterARefusalUntilALaterAnswer() {
        val from = System.getenv("ACCESS_SEED")?.toInt() ?: 1
        val seeds = System.getenv("ACCESS_SEEDS")?.toInt() ?: 25
        for (seed in from until from + seeds) scenario(seed)
        println("task access: $seeds seeds, $seen")
    }
}
