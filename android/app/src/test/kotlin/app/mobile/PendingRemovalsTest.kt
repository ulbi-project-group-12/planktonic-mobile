package app.mobile

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.mobile.auth.PreferencesSecretFile
import app.mobile.chats.PendingRemovals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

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
}
