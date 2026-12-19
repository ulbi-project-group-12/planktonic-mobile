package app.mobile

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import app.mobile.data.local.ConversationKind
import app.mobile.ui.chats.ChannelListPane
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.theme.AppTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The list badges: exact text for the eye, plural words for TalkBack (UL-779). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class UnreadBadgeTest {
    @get:Rule
    val compose = createComposeRule()

    private fun rows(vararg rows: ChannelRow) = ChatsUi(listOf(ChannelSection("direct", SectionTitle.Direct, rows.toList())))

    private fun list(chats: ChatsUi) = compose.setContent {
        AppTheme { ChannelListPane(chats, selectedId = null, onOpen = {}) }
    }

    @Test
    fun theBadgeShowsTheWholeCountAndSpeaksItInWords() {
        list(rows(ChannelRow("c1", "Ada", kind = ConversationKind.DIRECT, unread = 120, mentions = 2)))

        // iOS passes the integer to SwiftUI's badge, so there is no manual "99+" cap to copy.
        compose.onNodeWithText("120", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("99+", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("@2", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithContentDescription("120 unread messages").assertIsDisplayed()
        compose.onNodeWithContentDescription("2 unread mentions").assertIsDisplayed()
    }

    @Test
    fun singularsAreSpokenAndZeroShowsNothing() {
        list(
            rows(
                ChannelRow("c1", "Ada", kind = ConversationKind.DIRECT, unread = 1, mentions = 1),
                ChannelRow("c2", "Grace", kind = ConversationKind.DIRECT, unread = 0, mentions = 0),
            ),
        )

        compose.onNodeWithContentDescription("1 unread message").assertIsDisplayed()
        compose.onNodeWithContentDescription("1 unread mention").assertIsDisplayed()
        compose.onNodeWithText("0", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("@0", useUnmergedTree = true).assertDoesNotExist()
    }
}
