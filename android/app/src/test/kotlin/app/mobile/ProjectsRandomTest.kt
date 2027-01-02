package app.mobile

import app.mobile.ProjectWorld.Call
import app.mobile.projects.NewProjectField
import app.mobile.projects.ProjectField
import app.mobile.projects.ProjectTextProblem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import kotlin.random.Random

/**
 * Projects (UL-631) with everything that can come between, in random order: saves and creations with late, lost and failed answers, colleagues,
 * events, connects, refusals and lost rights. PROJECT_ORDERS says how many orders, PROJECT_SEED which is the first.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProjectsRandomTest {
    private val orders = System.getenv("PROJECT_ORDERS")?.toInt() ?: 250
    private val first = System.getenv("PROJECT_SEED")?.toInt() ?: 1

    private fun Random.chance(percent: Int) = nextInt(100) < percent

    /** Late, lost before or after the server did its work, without an end, or fine. */
    private fun ProjectWorld.weather(random: Random, trouble: Int) {
        around = { name ->
            when {
                !random.chance(trouble) -> Call(name)
                random.chance(50) -> Call(name, before = { delay(random.nextLong(1, 12_000)) }, after = { delay(random.nextLong(1, 12_000)) })
                random.chance(40) -> Call(name, after = { delay(random.nextLong(0, 3_000)); throw if (random.nextBoolean()) IOException() else httpError(502) })
                random.chance(50) -> Call(name, before = { throw if (random.nextBoolean()) IOException() else httpError(500) })
                random.chance(30) -> Call(name, before = { throw httpError(429, """{"retryAfterSeconds":3}""") })
                // The network gives a read up by itself.
                name != "save" && name != "create" -> Call(name, after = { delay(20_000); throw IOException() })
                else -> Call(name, after = { awaitCancellation() })
            }
        }
    }

    private fun each(what: String, run: suspend TestScope.(ProjectWorld, Random) -> Unit) {
        for (seed in first until first + orders) {
            try {
                runTest {
                    val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler))
                    try { run(ProjectWorld(scope), Random(seed)) } finally { scope.cancel() }
                }
            } catch (e: Throwable) {
                throw AssertionError("$what, PROJECT_SEED=$seed: ${e.message}", e)
            }
        }
    }

    @Test
    fun noTextIsLostAndNobodysIsReplacedUnseen() = each("edit") { world, random ->
        val project = world.server[0]
        // What the person has been shown of other people's names.
        val seen = mutableSetOf("Core")
        var typed: String? = null
        var n = 0
        world.onSaved = { before, after -> if (before != after) assertTrue("'$before' was replaced unseen", before.startsWith("mine") || before in seen) }
        fun look() {
            val page = world.page
            page.details?.let { seen += it.texts.name }
            page.edit.conflicts.forEach { seen += it.theirs }
            if (!project.isReadable || !world.isMember) assertNull("a refused project shows", page.details)
            // It changes with each refusal only.
            page.details?.let { assertEquals("from before a refusal", project.description, it.texts.description) }
            if (page.edit.isDone) {
                typed = null
                world.pages.startEdit(world.core)
            }
            typed?.let { assertEquals("the typed text", it, page.edit.drafts[ProjectField.NAME]?.text) }
        }
        world.pages.show(world.core)
        runCurrent()
        world.weather(random, 45)
        repeat(40) {
            val page = world.page
            when (random.nextInt(16)) {
                0, 1, 2 -> {
                    val text = "mine ${n++}"
                    world.type(ProjectField.NAME, text)
                    if (!page.edit.isLocked && page.edit.conflicts.isEmpty() && (page.details != null || typed != null)) typed = text
                }
                3, 4, 5 -> world.pages.save(world.core)
                6 -> {
                    project.name = "theirs ${n++}"
                    if (random.nextBoolean()) world.pages.changed("team", "CORE")
                }
                7 -> world.pages.connected()
                8 -> world.pages.keepMine(world.core)
                9 -> {
                    world.pages.keepTheirs(world.core)
                    if (page.edit.conflicts.isNotEmpty() && world.page.edit.conflicts.isEmpty()) typed = null
                }
                10 -> world.pages.closeQuestion(world.core)
                11 -> {
                    project.isReadable = !project.isReadable
                    if (!project.isReadable) project.description = "after ${n++}"
                    if (project.isReadable) world.pages.changed("team", "CORE") else world.tasks.projectRemoved("team", "CORE")
                }
                12 -> {
                    project.canEdit = random.chance(70)
                    world.pages.changed("team")
                }
                13, 14 -> if (world.isMember) {
                    project.description = "after ${n++}"
                    world.refuseWorkspace()
                } else {
                    world.isMember = true
                    world.pages.reload("team")
                }
                else -> Unit
            }
            look()
            advanceTimeBy(random.nextLong(0, 6_000))
            runCurrent()
            look()
        }
        // In good weather everything ends, and the text can be saved.
        world.around = { Call(it) }
        project.isReadable = true
        project.canEdit = true
        world.isMember = true
        advanceTimeBy(60_000)
        world.pages.reload("team")
        runCurrent()
        look()
        world.pages.retry(world.core)
        runCurrent()
        look()
        assertNotNull("the page is back", world.page.details)
        val mine = typed ?: return@each
        repeat(4) {
            if (world.page.edit.conflicts.isNotEmpty()) world.pages.keepMine(world.core) else world.pages.save(world.core)
            runCurrent()
        }
        assertEquals(mine, project.name)
        assertTrue(world.page.edit.isDone)
    }

    @Test
    fun noSecondProjectIsMadeUnnoticed() = each("create") { world, random ->
        world.conversations.refresh("team")
        world.new.readRight(world.team)
        runCurrent()
        world.new.start(world.team)
        world.weather(random, 60)
        val told = mutableSetOf("CORE")
        fun look() {
            val state = world.form
            if (!world.isMember) assertTrue("a refused workspace shows", state.isWorkspaceGone && state.found == null && state.created == null && state.canCreate == null)
            state.found?.let { found ->
                // A project has another name after each refusal.
                assertEquals("offered from before a refusal", world.server.firstOrNull { it.key == found.key }?.name, found.name)
                told += found.key
            }
            state.created?.let {
                told += it
                world.new.opened(world.team)
            }
            if (state.problems[NewProjectField.KEY] == ProjectTextProblem.KEY_TAKEN) told += state.form.key
            if (!state.isSending) assertEquals("made and not told", emptySet<String>(), world.server.map { it.key }.toSet() - told - setOfNotNull(state.form.doubt?.key))
        }
        repeat(30) {
            when (random.nextInt(9)) {
                0, 1 -> world.new.typeName(world.team, listOf("Web App", "Mobile App", "Core").random(random))
                2 -> world.new.typeKey(world.team, listOf("WEB", "APP", "CORE").random(random))
                3 -> if (world.isMember) {
                    // Somebody gives it another name: it is not known as the person's own any more.
                    world.server.filter { it.key != "CORE" }.forEach {
                        it.name += "'"
                        told += it.key
                    }
                    world.refuseWorkspace()
                } else {
                    world.isMember = true
                    world.pages.reload("team")
                }
                4 -> world.server.filter { it.key != "CORE" }.randomOrNull(random)?.let {
                    world.server -= it
                    world.tasks.projectRemoved("team", it.key)
                }
                else -> world.new.submit(world.team)
            }
            look()
            advanceTimeBy(random.nextLong(0, 31_000))
            runCurrent()
            look()
        }
    }
}
