package app.mobile

import android.app.Application
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.test.hasProgressBarRangeInfo
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.Density
import androidx.navigation3.runtime.rememberNavBackStack
import app.mobile.realtime.ConnectionState
import app.mobile.tasks.Project
import app.mobile.tasks.ProjectTasks
import app.mobile.tasks.TaskItem
import app.mobile.tasks.WorkspaceTasks
import app.mobile.ui.tasks.TaskListKey
import app.mobile.ui.tasks.TasksListDetail
import app.mobile.ui.tasks.TasksUiState
import app.mobile.ui.theme.AppTheme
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

    private fun show(projectName: String, fontScale: Float) {
        val item = TaskItem(task(dueAt = OffsetDateTime.parse("2020-01-02T10:00:00Z"))).copy(
            assigneeName = "Konstantin Konstantinopolsky the Third",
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
                        ConnectionState.CONNECTED,
                        currentWindowAdaptiveInfo(),
                        title = { TextButton(onClick = {}) { Text("Acme workspace", maxLines = 1) } },
                        onPickProject = {},
                        onRefresh = {},
                        onNewTask = {},
                        card = { _, _, _ -> },
                    )
                }
            }
        }
    }

    private fun assertNothingIsZeroWide(projectName: String, fontScale: Float) {
        show(projectName, fontScale)
        compose.waitForIdle()
        for (text in listOf("Acme workspace", projectName, "New task", "Overdue")) {
            val node = compose.onAllNodesWithText(text, useUnmergedTree = true).fetchSemanticsNodes().firstOrNull()
            assertTrue("$text is missing at font scale $fontScale", node != null)
            assertTrue("$text is zero wide at font scale $fontScale: ${node?.size}", node != null && node.size.width > 0)
        }
    }

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
    fun longProjectNamesLeaveEveryControlWidthAtFontScale1() {
        val name = "Marketing website and customer portal for the whole company and all its partners."
        assertNothingIsZeroWide(name, 1f)
    }

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
    fun longProjectNamesLeaveEveryControlWidthAtFontScale13() {
        val name = "Marketing website and customer portal for the whole company and all its partners."
        assertNothingIsZeroWide(name, 1.3f)
    }

    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
    fun longProjectNamesLeaveEveryControlWidthAtFontScale2() {
        val name = "Marketing website and customer portal for the whole company and all its partners."
        assertNothingIsZeroWide(name, 2f)
    }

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
    @Test
    @Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
    fun aFailedProjectListShowsAnErrorAndRetry() {
        var retries = 0
        compose.setContent {
            AppTheme {
                TasksListDetail(
                    rememberNavBackStack(TaskListKey),
                    TasksUiState(projects = emptyList(), projectsFailed = true),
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

        compose.onNodeWithText("Couldn’t load the projects").assertExists()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, retries)
    }

}
