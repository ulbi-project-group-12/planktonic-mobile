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

    private fun run(seed: Int) = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val random = Random(seed)
        val world = WorkspaceRefusalWorld(this, random, isSlow = true)
        val log = mutableListOf<String>()
        val sent = mutableMapOf<String, UUID>()
        try {
            world.open()
            var open = world.channels.getValue("team")[0]
            repeat(40) { step ->
                val slug = world.slugs.random(random)
                val id = world.all.random(random)
                when (random.nextInt(20)) {
                    0, 1, 2 -> { log += "out of $slug"; world.memberOf -= slug }
                    3, 4 -> { log += "in $slug"; world.memberOf += slug }
                    5, 6 -> { log += "list $slug"; world.list(slug) }
                    7, 8 -> { log += "people $slug"; world.people(slug) }
                    9 -> { log += "page ${world.all.indexOf(id)}"; world.process.scope.launch { runCatching { world.process.messages.refreshLatest("$id") } } }
                    10 -> { log += "press ${world.all.indexOf(id)}"; world.process.closed.retry("$id") }
                    11 -> { log += "switch to $slug"; world.current.set(slug) }
                    12 -> { log += "open ${world.all.indexOf(id)}"; open = id; world.process.feed.open("$id") }
                    13 -> { log += "no network"; world.disconnect(); world.trouble = WorkspaceRefusalWorld::offline }
                    14 -> {
                        val trouble = listOf(500, 429, 403).random(random)
                        log += "trouble $trouble"
                        world.trouble = { if (trouble == 403) WorkspaceRefusalWorld.ofAccount() else httpError(trouble) }
                    }
                    15 -> { log += "well"; world.trouble = null; world.connect() }
                    16, 17 -> {
                        val text = "text $step"
                        log += "$text to ${world.all.indexOf(id)}"
                        if (world.process.messages.send("$id", text) == SendResult.Queued) sent[text] = id
                        if (world.mustBeClosed(id)) held++
                        world.drain(id)
                    }
                    18 -> {
                        log += "restart"
                        world.restart()
                        restarts++
                        if (world.slugs.any(world::mustBeClosed)) stale++
                        // Before anything was read.
                        world.later(0)
                        world.slugs.forEach { if (world.mustBeClosed(it)) assertTrue("seed $seed step $step\n${log.joinToString("\n")}", world.process.closed.isRefusedWorkspace(it)) }
                        if (random.nextBoolean()) world.connect()
                        world.process.feed.open("$open")
                    }
                    else -> if (random.nextInt(4) == 0) {
                        log += "sign out and in"
                        world.signOutAndIn()
                        sent.clear()
                        assertEquals(emptySet<String>(), world.process.closed.ids.value)
                        assertEquals(emptySet<String>(), world.process.closed.workspaces.value.keys)
                        world.process.feed.open("$open")
                    }
                }
                world.later(random.nextLong(0, 6_000))
                val where = "seed $seed step $step\n${log.joinToString("\n")}"
                val names = world.process.names()
                for (each in world.slugs) {
                    val isClosed = world.process.closed.isRefusedWorkspace(each)
                    if (world.mustBeClosed(each)) {
                        closings++
                        assertTrue("$where\n$each shows", isClosed)
                        assertTrue("$where\n$names", names.none { it.contains(each, ignoreCase = true) })
                    }
                    if (isClosed) assertTrue("$where\n$each was never refused", each in world.refusedAt)
                }
                // Nobody knows of which workspace a channel is that no list has had since the sign-in.
                val here = world.slugs.flatMap { world.db.conversationDao().workspaceRows(it) }.map { it.id }.toSet()
                for (each in world.all) if ("$each" in here && world.mustBeClosed(each)) assertTrue("$where\n${world.all.indexOf(each)} shows", "$each" in world.process.closed)
                if (world.mustBeClosed(open)) assertTrue(where, world.process.feed.items.value.let { it == null || "$open" !in here })
                assertEquals("$where\nleft for a closed workspace", emptyList<String>(), world.leaked)
                val rows = world.all.flatMap { world.rows(it) }.map { it.body } + world.fake.server.map { it.body }
                val told = world.process.messages.lostTexts.all.value.map { it.text }
                // Only the word on the channel itself takes a text, and that is told.
                if (restarts == 0) assertEquals("$where\nlost without a word", emptyList<String>(), sent.keys.filter { it !in rows && it !in told })
            }
            world.trouble = null
            world.memberOf += world.slugs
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
                world.process.feed.open("$each")
                world.drain(each)
                // One text after another, each up to 4 s on its way.
                world.later(100_000)
                assertTrue("$where\n${world.all.indexOf(each)}", world.process.feed.items.value.orEmpty().map { it.body }.containsAll((1..3).map { "$each $it" }))
                // One that the server itself had refused stays as not sent, for the reader to send again.
                assertEquals(where, emptyList<String>(), world.rows(each).filter { it.id == null && it.status != MessageStatus.FAILED }.map { it.body })
            }
        } finally {
            world.close()
        }
    }

    @Test
    fun whatIsRefusedNeverShowsAndWhatIsBackDoes() {
        (System.getenv("WORKSPACE_FIRST_SEED")?.toInt() ?: 1).let { it until it + (System.getenv("WORKSPACE_SEEDS")?.toInt() ?: 100) }.forEach(::run)
        if (System.getenv("WORKSPACE_FIRST_SEED") == null) assertTrue("$closings closed, $held held, $restarts restarts, $stale while closed", listOf(closings, held, restarts, stale).all { it > 30 })
    }
}
