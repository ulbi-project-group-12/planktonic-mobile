package app.mobile

import android.app.Application
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.navigation3.runtime.rememberNavBackStack
import app.mobile.data.local.MessageStatus
import app.mobile.ui.chats.ChannelKey
import app.mobile.ui.chats.ChannelListKey
import app.mobile.ui.chats.ChatsListDetail
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.feed.EditProblem
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.LatestText
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performTextInput
import app.mobile.files.UploadFailure
import app.mobile.files.UploadFailureReason
import app.mobile.files.UploadItem
import app.mobile.files.UploadState
import app.mobile.ui.chats.ChannelPane
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.MessageEdit
import app.mobile.ui.theme.AppTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

private const val NOTICE = "This channel is archived. Sending messages is disabled."

/** An archived channel's screen (UL-834). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h640dp")
class ArchivedChannelUiTest {
    @get:Rule
    val compose = createComposeRule()

    private var ui by mutableStateOf(FeedUi(emptyList()))
    private var row by mutableStateOf<ChannelRow?>(ChannelRow("c1", "general"))

    private fun feed() = compose.setContent {
        AppTheme { ChannelFeed(ui, onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {}) }
    }

    private fun field() = compose.onNode(hasSetTextAction())

    @Test
    fun theTitleSaysArchivedAndNotFoundIsOnlyForAChannelWithoutARow() {
        compose.setContent { AppTheme { ChannelPane(row, showBack = true, onBack = {}) } }
        compose.onNodeWithText("Archived").assertDoesNotExist()

        row = ChannelRow("c1", "general", archived = true)
        // One node for a screen reader: the name and the mark.
        compose.onNodeWithText("general").assertTextContains("Archived")
        compose.onNodeWithText("Conversation not found").assertDoesNotExist()

        row = null
        compose.onNodeWithText("general").assertDoesNotExist()
        compose.onNodeWithText("Conversation not found").assertIsDisplayed()
    }

    @Test
    fun theTypedTextStaysWhileTheChannelIsArchivedAndAfterItIsRestored() {
        feed()
        field().performTextInput("half a thought")
        compose.onNodeWithText(NOTICE).assertDoesNotExist()

        ui = ui.copy(archived = true)
        compose.onNodeWithText(NOTICE).assertIsDisplayed()
        compose.onNodeWithText("half a thought").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Send").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Attach a file").assertIsNotEnabled()

        ui = ui.copy(archived = false)
        compose.onNodeWithText(NOTICE).assertDoesNotExist()
        compose.onNodeWithText("half a thought").assertIsEnabled()
        compose.onNodeWithContentDescription("Send").assertIsEnabled()
    }

    @Test
    fun attachedFilesStayAndAreNotUploadedAgain() {
        val failed = UploadState.Failed(UploadFailure(UploadFailureReason.entries.first { it.retry }))
        ui = FeedUi(emptyList(), uploads = listOf(UploadItem("u1", "notes.txt", 3L, failed)), archived = true)
        feed()

        compose.onNodeWithContentDescription("Retry uploading notes.txt").assertIsNotEnabled()
        compose.onNodeWithContentDescription("Remove notes.txt").assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun theOpenPaneIsNamedByTheArchivedRowThatTheListLeavesOut() {
        val chats = ChatsUi(emptyList(), archived = listOf(ChannelRow("c1", "history", archived = true)))
        compose.setContent {
            AppTheme { ChatsListDetail(rememberNavBackStack(ChannelListKey, ChannelKey("c1")), chats, currentWindowAdaptiveInfo()) }
        }

        compose.onNodeWithText("history").assertTextContains("Archived")
        compose.onNodeWithText("Conversation not found").assertDoesNotExist()
    }

    @Test
    fun theSentenceIsAnnouncedPolitely() {
        ui = FeedUi(emptyList(), archived = true)
        feed()

        compose.onNodeWithText(NOTICE).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }

    @Test
    fun aConflictAndADeletedMessageOfferNoWayToSend() {
        val edit = MessageEdit(1, "c1", "me", "m1", "s1", 1, "stored", 1, "changed")
        ui = FeedUi(emptyList(), editing = edit.copy(problem = EditProblem.CONFLICT, latest = LatestText(2, "theirs", false)))
        feed()
        compose.onNodeWithText("Save my text over it").assertIsEnabled()
        ui = ui.copy(archived = true)
        compose.onNodeWithText("Save my text over it").assertIsNotEnabled()

        ui = FeedUi(emptyList(), editing = edit.copy(problem = EditProblem.GONE))
        compose.onNodeWithText("Send as a new message").assertIsEnabled()
        ui = ui.copy(archived = true)
        compose.onNodeWithText("Send as a new message").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsEnabled()
    }

    @Test
    fun anOpenDeleteQuestionClosesWhenTheChannelIsArchived() {
        val own = FeedItem("me", "m1", "Me", "mine", 1L, false, false, false, MessageStatus.SENT, seq = 1, own = true)
        ui = FeedUi(listOf(own))
        feed()
        compose.onNodeWithText("mine").performTouchInput { longClick() }
        compose.onNodeWithText("Delete").performClick()
        compose.onNodeWithText("Delete this message?").assertIsDisplayed()

        ui = ui.copy(items = listOf(own.copy(archived = true)), archived = true)

        compose.onNodeWithText("Delete this message?").assertDoesNotExist()
    }

    @Test
    fun aQuestionAboutAnUnsentMessageStaysWhenTheChannelIsArchived() {
        val own = FeedItem("me", "m1", "Me", "mine", 1L, false, false, false, MessageStatus.FAILED, seq = null, own = true)
        ui = FeedUi(listOf(own))
        feed()
        compose.onNodeWithText("mine").performTouchInput { longClick() }
        compose.onNodeWithText("Delete").performClick()

        ui = ui.copy(items = listOf(own.copy(archived = true)), archived = true)

        compose.onNodeWithText("Delete this message?").assertIsDisplayed()
    }

    @Test
    fun anUnsentMessageOffersNoRetryInAnArchivedChannel() {
        val own = FeedItem("me", "m1", "Me", "mine", 1L, false, false, false, MessageStatus.FAILED, seq = null, own = true)
        ui = FeedUi(listOf(own))
        feed()
        compose.onNodeWithText("Not sent. Tap to send again.", useUnmergedTree = true).assertExists()

        ui = ui.copy(items = listOf(own.copy(archived = true)), archived = true)

        compose.onNodeWithText("Not sent. Tap to send again.", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithText("Not sent.", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("mine").performTouchInput { longClick() }
        compose.onNodeWithText("Delete").assertIsDisplayed()
        compose.onNodeWithText("Send again").assertDoesNotExist()
    }

    @Test
    fun anOpenEditCannotBeSaved() {
        ui = FeedUi(emptyList(), editing = MessageEdit(1, "c1", "me", "m1", "s1", 1, "stored", 1, "changed"))
        feed()
        compose.onNodeWithContentDescription("Save").assertIsEnabled()

        ui = ui.copy(archived = true)
        compose.onNodeWithContentDescription("Save").assertIsNotEnabled()
        compose.onNodeWithText("changed").assertIsNotEnabled()
    }
}
