package app.mobile

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.rememberNavBackStack
import app.mobile.realtime.ConnectionState
import app.mobile.tasks.Project
import app.mobile.tasks.ProjectTasks
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.WorkspaceTasks
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.tasks.TaskKey
import app.mobile.ui.tasks.TaskListKey
import app.mobile.ui.tasks.TasksListDetail
import app.mobile.ui.tasks.TasksUiState
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The Tasks tab's navigation and its controls, without the real Hilt application (UL-635). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class TasksScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val chats = ChatsUi(emptyList())

    @Test
    fun openingATaskSwitchesTheDestination() {
        val opened = mutableStateOf<TaskRoute?>(null)
        var tasksBackStack: NavBackStack<NavKey>? = null
        compose.setContent {
            AppTheme {
                MainScaffold(
                    chats = chats,
                    profile = {},
                    openedTask = opened.value,
                    tasks = { backStack, _, _ ->
                        tasksBackStack = backStack
                        Text("task host")
                    },
                )
            }
        }

        compose.runOnIdle { opened.value = TaskRoute.of("web", "web-12") }
        compose.waitForIdle()

        compose.onNodeWithText("task host").assertIsDisplayed()
        assertTrue(tasksBackStack?.any { it == TaskKey("WEB", "WEB-12") } == true)
    }

    @Test
    fun workspaceSwitchResetsTasksBackStack() {
        val workspace = mutableStateOf("one")
        var tasksBackStack: NavBackStack<NavKey>? = null
        compose.setContent {
            AppTheme {
                MainScaffold(
                    chats = chats,
                    profile = {},
                    workspaceSlug = workspace.value,
                    openedTask = TaskRoute("WEB", "WEB-1"),
                    tasks = { backStack, _, _ -> tasksBackStack = backStack },
                )
            }
        }
        compose.waitForIdle()
        val before = tasksBackStack
        assertTrue(before?.any { it is TaskKey } == true)

        compose.runOnIdle { workspace.value = "two" }
        compose.waitForIdle()

        assertTrue(tasksBackStack !== before)
        assertTrue(tasksBackStack?.none { it is TaskKey } == true)
    }

    @Test
    fun newTaskWaitsForTheListOnScreen() {
        val project = Project("WEB", "Web", canCreateChannel = true)
        val state = mutableStateOf(
            TasksUiState(projects = listOf(project), selectedProject = "WEB", tasks = WorkspaceTasks()),
        )
        compose.setContent {
            AppTheme {
                val backStack = rememberNavBackStack(TaskListKey)
                TasksListDetail(
                    backStack,
                    state.value,
                    ConnectionState.CONNECTED,
                    currentWindowAdaptiveInfo(),
                    onPickProject = {},
                    onRefresh = {},
                    onNewTask = {},
                    card = { _, _, _ -> },
                )
            }
        }

        compose.onNode(hasText("New task") and hasClickAction()).assertIsNotEnabled()
        compose.runOnIdle {
            state.value = state.value.copy(tasks = WorkspaceTasks(lists = mapOf("WEB" to ProjectTasks(items = emptyList()))))
        }
        compose.onNode(hasText("New task") and hasClickAction()).assertIsEnabled()
    }
}
