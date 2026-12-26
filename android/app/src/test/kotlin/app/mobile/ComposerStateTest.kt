package app.mobile

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.mobile.chats.HERE_PICK_ID
import app.mobile.chats.MentionCandidate
import app.mobile.chats.MentionPick
import app.mobile.ui.feed.ComposerState
import app.mobile.ui.feed.ComposerText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ComposerStateTest {
    private val ann = "0190a6f2-7c4e-7a10-8b2a-ba9876543210"
    private val other = "0190a6f2-7c4e-7a10-8b2a-aaaaaaaaaaaa"

    private fun typed(text: String, caret: Int = text.length, composition: TextRange? = null) =
        ComposerText(TextFieldValue(text, TextRange(caret), composition))

    @Test
    fun aPickPutsTheNameInAndTheCaretAfterIt() {
        // The keyboard is still composing the word that the pick replaces.
        val picked = typed("hi @an, ok", caret = 6, composition = TextRange(3, 6)).picked(MentionCandidate(ann, "Ann"))

        assertEquals("hi @Ann , ok", picked.text)
        assertEquals(TextRange(8), picked.value.selection)
        assertNull(picked.value.composition)
        assertEquals("hi <@$ann> , ok", picked.body)
    }

    @Test
    fun hereIsPickedLikeAPerson() {
        assertEquals("<!here> ", typed("@he").picked(MentionCandidate(HERE_PICK_ID, HERE_PICK_ID)).body)
    }

    @Test
    fun aDeletedNameIsForgottenAndAMovedCaretForgetsNothing() {
        val picked = typed("@an").picked(MentionCandidate(ann, "Ann"))

        assertEquals(1, picked.typed(picked.value.copy(selection = TextRange(0))).picks.size)
        val cut = picked.typed(TextFieldValue("@An"))
        assertEquals(emptyList<MentionPick>(), cut.picks)
        assertEquals("typed again by hand", "@Ann", cut.typed(TextFieldValue("@Ann")).body)
    }

    @Test
    fun whatComesBackStandsBeforeWhatWasTypedSinceInTheOrderItWasSent() {
        val composer = ComposerState()
        composer.set(typed("typed since", caret = 5))

        composer.giveBack(ComposerText("first"))
        assertEquals("first\ntyped since", composer.draft.text)
        assertEquals("the caret stays in the word it was in", TextRange(11), composer.draft.value.selection)
        composer.giveBack(ComposerText("second"))

        assertEquals("first\nsecond\ntyped since", composer.draft.text)
        assertEquals(TextRange(18), composer.draft.value.selection)
    }

    @Test
    fun anEmptyFieldTakesBackOnlyTheMessages() {
        val composer = ComposerState()
        composer.giveBack(ComposerText("first"))
        composer.giveBack(ComposerText("second"))

        assertEquals("first\nsecond", composer.draft.text)
        assertEquals(TextRange(12), composer.draft.value.selection)
        // Changed since: it is what is being typed now.
        composer.set(ComposerText("first\nsecond!"))
        composer.giveBack(ComposerText("third"))
        assertEquals("third\nfirst\nsecond!", composer.draft.text)
    }

    @Test
    fun mentionsComeBackWithTheirPeople() {
        val composer = ComposerState()
        composer.set(ComposerText("@Ann since", listOf(MentionPick("Ann", other))))

        composer.giveBack(ComposerText("@Ann lost", listOf(MentionPick("Ann", ann))))

        assertEquals("one label is one person", "@Ann (1) lost\n@Ann since", composer.draft.text)
        assertEquals("<@$ann> lost\n<@$other> since", composer.draft.body)
    }

    @Test
    fun aTakenDraftIsGoneBeforeTheSend() {
        val composer = ComposerState(ComposerText("hello"))

        assertEquals("hello", composer.take().text)
        assertEquals(ComposerText(), composer.draft)
    }

    @Test
    fun theNextKeyboardComposesAnew() {
        val composer = ComposerState()
        composer.set(typed("hello", composition = TextRange(0, 5)))
        composer.endComposition()

        assertNull(composer.draft.value.composition)
        assertEquals(TextRange(5), composer.draft.value.selection)
    }
}
