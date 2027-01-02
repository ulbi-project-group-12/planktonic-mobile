package app.mobile

import app.mobile.ui.chats.showing
import app.mobile.ui.chats.ChatsList
import app.mobile.realtime.ListTrust
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import android.app.Application
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import org.robolectric.RuntimeEnvironment
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.unit.dp
import app.mobile.chats.Conversation
import app.mobile.data.local.ConversationKind
import app.mobile.tasks.Project
import app.mobile.ui.chats.ChannelListPane
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.ui.chats.NewChannelActions
import app.mobile.ui.chats.NewChannelForm
import app.mobile.ui.chats.NewChannelState
import app.mobile.ui.chats.ProjectAccess
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsEnabled
import app.mobile.ui.chats.FoundChannel
import app.mobile.ui.chats.NewChannelFailure
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The sections of projects, with "New channel" (UL-619). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
class ChannelSectionsTest {
    @get:Rule
    val compose = createComposeRule()

    private fun row(name: String, key: String?) = Conversation(name, ConversationKind.CHANNEL, name, projectKey = key, projectName = key)

    private val known = listOf(Project("CORE", "Core", canCreateChannel = true), Project("WEB", "Web", canCreateChannel = false))

    @Test
    fun everyProjectHasASectionAndAChannelOfAnUnlistedOneIsNotShown() {
        val sections = ChatsViewModel.sectionsOf(listOf(row("general", "WEB"), row("secret", "GONE")), known)

        assertEquals(listOf("project:CORE", "project:WEB"), sections.map { it.key })
        assertEquals(listOf("CORE", null), sections.map { it.newChannelIn })
        assertEquals(listOf(emptyList(), listOf("general")), sections.map { section -> section.rows.map { it.name } })
    }

    @Test
    fun beforeTheProjectsAreKnownTheStoredRowsShowWithoutTheButton() {
        val sections = ChatsViewModel.sectionsOf(listOf(row("general", "WEB")))

        assertEquals(listOf("project:WEB" to null), sections.map { it.key to it.newChannelIn })
    }

    @Test
    fun onlyAProjectThatAllowsItHasTheButton() {
        val pressed = mutableListOf<String>()
        compose.setContent {
            ChannelListPane(ChatsUi(ChatsViewModel.sectionsOf(emptyList(), known), onNewChannel = { pressed += it }), null, {})
        }
        compose.onNodeWithContentDescription("New channel in Core").assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp).performClick()
        compose.onNodeWithContentDescription("New channel in Web").assertDoesNotExist()

        assertEquals(listOf("CORE"), pressed)
    }

    @Test
    fun theFormSaysWhatItHoldsAndSendsNothingWithoutTheRight() {
        var submitted = 0
        compose.setContent {
            NewChannelForm(
                NewChannelState("CORE", access = ProjectAccess.FORBIDDEN, name = "x".repeat(70), mayExist = true),
                NewChannelActions(onSubmit = { submitted++ }),
            )
        }
        compose.onNodeWithText("You can’t create channels in this project.").assertIsDisplayed()
        compose.onNodeWithText("The channel may have been created. Check the list before trying again.").assertExists()
        compose.onNodeWithText("70 of 80 characters").assertExists()
        compose.onNodeWithText("Create channel").assertIsNotEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    @Test
    fun aDisabledButtonSaysWhyAndAnEndedWaitSaysNothing() {
        var state by mutableStateOf(NewChannelState("CORE"))
        compose.setContent { NewChannelForm(state, NewChannelActions()) }
        val wait = "Too many attempts. Wait a moment and try again."
        compose.onNodeWithText("Waiting for the project list…").assertExists()

        state = state.copy(access = ProjectAccess.OPEN, resting = true)
        compose.onNodeWithText(wait).assertExists()
        compose.onNodeWithText("Create channel").assertIsNotEnabled()

        state = state.copy(resting = false, failure = NewChannelFailure.RATE_LIMITED)
        compose.onNodeWithText(wait).assertDoesNotExist()
        compose.onNodeWithText("Create channel").assertIsEnabled()

        state = state.copy(failure = NewChannelFailure.NAME_TAKEN, found = FoundChannel("1", "design"))
        compose.onNodeWithText("This name is already used in the workspace.", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Open it").assertIsEnabled()
    }

    /** From the gate of #126: another reader of the lists may get the projects and not their channels. */
    @Test
    fun aProjectWhoseChannelsWereNotReadIsNotCalledEmpty() {
        var chats by mutableStateOf(ChatsUi(ChatsViewModel.sectionsOf(emptyList(), known)))
        compose.setContent { ChannelListPane(chats, null, {}) }
        compose.onNodeWithText("No channels yet.").assertDoesNotExist()

        chats = ChatsUi(ChatsViewModel.sectionsOf(emptyList(), known, read = setOf("CORE")))
        compose.onNodeWithText("No channels yet.").assertIsDisplayed()

        chats = chats.copy(refreshing = true)
        compose.onNodeWithText("No channels yet.").assertDoesNotExist()

        chats = chats.copy(refreshing = false, syncFailed = true)
        compose.onNodeWithText("No channels yet.").assertDoesNotExist()
    }

    /** UL-1122: what a connect could not confirm does not show, which is not "no chats". */
    @Test
    fun aListThatIsHiddenSaysSoOnceAndCanBeAskedForAgain() {
        var asked = 0
        var chats by mutableStateOf(ChatsUi(emptyList(), refreshing = true, isHidden = true, onRefresh = { asked++ }))
        compose.setContent { ChannelListPane(chats, null, {}) }
        val empty = RuntimeEnvironment.getApplication().getString(app.mobile.R.string.chats_empty)
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText(empty).assertDoesNotExist()

        chats = chats.copy(refreshing = false, syncFailed = true)
        compose.onNodeWithText("Could not update the list. Pull down to try again.").assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        compose.onNodeWithText(empty).assertDoesNotExist()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, asked)

        chats = chats.copy(syncFailed = false, isHidden = false)
        compose.onNodeWithText(empty).assertIsDisplayed()
    }

    /** UL-1122: each state of a list that a connect has hidden, as the shell shows it. */
    @Test
    fun aHiddenListIsAwaitedOrFailedAndAPullAsksForIt() {
        var asked = 0
        var list by mutableStateOf<ChatsList?>(ChatsList(emptyList(), emptyList(), "team", trust = ListTrust.AWAITED))
        compose.setContent { ChannelListPane(ChatsUi(emptyList(), onRefresh = { asked++ }).showing(list), null, {}) }
        val empty = RuntimeEnvironment.getApplication().getString(app.mobile.R.string.chats_empty)
        val spinner = hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate)
        compose.onNode(spinner).assertIsDisplayed()
        compose.onNodeWithText(empty).assertDoesNotExist()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        compose.waitForIdle()
        assertEquals("a pull asks while it is awaited", 1, asked)

        list = list!!.copy(trust = ListTrust.FAILED)
        compose.onNode(spinner).assertDoesNotExist()
        compose.onNodeWithText("Could not update the list. Pull down to try again.").assertIsDisplayed()
        compose.onNodeWithText(empty).assertDoesNotExist()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(2, asked)

        list = list!!.copy(trust = ListTrust.SHOWN)
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText(empty).assertIsDisplayed()
    }

    @Test
    fun theButtonSaysThatItWaitsForTheList() {
        var state by mutableStateOf(NewChannelState("CORE", access = ProjectAccess.OPEN, isListRead = false))
        compose.setContent { NewChannelForm(state, NewChannelActions()) }
        compose.onNodeWithText("Loading the channel list…").assertIsNotEnabled()

        state = state.copy(isListRead = true)
        compose.onNodeWithText("Create channel").assertIsEnabled()
    }

    @Test
    @Config(qualifiers = "w320dp-h480dp-mdpi")
    fun theFormScrollsWhereItDoesNotFit() {
        RuntimeEnvironment.setFontScale(2f)
        compose.setContent {
            NewChannelForm(
                NewChannelState("CORE", "Core", ProjectAccess.OPEN, mayExist = true, found = FoundChannel("1", "design"), cut = true, keptInFull = false),
                NewChannelActions(),
            )
        }
        compose.onNodeWithText("Create channel").performScrollTo().assertIsDisplayed()
    }
}
