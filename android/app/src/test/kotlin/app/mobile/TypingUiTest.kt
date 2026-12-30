package app.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.height
import app.mobile.chats.ChannelClosure
import app.mobile.chats.MentionCandidate
import app.mobile.chats.MentionPeople
import app.mobile.chats.Typist
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.ComposerState
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.feed.MessageEdit
import app.mobile.ui.feed.TypingLine
import app.mobile.ui.feed.TypingOnScreen
import app.mobile.ui.feed.typingText
import app.mobile.ui.theme.AppTheme
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The line and the field as the reader meets them (UL-987); who is in the line is [TypingTest]'s. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h640dp")
class TypingUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val typists = MutableStateFlow(emptyList<Typist>())
    private var ui by mutableStateOf(FeedUi(emptyList()))
    private var speaks by mutableStateOf(true)
    private val composer = ComposerState()
    private var typed = 0

    private fun people(vararg names: String) = names.map { Typist(it.lowercase(), it) }

    private fun show() {
        compose.setContent {
            AppTheme {
                ChannelFeed(
                    ui, onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {}, actions = MessageActions(onTyped = { typed += 1 }),
                    composer = composer, typing = TypingOnScreen(typists),
                )
            }
        }
        compose.waitForIdle()
    }

    private val field get() = compose.onNode(hasSetTextAction())

    private fun set(vararg names: String) {
        typists.value = people(*names)
        compose.waitForIdle()
    }

    @Test
    fun onlyOwnLongerTextCounts() {
        composer.set(ComposerText("a draft"))
        show()
        assertEquals("a restored draft", 0, typed)
        field.performTextInput("x")
        compose.waitForIdle()
        assertEquals(1, typed)
        field.performTextReplacement("y")
        compose.waitForIdle()
        assertEquals("shorter", 1, typed)
        field.performTextClearance()
        field.performTextInput("   ")
        compose.waitForIdle()
        assertEquals("blank", 1, typed)
        composer.set(ComposerText("given back after a failure"))
        compose.waitForIdle()
        assertEquals(1, typed)
    }

    @Test
    fun aPickAndAFormatAreNoTyping() {
        ui = ui.copy(mentionable = MentionPeople(listOf(MentionCandidate("u1", "Annabel")), offersHere = false))
        show()
        field.performTextInput("@an")
        compose.waitForIdle()
        assertEquals(1, typed)
        compose.onNodeWithText("Annabel", substring = true).performClick()
        compose.waitForIdle()
        assertTrue(composer.draft.text, composer.draft.text.startsWith("@Annabel"))
        compose.onNodeWithContentDescription("Bold").performClick()
        compose.waitForIdle()
        assertTrue(composer.draft.text, "****" in composer.draft.text)
        assertEquals(1, typed)
    }

    @Test
    fun anEditIsNoTyping() {
        ui = ui.copy(editing = MessageEdit(1, "c1", "a", "m1", "s1", 1, "old", 1, "old"))
        show()
        field.performTextInput("longer")
        compose.waitForIdle()
        assertEquals(0, typed)
    }

    @Test
    fun theLineKeepsItsHeight() {
        show()
        val empty = field.getBoundsInRoot()
        set("Ann")
        compose.onNodeWithContentDescription("Ann is typing…").assertExists()
        assertEquals(empty, field.getBoundsInRoot())
        set("Ann".repeat(60), "Bob".repeat(60), "Cy", "Di")
        assertEquals(empty, field.getBoundsInRoot())
        set()
        assertEquals(empty, field.getBoundsInRoot())
        compose.onNodeWithContentDescription("typing", substring = true).assertDoesNotExist()
    }

    @Test
    fun aClosedChannelHasNoLine() {
        set("Ann")
        show()
        compose.onNodeWithContentDescription("Ann is typing…").assertExists()
        ui = ui.copy(items = null, closure = ChannelClosure.REFUSED)
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Ann is typing…").assertDoesNotExist()
        field.assertDoesNotExist()
    }

    /** A line alone, whose words TalkBack is told; null: it is told nothing. */
    private fun told(): String? = compose.onNodeWithContentDescription("", substring = true).fetchSemanticsNode().config.let {
        if (it.getOrNull(SemanticsProperties.LiveRegion) == null) null else it[SemanticsProperties.ContentDescription].single()
    }

    private fun showLine() {
        compose.mainClock.autoAdvance = false
        val typing = TypingOnScreen(typists) { old, now -> now - old.toSet() }
        compose.setContent { AppTheme { TypingLine(typing, speaks) } }
        frames()
    }

    private fun frames() = repeat(4) { compose.mainClock.advanceTimeByFrame() }

    private fun lineIs(vararg names: String) {
        typists.value = people(*names)
        frames()
    }

    @Test
    fun talkBackHearsOnlyWhoJoined() {
        showLine()
        lineIs("Ann")
        assertEquals("Ann is typing…", told())
        lineIs("Ann", "Bob")
        assertEquals("Bob is typing…", told())
        compose.mainClock.advanceTimeBy(1_100)
        assertEquals(null, told())
        compose.onNodeWithContentDescription("Ann and Bob are typing…").assertExists()
        lineIs("Bob")
        assertEquals("whoever goes is no news", null, told())
    }

    @Test
    fun nothingIsSaidWhileTheFeedIsCovered() {
        speaks = false
        showLine()
        lineIs("Ann")
        assertEquals(null, told())
        speaks = true
        frames()
        assertEquals("nor afterwards", null, told())
    }

    @Test
    fun theWordsAreTheWebs() {
        val words = { count: Int -> typingText(compose.activity.resources, listOf("Ann", "Bob", "Cy", "Di", "Ed", "Flo", "Gus").take(count)) }
        assertEquals(null, words(0))
        assertEquals("Ann is typing…", words(1))
        assertEquals("Ann and Bob are typing…", words(2))
        assertEquals("Ann, Bob and 1 other are typing…", words(3))
        assertEquals("Ann, Bob and 5 others are typing…", words(7))
    }

    @Test
    @Config(qualifiers = "ru")
    fun theWordsAreTheWebsInRussian() {
        val words = { count: Int -> typingText(compose.activity.resources, listOf("Аня", "Боб", "Вера", "Глеб", "Даша", "Ева", "Женя").take(count)) }
        assertEquals("Аня печатает…", words(1))
        assertEquals("Аня и Боб печатают…", words(2))
        assertEquals("Аня, Боб и ещё 1 человек печатают…", words(3))
        assertEquals("Аня, Боб и ещё 2 человека печатают…", words(4))
        assertEquals("Аня, Боб и ещё 5 человек печатают…", words(7))
    }

    @Test
    @Config(qualifiers = "w360dp-h640dp", fontScale = 2f)
    fun theLineIsOneLineHighWithLargeText() {
        showLine()
        lineIs("Ann".repeat(40), "Bob".repeat(40))
        val full = compose.onNodeWithContentDescription("", substring = true).getBoundsInRoot().height
        assertTrue("$full", full > 25.dp && full < 50.dp)
    }
}
