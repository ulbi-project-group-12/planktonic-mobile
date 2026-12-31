package app.mobile

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import app.mobile.ui.tasks.NewTaskHost
import app.mobile.ui.theme.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The sheet as the signed-in screens have it: what it is told is what the view model knows (UL-1095). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class NewTaskHostTest {
    @get:Rule
    val compose = createComposeRule()

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    @Test
    fun aWorkspaceThatIsRefusedIsNotNamedOnTheSheetOfAMessage() = runTest {
        val process = TasksProcess(testScheduler)
        process.channelsApi.channels = { key -> if (key == "WEB") listOf(channel("general").copy(id = CHANNEL)) else emptyList() }
        process.signedInto("team")
        process.currentWorkspace.set("team")
        process.taskApi.list = { _, key -> listOf(task(project = key)) }
        process.loadProjects("team", "WEB", "CORE")
        advanceUntilIdle()
        process.viewModel.startTaskFromMessage("$CHANNEL", "${idOf("message:1")}", "Fix it")
        advanceUntilIdle()
        compose.setContent { AppTheme { NewTaskHost(process.viewModel) } }
        compose.waitForIdle()
        compose.onNode(hasText("WEB", substring = true)).assertExists()

        process.taskApi.list = { _, _ -> throw httpError(503) }
        process.tasks.workspaceRefused("team", process.tasks.asking())
        runCurrent()
        compose.waitForIdle()
        compose.onNodeWithText("Workspace not found").assertIsDisplayed()
        compose.onNode(hasText("WEB", substring = true)).assertDoesNotExist()
        compose.onAllNodesWithText("Fix it")[0].assertExists()
    }
}
