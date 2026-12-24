package app.mobile

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedItem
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

/** The menu of somebody else's message (UL-613). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h640dp")
class ModeratorDeleteUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val hers = FeedItem(
        authorId = "ada", clientMsgId = "m1", authorName = "Ada", body = "hers", createdAt = 0, edited = false, deleted = false,
        deletedByModerator = false, status = MessageStatus.SENT, seq = 1, id = "s1",
    )
    private var ui by mutableStateOf(FeedUi(listOf(hers)))
    private val deleted = mutableListOf<FeedItem>()

    private fun show(moderates: Boolean, dark: Boolean = false) {
        moderate(moderates)
        compose.setContent {
            AppTheme(darkTheme = dark) {
                ChannelFeed(
                    ui, onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {},
                    actions = MessageActions(onDelete = { deleted += it }),
                )
            }
        }
    }

    private fun moderate(may: Boolean) {
        ui = ui.copy(items = listOf(hers.copy(canModerate = may)))
    }

    private fun row() = compose.onNode(hasText("hers"))

    private fun actions() = row().fetchSemanticsNode().config.getOrNull(SemanticsActions.CustomActions).orEmpty()

    private fun menuItems(text: String) = compose.onAllNodes(hasText(text) and hasClickAction()).fetchSemanticsNodes().size

    @Test
    fun aModeratorDeletesThroughTheMenuAndTheQuestion() {
        show(moderates = true)
        row().performTouchInput { longClick() }
        assertEquals(0, menuItems("Edit"))
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete member's message").assertIsDisplayed()
        assertTrue(deleted.isEmpty())
        compose.onNodeWithText("Delete").performClick()
        assertEquals(listOf("m1"), deleted.map { it.clientMsgId })
    }

    @Test
    fun talkBackHasTheSameAction() {
        show(moderates = true, dark = true)
        assertEquals(listOf("Delete"), actions().map { it.label })
        compose.runOnIdle { actions().single().action() }
        compose.onNodeWithText("Delete member's message").assertIsDisplayed()
    }

    @Test
    fun aMemberHasNeither() {
        show(moderates = false)
        assertTrue(actions().isEmpty())
        row().performTouchInput { longClick() }
        assertEquals(0, menuItems("Delete"))
    }

    @Test
    fun theMenuClosesWithTheRightAndDoesNotComeBack() {
        show(moderates = true)
        row().performTouchInput { longClick() }
        assertEquals(1, menuItems("Delete"))
        moderate(false)
        compose.waitForIdle()
        assertEquals(0, menuItems("Delete"))
        moderate(true)
        compose.waitForIdle()
        assertEquals(0, menuItems("Delete"))
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h640dp")
    fun aDeletedOneSaysByWhomInRussian() {
        show(moderates = true)
        ui = ui.copy(items = listOf(hers.copy(canModerate = true, body = "", deleted = true, deletedByModerator = true)))
        compose.onNodeWithText("Сообщение удалено администратором").assertIsDisplayed()
    }

    private fun ask() {
        row().performTouchInput { longClick() }
        compose.onNodeWithText("Delete").performClick()
    }

    @Test
    fun theQuestionNamesTheAuthorOnceTheNameIsKnown() {
        fun question(author: String) =
            "This is $author's message, not yours. Everyone in the channel will see “Message deleted by admin”. This action cannot be undone."
        show(moderates = true)
        ui = ui.copy(items = listOf(hers.copy(canModerate = true, authorName = null)))
        ask()
        compose.onNodeWithText(question("Member")).assertIsDisplayed()
        moderate(true)
        compose.onNodeWithText(question("Ada")).assertIsDisplayed()
    }

    @Test
    fun onesOwnMessageKeepsItsQuestion() {
        show(moderates = false)
        ui = ui.copy(items = listOf(hers.copy(own = true)))
        ask()
        compose.onNodeWithText("Delete this message?").assertIsDisplayed()
        compose.onNodeWithText("It will be deleted for everyone in the conversation.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h640dp")
    fun theQuestionInRussian() {
        fun question(author: String) =
            "Это сообщение участника $author, а не ваше. Все в канале увидят «Сообщение удалено администратором». Действие нельзя отменить."
        show(moderates = true)
        ui = ui.copy(items = listOf(hers.copy(canModerate = true, authorName = null)))
        row().performTouchInput { longClick() }
        compose.onNodeWithText("Удалить").performClick()
        compose.onNodeWithText("Удалить сообщение участника").assertIsDisplayed()
        compose.onNodeWithText(question("Участник")).assertIsDisplayed()
        moderate(true)
        compose.onNodeWithText(question("Ada")).assertIsDisplayed()
    }
}
