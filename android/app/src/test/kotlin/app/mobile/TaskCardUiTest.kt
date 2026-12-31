package app.mobile

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.lifecycle.SavedStateHandle
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.ProjectTasks
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.TaskItem
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskSource
import app.mobile.tasks.base
import app.mobile.ui.tasks.TaskCard
import app.mobile.ui.tasks.TaskCardRoute
import app.mobile.ui.tasks.TasksViewModel
import app.mobile.ui.tasks.cardActions
import app.mobile.ui.theme.AppTheme
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.time.OffsetDateTime
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.advanceUntilIdle
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import android.view.accessibility.AccessibilityManager
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows.shadowOf

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class)
class TaskCardUiTest {
    @get:Rule
    val compose = createComposeRule()

    private class Fixture(scheduler: TestCoroutineScheduler) {
        val tokens = signedInStore()
        val workspaceApi = FakeWorkspaceApi()
        val tasksApi = FakeTasksApi()
        val workspaces = WorkspaceRepository(
            FakeWorkspaceDao(),
            MemoryCurrentWorkspaceStore(),
            PendingInvite(),
            SessionApi(workspaceApi),
            SessionApi(FakeInviteApi()),
            tokens.signIns,
        )
        val tasks = TaskRepository(
            SessionApi(tasksApi),
            SessionApi(tasksApi),
            tokens.signIns,
            CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler)),
        )
        val projects = ProjectRepository()
        val conversations = ConversationRepository(
            FakeConversationDao(),
            SessionApi(FakeChannelsApi()),
            SessionApi(workspaceApi),
            FakeCurrentUserDao(),
            SessionApi(FakeReadStateApi()),
            tokens.signIns,
            projects = projects,
            tasks = tasks,
        )
        val viewModel = TasksViewModel(workspaces, conversations, projects, tasks, tokens.signIns, FakeRealtime(), SavedStateHandle())
    }

    @Test
    fun aRestoredCardIsReadWhenTheWorkspaceArrives() {
        val scheduler = TestCoroutineScheduler()
        val fixture = Fixture(scheduler)
        fixture.tasksApi.byKey = { _, _, _ -> task(project = "CORE", number = 4, title = "restored card") }
        compose.setContent {
            AppTheme {
                TaskCardRoute(TaskRoute("CORE", "CORE-4"), fixture.viewModel, true, {}, {})
            }
        }
        compose.waitForIdle()
        runBlocking {
            fixture.workspaceApi.list = { listOf(workspace("team")) }
            fixture.workspaces.refresh()
            fixture.workspaceApi.projects = { listOf(project("WEB"), project("CORE")) }
            fixture.conversations.refresh("team")
        }
        repeat(5) {
            compose.waitForIdle()
            scheduler.advanceUntilIdle()
        }

        assertEquals(1, fixture.tasksApi.cardCalls.size)
    }

    /** The card changes the task of the workspace it was opened in, and a menu does not go over to the next one. */
    @Test
    fun aPickIsSavedInTheWorkspaceItWasMadeIn() {
        val scheduler = TestCoroutineScheduler()
        val fixture = Fixture(scheduler)
        val saved = mutableListOf<Pair<String, Int>>()
        fun settle() = repeat(5) {
            compose.waitForIdle()
            scheduler.advanceUntilIdle()
        }
        fixture.tasksApi.byKey = { slug, _, _ -> task(version = if (slug == "team") 3 else 8) }
        fixture.tasksApi.update = { slug, _, request ->
            saved += slug to request.version
            task(version = request.version + 1, priority = "HIGH")
        }
        fixture.workspaceApi.list = { listOf(workspace("team"), workspace("other")) }
        fixture.workspaceApi.projects = { listOf(project("WEB")) }
        compose.setContent {
            AppTheme { TaskCardRoute(TaskRoute("WEB", "WEB-1"), fixture.viewModel, true, {}, {}) }
        }
        runBlocking {
            fixture.workspaces.refresh()
            fixture.conversations.refresh("team")
        }
        settle()
        assertEquals("the card asks what its pickers offer", listOf("WEB"), fixture.tasksApi.columnCalls)

        fun row() = compose.onNode(hasText("Priority") and hasClickAction())
        fun switchTo(slug: String) {
            runBlocking { fixture.workspaces.switchTo(slug) }
            settle()
            assertEquals(slug, fixture.viewModel.ui.value.tasks.place?.slug)
        }

        row().performClick()
        val route = TaskRoute("WEB", "WEB-1")
        val actions = cardActions(fixture.viewModel, fixture.viewModel.ui.value.tasks.place, route)
        val seen = fixture.viewModel.ui.value.tasks.item(route)!!.base(TaskField.PRIORITY)
        switchTo("other")
        compose.onNodeWithText("High").assertDoesNotExist()
        // The finger was faster than the next frame.
        compose.runOnIdle { actions.save(TaskFieldValue.Priority("HIGH"), seen) }
        settle()
        assertEquals("the finger was on the former workspace's menu", emptyList<Any>(), saved)
        row().performClick()
        compose.onNodeWithText("High").assertExists()
        switchTo("team")
        compose.onNodeWithText("High").assertDoesNotExist()
        row().performClick()
        compose.onNodeWithText("High").performClick()
        settle()

        assertEquals(listOf("team" to 3), saved)
        compose.onNode(hasText("High") and hasClickAction()).assertExists()
        val asked = fixture.tasksApi.columnCalls.size
        fixture.viewModel.showCard(TaskRoute("WEB", "WEB-1"))
        settle()
        assertEquals("a column can be new since", asked + 1, fixture.tasksApi.columnCalls.size)
    }

    /** The typed text is not the screen's: the card can go and come back, also in a new activity (UL-1048). */
    @Test
    fun aTypedTitleOutlivesTheCardAndIsSavedFromIt() {
        val scheduler = TestCoroutineScheduler()
        val fixture = Fixture(scheduler)
        val shown = mutableStateOf(true)
        fun settle() = repeat(5) {
            compose.waitForIdle()
            scheduler.advanceUntilIdle()
        }
        var server = task(version = 3, title = "Old", description = "words")
        fixture.tasksApi.byKey = { _, _, _ -> server }
        fixture.tasksApi.update = { _, _, request -> task(version = 4, title = request.title!!, description = "words").also { server = it } }
        fixture.workspaceApi.list = { listOf(workspace("team")) }
        fixture.workspaceApi.projects = { listOf(project("WEB")) }
        compose.setContent {
            AppTheme { if (shown.value) TaskCardRoute(TaskRoute("WEB", "WEB-1"), fixture.viewModel, true, {}, {}) }
        }
        runBlocking {
            fixture.workspaces.refresh()
            fixture.conversations.refresh("team")
        }
        settle()

        compose.onNode(hasContentDescription("Edit title")).performClick()
        val long = "x".repeat(10_001)
        compose.onNode(hasSetTextAction()).performTextReplacement(long)
        settle()
        compose.onNodeWithText("There is no room to keep all of this text if the app closes.", useUnmergedTree = true).assertExists()
        compose.onNode(hasSetTextAction()).performTextReplacement("Mine")
        settle()
        compose.onNodeWithText("There is no room to keep all of this text if the app closes.", useUnmergedTree = true).assertDoesNotExist()
        compose.runOnIdle { shown.value = false }
        settle()
        compose.runOnIdle { shown.value = true }
        settle()
        compose.onNode(hasSetTextAction()).assertTextContains("Mine")
        compose.onNode(hasText("Save") and hasClickAction()).performClick()
        settle()
        assertEquals(listOf("Mine" to 3), fixture.tasksApi.updates.map { it.title to it.version })
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNode(hasContentDescription("Edit title")).assertExists()

        // An untouched editor goes with its card.
        compose.onNode(hasContentDescription("Edit title")).performClick()
        settle()
        compose.runOnIdle { shown.value = false }
        settle()
        compose.runOnIdle { shown.value = true }
        settle()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNode(hasContentDescription("Edit title")).performClick()
        settle()
        compose.onNode(hasText("Cancel") and hasClickAction()).performClick()
        settle()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        assertEquals(1, fixture.tasksApi.updates.size)
    }

    @Test
    fun openInChannelOpensTheSourceChannel() {
        val channelId = idOf("general").toString()
        var opened: String? = null
        compose.setContent {
            AppTheme {
                TaskCard(
                    route = TaskRoute("WEB", "WEB-1"),
                    item = TaskItem(task()),
                    now = OffsetDateTime.now(),
                    source = TaskSource(channelId, idOf("message").toString(), readable = true, deleted = false, authorName = "Me", preview = "words"),
                    failure = null,
                    showBack = true,
                    onBack = {},
                    onRetry = {},
                    onOpenChannel = { opened = it },
                )
            }
        }

        compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Open in channel"))
        compose.waitForIdle()
        compose.onNode(hasClickAction() and hasAnyDescendant(hasText("Open in channel")), useUnmergedTree = true).performClick()

        assertEquals(channelId, opened)
    }

    @Test
    fun aSourceInAChannelTheReaderCannotReadHasNoLink() {
        val sources = listOf(
            TaskSource(null, null, readable = false, deleted = false, authorName = null, preview = null),
            TaskSource(idOf("general").toString(), idOf("message").toString(), readable = false, deleted = false, authorName = null, preview = null),
        )
        val source = mutableStateOf(sources.first())
        compose.setContent {
            AppTheme {
                TaskCard(TaskRoute("WEB", "WEB-1"), TaskItem(task()), OffsetDateTime.now(), source.value, null, true, {}, {}, {})
            }
        }
        for (next in sources) {
            compose.runOnIdle { source.value = next }
            compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText("Source message"))
            compose.onNodeWithText("You can’t read the channel of this message.").assertExists()
            compose.onNodeWithText("Open in channel").assertDoesNotExist()
        }
    }

    @Test
    fun aFailedRefreshIsShownOnALoadedCard() {
        compose.setContent {
            AppTheme {
                TaskCard(
                    route = TaskRoute("WEB", "WEB-1"),
                    item = TaskItem(task()),
                    now = OffsetDateTime.now(),
                    source = null,
                    failure = TaskFailure.UNAVAILABLE,
                    showBack = true,
                    onBack = {},
                    onRetry = {},
                    onOpenChannel = {},
                )
            }
        }

        compose.onNodeWithText("Couldn’t refresh the task").assertIsDisplayed()
    }

    @Test
    fun aCardTurnsOverdueWhenItsDeadlinePasses() {
        val due = OffsetDateTime.parse("2026-01-02T10:00:00Z")
        val now = mutableStateOf(due.minusMinutes(1))
        compose.setContent {
            AppTheme {
                TaskCard(TaskRoute("WEB", "WEB-1"), TaskItem(task(dueAt = due)), now.value, null, null, true, {}, {}, {})
            }
        }
        compose.onNodeWithText("Overdue").assertDoesNotExist()
        compose.runOnIdle { now.value = due.plusSeconds(1) }
        compose.onNodeWithText("Overdue").assertExists()
    }

    /** TalkBack was somewhere in the card: it goes to the reason. A card that never opened takes no focus. */
    @Test
    fun aCardThatClosesSaysWhyAndTakesTheFocusThere() {
        shadowOf(ApplicationProvider.getApplicationContext<Application>().getSystemService(AccessibilityManager::class.java)).setTouchExplorationEnabled(true)
        val item = mutableStateOf<TaskItem?>(null)
        val failure = mutableStateOf<TaskFailure?>(TaskFailure.PROJECT_GONE)
        compose.setContent {
            AppTheme { TaskCard(TaskRoute("WEB", "WEB-1"), item.value, OffsetDateTime.now(), null, failure.value, true, {}, {}, {}) }
        }
        compose.onNodeWithText("Project not found").assertIsNotFocused()
        for ((loss, words) in listOf(TaskFailure.WORKSPACE_GONE to "Workspace not found", TaskFailure.FORBIDDEN to "You can’t see the tasks of this project")) {
            compose.runOnIdle { item.value = TaskItem(task()); failure.value = null }
            compose.waitForIdle()
            compose.runOnIdle { item.value = null; failure.value = loss }
            compose.onNodeWithText(words).assertIsFocused().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        }
    }
}
