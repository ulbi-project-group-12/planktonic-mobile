package app.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import app.mobile.chats.MentionCandidate
import app.mobile.chats.MentionPeople
import app.mobile.chats.MentionPick
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.ComposerState
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.feed.MessageEdit
import app.mobile.ui.markdown.MarkdownFormat
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The formatting bar as the writer meets it (UL-612); its Markdown is [MarkdownFormatTest]'s. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h640dp")
class ComposerBarTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private var ui by mutableStateOf(FeedUi(emptyList()))
    private val composer = ComposerState()
    private var drafts = 0
    private val edited = mutableListOf<String>()

    private fun show() {
        compose.setContent {
            AppTheme {
                ChannelFeed(ui, onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {}, actions = MessageActions(onDraft = { drafts += 1 }, onEditText = { edited += it.text }), composer = composer)
            }
        }
        compose.waitForIdle()
    }

    private val field get() = compose.onNode(hasSetTextAction())

    private fun button(name: String) = compose.onNodeWithContentDescription(name)

    @Test
    fun aPressOnBoldKeepsTheFieldFocusedAndTheWordSelected() {
        show()
        button("Bold").assertDoesNotExist()
        field.performTextInput("make it bold")
        field.performTextInputSelection(TextRange(8, 12))
        compose.waitForIdle()
        val place = field.getBoundsInRoot()
        val typed = drafts
        button("Bold").assertTouchHeightIsEqualTo(48.dp).performClick()
        compose.waitForIdle()

        assertEquals("make it **bold**", composer.draft.text)
        assertEquals(TextRange(10, 14), composer.draft.value.selection)
        field.assertIsFocused()
        assertEquals("nothing moves", place, field.getBoundsInRoot())
        assertEquals("a leave asked for before is not about it", typed + 1, drafts)
        button("Bold").performClick()
        compose.waitForIdle()
        assertEquals("make it bold", composer.draft.text)
    }

    @Test
    @Config(qualifiers = "ru")
    fun theBarSpeaksRussian() {
        show()
        field.performTextInput("x")
        compose.waitForIdle()
        for (name in listOf("Форматирование", "Жирный", "Список", "Ссылка", "Код")) button(name).assertExists()
        button("Код").performClick()
        compose.waitForIdle()
        assertEquals("x``", composer.draft.text)
    }

    @Test
    fun theKeysOfTheWebWork() {
        show()
        field.performTextInput("x")
        field.performTextInputSelection(TextRange(0, 1))
        for ((key, text) in listOf(Key.B to "**x**", Key.B to "x", Key.E to "`x`", Key.E to "x")) {
            field.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(key) } }
            compose.waitForIdle()
            assertEquals(text, composer.draft.text)
        }
        field.performKeyInput { withKeyDown(Key.CtrlLeft) { withKeyDown(Key.ShiftLeft) { pressKey(Key.B) } } }
        field.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Eight) } }
        compose.waitForIdle()
        assertEquals("other keys format nothing", "", composer.draft.text.filter { it in "*- " })
        composer.set(ComposerText(TextFieldValue("x", TextRange(0, 1))))
        compose.waitForIdle()
        field.performKeyInput { withKeyDown(Key.CtrlLeft) { withKeyDown(Key.ShiftLeft) { pressKey(Key.Eight) } } }
        field.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.K) } }
        compose.waitForIdle()
        assertEquals("- [x]()", composer.draft.text)
    }

    /** With a hardware keyboard the `@` list has the focus, and it goes with the letters before the caret. */
    @Test
    fun thePressGivesTheFocusOfTheListBackToTheField() {
        ui = ui.copy(mentionable = MentionPeople(listOf(MentionCandidate("u1", "Ann")), offersHere = false))
        show()
        field.performTextInput("@an")
        compose.waitForIdle()
        field.performKeyInput { pressKey(Key.DirectionUp) }
        compose.waitForIdle()
        field.assertIsNotFocused()
        button("Bold").performClick()
        compose.waitForIdle()
        assertEquals("@an****", composer.draft.text)
        field.assertIsFocused()
        button("Bold").assertExists()
    }

    @Test
    fun anArchivedChannelHasNoBar() {
        show()
        field.performTextInput("x")
        compose.waitForIdle()
        button("Bold").assertExists()
        ui = ui.copy(archived = true)
        compose.waitForIdle()
        button("Bold").assertDoesNotExist()
    }

    @Test
    fun anOpenEditIsFormattedAndTheDraftIsNot() {
        composer.set(ComposerText("draft"))
        ui = ui.copy(editing = MessageEdit(1, "c1", "a", "m1", "s1", 1, "old", 1, "old"))
        show()
        field.performClick()
        compose.waitForIdle()
        button("List").performClick()
        compose.waitForIdle()
        assertEquals(listOf("- old"), edited)
        assertEquals("draft", composer.draft.text)
    }

    /** The keyboard would write its word again over the markers. */
    @Test
    fun aComposedWordEndsBeforeItIsFormatted() {
        val composing = ComposerText(TextFieldValue("word", TextRange(4), composition = TextRange(0, 4)))
        val next = composing.formatted(MarkdownFormat.BOLD)
        assertEquals("word****", next.text)
        assertNull(next.value.composition)
    }

    /** A picked name is a mention also in bold, and the pick goes when the name is broken. */
    @Test
    fun aPickedNameStaysPicked() {
        val picks = listOf(MentionPick("Ann", "0190a6f2-7c4e-7a10-8b2a-0123456789ab"))
        val bold = ComposerText(TextFieldValue("@Ann", TextRange(0, 4)), picks).formatted(MarkdownFormat.BOLD)
        assertEquals("**<@${picks.single().userId}>**", bold.body)
        val broken = ComposerText(TextFieldValue("@Ann", TextRange(2)), picks).formatted(MarkdownFormat.BOLD)
        assertEquals(emptyList<MentionPick>(), broken.picks)
    }
}
