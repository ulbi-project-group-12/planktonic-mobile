package app.mobile

import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.semantics.SemanticsProperties
import android.app.Application
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.navigation3.runtime.rememberNavBackStack
import app.mobile.realtime.ConnectionState
import app.mobile.tasks.Project
import app.mobile.tasks.ProjectTasks
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskPerson
import app.mobile.tasks.WorkspaceTasks
import app.mobile.ui.tasks.TaskListKey
import app.mobile.ui.tasks.TasksListDetail
import app.mobile.ui.tasks.TasksUiState
import app.mobile.ui.theme.AppTheme
import app.mobile.ui.workspace.WorkspaceSwitcher
import app.mobile.ui.workspace.WorkspacesState
import app.mobile.workspace.Workspace
import java.time.OffsetDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class TasksWidthTest {
    @get:Rule
    val compose = createComposeRule()

    private fun show(projectName: String, fontScale: Float, workspaceName: String = "Acme workspace") {
        val item = TaskItem(task(dueAt = OffsetDateTime.parse("2020-01-02T10:00:00Z"))).copy(
            assignee = TaskPerson("k", "Konstantin Konstantinopolsky the Third"),
        )
        compose.setContent {
            AppTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    TasksListDetail(
                        rememberNavBackStack(TaskListKey),
                        TasksUiState(
                            projects = listOf(Project("WEB", projectName, canCreateChannel = true)),
                            selectedProject = "WEB",
                            tasks = WorkspaceTasks(mapOf("WEB" to ProjectTasks(listOf(item)))),
                        ),
                        OffsetDateTime.now(),
                        ConnectionState.CONNECTED,
                        currentWindowAdaptiveInfo(),
                        title = {
                            val workspace = Workspace("acme", workspaceName)
                            WorkspaceSwitcher(WorkspacesState(listOf(workspace), workspace, synced = true, syncFailed = false), {}, {}, {})
                        },
                        onPickProject = {},
                        onRefresh = {},
                        onNewTask = {},
                        card = { _, _, _ -> },
                    )
                }
            }
        }
    }

    /** Every control can be hit and read: its touch target, and room for a few letters of its text. */
    private fun assertEveryControlHasRoom(fontScale: Float, newTask: String = "New task", overdue: String = "Overdue") {
        val projectName = "Marketing website and customer portal for the whole company and all its partners."
        val workspaceName = "The whole company with all of its many partners"
        show(projectName, fontScale, workspaceName)
        compose.waitForIdle()
        val screen = compose.onRoot().fetchSemanticsNode().size.width
        val targets = compose.onAllNodes(hasClickAction()).fetchSemanticsNodes()
        assertEquals(4, targets.size)
        for (target in targets) {
            val bounds = target.boundsInRoot
            assertTrue("$bounds at $fontScale", bounds.width >= 48 && bounds.height >= 40)
            assertTrue("$bounds leaves the screen at $fontScale", bounds.left >= 0 && bounds.right <= screen)
        }
        // The two share their row: neither takes the other's room.
        val picker = compose.onNodeWithContentDescription(projectName).fetchSemanticsNode().boundsInRoot
        assertTrue("$picker of $screen at $fontScale", picker.width >= screen * 0.4f)
        for (text in listOf(workspaceName, projectName, newTask, overdue, "To do", "Сделать", "WEB-1", "task 1", "Konstantin Konstantinopolsky the Third")) {
            val node = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            if (node == null && text in listOf("To do", "Сделать")) continue
            assertTrue("$text is missing", node != null)
            assertTrue("$text has ${node?.size} at $fontScale", node!!.boundsInRoot.width >= 24 * fontScale)
        }
    }

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w320dp-h740dp-mdpi")
    fun everyControlHasRoomAt320WithFontScale1() = assertEveryControlHasRoom(1f)

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "ru-w320dp-h740dp-mdpi")
    fun everyControlHasRoomAt320WithFontScale1InRussian() = assertEveryControlHasRoom(1f, "Новая задача", "Просрочено")

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w320dp-h740dp-mdpi")
    fun everyControlHasRoomAt320WithFontScale13() = assertEveryControlHasRoom(1.3f)

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "ru-w320dp-h740dp-mdpi")
    fun everyControlHasRoomAt320WithFontScale13InRussian() = assertEveryControlHasRoom(1.3f, "Новая задача", "Просрочено")

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w320dp-h740dp-mdpi")
    fun everyControlHasRoomAt320WithFontScale2() = assertEveryControlHasRoom(2f)

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "ru-w320dp-h740dp-mdpi")
    fun everyControlHasRoomAt320WithFontScale2InRussian() = assertEveryControlHasRoom(2f, "Новая задача", "Просрочено")

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
    fun everyControlHasRoomAt360WithFontScale1() = assertEveryControlHasRoom(1f)

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "ru-w360dp-h740dp-mdpi")
    fun everyControlHasRoomAt360WithFontScale1InRussian() = assertEveryControlHasRoom(1f, "Новая задача", "Просрочено")

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
    fun everyControlHasRoomAt360WithFontScale13() = assertEveryControlHasRoom(1.3f)

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "ru-w360dp-h740dp-mdpi")
    fun everyControlHasRoomAt360WithFontScale13InRussian() = assertEveryControlHasRoom(1.3f, "Новая задача", "Просрочено")

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
    fun everyControlHasRoomAt360WithFontScale2() = assertEveryControlHasRoom(2f)

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "ru-w360dp-h740dp-mdpi")
    fun everyControlHasRoomAt360WithFontScale2InRussian() = assertEveryControlHasRoom(2f, "Новая задача", "Просрочено")

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
    fun thePickerNamesTheWholeProjectToTalkBack() {
        val name = "Marketing website and customer portal for the whole company and all its partners."
        show(name, 1f)
        compose.waitForIdle()

        compose.onNodeWithContentDescription(name).assertExists()
    }

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
    fun noProjectsHasNoEndlessSpinner() {
        compose.setContent {
            AppTheme {
                TasksListDetail(
                    rememberNavBackStack(TaskListKey),
                    TasksUiState(projects = emptyList()),
                    OffsetDateTime.now(),
                    ConnectionState.CONNECTED,
                    currentWindowAdaptiveInfo(),
                    onPickProject = {},
                    onRefresh = {},
                    onNewTask = {},
                    card = { _, _, _ -> },
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("No projects yet").assertExists()
        val spinners = compose.onAllNodes(hasProgressBarRangeInfo(ProgressBarRangeInfo.Indeterminate), useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals(0, spinners.size)
    }
    /** UL-1122: what a connect has hidden may wait for long. */
    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
    fun aPullAsksWhileTheProjectsAreAwaited() {
        var asked = 0
        var state by mutableStateOf(TasksUiState(projects = null))
        compose.setContent {
            AppTheme {
                TasksListDetail(
                    rememberNavBackStack(TaskListKey),
                    state,
                    OffsetDateTime.now(),
                    ConnectionState.CONNECTED,
                    currentWindowAdaptiveInfo(),
                    onPickProject = {},
                    onRefresh = { asked++ },
                    onNewTask = {},
                    card = { _, _, _ -> },
                )
            }
        }
        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        compose.waitForIdle()
        assertEquals(1, asked)
        // A pull of shown projects is no pull of what is hidden later.
        state = TasksUiState(projects = emptyList())
        compose.waitForIdle()
        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        compose.waitForIdle()
        state = TasksUiState(projects = null)
        compose.waitForIdle()
        compose.onNode(hasScrollAction()).performTouchInput { swipeDown() }
        compose.waitForIdle()
        assertEquals(3, asked)
    }

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
    fun aFailedProjectListShowsAnErrorAndRetry() {
        var retries = 0
        compose.setContent {
            AppTheme {
                TasksListDetail(
                    rememberNavBackStack(TaskListKey),
                    TasksUiState(projects = emptyList(), projectsFailed = true),
                    OffsetDateTime.now(),
                    ConnectionState.CONNECTED,
                    currentWindowAdaptiveInfo(),
                    onPickProject = {},
                    onRefresh = { retries += 1 },
                    onNewTask = {},
                    card = { _, _, _ -> },
                )
            }
        }
        compose.waitForIdle()

        compose.onNodeWithText("Couldn’t load the projects").assertExists().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, retries)
    }

}
