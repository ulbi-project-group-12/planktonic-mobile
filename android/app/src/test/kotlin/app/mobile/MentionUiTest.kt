package app.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MentionCandidate
import app.mobile.chats.MentionPeople
import app.mobile.chats.MentionPick
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.ComposerState
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.EditProblem
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.LatestText
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.feed.MessageEdit
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The `@` list and the mentions of the feed as the reader meets them (UL-596). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h640dp")
class MentionUiTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val ann = "0190a6f2-7c4e-7a10-8b2a-0123456789ab"
    private val bob = "0190a6f2-7c4e-7a10-8b2a-aaaaaaaaaaaa"
    private val me = "0190a6f2-7c4e-7a10-8b2a-ba9876543210"
    private val people = MentionPeople(listOf(MentionCandidate(ann, "Ann"), MentionCandidate(bob, "Bob")), offersHere = true)
    private var ui by mutableStateOf(
        FeedUi(listOf(message("hello")), mentionable = people, memberNames = mapOf(ann to "Ann", bob to "Bob", me to "Me"), readerId = me),
    )
    private val composer = ComposerState()
    private val sent = mutableListOf<String>()
    private val edited = mutableListOf<ComposerText>()
    private val covered = mutableListOf<Boolean>()
    private var asked = 0
    private var drafts = 0
    private var accepts = true

    private fun message(body: String, seq: Long = 1) = FeedItem("a", "m$seq", "Zed", body, 0, false, false, false, MessageStatus.SENT, seq, false)

    private fun show() {
        compose.setContent {
            AppTheme {
                ChannelFeed(
                    ui, onLoadOlder = {}, onRefresh = {}, onSend = { sent += it.body; accepts }, onRetry = {}, onFeedCovered = { covered += it },
                    actions = MessageActions(onMention = { asked += 1 }, onEditText = { edited += it }, onDraft = { drafts += 1 }),
                    composer = composer,
                )
            }
        }
        compose.waitForIdle()
        covered.clear()
    }

    private val field get() = compose.onNode(hasSetTextAction())

    private fun type(text: String) {
        field.performTextInput(text)
        compose.waitForIdle()
    }

    private fun suggestion(name: String) = compose.onNode(hasText(name) and hasSetTextAction().not())

    @Test
    fun anAtShowsTheListOverTheFeedAndDoesNotCoverIt() {
        show()
        type("hi @an")

        assertEquals(1, asked)
        suggestion("Ann").assertIsDisplayed().assertHeightIsAtLeast(48.dp)
        suggestion("Bob").assertDoesNotExist()
        compose.onNodeWithContentDescription("People to mention: 1").assertExists()
        assertTrue("reading goes on", covered.isEmpty())
        type("n")
        assertEquals("not with every letter", 1, asked)
    }

    @Test
    fun aTapPutsTheMentionInAndSendsIt() {
        show()
        type("@an")
        suggestion("Ann").performClick()
        compose.waitForIdle()

        assertEquals("@Ann ", composer.draft.text)
        assertEquals(TextRange(5), composer.draft.value.selection)
        field.assertIsFocused()
        suggestion("Ann").assertDoesNotExist()
        type("hello")
        compose.onNodeWithContentDescription("Send").performClick()
        assertEquals(listOf("<@$ann> hello"), sent)
        compose.runOnIdle { assertEquals("", composer.draft.text) }
    }

    /** A leave that is under way must see it: another message would be sent now. */
    @Test
    fun aPickThatLeavesTheTextAsItWasIsWritingAndAMovedCaretIsNot() {
        show()
        type("@Ann ")
        val typed = drafts
        field.performTextInputSelection(TextRange(4))
        compose.waitForIdle()
        assertEquals(typed, drafts)

        suggestion("Ann").performClick()
        compose.waitForIdle()

        assertEquals("@Ann ", composer.draft.text)
        assertEquals("<@$ann> ", composer.draft.body)
        assertEquals(typed + 1, drafts)
    }

    /** A hardware keyboard goes to the list, which stays, and is back in the field after the pick. */
    @Test
    fun aPickFromTheKeyboardGivesTheFocusBack() {
        show()
        type("@an")
        field.performKeyInput { pressKey(Key.DirectionUp) }
        compose.onNodeWithContentDescription("Bold").assertExists()
        suggestion("Ann").assertIsFocused().performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()

        assertEquals("@Ann ", composer.draft.text)
        field.assertIsFocused()
    }

    @Test
    fun hereSaysWhomItMeans() {
        show()
        type("@he")

        compose.onNodeWithText("Everyone in this channel").assertIsDisplayed().performClick()
        compose.waitForIdle()

        assertEquals("<!here> ", composer.draft.body)
    }

    @Test
    fun aMessageThatIsRefusedAtOnceStaysInTheField() {
        accepts = false
        show()
        type("@an")
        suggestion("Ann").performClick()
        compose.onNodeWithContentDescription("Send").performClick()

        compose.runOnIdle { assertEquals("<@$ann> ", composer.draft.body) }
    }

    @Test
    fun backAndATouchOfTheFeedCloseTheListUntilTheNextAt() {
        // The first one is above the list.
        ui = ui.copy(items = listOf(message("hello")) + (2L..6L).map { message("msg $it", it) })
        show()
        for (close in listOf<() -> Unit>(
            { compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() } },
            { compose.onNodeWithText("hello").performClick() },
        )) {
            type("@")
            suggestion("Ann").assertIsDisplayed()
            close()
            compose.waitForIdle()
            suggestion("Ann").assertDoesNotExist()
            assertEquals("nobody was picked", "@", composer.draft.text)
            type("a")
            suggestion("Ann").assertDoesNotExist()
            type(" @")
            suggestion("Ann").assertIsDisplayed()
            field.performTextClearance()
        }
        assertTrue(!compose.activity.isFinishing)
    }

    @Test
    fun nobodyIsOfferedBeforeTheAnswerNorInAnArchivedChannel() {
        ui = ui.copy(mentionable = null)
        show()
        type("@")
        compose.onNodeWithText("Everyone in this channel").assertDoesNotExist()

        ui = ui.copy(mentionable = people)
        suggestion("Ann").assertIsDisplayed()
        ui = ui.copy(archived = true)
        suggestion("Ann").assertDoesNotExist()
        assertEquals("the text stays", "@", composer.draft.text)
    }

    @Test
    fun theCounterCountsTheTokens() {
        composer.set(ComposerText("@Ann " + "x".repeat(MESSAGE_BODY_MAX_LENGTH - 30), listOf(MentionPick("Ann", ann))))
        show()

        compose.onNodeWithText("${MESSAGE_BODY_MAX_LENGTH - 30 + 40} / $MESSAGE_BODY_MAX_LENGTH", useUnmergedTree = true).assertExists()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
    }

    /** The text field keeps its focus when the edit takes it over, and says nothing of it. */
    @Test
    fun anEditOffersPeopleToo() {
        show()
        type("a draft")
        ui = ui.copy(editing = MessageEdit(1, "c1", "a", "m1", "s1", 1, "stored ", 1, "stored "))
        compose.waitForIdle()

        type("@bo")
        suggestion("Bob").performClick()
        compose.waitForIdle()

        assertEquals("stored <@$bob> ", edited.last().body)
        assertEquals("a draft", composer.draft.text)
    }

    @Test
    fun theConflictShowsNames() {
        ui = ui.copy(
            editing = MessageEdit(
                1, "c1", "a", "m1", "s1", 1, "stored", 1, "stored", problem = EditProblem.CONFLICT,
                latest = LatestText(2, "ask <@$ann> and <@00000000-0000-4000-8000-000000000000>, <!here>, `<!here> <@$ann>`"),
            ),
        )
        show()

        compose.onNodeWithText("ask @Ann and @Former member, @here, `<!here> <@$ann>`").assertIsDisplayed()
    }

    @Test
    fun myMentionAndHereStandOutMoreThanThoseOfOthers() {
        ui = ui.copy(items = listOf(message("<@$ann> <@${me.uppercase()}> <!here>")))
        show()

        val text = compose.onNodeWithText("@Ann @Me @here", useUnmergedTree = true).fetchSemanticsNode()
            .config.getOrNull(SemanticsProperties.Text)!!.single()
        val (others, mine, here) = text.spanStyles.map { it.item }
        assertEquals(mine, here)
        assertEquals(FontWeight.Medium, others.fontWeight)
        assertEquals(FontWeight.Bold, mine.fontWeight)
        assertNotEquals(others.color, mine.color)
        assertNotEquals(others.background, mine.background)
    }
}
