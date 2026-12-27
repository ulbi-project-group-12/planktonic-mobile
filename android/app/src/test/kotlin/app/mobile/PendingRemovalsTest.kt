package app.mobile

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.mobile.auth.PreferencesSecretFile
import app.mobile.chats.PendingRemovals
import app.mobile.chats.ThreadRemovals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.concurrent.thread

/** The notes in the app's own preferences (UL-902); what they do is in [ChannelRemovalRetryTest]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class PendingRemovalsTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    private fun PendingRemovals.shown() = notes.map { it.signInId to it.channelId }

    @Test
    fun notesOutliveTheProcessBesideTheSession() {
        PreferencesSecretFile(context).write(byteArrayOf(1))
        val removals = PendingRemovals(context)
        // A session stored before sign-ins had ids has an empty one.
        removals.note("", listOf("a"))
        removals.note("s", listOf("b", "c")).last().let(removals::finish)
        // What each is to take, too: nothing named, two, or whatever is there.
        removals.note("s", listOf("d"), only = emptySet())
        removals.note("s", listOf("e"), only = setOf("one", "two"))

        assertEquals(listOf("" to "a", "s" to "b", "s" to "d", "s" to "e"), PendingRemovals(context).shown())
        assertEquals(listOf(null, null, emptySet(), setOf("one", "two")), PendingRemovals(context).notes.map { it.only })
        assertEquals(1, PreferencesSecretFile(context).read()!!.size)

        removals.clear()
        assertEquals(emptyList<Pair<String, String>>(), PendingRemovals(context).shown())
        assertNull(PreferencesSecretFile(context, "channels", file = "pending_removals").read())
    }

    /**
     * What a removal took from the threads (UL-989) may not reach the disk at first. It shares the file of the notes, so the
     * commit that ends its note brings it; until one works the note is there, and the next process asks and removes again.
     */
    @Test
    fun aNoteDoesNotLeaveTheDiskBeforeWhatItTookFromThreads() {
        for (only in listOf(null, setOf("draft"))) {
            val folder = java.io.File(context.dataDir, "shared_prefs")
            fun disk() = java.io.File(folder, "pending_removals.xml").readText()
            val removals = PendingRemovals(context)
            val threads = ThreadRemovals(context)
            val note = removals.note("s", listOf("a"), only).single()
            folder.setWritable(false)
            try {
                threads.note("a", only)
                removals.finish(note)
            } finally {
                folder.setWritable(true)
            }
            assertTrue("the note stays", "channels" in disk() && "threads" !in disk())
            // The next occasion.
            removals.retryWrite()
            assertTrue("both at once", "channels" !in disk() && "threads" in disk())
            assertTrue(threads.took("a", 0, "draft"))
            threads.clear()
        }
    }

    @Test
    fun anOlderNoteDoesNotDropALaterOneOfTheSameChannel() {
        val removals = PendingRemovals()
        removals.note("s", listOf("a"))
        val asked = removals.notes
        removals.note("s", listOf("A"))

        removals.returned(asked, listOf("a"))
        removals.drop(asked.single())

        assertEquals(listOf("s" to "A"), removals.shown())
    }

    /** The app before the names were stored: a sign-in and a channel. */
    @Test
    fun notesOfAnEarlierVersionTakeWhateverIsThere() {
        val preferences = FakePreferences()
        preferences.file("channels").write("s a\n b".encodeToByteArray())

        val notes = PendingRemovals(preferences.file("channels")).notes

        assertEquals(listOf(Triple("s", "a", null), Triple("", "b", null)), notes.map { Triple(it.signInId, it.channelId, it.only) })
    }

    /** What the next process finds when the last write worked or failed. "all": a note without names. */
    @Test
    fun aWriteThatFailsNeverLeavesMoreToTakeThanWasNoted() {
        class Case(val name: String, val before: Set<String>?, val worked: String, val failed: String, val write: PendingRemovals.() -> Unit)
        val names = setOf("one")
        var held: PendingRemovals.Note? = null
        val none = emptySet<String>()
        val cases = listOf(
            Case("an event", none, "all", "nothing") { note("s", listOf("a")) },
            Case("an event over names", names, "all", "one") { note("s", listOf("a")) },
            Case("the background", none, "one", "nothing") { noteOnDisk("s", "a", names) },
            Case("a leave begins", none, "all", "nothing") { hold("a") { "s" } },
            Case("over names", names, "one", "one") { hold("a") { "s" } },
            Case("over an event", null, "all", "all") { hold("a") { "s" } },
            Case("a removal is done", names, "nothing", "one") { finish(of("a")!!) },
            Case("it can be read", names, "nothing", "one") { drop(of("a")!!) },
            Case("a list has it", names, "nothing", "one") { returned(notes, listOf("a")) },
            Case("sign-out", names, "nothing", "one") { clear() },
            Case("the next sign-in", names, "nothing", "one") { forgetOthers { "next" } },
        )
        fun check(name: String, before: Set<String>?, prepare: PendingRemovals.() -> Unit, worked: String, failed: String, write: PendingRemovals.() -> Unit) {
            for (fails in listOf(false, true)) {
                val preferences = FakePreferences()
                val removals = PendingRemovals(preferences.file("channels"))
                if (before == null || before.isNotEmpty()) removals.note("s", listOf("a"), before)
                removals.prepare()
                preferences.fails = fails
                removals.write()
                fun next() = preferences.copyOfDisk().let { PendingRemovals(it.file("channels")).of("a") }.let { it?.run { only?.joinToString() ?: "all" } ?: "nothing" }
                assertEquals("$name, fails: $fails", if (fails) failed else worked, next())
                // The next occasion writes what this process has.
                preferences.fails = false
                removals.retryWrite()
                assertEquals("$name, written later", removals.of("a")?.run { only?.joinToString() ?: "all" } ?: "nothing", next())
            }
        }
        for (case in cases) check(case.name, case.before, {}, case.worked, case.failed, case.write)
        val hold: PendingRemovals.() -> Unit = { held = hold("a") { "s" } }
        check("a leave is refused", none, hold, "nothing", "all") { release(held!!, open = false) }
        check("refused over names", names, hold, "one", "one") { release(held!!, open = false) }
        check("refused over an event", null, hold, "all", "all") { release(held!!, open = false) }
        check("its end is not known", none, hold, "all", "all") { release(held!!, open = true) }
        check("not known over names", names, hold, "one", "one") { release(held!!, open = true) }
        var over: PendingRemovals.Note? = null
        val holdOver: PendingRemovals.() -> Unit = {
            over = of("a")
            hold()
        }
        // What is there after that came later.
        check("an event is done under a leave", null, holdOver, "", "all") { finish(over!!) }
        check("names are done under a leave", names, holdOver, "one", "one") { finish(over!!) }
        for (open in listOf(true, false)) {
            check("done after the leave has ended, open: $open", null, { holdOver(); release(held!!, open) }, "", "all") { finish(over!!) }
            check("done under a leave after that one", null, { holdOver(); release(held!!, open); hold() }, "", "all") { finish(over!!) }
        }
        check("done under the second of two leaves", null, { holdOver(); hold() }, "", "all") { finish(over!!) }
        // Only one of them is noted: the later one, whichever ends first.
        check("a second leave over names", names, hold, "one", "one") { hold("a") { "s" } }
        check("the first of two leaves ends", names, { hold(); over = held; hold() }, "one", "one") { release(over!!, open = false) }
    }

    @Test
    fun theCountsCanBeReadWhileTheyAreCleared() {
        val removals = PendingRemovals()
        var failure: Throwable? = null
        val reading = thread {
            runCatching { repeat(300_000) { removals.allChanges() } }.onFailure { failure = it }
        }
        while (reading.isAlive) {
            removals.note("s", listOf("a"))
            removals.clear()
        }
        assertNull(failure)
    }
}
