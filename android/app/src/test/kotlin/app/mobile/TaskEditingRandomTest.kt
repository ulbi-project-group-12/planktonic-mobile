package app.mobile

import app.mobile.api.models.NotificationList200ResponseItemsInnerActor
import app.mobile.api.models.TaskList200ResponseInner
import app.mobile.auth.SessionApi
import app.mobile.tasks.Place
import app.mobile.tasks.TaskEdit
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskPerson
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskSaveFailure
import app.mobile.tasks.TaskTrouble
import app.mobile.tasks.base
import app.mobile.tasks.value
import java.io.IOException
import java.net.UnknownHostException
import java.time.OffsetDateTime
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Two fields of two tasks, other people, a bad network, refusals and workspace switches in any order (UL-637). */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskEditingRandomTest {
    private class Remote(var version: Int = 1, var due: OffsetDateTime = START, var assignee: String? = null) {
        /** When somebody else last wrote the field. */
        val theirs = mutableMapOf(TaskField.DUE to 0, TaskField.ASSIGNEE to 0)
    }

    private val outcomes = mutableMapOf<String, Int>()

    private fun scenario(seed: Int) = runTest {
        val random = Random(seed)
        val tokens = signedInStore()
        val signIn = tokens.current.signIn
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
        val api = FakeTasksApi()
        val tasks = TaskRepository(SessionApi(api), SessionApi(api), tokens.signIns, scope)
        val keys = listOf("WEB-1", "WEB-2")
        val server = keys.associateWith { Remote() }
        var access = true
        var online = true
        var ask = 0
        var visit = 0
        /** The last request made before the reader was refused the task: nothing asked until then may show. */
        val lossMarks = keys.associateWith { 0 }.toMutableMap()
        var names = 0
        var projectLoss = 0
        /** The newest read that let the reader in: a refusal asked for before it closes nothing (UL-1095). */
        var admitted = 0
        var isClosed = false
        val out = mutableSetOf<Pair<String, TaskField>>()
        /** The version the reader saw when they picked or retried. */
        val seenAt = mutableMapOf<Pair<String, TaskField>, Int>()
        val stored = mutableSetOf<String>()
        val people = mutableMapOf<String, String>()
        val log = mutableListOf<String>()
        fun fail(text: String): Nothing = throw AssertionError("seed $seed: $text\n${log.joinToString("\n")}")

        fun json(key: String, title: String): TaskList200ResponseInner {
            val remote = server.getValue(key)
            return task(
                number = key.last().digitToInt(), version = remote.version, dueAt = remote.due, title = title,
                assignee = remote.assignee?.let { NotificationList200ResponseItemsInnerActor(idOf("person:$it"), it) },
            )
        }
        fun loseProject() {
            isClosed = true
            projectLoss = ask
            keys.forEach { lossMarks[it] = ask }
        }
        suspend fun <T> read(answer: (Int) -> T): T {
            val number = ++ask
            val asked = visit
            delay(random.nextLong(0, 40))
            val allowed = access
            val value = if (allowed) answer(number) else null
            delay(random.nextLong(0, 40))
            if (!online) throw UnknownHostException()
            if (value != null) {
                if (asked == visit && number > projectLoss) {
                    admitted = maxOf(admitted, number)
                    isClosed = false
                }
                return value
            }
            // Also to a former visit, and again after another refusal: what is asked from now on lets the reader in.
            if (isClosed || number > admitted) loseProject()
            throw httpError(403, """{"code":"task.read_forbidden"}""")
        }
        api.byKey = { _, _, key -> read { json(key, "$it") } }
        api.list = { _, _ -> read { number -> keys.map { json(it, "$number") } } }
        api.update = { _, key, request ->
            val field = if (request.dueAt != null) TaskField.DUE else TaskField.ASSIGNEE
            val id = key to field
            if (!out.add(id)) fail("two saves of $id at once")
            val number = ++ask
            val asked = askedNow()
            try {
                // A place in the queue, and the way to the server.
                delay(random.nextLong(0, 60))
                asked.ensureMayLeave()
                val edit = tasks.current(signIn, "team").edits[key]?.get(field)
                if (edit?.refused == true) fail("$id left after the refusal")
                delay(random.nextLong(0, 30))
                if (!online) throw UnknownHostException()
                if (random.nextInt(8) == 0) throw httpError(429)
                if (!access) {
                    // An older save's 404 says nothing after the refusal it was told of.
                    if (tasks.current(signIn, "team").edits[key]?.get(field)?.refused != true) lossMarks[key] = ask
                    throw httpError(404, """{"code":"task.not_found"}""")
                }
                val remote = server.getValue(key)
                if (request.version != remote.version) {
                    val body = conflictBody(json(key, "$number"))
                    delay(random.nextLong(0, 60))
                    throw httpError(409, body)
                }
                if (remote.theirs.getValue(field) > seenAt.getValue(id)) fail("$id replaced a value nobody saw")
                remote.version++
                if (field == TaskField.DUE) {
                    remote.due = request.dueAt!!.value!!
                    stored += "${remote.due}"
                } else {
                    remote.assignee = people.getValue(request.assigneeId!!.value.toString())
                    stored += remote.assignee!!
                }
                val answer = json(key, "$number")
                delay(random.nextLong(0, 60))
                if (random.nextInt(3) == 0) throw IOException("lost")
                answer
            } finally {
                out -= id
            }
        }

        val versions = mutableMapOf<String, Pair<Int, Int>>()
        fun verify() {
            val state = tasks.current(signIn, "team")
            for (key in keys) {
                val route = TaskRoute("WEB", key)
                val copy = state.server(route) ?: continue
                val lossMark = lossMarks.getValue(key)
                if (copy.title.toInt() <= lossMark) fail("$key asked at ${copy.title} is shown after the refusal at $lossMark")
                versions[key]?.let { (mark, version) -> if (mark == lossMark && copy.version < version) fail("$key went back to ${copy.version}") }
                versions[key] = lossMark to copy.version
                val shown = state.item(route)!!
                state.edits[key].orEmpty().forEach { (field, edit) ->
                    if (edit.isSaving && !edit.refused && !shown.value(field).isSame(edit.value)) fail("$key does not show what is being saved")
                    if (!edit.isSaving && !shown.value(field).isSame(copy.value(field))) fail("$key shows what was not saved")
                    if (!edit.isSaving && edit.trouble == null) fail("$key keeps a value without a reason")
                }
                val row = state.rows("WEB")?.firstOrNull { it.key == key }
                if (row != null && row.version == shown.version && row.dueAt != shown.dueAt) fail("the row and the card differ")
            }
        }

        fun open() {
            keys.forEach { tasks.show("team", TaskRoute("WEB", it)); tasks.readCard("team", TaskRoute("WEB", it)) }
            tasks.readList("team", "WEB")
        }

        tasks.activate(signIn, "team")
        open()
        repeat(80) {
            val key = keys.random(random)
            val route = TaskRoute("WEB", key)
            val field = if (random.nextBoolean()) TaskField.DUE else TaskField.ASSIGNEE
            val unsaved = tasks.unsaved(Place(signIn, "team"))!!
            val item = tasks.current(signIn, "team").item(route)
            val edit: TaskEdit? = tasks.current(signIn, "team").edits[key]?.get(field)
            val op = random.nextInt(16)
            log += "$currentTime op$op $key $field v${server.getValue(key).version} item=${item?.version} edit=$edit"
            when (op) {
                in 0..4 -> if (item != null) {
                    val name = "M${names++}"
                    val value = if (field == TaskField.DUE) TaskFieldValue.Due(START.plusMinutes(names.toLong())) else TaskFieldValue.Assignee(TaskPerson(idOf("person:$name").toString().also { people[it] = name }, name))
                    val base = item.base(field)
                    val before = seenAt[key to field]
                    seenAt[key to field] = base.version
                    if (!unsaved.save(route, value, base)) {
                        if (before != null) seenAt[key to field] = before
                    }
                }
                5, 6 -> if (item != null && edit != null && !edit.isSaving) {
                    if (edit.trouble == TaskTrouble.Conflict) seenAt[key to field] = item.version
                    outcomes.merge(if (edit.trouble == TaskTrouble.Conflict) "conflict" else (edit.trouble as TaskTrouble.Failed).failure.name, 1, Int::plus)
                    unsaved.retry(route, field, item.base(field))
                }
                7 -> if (random.nextInt(4) == 0) unsaved.dismiss(route, field)
                8, 9 -> {
                    val remote = server.getValue(key)
                    remote.version++
                    remote.theirs[field] = remote.version
                    val name = "X${names++}"
                    if (field == TaskField.DUE) remote.due = START.plusMinutes(names.toLong()) else remote.assignee = name
                    if (random.nextBoolean() && online) tasks.taskUpdated("team", "WEB", key)
                }
                10 -> server.getValue(key).version++
                11 -> if (random.nextInt(3) == 0) {
                    access = false
                    if (random.nextBoolean()) { loseProject(); tasks.projectRemoved("team", "WEB") }
                } else access = true
                12 -> online = random.nextInt(3) > 0
                13 -> if (random.nextBoolean()) { online = true; tasks.refresh("team") } else open()
                14 -> if (random.nextInt(3) == 0) {
                    tasks.activate(signIn, "other")
                    advanceTimeBy(random.nextLong(0, 80))
                    versions.clear()
                    visit++
                    tasks.activate(signIn, "team")
                    open()
                }
                15 -> tasks.readList("team", "WEB")
            }
            verify()
            advanceTimeBy(random.nextLong(0, 50))
            runCurrent()
            verify()
        }
        online = true
        access = true
        advanceUntilIdle()
        val calls = api.updates.size
        open()
        advanceUntilIdle()
        verify()
        if (api.updates.size != calls) fail("a save by itself")
        val state = tasks.current(signIn, "team")
        for (key in keys) {
            assertEquals("seed $seed", server.getValue(key).version, state.server(TaskRoute("WEB", key))?.version)
            state.edits[key].orEmpty().forEach { (field, edit) ->
                if (edit.isSaving) fail("$key $field never ended")
                assertTrue(edit.trouble is TaskTrouble)
            }
        }
        assertNull(tasks.store(signIn, "team").takeIf { it.isReading })
        outcomes.merge("stored", stored.size, Int::plus)
        scope.cancel()
    }

    @Test
    fun inAnyOrderNothingIsReplacedUnseenAndNothingRefusedIsShown() {
        for (seed in 1..SEEDS) scenario(seed)
        println("random edits seeds=$SEEDS $outcomes")
        for (needed in listOf("conflict", "stored", TaskSaveFailure.OFFLINE.name, TaskSaveFailure.NO_ANSWER.name, TaskSaveFailure.TOO_MANY.name)) {
            assertTrue("$needed was not reached: $outcomes", (outcomes[needed] ?: 0) > 0)
        }
    }

    private companion object {
        val START: OffsetDateTime = OffsetDateTime.parse("2027-01-01T10:00:00Z")
        const val SEEDS = 100
    }
}
