package app.mobile

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.mobile.chats.Member
import app.mobile.ui.chats.ChannelListPane
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.NewChannelActions
import app.mobile.ui.chats.NewChannelForm
import app.mobile.ui.chats.NewChannelState
import app.mobile.ui.chats.NewMessageContent
import app.mobile.ui.chats.NewMessageState
import app.mobile.ui.chats.GroupNotice
import app.mobile.ui.chats.SheetPeople
import app.mobile.ui.chats.ProjectAccess
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What stands in the place of a workspace that the server refuses (UL-1100). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w400dp-h800dp")
class WorkspaceRefusalUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val gone = "Workspace not found"
    private var presses = 0

    @Test
    fun theListSaysItAndOffersAnotherTry() {
        compose.setContent { ChannelListPane(ChatsUi(emptyList(), syncFailed = true, isRefused = true, onRefresh = { presses++ }), null, {}) }
        compose.onNodeWithText(gone).assertIsDisplayed()
        // Neither "could not update" nor "no channels yet".
        compose.onNodeWithText("Could not update the list", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, presses)
    }

    @Test
    @Config(qualifiers = "ru-w400dp-h800dp")
    fun inRussian() {
        compose.setContent { ChannelListPane(ChatsUi(emptyList(), isRefused = true), null, {}) }
        compose.onNodeWithText("Пространство не найдено").assertIsDisplayed()
    }

    @Test
    fun newMessageShowsNobody() {
        var state by mutableStateOf<NewMessageState>(NewMessageState.Ready(listOf(Member("a", "Ada")), picked = setOf("a"), isRefused = true))
        compose.setContent { NewMessageContent(state, onToggle = {}, onSearch = {}, onSubmit = {}, onRetry = { presses++ }) }
        compose.onNodeWithText("Ada").assertDoesNotExist()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.onNodeWithText(gone).assertIsDisplayed()
        state = NewMessageState.WorkspaceGone
        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, presses)
    }

    /** The workspace is back: neither "nobody here" nor the button, until its people are read. */
    @Test
    fun newMessageSaysThatItsPeopleAreMissing() {
        var state by mutableStateOf(NewMessageState.Ready(emptyList(), picked = setOf("a"), people = SheetPeople.Awaited))
        compose.setContent { NewMessageContent(state, onToggle = {}, onSearch = {}, onSubmit = {}, onRetry = { presses++ }) }
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText("Message").assertDoesNotExist()
        compose.onNodeWithText("There is no one else", substring = true).assertDoesNotExist()
        state = state.copy(people = SheetPeople.Failed, notice = GroupNotice.EarlierExists(names = null))
        compose.onNodeWithText("Open conversation").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, presses)
    }

    @Test
    fun newChannelKeepsItsText() {
        compose.setContent { NewChannelForm(NewChannelState("CORE", access = ProjectAccess.GONE, isWorkspaceGone = true, name = "design"), NewChannelActions()) }
        compose.onNodeWithText(gone).assertExists()
        compose.onNodeWithText("design").assertExists()
        compose.onNodeWithText("Create channel").assertIsNotEnabled()
    }
}
