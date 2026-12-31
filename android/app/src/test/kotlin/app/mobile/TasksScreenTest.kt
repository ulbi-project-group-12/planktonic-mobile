package app.mobile

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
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
import app.mobile.tasks.TaskTrouble
import app.mobile.tasks.WorkspaceTasks
import app.mobile.tasks.base
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.tasks.TaskKey
import app.mobile.ui.tasks.TaskListKey
import app.mobile.ui.tasks.TasksListDetail
import app.mobile.ui.tasks.TasksUiState
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import java.time.OffsetDateTime
import app.mobile.tasks.TaskDraft
import app.mobile.tasks.TaskEdit
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldSave
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskItem
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.performClick
import app.mobile.tasks.TaskFailure
import org.junit.Assert.assertEquals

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

        compose.onNode(hasText("New task") and hasClickAction()).assertIsNotEnabled()
        compose.runOnIdle {
            state.value = state.value.copy(tasks = WorkspaceTasks(lists = mapOf("WEB" to ProjectTasks(items = emptyList()))))
        }
        compose.onNode(hasText("New task") and hasClickAction()).assertIsEnabled()
    }

    /** Whatever is known of its projects: that the workspace is gone is why there is nothing (UL-1095). */
    @Test
    fun aRefusedWorkspaceSaysSoAndIsAskedAgainByAPress() {
        val gone = WorkspaceTasks(lists = mapOf("WEB" to ProjectTasks(failure = TaskFailure.WORKSPACE_GONE)), isRefused = true)
        val project = Project("WEB", "Web", canCreateChannel = true)
        val state = mutableStateOf(TasksUiState(projects = listOf(project), selectedProject = "WEB", tasks = gone))
        var asked = 0
        compose.setContent {
            AppTheme {
                TasksListDetail(
                    rememberNavBackStack(TaskListKey), state.value, OffsetDateTime.now(), ConnectionState.CONNECTED, currentWindowAdaptiveInfo(),
                    onPickProject = {}, onRefresh = { asked++ }, onNewTask = {}, card = { _, _, _ -> },
                )
            }
        }
        for (now in listOf(state.value, TasksUiState(tasks = gone), TasksUiState(projects = emptyList(), projectsFailed = true, tasks = gone))) {
            compose.runOnIdle { state.value = now }
            compose.onNodeWithText("Workspace not found").assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
            compose.onNodeWithText("The workspace was deleted, or you no longer have access to it.").assertIsDisplayed()
            compose.onNode(hasText("New task") and hasClickAction()).assertIsNotEnabled()
            compose.onAllNodes(hasText("Web") or hasText("WEB") or hasContentDescription("Web")).assertCountEquals(0)
            compose.onNodeWithText("Try again").performClick()
        }
        compose.runOnIdle { assertEquals(3, asked) }
    }

    /** A value that was not saved is only in this process, so the list tells of it too. */
    @Test
    fun aRowSaysThatSomethingIsNotSaved() {
        val item = TaskItem(task())
        val high = TaskFieldValue.Priority("HIGH")
        val edit = TaskEdit(TaskFieldSave(high, item.base(TaskField.PRIORITY)), isSaving = false, trouble = TaskTrouble.Conflict)
        val lists = mapOf("WEB" to ProjectTasks(listOf(item)))
        val state = mutableStateOf(TasksUiState(listOf(Project("WEB", "Web", canCreateChannel = true)), "WEB", WorkspaceTasks(lists)))
        compose.setContent {
            AppTheme {
                TasksListDetail(
                    rememberNavBackStack(TaskListKey), state.value, OffsetDateTime.now(), ConnectionState.CONNECTED, currentWindowAdaptiveInfo(),
                    onPickProject = {}, onRefresh = {}, onNewTask = {}, card = { _, _, _ -> },
                )
            }
        }
        compose.onNodeWithText("Not saved", useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(tasks = WorkspaceTasks(lists, edits = mapOf("WEB-1" to mapOf(TaskField.PRIORITY to edit)))) }
        compose.onNodeWithText("Not saved", useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasContentDescription("Not saved", substring = true)).assertExists()
        val draft = TaskDraft(TaskField.TITLE, item.title, item.base(TaskField.TITLE))
        compose.runOnIdle { state.value = state.value.copy(tasks = WorkspaceTasks(lists, drafts = mapOf("WEB-1" to mapOf(TaskField.TITLE to draft)))) }
        compose.onNodeWithText("Not saved", useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { state.value = state.value.copy(tasks = WorkspaceTasks(lists, drafts = mapOf("WEB-1" to mapOf(TaskField.TITLE to draft.copy(text = "typed"))))) }
        compose.onNodeWithText("Not saved", useUnmergedTree = true).assertIsDisplayed()
    }

    /** Nothing else changes: the screen stays open while the deadline passes. */
    @Test
    fun aRowTurnsOverdueWhenItsDeadlinePasses() {
        val due = OffsetDateTime.parse("2026-01-02T10:00:00Z")
        val now = mutableStateOf(due.minusMinutes(1))
        val state = TasksUiState(
            projects = listOf(Project("WEB", "Web", canCreateChannel = true)),
            selectedProject = "WEB",
            tasks = WorkspaceTasks(mapOf("WEB" to ProjectTasks(listOf(TaskItem(task(dueAt = due)))))),
        )
        compose.setContent {
            AppTheme {
                TasksListDetail(
                    rememberNavBackStack(TaskListKey), state, now.value, ConnectionState.CONNECTED, currentWindowAdaptiveInfo(),
                    onPickProject = {}, onRefresh = {}, onNewTask = {}, card = { _, _, _ -> },
                )
            }
        }
        compose.onNodeWithText("Overdue", useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { now.value = due.plusSeconds(1) }
        compose.onNodeWithText("Overdue", useUnmergedTree = true).assertExists()
    }
}
