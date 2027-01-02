package app.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import app.mobile.push.PendingPushOpen
import app.mobile.ui.theme.AppTheme
import app.mobile.ui.workspace.WorkspaceMembersRoute
import app.mobile.ui.workspace.WorkspaceMembersViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** From the menu of a person to the new roles, with "Confirm it's you" in between, over the real parts of the app (UL-1019). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class WorkspaceTransferScreenTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private lateinit var world: MembersWorld
    private lateinit var model: WorkspaceMembersViewModel

    @Before
    fun open() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        world = MembersWorld(CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()))
        world.security.recent = false
        runBlocking { world.workspaces.refresh() }
        model = WorkspaceMembersViewModel(world.workspaces, world.members, world.conversations, PendingPushOpen(), world.tokens.signIns)
        compose.setContent { AppTheme { WorkspaceMembersRoute(model, onBack = {}) } }
        menuOf("Bob")
        compose.onNodeWithText("Transfer the workspace…").performClick()
        press("Transfer")
        compose.onNodeWithText(QUESTION).assertIsDisplayed()
    }

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private fun menuOf(name: String) = compose.onNodeWithContentDescription("Actions: $name").performClick()
    private fun inDialog(text: String) = compose.onNode(hasText(text) and hasClickAction() and hasAnyAncestor(isDialog()))

    private fun press(text: String) {
        inDialog(text).assertIsEnabled().performClick()
        compose.waitForIdle()
    }

    @Test
    fun theProofFinishesTheTransfer() {
        inDialog("Transferring…").assertIsNotEnabled()
        compose.onNode(hasText("Password") and hasSetTextAction()).performTextInput(ACCOUNT_PASSWORD)
        press("Confirm")
        for (title in listOf(QUESTION, TITLE)) compose.onNodeWithText(title).assertDoesNotExist()
        compose.onNodeWithText("Bob is now the owner. You are an admin.").assertIsDisplayed()
        assertEquals(2, world.count("transfer"))
        menuOf("Ann")
        compose.onNodeWithText("Message").assertIsDisplayed()
        compose.onNodeWithText("Role: Member").assertDoesNotExist()
        compose.onNodeWithText("Transfer the workspace…").assertDoesNotExist()
    }

    /** One step back: the question about the transfer is still there, and nothing was sent. */
    @Test
    fun aCancelledProofLeavesTheDialog() {
        compose.runOnUiThread { model.reauthentication.cancel() }
        compose.waitForIdle()
        compose.onNodeWithText(QUESTION).assertDoesNotExist()
        compose.onNodeWithText(TITLE).assertIsDisplayed()
        assertEquals(1, world.count("transfer"))
        press("Transfer")
        compose.onNodeWithText(QUESTION).assertIsDisplayed()
    }

    /** Both dialogs stay through a rotation, and the proof over the transfer. A screen that is gone ends it. */
    @Test
    fun aRotationEndsNothingAndLeavingDoes() {
        compose.activityRule.scenario.recreate()
        compose.runOnUiThread { compose.activity.setContent { AppTheme { WorkspaceMembersRoute(model, onBack = {}) } } }
        compose.waitForIdle()
        compose.onNodeWithText(QUESTION).assertIsDisplayed()
        compose.runOnUiThread { compose.activity.setContent { } }
        compose.waitForIdle()
        assertNull(model.reauthentication.state.value)
        assertNull(world.state.busy)
        assertEquals(1, world.count("transfer"))
    }

    private companion object {
        const val QUESTION = "Confirm it’s you"
        const val TITLE = "Transfer the workspace"
    }
}
