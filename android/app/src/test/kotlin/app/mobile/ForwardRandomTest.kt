package app.mobile

import app.mobile.chats.LiveMessageKind
import app.mobile.ui.feed.ForwardHidden
import java.io.IOException
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The "Forward" sheet against a small server, with presses, losses, refusals, lists, workspaces and processes in any order (UL-608). */
@OptIn(ExperimentalCoroutinesApi::class)
class ForwardRandomTest {
    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    /** What the runs came across: a check that nothing reaches is no check. */
    private val seen = mutableMapOf<String, Int>()

    private fun saw(what: String) {
        seen[what] = (seen[what] ?: 0) + 1
    }

    @Test
    fun keysAndAnswersInAnyOrder() {
        repeat(RUNS) { seed ->
            try {
                run(seed)
            } catch (failure: Throwable) {
                throw AssertionError("seed $seed: ${failure.message}", failure)
            }
        }
        for (what in listOf("done", "copy in doubt", "another in doubt", "same copy", "source closed", "unconfirmed", "reborn while sending", "back from another workspace", "gone")) {
            assertTrue("$what: $seen", (seen[what] ?: 0) >= 5)
        }
    }

    private fun run(seed: Int) {
        val scheduler = TestCoroutineScheduler()
        Dispatchers.setMain(UnconfinedTestDispatcher(scheduler))
        runTest(scheduler) {
            val random = Random(seed)
            val log = mutableListOf<String>()
            var process = ForwardProcess()
            process.messagesApi.seed(1)
            process.arrive()
            process.messages.refreshLatest("$CHANNEL")
            val server = process.server
            val api = process.messagesApi
            runCurrent()

            var note = ""
            var before = emptySet<UUID>()
            /** The app has heard of a deletion, or was told that the message is not there. */
            var isGoneTold = false

            suspend fun lag() = delay(if (random.nextInt(4) == 0) random.nextLong(0, 40_000) else 0)
            server.before = {
                lag()
                when (random.nextInt(12)) {
                    0 -> httpError(429, """{"retryAfterMs":2000}""")
                    1 -> IOException("lost on its way")
                    2 -> httpError(400, """{"code":"validation.failed"}""")
                    else -> null
                }
            }
            server.after = {
                lag()
                if (random.nextInt(2) == 0) IOException("the answer is lost") else null
            }
            api.aroundAnswer = { channel, _ ->
                lag()
                if (random.nextInt(4) == 0) IOException() else if (channel in server.unreadable) ForwardServer.noChannel() else null
            }

            fun check() {
                val sheet = process.sheet ?: return
                val where = "$log\n$sheet"
                assertEquals("the note $where", note, sheet.note)
                if (sheet.hidden != null) assertNull("nothing of it $where", sheet.preview) else assertNotNull(where, sheet.preview)
                if ("$CHANNEL" in process.messages.closedChannels) {
                    saw("source closed")
                    assertEquals(where, ForwardHidden.CHANNEL, sheet.hidden)
                }
                if (isGoneTold) assertTrue(where, sheet.hidden == ForwardHidden.MESSAGE || sheet.hidden == ForwardHidden.CHANNEL)
                if (sheet.hidden == ForwardHidden.UNCONFIRMED) saw("unconfirmed")
                if (sheet.hidden == ForwardHidden.MESSAGE) saw("gone")
                if (sheet.sending) return
                val mine = server.copies.values.filter { it.clientMsgId !in before }
                // Without its target on the sheet nothing is chosen to be warned of, except what the warning itself says.
                val picked = sheet.picked?.id ?: return
                val current = mine.filter { "${it.channelId}" == picked && it.body == note.trim() }
                if (current.isNotEmpty()) {
                    saw("copy in doubt")
                    assertTrue("a copy exists $where", sheet.failure?.name?.startsWith("UNCLEAR") == true)
                }
                if (mine.size > current.size) {
                    saw("another in doubt")
                    assertTrue("another copy exists $where", sheet.otherMayExist)
                }
            }

            repeat(STEPS) {
                if (process.sheet == null && process.currentWorkspace.slug.value == "team" && !isGoneTold) {
                    // A request that is out belongs to a sheet that is there.
                    process.model.start("$CHANNEL", feedItem(body = "m1"))
                    advanceTimeBy(600)
                    if (process.sheet != null) {
                        log += "start"
                        note = process.sheet!!.note
                        before = server.copies.keys.toSet()
                    }
                }
                val open = process.sheet
                when (val step = random.nextInt(17)) {
                    in 0..2 -> open?.targets?.rows?.randomOrNull(random)?.let {
                        log += "pick ${it.label}"
                        process.model.pick(it.id)
                    }
                    3, 4 -> if (open != null) {
                        val next = NOTES.random(random)
                        log += "note '$next'"
                        process.model.updateNote(next)
                        if (!open.sending) note = next
                    }
                    in 5..8 -> if (open?.canSubmit == true) {
                        log += "submit"
                        process.model.submit()
                        runCurrent()
                        val sent = server.sent.size
                        if (process.sheet?.sending == true) process.model.submit()
                        runCurrent()
                        assertEquals("one press, one request $log", sent, server.sent.size)
                    }
                    9 -> {
                        val id = listOf(DESIGN, SECRET, ADA_CHAT, CHANNEL).random(random)
                        log += "access $id"
                        if (!server.unreadable.remove(id)) server.unreadable += id
                    }
                    10 -> {
                        log += "archive"
                        if (!server.archived.remove(DESIGN)) server.archived += DESIGN
                        val at = OffsetDateTime.parse("2026-12-02T10:00:00Z").takeIf { DESIGN in server.archived }
                        process.channels = process.channels.map { if (it.id == DESIGN) it.copy(archivedAt = at) else it }
                    }
                    11 -> {
                        log += "lists"
                        process.model.refreshLists()
                    }
                    12 -> {
                        log += "check"
                        process.model.check()
                        process.messages.askAccess("$CHANNEL")
                    }
                    13 -> {
                        log += "workspace"
                        process.currentWorkspace.set("other")
                        runCurrent()
                        assertNull(process.sheet)
                        advanceTimeBy(random.nextLong(0, 40_000))
                        process.currentWorkspace.set("team")
                        runCurrent()
                        if (process.sheet != null) saw("back from another workspace")
                    }
                    14 -> if (random.nextInt(2) == 0) {
                        log += "reborn"
                        if (process.sheet?.sending == true) saw("reborn while sending")
                        val had = process.sheet != null
                        process.end()
                        process = process.reborn()
                        process.arrive()
                        advanceTimeBy(600)
                        assertEquals("$log", had, process.sheet != null)
                    }
                    15 -> if (random.nextInt(8) == 0) {
                        log += "deleted"
                        api.server.replaceAll { it.copy(body = "", version = 2, deletedAt = OffsetDateTime.parse("2026-12-02T10:00:00Z")) }
                        if (random.nextInt(2) == 0) process.messages.receiveLive(LiveMessageKind.DELETED, api.server.single())
                    }
                    else -> {
                        log += "time $step"
                        advanceTimeBy(random.nextLong(0, 45_000))
                    }
                }
                runCurrent()
                if (process.sheet?.hidden == ForwardHidden.MESSAGE) isGoneTold = true
                check()
            }

            // Whatever happened, a pair has one copy in one sheet, and the answers that were lost are found again.
            advanceTimeBy(100_000)
            val last = server.copies.values.filter { it.clientMsgId !in before }
            assertEquals("one copy of each $log", last.size, last.distinctBy { it.channelId to it.body }.size)
            if (server.sent.groupBy { it.key }.any { (key, tries) -> tries.size > 1 && key in server.copies }) saw("same copy")
            if (server.copies.isNotEmpty() && process.sheet == null) saw("done")
            process.end()
        }
    }

    private companion object {
        const val RUNS = 400
        const val STEPS = 45
        val NOTES = listOf("", " ", "a", " a ", "b")
    }
}
