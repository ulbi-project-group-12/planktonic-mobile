package app.mobile

import app.mobile.auth.Tokens
import java.io.IOException
import java.net.UnknownHostException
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
 * The "New task" sheet in random order (UL-635): typing, presses, slow, lost and refused answers, workspace switches,
 * ends of the process, sign-outs, lost projects. Every typed title is unique, so the server can tell what became of it.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class NewTaskSheetRandomTest {
    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private data class Slot(val slug: String, val project: String)

    private var warned = 0
    private var restored = 0
    private var made = 0

    private fun scenario(seed: Int) {
        val scheduler = TestCoroutineScheduler()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        runTest(scheduler) {
            val random = Random(seed)
            val server = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
            val rows = mutableMapOf<Slot, MutableList<String>>()
            val refused = mutableSetOf<Slot>()
            var offline = false
            var presses = 0
            var typedTexts = 0
            var accounts = 0
            val sent = mutableListOf<String>()
            /** What each key made; the next process knows none, and says so. */
            val keys = mutableMapOf<UUID, Pair<Slot, String>>()
            val unsure = mutableSetOf<String>()
            /** What each sheet must still have. */
            val texts = mutableMapOf<Slot, String>()
            val former = mutableSetOf<String>()
            val log = ArrayDeque<String>()
            fun told(what: String) = "seed $seed: $what\n" + log.joinToString("\n")

            fun serve(process: TasksProcess) {
                process.taskApi.list = { slug, key ->
                    delay(random.nextLong(0, 60))
                    val slot = Slot(slug, key)
                    if (offline) throw if (random.nextBoolean()) UnknownHostException() else IOException("reset")
                    if (slot in refused) throw httpError(if (random.nextBoolean()) 403 else 404)
                    rows[slot].orEmpty().mapIndexed { index, title -> task(project = key, number = index + 1, title = title, description = "") }
                }
                process.taskApi.create = { slug, key, request ->
                    sent += request.title
                    val slot = Slot(slug, key)
                    // It arrives, or not, whatever becomes of the phone.
                    val arrival = server.async {
                        delay(random.nextLong(0, 40))
                        when {
                            slot in refused -> null
                            request.clientRequestId!!.value in keys -> keys.getValue(request.clientRequestId!!.value!!).let { made ->
                                if (made == slot to request.title) rows.getValue(slot).indexOf(request.title) + 1 else REUSED
                            }
                            random.nextInt(6) == 0 -> -1
                            else -> {
                                keys[request.clientRequestId!!.value!!] = slot to request.title
                                rows.getOrPut(slot) { mutableListOf() }.apply { add(request.title) }.size
                            }
                        }
                    }
                    val number = arrival.await() ?: throw httpError(403)
                    delay(if (random.nextInt(5) == 0) 40_000 else random.nextLong(0, 40))
                    if (number == REUSED) throw httpError(409, """{"code":"task.client_request_id_reused","taskKey":"$key-${rows.getValue(slot).indexOf(keys.getValue(request.clientRequestId!!.value!!).second) + 1}"}""")
                    if (number < 0 || random.nextInt(4) == 0) throw IOException("reset")
                    task(project = key, number = number, title = request.title, description = "")
                }
            }

            suspend fun arrive(process: TasksProcess) {
                process.signedInto("team", "other")
                process.loadProjects("team", "WEB", "CORE")
                process.loadProjects("other", "WEB", "SHOP")
            }

            var process = TasksProcess(scheduler)
            serve(process)
            arrive(process)
            var slot: Slot? = null

            fun verify() {
                assertTrue(told("sent ${sent.size} times with $presses presses"), sent.size <= presses)
                rows.values.forEach { made -> assertEquals(told("made twice"), made.filter { it !in unsure }.distinct(), made.filter { it !in unsure }) }
                val sheet = process.sheet ?: return
                if (sheet.title.isNotEmpty()) assertFalse(told("text of another account"), sheet.title in former)
                val there = rows.values.any { sheet.title in it }
                if (there && !sheet.submitting) {
                    assertTrue(told("${sheet.title} exists and nothing says so"), sheet.mayExist || sheet.hasDoubt || sheet.notice != null)
                    warned++
                }
            }

            fun find() {
                process.shell()
                val sheet = process.sheet
                if (sheet == null) {
                    slot = null
                    return
                }
                if (slot != null) return
                // The projects may not be here yet; what is saved says whose sheet it is.
                val slug = process.viewModel.placeKey.value.orEmpty().split('/')[1]
                val project = OPEN.findAll(process.savedText()).last { it.groupValues[1] == slug }.groupValues[2]
                val here = Slot(slug, project)
                slot = here
                val expected = texts[here]
                if (sheet.title.isEmpty() && expected != null) {
                    assertTrue(told("$expected of $here is lost"), rows.values.any { expected in it })
                    made++
                    texts.remove(here)
                } else if (sheet.title != expected.orEmpty()) {
                    // Put away while it was in doubt: it comes back with what was sent last.
                    assertTrue(told("text of $here: $expected"), expected == null && sheet.title in sent && sheet.hasDoubt)
                    texts[here] = sheet.title
                }
            }

            repeat(50) {
                val step = random.nextInt(20)
                log += "${scheduler.currentTime} step $step $slot ${process.sheet}"
                when (step) {
                    0, 1, 2 -> process.viewModel.startNewTask()
                    3, 4, 5 -> if (process.sheet != null) {
                        val title = "text ${++typedTexts}."
                        process.viewModel.updateNewTaskTitle(title)
                        slot?.let { texts[it] = title }
                    }
                    6, 7, 8, 9 -> if (process.sheet != null) {
                        presses++
                        process.sheet?.let { if (it.mayExist) unsure += it.title }
                        process.viewModel.submitNewTask()
                    }
                    10 -> {
                        val sheet = process.sheet
                        if (sheet != null && !sheet.submitting) slot?.let(texts::remove)
                        process.viewModel.dismissNewTask()
                    }
                    11, 12 -> {
                        process.currentWorkspace.set(if (process.currentWorkspace.slug.value == "team") "other" else "team")
                        slot = null
                    }
                    13 -> if (process.sheet == null) process.viewModel.pickProject(listOf("WEB", "CORE", "SHOP").random(random))
                    14 -> {
                        process.end()
                        process = process.reborn().also(::serve)
                        slot = null
                        if (random.nextBoolean()) arrive(process) else process.signedInto("team", "other")
                        if (process.sheet != null) restored++
                    }
                    15 -> if (random.nextInt(3) == 0) {
                        former += texts.values + sent
                        texts.clear()
                        slot = null
                        process.tokens.save(null)
                        process.tasks.onSignOut()
                        process.projects.onSignOut()
                        runCurrent()
                        assertEquals(told("saved after the sign-out"), "", process.savedText())
                        process.tokens.save(Tokens("access ${++accounts}", "refresh $accounts"))
                        arrive(process)
                    }
                    16 -> {
                        val lost = Slot(listOf("team", "other").random(random), listOf("WEB", "CORE", "SHOP").random(random))
                        if (!refused.add(lost)) refused.remove(lost)
                        if (lost.slug == process.currentWorkspace.slug.value) {
                            if (lost in refused) process.tasks.projectRemoved(lost.slug, lost.project) else process.tasks.projectAdded(lost.slug, lost.project)
                        }
                    }
                    17 -> offline = random.nextBoolean()
                    18 -> process.viewModel.refresh()
                    19 -> process.viewModel.openTask("WEB", "WEB-1")
                }
                find()
                verify()
                repeat(random.nextInt(1, 5)) {
                    advanceTimeBy(random.nextLong(0, if (random.nextInt(6) == 0) 35_000 else 30))
                    runCurrent()
                    find()
                    verify()
                }
            }
            offline = false
            advanceUntilIdle()
            find()
            verify()
            val ui = process.viewModel.ui.value
            ui.selectedProject?.let { key ->
                val list = ui.tasks.lists[key]
                assertTrue(told("$key loads for ever"), list?.items != null || list?.failure != null)
            }
            process.end()
            server.cancel()
        }
        Dispatchers.resetMain()
    }

    @Test
    fun noTextIsLostSentTwiceUnwarnedOrShownToAnother() {
        for (seed in 1..SEEDS) scenario(seed)
        // The runs reach what they are about.
        println("random sheet seeds=$SEEDS warned=$warned restored=$restored made=$made")
        assertTrue(warned > 0 && restored > 0)
    }

    private companion object {
        const val SEEDS = 150
        const val REUSED = -2
        val OPEN = Regex(""""slug":"(\w+)","projectKey":"(\w+)",[^}]*"open":true""")
    }
}
