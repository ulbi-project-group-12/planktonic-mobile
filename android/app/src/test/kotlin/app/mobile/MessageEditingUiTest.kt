package app.mobile

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.ComposerState
import app.mobile.ui.feed.EditProblem
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.LatestText
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.feed.MessageEdit
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The composer while a message is edited (UL-872). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h640dp")
class MessageEditingUiTest {
    @get:Rule
    val compose = createComposeRule()
    private val restoration = StateRestorationTester(compose)

    private val opened = MessageEdit(1, "c1", "me", "m1", "s1", 1, "stored", 1, "stored")
    private var ui by mutableStateOf(FeedUi(emptyList()))
    private val saves = mutableListOf<Pair<String, Int?>>()
    private val sentAsNew = mutableListOf<String>()
    private var reads = 0

    /** The view model's, which outlives the screen. */
    private val composer = ComposerState()

    /** What is typed goes into the edit, as the view model does it. */
    private fun show(edit: MessageEdit?) {
        ui = ui.copy(editing = edit)
        restoration.setContent {
            AppTheme {
                ChannelFeed(
                    ui, onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {},
                    actions = MessageActions(
                        onEditText = { ui = ui.copy(editing = ui.editing?.with(it)) },
                        onSaveEdit = { saves += it.text to null; true },
                        onSaveEditOver = { text, version -> saves += text.text to version },
                        onReadLatestText = { reads += 1 },
                        onSendEditAsNew = { sentAsNew += it.text },
                    ),
                    composer = composer,
                )
            }
        }
    }

    private fun field() = compose.onNode(hasSetTextAction())

    private fun save() = compose.onNodeWithContentDescription("Save")

    @Test
    fun theDraftIsBackAfterTheEditAndNothingIsLostOnRecreation() {
        show(null)
        field().performTextInput("a draft")
        ui = ui.copy(editing = opened)
        field().assertTextContains("stored")
        field().performTextReplacement("my text")
        save().performClick()
        assertEquals(listOf<Pair<String, Int?>>("my text" to null), saves)
        field().assertTextContains("my text")

        restoration.emulateSavedInstanceStateRestore()
        field().assertTextContains("my text")
        ui = ui.copy(editing = null)
        field().assertTextContains("a draft")
    }

    @Test
    fun aSecondTapOnSaveDoesNotSendTheDraft() {
        show(null)
        field().performTextInput("a draft")
        ui = ui.copy(editing = opened)
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        compose.runOnIdle { ui = ui.copy(editing = null) }
        compose.waitForIdle()
        // The frame that drew Send started the half second.
        compose.mainClock.advanceTimeBy(512)
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.mainClock.advanceTimeBy(32)
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
    }

    @Test
    fun oneMessageIsEditedAtATimeAndStaysMeanwhile() {
        val edited = FeedItem(
            authorId = "me", clientMsgId = "m1", authorName = "Me", body = "stored", createdAt = 0, edited = false, deleted = false,
            deletedByModerator = false, status = MessageStatus.SENT, seq = 1, own = true, id = "s1",
        )
        show(opened)
        ui = ui.copy(items = listOf(edited, edited.copy(clientMsgId = "m2", body = "second", seq = 2, id = "s2")))
        fun actionsOf(text: String) =
            compose.onNode(hasText(text) and SemanticsMatcher.keyIsDefined(SemanticsActions.CustomActions) and !hasSetTextAction())
                .fetchSemanticsNode().config[SemanticsActions.CustomActions].map { it.label }
        assertEquals(emptyList<String>(), actionsOf("stored"))
        assertEquals(listOf("Delete"), actionsOf("second"))

        ui = ui.copy(editing = null)
        compose.waitForIdle()
        assertEquals(listOf("Edit", "Delete"), actionsOf("stored"))
    }

    @Test
    fun aSaveThatIsOutCannotBeRepeatedOrCancelled() {
        show(opened.copy(text = "my text", saving = true))
        compose.onNodeWithContentDescription("Saving…").assertIsDisplayed()
        save().assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()

        ui = ui.copy(editing = opened.copy(text = "my text", problem = EditProblem.OFFLINE))
        compose.onNodeWithContentDescription("No connection to the server. Check the network and try again.").assertIsDisplayed()
        field().assertTextContains("my text")
        save().assertIsEnabled()
        compose.onNodeWithText("Cancel").assertIsEnabled()
    }

    @Test
    fun aConflictShowsTheOtherTextAndSavesOverThatVersion() {
        show(opened.copy(text = "my text", problem = EditProblem.CONFLICT, latest = LatestText(4, "line\n".repeat(200))))
        save().assertIsNotEnabled()
        field().assertIsDisplayed()
        compose.onNodeWithText("line\n".repeat(200)).assertIsDisplayed()
        compose.onNodeWithText("Save my text over it").assertIsDisplayed().performClick()
        assertEquals(listOf<Pair<String, Int?>>("my text" to 4), saves)

        ui = ui.copy(editing = ui.editing?.copy(latest = null))
        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, reads)
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h640dp")
    fun theTextOfADeletedMessageCanBeSentAsANewOne() {
        show(opened.copy(text = "my text", problem = EditProblem.GONE))
        compose.onNodeWithContentDescription("Этого сообщения больше нет.").assertIsDisplayed()
        compose.onNodeWithContentDescription("Сохранить").assertIsNotEnabled()
        compose.onNodeWithText("Отправить как новое сообщение").performClick()
        assertEquals(listOf("my text"), sentAsNew)

        ui = ui.copy(editing = ui.editing?.copy(sendingNew = true))
        compose.onNodeWithText("Отправить как новое сообщение").assertIsNotEnabled()
        compose.onNodeWithText("Отмена").assertIsNotEnabled()
    }

    @Test
    fun aTextSentEarlierIsNotCalledSomeoneElses() {
        show(opened.copy(text = "my text", problem = EditProblem.CONFLICT, latest = LatestText(2, "first", sentEarlier = true)))
        compose.onNodeWithContentDescription("The message already contains your earlier text. Review it and try again.").assertIsDisplayed()
        ui = ui.copy(editing = ui.editing?.copy(latest = LatestText(3, "other")))
        compose.onNodeWithContentDescription("The message was edited elsewhere. Review it and try again.").assertIsDisplayed()
    }

    @Test
    fun anUnchangedMessageWithoutTextCanBeSaved() {
        show(opened.copy(original = "", text = ""))
        save().assertIsEnabled().performClick()
        assertEquals(listOf<Pair<String, Int?>>("" to null), saves)
        ui = ui.copy(editing = opened.copy(token = 2, original = "", text = "", sent = listOf("my text")))
        save().assertIsNotEnabled()
        ui = ui.copy(editing = opened.copy(token = 3, text = ""))
        save().assertIsNotEnabled()
        ui = ui.copy(editing = opened.copy(token = 4, original = "", text = "", problem = EditProblem.CONFLICT, latest = LatestText(2, "")))
        compose.onNodeWithText("Save my text over it").assertIsEnabled()
        ui = ui.copy(editing = opened.copy(token = 5, original = "", text = "", problem = EditProblem.CONFLICT, latest = LatestText(2, "other")))
        compose.onNodeWithText("Save my text over it").assertIsNotEnabled()
    }

    @Test
    fun aRateLimitNamesTheWait() {
        show(opened.copy(problem = EditProblem.RATE_LIMITED, retryAt = System.currentTimeMillis() + 600_000))
        compose.onNodeWithContentDescription("Too many attempts. Try again in 10 min.").assertIsDisplayed()
        save().assertIsEnabled()
        ui = ui.copy(editing = opened.copy(problem = EditProblem.RATE_LIMITED, retryAt = 1))
        compose.onNodeWithContentDescription("You can try again now.").assertIsDisplayed()
        save().assertIsEnabled()
    }
}
