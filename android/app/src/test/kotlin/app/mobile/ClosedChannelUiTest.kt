package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTouchInput
import app.mobile.chats.ChannelClosure
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.MessageStatus
import app.mobile.ui.chats.ChannelInfoScreen
import app.mobile.ui.chats.ChannelInfoState
import app.mobile.ui.chats.ChannelPane
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.feed.ThreadActions
import app.mobile.ui.feed.ThreadPane
import app.mobile.ui.feed.ThreadUi
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val CLOSED = "This channel is not available to you."

/** What stands in the place of a channel that is closed to the reader (UL-1055). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w400dp-h800dp")
class ClosedChannelUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val done = mutableListOf<String>()

    private fun item(seq: Long) = FeedItem(
        authorId = "$ADA", clientMsgId = "c$seq", authorName = "Ada", body = "msg $seq", createdAt = seq, edited = false, deleted = false,
        deletedByModerator = false, status = MessageStatus.SENT, seq = seq, id = "m$seq", saved = false,
    )

    private val rows = (1L..80L).map(::item)
    private var ui by mutableStateOf(FeedUi(items = rows))

    private fun feed() = compose.setContent {
        AppTheme {
            Surface(androidx.compose.ui.Modifier.fillMaxSize()) {
                ChannelFeed(ui, onLoadOlder = {}, onRefresh = { done += "again" }, onSend = { true }, onRetry = {}, actions = MessageActions(onSave = { _, _ -> }))
            }
        }
    }

    private fun close() {
        ui = ui.copy(items = null, closure = ChannelClosure.REFUSED)
        compose.waitForIdle()
        compose.onNodeWithText(CLOSED).assertIsDisplayed()
    }

    private fun reopen() {
        // The rows of Room come a moment after the channel.
        ui = ui.copy(closure = ChannelClosure.OPEN)
        compose.waitForIdle()
        ui = ui.copy(items = rows)
        compose.waitForIdle()
    }

    @Test
    fun aReaderOfOldMessagesComesBackToTheSamePlace() {
        feed()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(40)
        compose.waitForIdle()
        val shown = rows.first { compose.onAllNodes(androidx.compose.ui.test.hasText(it.body)).fetchSemanticsNodes().isNotEmpty() && it.seq!! > 30 }.body
        val top = compose.onNodeWithText(shown).getUnclippedBoundsInRoot().top
        close()
        compose.onNodeWithText(shown).assertDoesNotExist()
        reopen()
        assertEquals(top, compose.onNodeWithText(shown).getUnclippedBoundsInRoot().top)
    }

    @Test
    fun aReaderAtTheEndComesBackToTheEnd() {
        feed()
        close()
        ui = ui.copy(closure = ChannelClosure.OPEN, items = rows + item(81) + item(82))
        compose.waitForIdle()
        compose.onNodeWithText("msg 82").assertIsDisplayed()
    }

    /** It is told, and an open menu does not wait below. */
    @Test
    fun whatWasOpenGoesWithTheChannel() {
        feed()
        compose.onNodeWithText("msg 80").performTouchInput { longClick() }
        compose.onNodeWithText("Add to saved").assertIsDisplayed()
        close()
        compose.onNodeWithText("Add to saved").assertDoesNotExist()
        compose.onNodeWithText(CLOSED).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("again"), done)
        ui = ui.copy(refreshing = true)
        compose.onNodeWithText("Try again").assertIsNotEnabled()
        reopen()
        compose.onNodeWithText("Add to saved").assertDoesNotExist()
    }

    @Test
    fun aQuestionDoesNotComeBackWithTheChannel() {
        ui = ui.copy(items = rows.map { it.copy(canModerate = true) })
        feed()
        compose.onNodeWithText("msg 80").performTouchInput { longClick() }
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete member's message").assertIsDisplayed()
        close()
        compose.onNodeWithText("Delete member's message").assertDoesNotExist()
        ui = ui.copy(closure = ChannelClosure.OPEN, items = rows.map { it.copy(canModerate = true) })
        compose.waitForIdle()
        compose.onNodeWithText("Delete member's message").assertDoesNotExist()
    }

    @Test
    fun aClosedThreadShowsNothingElse() {
        compose.setContent {
            AppTheme { ThreadPane(ThreadUi(closure = ChannelClosure.REFUSED, keepsText = true), beside = false, onClose = {}, actions = ThreadActions(onRetryAccess = { done += "access" }, onRetry = { done += "thread" })) }
        }
        compose.onNodeWithText("What you have not sent is kept on this device.", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("access"), done)
    }

    @Test
    fun theNameGoesFromTheTitle() {
        var row by mutableStateOf(ChannelRow("$CHANNEL", "general", kind = ConversationKind.CHANNEL))
        compose.setContent { AppTheme { ChannelPane(row, showBack = true, onBack = {}, pins = { androidx.compose.material3.Text("pins") }) } }
        compose.onNodeWithText("general").assertExists()
        compose.onNodeWithText("pins").assertExists()
        row = row.copy(isClosed = true)
        compose.onNodeWithText("general").assertDoesNotExist()
        compose.onNodeWithText("pins").assertDoesNotExist()
        compose.onNodeWithText("Unavailable channel").assertExists()
    }

    /** Who is in it is not told, and leaving it stays possible. */
    @Test
    fun aboutAClosedChannelOnlyTheLeaveIsLeft() {
        val state = ChannelInfoState("$CHANNEL", slug = "team", kind = ConversationKind.GROUP, isRefused = true)
        compose.setContent { AppTheme { ChannelInfoScreen(state, onBack = {}, onRetry = { done += "again" }, onLeave = {}) } }
        compose.onNodeWithText(CLOSED).assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("again"), done)
        compose.onNodeWithText("Leave", substring = true).assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "ru")
    fun itIsSaidInRussian() {
        feed()
        ui = ui.copy(items = null, closure = ChannelClosure.REFUSED, keepsText = true)
        compose.onNodeWithText("Этот канал вам недоступен", substring = true).assertIsDisplayed()
        compose.onNodeWithText("Повторить").assertIsDisplayed()
    }
}
