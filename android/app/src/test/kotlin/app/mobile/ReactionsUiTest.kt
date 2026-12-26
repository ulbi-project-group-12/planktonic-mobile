package app.mobile

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import app.mobile.chats.REACTION_EMOJIS
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.Reaction
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedNotice
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h640dp")
class ReactionsUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val chips = listOf(Reaction("👍", 2, mine = true), Reaction("🎉", 1, mine = false))
    private val item = FeedItem(
        authorId = "ada", clientMsgId = "k", authorName = "Ada", body = "hello", deleted = false, deletedByModerator = false,
        createdAt = 0, edited = false, status = MessageStatus.SENT, own = false, seq = 1, id = "m", reactions = chips, canReact = true,
    )
    private var ui by mutableStateOf(FeedUi(listOf(item)))
    private val tapped = mutableListOf<String>()
    private var covered = false

    private fun feed(dark: Boolean = false) = compose.setContent {
        AppTheme(darkTheme = dark) {
            ChannelFeed(ui, onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {}, onFeedCovered = { covered = it }, actions = MessageActions(onReact = { on, emoji -> tapped += "${on.clientMsgId} $emoji" }))
        }
    }

    private fun described(text: String) = compose.onNodeWithContentDescription(text)

    /** What TalkBack offers on the message. */
    private fun customActions() = compose.onNode(SemanticsMatcher("message") { node ->
        node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "hello" } || node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().isNotEmpty()
    }).fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty()

    @Test
    fun aChipSaysWhoseItIsAndATapTogglesIt() {
        feed()
        described("👍 2 reactions, including yours. Remove yours").assertIsSelected().assertHasClickAction().performClick()
        described("🎉 1 reaction. React too").assertIsNotSelected().performClick()
        assertEquals(listOf("k 👍", "k 🎉"), tapped)
    }

    @Test
    fun theChipsShowInTheDarkThemeToo() {
        feed(dark = true)
        described("👍 2 reactions, including yours. Remove yours").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h640dp")
    fun aChipIsNamedInRussian() {
        ui = FeedUi(listOf(item.copy(reactions = listOf(Reaction("👍", 3, mine = true), Reaction("🎉", 5, mine = false)))))
        feed()
        described("👍 — 3 реакции, включая вашу. Снять свою").assertIsDisplayed()
        described("🎉 — 5 реакций. Поставить тоже").assertIsDisplayed()
    }

    /** An archived channel, or a direct message whose person left. */
    @Test
    fun chipsAreNotButtonsWhereNobodyCanReact() {
        ui = FeedUi(listOf(item.copy(canReact = false)), archived = true)
        feed()
        // TalkBack reads them with the message.
        for (label in listOf("👍 2 reactions, including yours", "🎉 1 reaction")) {
            compose.onNodeWithContentDescription(label, useUnmergedTree = true).assertIsDisplayed().assertHasNoClickAction().performClick()
        }
        assertEquals(emptyList<String>(), tapped)
        described("Add reaction").assertDoesNotExist()
        compose.onNodeWithText("hello").performTouchInput { longClick() }
        compose.onNodeWithText("Add reaction").assertDoesNotExist()
        assertEquals(emptyList<String>(), customActions().map { it.label })
    }

    @Test
    fun aLongPressOpensThePickerWithTheWebsEmoji() {
        ui = FeedUi(listOf(item.copy(reactions = chips.take(1))))
        feed()
        compose.onNodeWithText("hello").performTouchInput { longClick() }
        compose.onNodeWithText("Add reaction").performClick()
        compose.onNodeWithText("Add reaction").assertIsDisplayed()
        assertTrue("nothing is read behind it", covered)
        for (emoji in REACTION_EMOJIS) described("React with $emoji").assertExists()
        described("React with 👍").assertIsSelected()
        described("React with 🚀").assertIsNotSelected().performClick()
        assertEquals(listOf("k 🚀"), tapped)
        compose.onNodeWithText("Add reaction").assertDoesNotExist()
    }

    @Test
    fun thePickerOpensFromTalkBackAndFromTheChips() {
        feed()
        val action = customActions().first { it.label == "Add reaction" }
        compose.runOnIdle { action.action() }
        described("React with 👀").performClick()
        described("Add reaction").performClick()
        described("React with 💯").performClick()
        assertEquals(listOf("k 👀", "k 💯"), tapped)
    }

    /** The message is deleted, or the channel archived, while it is open. */
    @Test
    fun thePickerGoesWithTheRightToReact() {
        feed()
        described("Add reaction").performClick()
        compose.onNodeWithText("Add reaction").assertIsDisplayed()
        ui = FeedUi(listOf(item.copy(canReact = false)))
        compose.onNodeWithText("Add reaction").assertDoesNotExist()
        ui = FeedUi(listOf(item))
        compose.waitForIdle()
        compose.onNodeWithText("Add reaction").assertDoesNotExist()
    }

    /** The list is laid out from its end: chips anywhere, also as many gone as come, leave the last message in view. */
    @Test
    fun theEndOfTheFeedStaysWhenChipsComeAndGo() {
        fun items(withChips: (Int) -> Boolean) = (1..30).map {
            item.copy(clientMsgId = "k$it", id = "m$it", seq = it.toLong(), body = "text $it", reactions = if (withChips(it)) chips else emptyList())
        }
        ui = FeedUi(items { it == 29 })
        feed()
        compose.onNodeWithText("text 30").assertIsDisplayed()
        val bottom = compose.onNodeWithText("text 29", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.bottom
        ui = FeedUi(items { it == 30 })
        described("👍 2 reactions, including yours. Remove yours").assertIsDisplayed()
        compose.onNodeWithText("text 30").assertIsDisplayed()
        ui = FeedUi(items { it == 29 })
        compose.waitForIdle()
        assertEquals(bottom, compose.onNodeWithText("text 29", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.bottom)
    }

    @Test
    fun aTapThatWasNotSavedIsSaid() {
        ui = FeedUi(listOf(item), notice = FeedNotice.REACTION_FAILED)
        feed()
        compose.onNodeWithText("The reaction was not saved. Try again.").assertIsDisplayed()
        ui = ui.copy(notice = FeedNotice.REACTION_FORBIDDEN)
        compose.onNodeWithText("You cannot react to messages in this channel.").assertIsDisplayed()
    }
}
