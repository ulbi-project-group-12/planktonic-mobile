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
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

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

    /** The name typed by hand in one of the texts, picked in the other. */
    @Test
    fun aNameTypedByHandStaysTextNextToAMessageThatMentionsThem() {
        val pick = listOf(MentionPick("Ann", ann))
        for ((since, sent) in listOf(ComposerText("@Ann since") to ComposerText("@Ann lost", pick), ComposerText("@Ann since", pick) to ComposerText("@Ann lost"))) {
            val composer = ComposerState(since)
            composer.giveBack(sent)
            assertEquals(sent.body + "\n" + since.body, composer.draft.body)
            assertEquals("@Ann (1)", "@" + composer.draft.picks.single().label)
        }
        val composer = ComposerState(ComposerText("@here since"))
        composer.giveBack(ComposerText("@here lost", listOf(MentionPick(HERE_PICK_ID, HERE_PICK_ID))))
        assertEquals("<!here> lost\n@here since", composer.draft.text)
        assertEquals("<!here> lost\n@here since", composer.draft.body)
    }

    @Test
    fun aLongerNameThatComesBackTakesNoMentionOver() {
        val composer = ComposerState(ComposerText("@Ann Lee since", listOf(MentionPick("Ann", ann))))
        composer.giveBack(ComposerText("@Ann Lee lost", listOf(MentionPick("Ann Lee", other))))

        assertEquals("<@$other> lost\n<@$ann> Lee since", composer.draft.body)
        assertEquals("both by name", 2, composer.draft.picks.size)
    }

    @Test
    fun theCaretStaysWhereItWasWhenANameBeforeItIsWrittenOtherwise() {
        val composer = ComposerState(ComposerText(TextFieldValue("hi @Ann since", TextRange(9, 11)), listOf(MentionPick("Ann", ann))))
        composer.giveBack(ComposerText("@Ann lost"))

        val draft = composer.draft
        assertEquals("@Ann lost\nhi @Ann (1) since", draft.text)
        assertEquals("in", draft.text.substring(draft.value.selection.start, draft.value.selection.end))
        composer.giveBack(ComposerText("more"))
        assertEquals("in", composer.draft.text.substring(composer.draft.value.selection.start, composer.draft.value.selection.end))
    }

    @Test
    fun theCaretStaysBetweenTwoNamesThatAreWrittenOtherwise() {
        fun caretAfter(offset: Int, picks: List<MentionPick> = listOf(MentionPick("Ann", ann)), sent: ComposerText = ComposerText("@Ann lost")): String {
            val composer = ComposerState(ComposerText(TextFieldValue("@Ann x @Ann", TextRange(offset)), picks))
            composer.giveBack(sent)
            return composer.draft.text.substring(0, composer.draft.value.selection.start)
        }
        assertEquals("@Ann lost\n@Ann (1) x", caretAfter(6))
        assertEquals("@Ann lost\n", caretAfter(0))
        assertEquals("after a name it was in", "@Ann lost\n@Ann (1)", caretAfter(2))
        assertEquals("@Ann lost\n@Ann (1) x @Ann (1)", caretAfter(11))
        assertEquals("nothing is written otherwise", "lost\n@A", caretAfter(2, sent = ComposerText("lost")))
    }

    /** The server takes any name. */
    @Test
    fun aNameWithALineBreakKeepsTheOrderAndThePeople() {
        val composer = ComposerState(ComposerText("since"))
        val sent = ComposerText("@A\nB lost", listOf(MentionPick("A\nB", ann)))
        composer.giveBack(sent)
        composer.giveBack(ComposerText("second"))

        assertEquals("<@$ann> lost\nsecond\nsince", composer.draft.body)
        assertEquals(composer.draft.text.length, composer.draft.value.selection.end)
    }

    /** What is sent after any give-backs is what each text said, one after the other. */
    @Test
    fun whatCameBackMeansWhatItMeant() {
        val pieces = listOf("@Ann", "@Ann", "@Ann Lee", "@Ann Lee", "@Ann (1)", "@here", "`", "```", "~~~", "\n", "\n", "    ", " ", " ", "x", ",", "<@$ann>", "<!here>", "@")
        val labels = listOf("Ann", "Ann Lee", "Ann (1)")
        val random = Random(596)
        fun text(): ComposerText {
            val written = (0..random.nextInt(7)).joinToString("") { pieces[random.nextInt(pieces.size)] }
            val picks = labels.filter { random.nextBoolean() }.map { MentionPick(it, listOf(ann, other)[random.nextInt(2)]) }
            return ComposerText("").typed(TextFieldValue(written, TextRange(random.nextInt(written.length + 1))))
                .copy(picks = picks + if (random.nextBoolean()) listOf(MentionPick(HERE_PICK_ID, HERE_PICK_ID)) else emptyList())
        }
        repeat(3_000) {
            val since = text()
            val composer = ComposerState(since)
            val bodies = mutableListOf<String>()
            repeat(3) {
                val sent = text()
                if (sent.body.isBlank()) return@repeat
                composer.giveBack(sent)
                bodies += sent.body
                val caret = composer.draft.value.selection.start
                assertTrue("$caret", caret in 0..composer.draft.text.length)
                assertEquals((bodies + listOfNotNull(since.body.takeIf { since.text.isNotBlank() })).joinToString("\n"), composer.draft.body)
            }
        }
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
