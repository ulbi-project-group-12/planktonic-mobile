package app.mobile

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.mobile.chats.Member
import app.mobile.data.local.ConversationKind
import app.mobile.ui.chats.ChannelInfoScreen
import app.mobile.ui.chats.ChannelInfoState
import app.mobile.ui.chats.ChannelKey
import app.mobile.ui.chats.ChannelListKey
import app.mobile.ui.chats.ChannelPane
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.NewMessageContent
import app.mobile.ui.chats.NewMessageState
import app.mobile.ui.chats.closeChannel
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class GroupConversationUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val checkbox = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox)

    @Test
    fun peopleAreCheckboxesAndTheButtonSaysWhatItWillDo() {
        val state = mutableStateOf(NewMessageState.Ready(listOf(Member("a", "Ada"), Member("b", "Alan"))))
        compose.setContent {
            NewMessageContent(
                state.value,
                onToggle = { id -> state.value = state.value.let { it.copy(picked = if (id in it.picked) it.picked - id else it.picked + id) } },
                onSearch = {},
                onSubmit = {},
                onRetry = {},
            )
        }

        compose.onNodeWithText("Ada").assert(checkbox).assertIsOff()
        compose.onNodeWithText("Message").assertIsNotEnabled()

        compose.onNodeWithText("Ada").performClick()
        compose.onNodeWithText("Ada").assertIsOn()
        compose.onNodeWithText("Message").assertIsEnabled()

        compose.onNodeWithText("Alan").performClick()
        compose.onNodeWithText("Create group").assertIsEnabled()
        compose.onNodeWithText("Choose two to 49 people from this workspace.").assertExists()
    }

    @Test
    fun leavingIsAskedForAgainBeforeItHappens() {
        var leaves = 0
        compose.setContent { ChannelInfoScreen(ChannelInfoState("g", participants = emptyList()), onBack = {}, onRetry = {}, onLeave = { leaves++ }) }

        compose.onNodeWithText("Leave group").performClick()
        compose.onNodeWithText("Are you sure you want to leave this group conversation?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(0, leaves)

        compose.onNodeWithText("Leave group").performClick()
        compose.onNodeWithText("Leave").performClick()
        assertEquals(1, leaves)
    }

    @Test
    fun onlyAGroupHasAboutChannel() {
        val kind = mutableStateOf(ConversationKind.GROUP)
        var asked = 0
        compose.setContent { ChannelPane(ChannelRow("c", "Name", kind = kind.value), showBack = false, onBack = {}, onInfo = { asked++ }) }

        compose.onNodeWithContentDescription("About channel").performClick()
        assertEquals(1, asked)

        kind.value = ConversationKind.DIRECT
        compose.onAllNodesWithContentDescription("About channel").assertCountEquals(0)
    }

    @Test
    fun closingTheConversationClosesItsAboutScreenToo() {
        val backStack = NavBackStack<NavKey>(ChannelListKey, ChannelKey("c"), app.mobile.ui.chats.ChannelInfoKey("c"))

        backStack.closeChannel()

        assertEquals(listOf<NavKey>(ChannelListKey), backStack.toList())
    }
}
