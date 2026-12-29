package app.mobile

import app.mobile.auth.Tokens
import app.mobile.data.local.MessageTask
import app.mobile.tasks.MessageRef
import java.io.IOException
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * "Create task" on messages in random order (UL-643): typing, projects, presses, slow, lost and refused answers, a
 * message or a channel that goes, workspace switches, ends of the process, sign-outs. Every title is typed once, so the
 * server can tell what became of it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TaskFromMessageRandomTest {
    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private class Made(val message: UUID, val key: String, val title: String)

    private var made = 0
    private var warned = 0
    private var restored = 0
    private var told = 0

    private fun scenario(seed: Int) {
        val scheduler = TestCoroutineScheduler()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        runTest(scheduler) {
            val random = Random(seed)
            val server = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
            val rows = mutableListOf<Made>()
            val deleted = mutableSetOf<UUID>()
            var inChannel = true
            var presses = 0
            var typed = 0
            var accounts = 0
            val sent = mutableListOf<String>()
            /** What each key made; the next process knows none, and says so. */
            val keys = mutableMapOf<UUID, Made>()
            val asked = mutableSetOf<UUID>()
            val unsure = mutableSetOf<String>()
            /** The last text of each message's sheet. */
            val texts = mutableMapOf<UUID, String>()
            val former = mutableSetOf<String>()
            var on: UUID? = null
            val log = ArrayDeque<String>()
            fun why(what: String) = "seed $seed: $what\n" + log.joinToString("\n")
            val messages = listOf(idOf("message:1"), idOf("message:2"))

            fun serve(process: TasksProcess) {
                process.channelsApi.channels = { key -> if (key == "WEB" && inChannel) listOf(channel("general").copy(id = CHANNEL)) else emptyList() }
                process.taskApi.list = { slug, key ->
                    delay(random.nextLong(0, 60))
                    if (slug != "team") emptyList() else rows.filter { it.key.startsWith(key) }.map { task(project = key, number = it.key.substringAfter('-').toInt(), title = it.title, description = "") }
                }
                process.taskApi.create = { slug, key, request ->
                    assertEquals("team", slug)
                    val source = checkNotNull(request.sourceMessageId)
                    val id = checkNotNull(request.clientRequestId?.value)
                    if (asked.add(id)) assertFalse(why("sent for a message that is known to be gone"), process.tasks.plaques.isDeleted("$source") || process.tasks.plaques.isRefused("$CHANNEL"))
                    sent += request.title
                    val arrival = server.async {
                        delay(random.nextLong(0, 40))
                        keys[id]?.let { return@async if (it.title == request.title && it.message == source && it.key.startsWith("$key-")) it.key else "409 ${it.key}" }
                        if (source in deleted || !inChannel) return@async null
                        if (random.nextInt(6) == 0) return@async ""
                        val name = "$key-${rows.count { it.key.startsWith(key) } + 1}"
                        rows += Made(source, name, request.title).also { keys[id] = it }
                        name
                    }
                    val name = arrival.await() ?: throw httpError(403, """{"code":"task.source_message_forbidden"}""")
                    delay(if (random.nextInt(5) == 0) 40_000 else random.nextLong(0, 40))
                    if (name.startsWith("409")) throw httpError(409, """{"code":"task.client_request_id_reused","taskKey":"${name.substringAfter(' ')}"}""")
                    if (name.isEmpty() || random.nextInt(4) == 0) throw if (random.nextBoolean()) IOException("reset") else httpError(502)
                    task(project = key, number = name.substringAfter('-').toInt(), title = request.title, description = "")
                }
            }

            suspend fun arrive(process: TasksProcess) {
                process.signedInto("team", "other")
                process.loadProjects("other", "SHOP")
                process.loadProjects("team", "WEB", "CORE")
            }

            var process = TasksProcess(scheduler)
            serve(process)
            process.currentWorkspace.set("team")
            arrive(process)
            process.messagesApi.seed(2)
            process.messages.refreshLatest("$CHANNEL")

            fun verify() {
                assertTrue(why("sent ${sent.size} times with $presses presses"), sent.size <= presses)
                rows.map { it.title }.filter { it !in unsure }.let { assertEquals(why("made twice"), it.distinct(), it) }
                process.shell()
                if (process.viewModel.madeTask.value != null) {
                    told++
                    assertEquals(why("told elsewhere"), "team", process.currentWorkspace.slug.value)
                }
                val sheet = process.sheet
                if (sheet == null) {
                    on = null
                    return
                }
                assertFalse(why("text of another account"), sheet.title in former)
                if (rows.any { it.title == sheet.title } && !sheet.submitting) {
                    assertTrue(why("${sheet.title} exists and nothing says so"), sheet.mayExist || sheet.hasDoubt || sheet.notice != null)
                    warned++
                }
            }

            fun opened(message: UUID) {
                val sheet = process.sheet ?: return
                on = message
                val expected = texts[message] ?: return
                if (sheet.title != expected) {
                    assertTrue(why("$expected is lost"), rows.any { it.title == expected && it.message == message } || (sheet.hasDoubt && sheet.title in sent))
                    made++
                    texts -= message
                }
            }

            repeat(50) {
                val step = random.nextInt(22)
                log += "${scheduler.currentTime} step $step $on ${process.sheet}"
                when (step) {
                    0, 1, 2, 3 -> if (process.sheet == null && process.currentWorkspace.slug.value == "team") {
                        val message = messages.random(random)
                        process.viewModel.startTaskFromMessage("$CHANNEL", "$message", "of the message")
                        runCurrent()
                        opened(message)
                    }
                    4, 5, 6 -> if (process.sheet?.isLocked == false) {
                        val title = "text ${++typed}."
                        process.viewModel.updateNewTaskTitle(title)
                        process.viewModel.updateNewTaskDetails("")
                        on?.let { texts[it] = title }
                    }
                    7, 8, 9, 10, 11 -> process.sheet?.let { sheet ->
                        if (sheet.title.startsWith("text")) {
                            if (sheet.mayExist) unsure += sheet.title
                            presses++
                            process.viewModel.submitNewTask()
                            if (random.nextInt(3) == 0) process.viewModel.submitNewTask()
                        }
                    }
                    12 -> process.viewModel.pickNewTaskProject(if (process.sheet?.projectKey == "CORE") "WEB" else "CORE")
                    13 -> {
                        if (process.sheet?.submitting == false) on?.let(texts::remove)
                        process.viewModel.dismissNewTask()
                    }
                    14, 15 -> process.currentWorkspace.set(if (process.currentWorkspace.slug.value == "team") "other" else "team")
                    16 -> {
                        val was = on
                        process.end()
                        val there = process.messagesApi.server.toList()
                        process = process.reborn().also(::serve)
                        process.messagesApi.server += there
                        on = null
                        arrive(process)
                        runCurrent()
                        if (process.sheet != null) {
                            restored++
                            opened(checkNotNull(was) { why("a sheet came back that was not open") })
                        }
                    }
                    17 -> if (random.nextInt(3) == 0) {
                        former += texts.values + sent
                        texts.clear()
                        on = null
                        process.tokens.save(null)
                        process.tasks.onSignOut()
                        process.messages.onSignOut()
                        process.projects.onSignOut()
                        runCurrent()
                        assertEquals(why("saved after the sign-out"), "", process.savedText())
                        process.tokens.save(Tokens("access ${++accounts}", "refresh $accounts"))
                        arrive(process)
                    }
                    18 -> if (random.nextInt(4) == 0) messages.random(random).let {
                        deleted += it
                        if (random.nextBoolean()) process.tasks.plaques.noteDeleted("$it")
                    }
                    19 -> {
                        inChannel = !inChannel
                        process.conversations.refresh("team")
                        if (inChannel) process.messages.refreshLatest("$CHANNEL")
                    }
                    20, 21 -> rows.randomOrNull(random)?.let {
                        process.tasks.plaques.hearCreated("team", MessageRef("$CHANNEL", "${it.message}"), MessageTask(it.key, it.key.substringBefore('-'), it.title, "TODO"), 1)
                    }
                }
                verify()
                repeat(random.nextInt(1, 5)) {
                    advanceTimeBy(random.nextLong(0, if (random.nextInt(6) == 0) 35_000 else 30))
                    runCurrent()
                    verify()
                }
            }
            advanceUntilIdle()
            verify()
            assertFalse(why("locked for ever"), process.sheet?.isLocked == true)
            process.end()
            server.cancel()
        }
        Dispatchers.resetMain()
    }

    @Test
    fun noTextIsLostSentTwiceUnwarnedOrToldInAnotherWorkspace() {
        for (seed in 1..SEEDS) scenario(seed)
        println("random task from message seeds=$SEEDS made=$made warned=$warned restored=$restored told=$told")
        assertTrue("$made $warned $restored $told", made > 0 && warned > 0 && restored > 0 && told > 0)
    }

    private companion object {
        const val SEEDS = 150
    }
}
