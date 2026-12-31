package app.mobile

import android.app.Application
import app.mobile.chats.SendResult
import app.mobile.data.local.MessageStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID
import kotlin.random.Random

/** Losing whole workspaces and coming back (UL-1100) in random order, against what [WorkspaceRefusalWorld] has noted of the requests. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class WorkspaceRefusalRandomTest {
    @After fun reset() = Dispatchers.resetMain()

    private var closings = 0
    private var held = 0
    private var restarts = 0
    private var stale = 0

    /** Texts looked for after a step, and those of them after a restart of their own world. */
    private var checked = 0
    private var checkedLater = 0

    /** A text on its way: [at] by the clock of the world, [process] by [restarts]. */
    private class Sent(val id: UUID, val at: Int, val process: Int)

    /**
     * Each text is here or on the server. Only the word on its channel itself takes one, never that on the workspace, and it is [told], but for
     * those of an earlier process: `LostTexts` knows what was pressed in its own. What went so is no longer in [sent].
     */
    private suspend fun WorkspaceRefusalWorld.check(sent: MutableMap<String, Sent>, told: List<String>, where: String) {
        val known = (all.flatMap { rows(it) }.map { it.body } + fake.server.map { it.body }).toSet()
        for ((text, of) in sent.filterKeys { it !in known }) {
            assertTrue("$where\n$text went without a word on its channel", (lostAloneAt[of.id] ?: 0) > of.at)
            assertTrue("$where\n$text went and nobody was told", text in told || of.process < restarts)
            sent -= text
            gone++
        }
    }

    private var gone = 0

    private fun run(seed: Int) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val random = Random(seed)
        val world = WorkspaceRefusalWorld(this, random, isSlow = true)
        val log = mutableListOf<String>()
        val sent = mutableMapOf<String, Sent>()
        val restartsBefore = restarts
        try {
            world.open()
            world.dropsLeft = seed % 2 == 0
            var open = world.channels.getValue("team")[0]
            repeat(40) { step ->
                val slug = world.slugs.random(random)
                val id = world.all.random(random)
                when (random.nextInt(21)) {
                    0, 1, 2 -> { log += "out of $slug"; world.memberOf -= slug }
                    3, 4 -> { log += "in $slug"; world.memberOf += slug }
                    5, 6 -> { log += "list $slug"; world.list(slug) }
                    7, 8 -> { log += "people $slug"; world.people(slug) }
                    9 -> { log += "page ${world.all.indexOf(id)}"; world.process.scope.launch { runCatching { world.process.messages.refreshLatest("$id") } } }
                    10 -> { log += "press ${world.all.indexOf(id)}"; world.process.closed.retry("$id") }
                    11 -> { log += "switch to $slug"; world.current.set(slug) }
                    12 -> { log += "open ${world.all.indexOf(id)}"; if (world.openFeed(id)) open = id }
                    13 -> { log += "no network"; world.disconnect(); world.trouble = WorkspaceRefusalWorld::offline }
                    14 -> {
                        val trouble = listOf(500, 429, 403, 404).random(random)
                        log += "trouble $trouble"
                        world.trouble = { if (trouble == 403) WorkspaceRefusalWorld.ofAccount() else if (trouble == 404) bareError(404) else httpError(trouble) }
                    }
                    15 -> { log += "well"; world.trouble = null; world.connect() }
                    16, 17 -> {
                        val text = "text $step"
                        log += "$text to ${world.all.indexOf(id)}"
                        if (world.process.messages.send("$id", text) == SendResult.Queued) sent[text] = Sent(id, world.clock, restarts)
                        if (world.mustBeClosed(id)) held++
                        world.drain(id)
                    }
                    20 -> { log += "workspaces"; world.process.scope.launch { runCatching { world.process.workspaces.refresh() } } }
                    18 -> {
                        log += "restart"
                        val before = world.process
                        world.restart()
                        restarts++
                        // What the last process told went with it. All else is still expected.
                        world.check(sent, before.messages.lostTexts.all.value.map { it.text }, "seed $seed step $step\n${log.joinToString("\n")}")
                        if (world.slugs.any(world::mustBeClosed)) stale++
                        // Before anything was read.
                        world.later(0)
                        world.slugs.forEach { if (world.mustBeClosed(it) && it !in world.forgotten) assertTrue("seed $seed step $step\n${log.joinToString("\n")}", world.process.closed.isRefusedWorkspace(it)) }
                        if (random.nextBoolean()) world.connect()
                        world.openFeed(open)
                    }
                    else -> if (random.nextInt(4) == 0) {
                        log += "sign out and in"
                        world.signOutAndIn()
                        sent.clear()
                        world.openFeed(open)
                    }
                }
                world.later(random.nextLong(0, 6_000))
                val where = "seed $seed step $step\n${log.joinToString("\n")}"
                val names = world.process.names()
                for (each in world.slugs) {
                    val isClosed = world.process.closed.isRefusedWorkspace(each)
                    if (world.mustBeClosed(each)) {
                        closings++
                        assertTrue("$where\n$each shows", isClosed || each in world.forgotten)
                        assertTrue("$where\n$names", names.none { it.contains(each, ignoreCase = true) })
                    }
                    if (isClosed) assertTrue("$where\n$each was never refused", each in world.everRefused)
                }
                // One that has nothing here and no row has nothing to show.
                val here = world.slugs.flatMap { world.db.conversationDao().workspaceRows(it) }.map { it.id }.toSet()
                for (each in world.all) if (world.mustBeClosed(each) && ("$each" in here && world.slugOf(each) !in world.forgotten || world.rows(each).any { it.id != null && it.body !in world.takenInForgotten })) assertTrue("$where\n${world.all.indexOf(each)} shows", "$each" in world.process.closed)
                if (world.mustBeClosed(open)) assertEquals(where, emptyList<String>(), world.process.feed.items.value.orEmpty().map { it.body })
                assertEquals("$where\nleft for a closed workspace", emptyList<String>(), world.leaked)
                world.check(sent, world.process.messages.lostTexts.all.value.map { it.text }, where)
                checked += sent.size
                if (restarts > restartsBefore) checkedLater += sent.size
            }
            world.trouble = null
            world.memberOf += world.slugs
            // One that is still out lacks them, and the last to come is stored.
            world.later(5_000)
            world.process.workspaces.refresh()
            world.connect()
            world.later(1_300_000)
            val where = "seed $seed at the end\n${log.joinToString("\n")}"
            assertEquals(where, emptySet<String>(), world.process.closed.workspaces.value.keys)
            for (slug in world.slugs) {
                world.current.set(slug)
                world.later(20_000)
                assertEquals(where, listOf(slug.replaceFirstChar(Char::uppercase), "$slug channel 0", "$slug channel 1", "$slug friend"), world.process.names())
            }
            // A channel that was lost by itself comes back with the list of its workspace, once that is open.
            val left = world.process.closed.snapshot().let { now -> now.ids.map { id -> "${world.all.indexOfFirst { "$it" == id }} ${now.closings[id]}, asked ${world.asked["$id page"]}, removed ${world.process.conversations.isRemoved(id)}" } }
            assertEquals(where, emptyList<String>(), left)
            for (each in world.all) {
                world.openFeed(each)
                world.drain(each)
                // One text after another, each up to 4 s on its way.
                world.later(100_000)
                assertTrue("$where\n${world.all.indexOf(each)} shows ${world.process.feed.items.value?.map { it.body }}, here ${world.rows(each).map { it.body }}, asked ${world.asked["$each page"]}, behind ${world.process.messages.behind.value}", world.process.feed.items.value.orEmpty().map { it.body }.containsAll((1..3).map { "$each $it" }))
                // One that the server itself had refused stays as not sent, for the reader to send again.
                assertEquals(where, emptyList<String>(), world.rows(each).filter { it.id == null && it.status != MessageStatus.FAILED }.map { it.body })
            }
            world.check(sent, world.process.messages.lostTexts.all.value.map { it.text }, where)
        } finally {
            world.close()
        }
    }

    @Test
    fun whatIsRefusedNeverShowsAndWhatIsBackDoes() {
        (System.getenv("WORKSPACE_FIRST_SEED")?.toInt() ?: 1).let { it until it + (System.getenv("WORKSPACE_SEEDS")?.toInt() ?: 100) }.forEach(::run)
        if (System.getenv("WORKSPACE_FIRST_SEED") == null) assertTrue("$closings closed, $held held, $restarts restarts, $stale while closed, $checked texts, $checkedLater after a restart", listOf(closings, held, restarts, stale, checked, checkedLater).all { it > 30 })
    }
}
