package app.mobile

import androidx.lifecycle.SavedStateHandle
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.SavedTexts
import app.mobile.ui.feed.ThreadTextsViewModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What of the writing in threads comes back after the end of the process (UL-989). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = android.app.Application::class)
class ThreadTextsTest {
    private val saved = SavedStateHandle()

    /** What the next process gets. */
    private fun copy() = SavedStateHandle(saved.keys().associateWith { saved.get<String>(it) })

    @Test
    fun draftsAndEditsComeBackToTheSignInThatWroteThem() = threadWorld {
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        api.put(serverReply(4, author = ME, body = "old"))
        val model = shown()
        model.startEdit(model.ui.value.replies.last())
        model.setEditText(ComposerText("newer"))
        model.composer.value!!.draft.set(ComposerText("draft"))
        now()
        val names = composers.items.value
        val state = copy()
        assertEquals(1, state.keys().size)
        composers.onSignOut()
        now()
        assertTrue("nothing is kept of a sign-in that is over", saved.keys().isEmpty())

        // As the next process, with nothing of it opened.
        ThreadTextsViewModel(composers, SavedTexts(), state)
        assertEquals(names, composers.items.value)
        now()
        assertEquals(1, state.keys().size)
        val again = shown()
        assertEquals("draft", again.composer.value!!.draft.draft.text)
        assertEquals("newer", again.ui.value.editing?.text)

        val other = SavedStateHandle(state.keys().associateWith { state.get<String>(it) })
        base.tokens.signIns.change {
            composers.onSignOut()
            base.tokens.save(app.mobile.auth.Tokens("access 2", "refresh 2"))
        }
        ThreadTextsViewModel(composers, SavedTexts(), other)
        now()
        assertTrue(composers.items.value.isEmpty() && other.keys().isEmpty())
    }

    @Test
    fun whatIsWrittenSinceStays() = threadWorld {
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        val composer = composers.open(base.channel, rootId)!!
        composer.draft.set(ComposerText("before"))
        now()
        val state = copy()
        composer.draft.set(ComposerText("since"))
        ThreadTextsViewModel(composers, SavedTexts(), state)
        assertEquals("since", composer.draft.draft.text)
    }

    @Test
    fun theyShareTheRoomOfAllDrafts() = threadWorld {
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        val composer = composers.open(base.channel, rootId)!!
        composer.draft.set(ComposerText("x".repeat(SavedTexts.MAX_LENGTH)))
        now()
        assertTrue("in memory only", saved.keys().isEmpty())
        composer.draft.set(ComposerText("short"))
        now()
        assertEquals(1, saved.keys().size)
        composer.draft.set(ComposerText(" "))
        now()
        assertTrue(saved.keys().isEmpty())
    }

    @Test
    fun aBrokenCopyIsDropped() = threadWorld {
        saved["thread:x"] = "{"
        ThreadTextsViewModel(composers, SavedTexts(), saved)
        assertNull(saved.get<String>("thread:x"))
    }
}
