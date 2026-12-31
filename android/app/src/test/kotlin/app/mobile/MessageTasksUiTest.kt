package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import app.mobile.data.local.MessageStatus
import app.mobile.data.local.MessageTask
import app.mobile.tasks.NewTaskFailure
import app.mobile.tasks.NewTaskState
import app.mobile.tasks.Project
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.TaskSourceState
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.tasks.MadeTaskNotice
import app.mobile.ui.tasks.MessageTasks
import app.mobile.ui.tasks.NewTaskSheet
import app.mobile.ui.theme.AppTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The plaques, the menu's "Create task", the sheet and the word that the task is there (UL-643). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
class MessageTasksUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val item = FeedItem(
        authorId = "ada", clientMsgId = "k", authorName = "Ada", body = "hello", deleted = false, deletedByModerator = false,
        createdAt = 0, edited = false, status = MessageStatus.SENT, own = false, seq = 1, id = "m",
        tasks = listOf(MessageTask("WEB-12", "WEB", "Fix the login", "IN_PROGRESS")),
    )
    private var ui by mutableStateOf(FeedUi(listOf(item)))
    private val done = mutableListOf<String>()
    private val actions = MessageActions(onMakeTask = { done += "make ${it.id}" }, onOpenTask = { done += "open ${it.key}" })

    private fun feed(fontScale: Float = 1f, actions: MessageActions = this.actions) {
        compose.setContent {
            AppTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                    ChannelFeed(ui, onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {}, actions = actions)
                }
            }
        }
        compose.waitForIdle()
    }

    private fun customActions(): List<String> {
        fun all(node: SemanticsNode): List<String> = node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label } + node.children.flatMap(::all)
        return all(compose.onRoot().fetchSemanticsNode())
    }

    @Test
    fun aPlaqueSaysTheTaskAndOpensIt() {
        feed()
        compose.onNodeWithContentDescription("Task WEB-12, Fix the login, In progress").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(listOf("open WEB-12"), done)
    }

    @Test
    fun theMenuMakesATask() {
        ui = FeedUi(listOf(item.copy(tasks = emptyList())))
        feed()
        compose.onNodeWithText("hello").performTouchInput { longClick() }
        compose.onNodeWithText("Create task").performClick()
        assertEquals(listOf("make m"), done)
        assertTrue("Create task" in customActions())
    }

    @Test
    fun noTaskIsMadeFromADeletedOrUnsentMessageInAnArchivedChannelOrInAThread() {
        feed()
        for (state in listOf(
            FeedUi(listOf(item.copy(deleted = true, body = "", tasks = emptyList()))),
            FeedUi(listOf(item.copy(status = MessageStatus.PENDING, seq = null, id = null))),
            FeedUi(listOf(item.copy(archived = true)), archived = true),
        )) {
            ui = state
            compose.waitForIdle()
            assertTrue("$state", "Create task" !in customActions())
        }
        ui = FeedUi(listOf(item))
        compose.waitForIdle()
        assertTrue("Create task" in customActions())
    }

    @Test
    fun aFeedWithoutTasksOffersNone() {
        feed(actions = MessageActions())
        assertTrue("Create task" !in customActions())
    }

    /** However long the key and the status are. */
    @Test
    fun theTitleHasRoomAtTheLargestFont() {
        val key = "LONGPROJECT-123456"
        val tasks = listOf(MessageTask(key, "LONGPROJECT", "A title that is long enough for a second line", "A_VERY_LONG_STATUS_OF_A_COLUMN"))
        val scale = mutableStateOf(1f)
        compose.setContent {
            AppTheme {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, scale.value)) {
                    Box(Modifier.width(260.dp)) { MessageTasks(tasks) {} }
                }
            }
        }
        for (one in listOf(1f, 1.3f, 1.31f, 2f)) {
            scale.value = one
            compose.waitForIdle()
            val title = compose.onNodeWithText("A title that is long enough for a second line", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            assertTrue("$one: ${title.width}", title.width >= if (one > 1.3f) 200 else 40)
            assertTrue("$one: ${title.right}", title.right <= 260)
        }
    }

    @Test
    fun aPlaqueIsLargeEnoughForAFinger() {
        feed()
        val touch = compose.onNodeWithContentDescription("Task WEB-12, Fix the login, In progress").fetchSemanticsNode().touchBoundsInRoot
        assertTrue("${touch.height}", touch.height >= 48)
    }

    @Test
    @Config(qualifiers = "ru-w360dp-h740dp-mdpi")
    fun thePlaqueIsReadInRussian() {
        feed()
        compose.onNodeWithContentDescription("Задача WEB-12, Fix the login, В работе").assertIsDisplayed()
    }

    private var sheet by mutableStateOf(NewTaskState(title = "typed", details = "words", projectKey = "WEB", source = TaskSourceState.HERE))
    private var projects by mutableStateOf(listOf(Project("CORE", "Core", true), Project("WEB", "Web", true)))

    private fun sheet() {
        compose.setContent { AppTheme { NewTaskSheet(sheet, {}, {}, { done += "submit" }, {}, projects, { done += "project $it" }) } }
        compose.waitForIdle()
    }

    @Test
    fun theSheetOffersTheProjects() {
        sheet()
        compose.onNodeWithText("Task from message").assertIsDisplayed()
        compose.onNodeWithText("WEB — Web").performClick()
        compose.onNodeWithText("CORE — Core").performClick()
        assertEquals(listOf("project CORE"), done)
        projects = emptyList()
        compose.onNodeWithText("There is no project in this workspace where you can create tasks.").assertIsDisplayed()
    }

    /** Of a workspace that is refused not even the picked project is named (UL-1095), and what was typed stays. */
    @Test
    fun aRefusedWorkspaceNamesNoProjectOnTheSheet() {
        compose.setContent { AppTheme { NewTaskSheet(sheet, {}, {}, {}, {}, projects = null, projectsRefused = true, onReadProjects = { done += "read" }) } }
        compose.waitForIdle()
        compose.onNodeWithText("Workspace not found").assertIsDisplayed()
        compose.onNodeWithText("WEB", substring = true).assertDoesNotExist()
        compose.onNodeWithText("typed").assertExists()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("read"), done)
        // Said once, also after a press.
        sheet = sheet.copy(failure = NewTaskFailure.WORKSPACE_GONE)
        compose.waitForIdle()
        compose.onNodeWithText("Workspace not found").assertExists()
    }

    @Test
    fun projectsThatCouldNotBeReadAreAskedForAgain() {
        compose.setContent { AppTheme { NewTaskSheet(sheet, {}, {}, {}, {}, projects = null, projectsFailed = true, onReadProjects = { done += "read" }) } }
        compose.waitForIdle()
        compose.onNodeWithText("There is no project in this workspace where you can create tasks.").assertDoesNotExist()
        compose.onNodeWithText("Couldn’t load the projects").assertIsDisplayed()
        compose.onNodeWithText("WEB").assertExists()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("read"), done)
    }

    @Test
    fun nothingChangesWhileTheTaskIsMade() {
        sheet = sheet.copy(submitting = true)
        sheet()
        for (text in listOf("WEB — Web", "typed", "words")) compose.onNodeWithText(text).assertIsNotEnabled()
        sheet = sheet.copy(submitting = false)
        for (text in listOf("WEB — Web", "typed", "words")) compose.onNodeWithText(text).assertIsEnabled()
    }

    @Test
    fun aMessageThatIsGoneTakesTheButtonAndALostChannelTheTextsToo() {
        sheet = sheet.copy(source = TaskSourceState.GONE, failure = NewTaskFailure.SOURCE_GONE)
        sheet()
        // Said once.
        compose.onNodeWithText("This message is not available.").assertIsDisplayed()
        compose.onNodeWithText("typed").assertExists()
        compose.onNodeWithText("Create task").assertIsNotEnabled()
        sheet = sheet.copy(source = TaskSourceState.ARCHIVED)
        compose.onNodeWithText("This channel is archived: no tasks are created from its messages.").assertExists()
        compose.onNodeWithText("This message is not available.").assertDoesNotExist()
        compose.onNodeWithText("typed").assertExists()
        compose.onNodeWithText("Create task").assertIsNotEnabled()
        sheet = sheet.copy(source = TaskSourceState.LOST)
        compose.waitForIdle()
        for (text in listOf("typed", "words", "Create task")) compose.onNodeWithText(text).assertDoesNotExist()
        // Nobody has said yet: neither the text, nor that it is lost.
        sheet = sheet.copy(source = TaskSourceState.UNKNOWN, failure = null)
        compose.waitForIdle()
        for (text in listOf("typed", "words", "Create task", "This message is not available.")) compose.onNodeWithText(text).assertDoesNotExist()
        compose.onNodeWithContentDescription("Loading the task").assertExists()
    }

    @Test
    fun theWordOfTheTaskOpensItAndGoesByItself() {
        var route by mutableStateOf<TaskRoute?>(TaskRoute("WEB", "WEB-12"))
        var shown = 0
        compose.mainClock.autoAdvance = false
        compose.setContent { AppTheme { route?.let { MadeTaskNotice(it, onOpen = { done += "open" }, onClose = { route = null }, onShown = { shown++ }) } } }
        compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("Task WEB-12 created").assertIsDisplayed()
        assertEquals(1, shown)
        compose.onNodeWithText("Open").performClick()
        assertEquals(listOf("open"), done)
        compose.mainClock.advanceTimeBy(7_000)
        compose.onNodeWithText("Task WEB-12 created").assertExists()
        compose.mainClock.advanceTimeBy(1_500)
        compose.onNodeWithText("Task WEB-12 created").assertDoesNotExist()
    }
}
