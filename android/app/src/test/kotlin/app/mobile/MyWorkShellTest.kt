package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import app.mobile.chats.MentionListState
import app.mobile.chats.MyMention
import app.mobile.data.local.ConversationKind
import app.mobile.realtime.ConnectionState
import app.mobile.tasks.MyTask
import app.mobile.tasks.MyTasks
import app.mobile.tasks.TaskColumn
import app.mobile.tasks.TaskRoute
import app.mobile.tasks.WorkspaceTasks
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.feed.LocalOpenRequests
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.tasks.MyWorkActions
import app.mobile.ui.tasks.TasksListDetail
import app.mobile.ui.tasks.TasksUiState
import app.mobile.ui.theme.AppTheme
import java.time.OffsetDateTime
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The way into "My work" and out of it, through the real shell (UL-661). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
class MyWorkShellTest {
    @get:Rule
    val compose = createComposeRule()

    private var toOpen by mutableStateOf<TaskRoute?>(null)
    private var takes = true
    private val task = MyTask("1", "WEB-1", "WEB", "Website", "my task", "HIGH", null, TaskColumn("c", "To do", "TODO"))

    private fun mention(n: Int, isReply: Boolean) = MyMention("m$n", "message$n", "c1", "general", ConversationKind.CHANNEL, "Ada", "mention $n", false, 7L.takeUnless { isReply }, "root".takeIf { isReply }, 0)

    private val mentions = MentionListState("team", listOf(mention(1, isReply = false), mention(2, isReply = true)), false, false, false, false, false, false, false)

    @Composable
    private fun Shell() = AppTheme {
        MainScaffold(
            chats = ChatsUi(listOf(ChannelSection("direct", SectionTitle.Direct, listOf(ChannelRow("c1", "general", kind = ConversationKind.CHANNEL))))),
            profile = {},
            workspaceSlug = "team",
            conversation = { id, _ -> Text("feed of $id at ${LocalOpenRequests.current?.waiting?.seq}") },
            thread = { id, root, _, onClose -> Column { Text("thread $root of $id"); TextButton(onClose) { Text("close") } } },
            openedTask = toOpen,
            takeOpenedTask = { takes.also { toOpen = null } },
            tasks = { stack, info, shell ->
                TasksListDetail(
                    stack, TasksUiState(tasks = WorkspaceTasks(mine = MyTasks(items = listOf(task)))), OffsetDateTime.parse("2026-12-30T12:00:00Z"), ConnectionState.CONNECTED, info,
                    title = { Text("Team") }, onPickProject = {}, onRefresh = {}, onNewTask = {},
                    card = { route, _, onBack -> Column { Text("card of ${route.taskKey}"); TextButton(onBack) { Text("leave") } } },
                    section = shell.section, onSection = shell.onSection, mentions = mentions, myWork = MyWorkActions(onOpenMessage = shell.open),
                )
            },
        )
    }

    private fun tap(text: String) = compose.onNodeWithText(text).performClick().also { compose.waitForIdle() }

    private fun tapRow(text: String) = compose.onNode(hasContentDescription(text, substring = true)).performClick().also { compose.waitForIdle() }

    @Test
    fun `my work is the first section`() {
        compose.setContent { Shell() }
        tap("Tasks")
        compose.onNodeWithText("My work").assertIsSelected()
    }

    @Test
    fun `the section survives a new activity`() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Shell() }
        tap("Tasks")
        tap("Projects")
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText("Projects").assertIsSelected()
    }

    /** The user asked for something else since (UL-671). */
    @Test
    fun `a task that is not wanted any more leads nowhere`() {
        compose.setContent { Shell() }
        takes = false
        toOpen = TaskRoute("WEB", "WEB-1")
        compose.waitForIdle()
        compose.onNodeWithText("card of WEB-1").assertDoesNotExist()
        compose.onNodeWithText("My work").assertDoesNotExist()
        takes = true
        toOpen = TaskRoute("WEB", "WEB-1")
        compose.waitForIdle()
        compose.onNodeWithText("card of WEB-1").assertIsDisplayed()
    }

    @Test
    fun `a task opens and back leads to my work`() {
        compose.setContent { Shell() }
        tap("Tasks")
        tapRow("WEB-1, my task")
        compose.onNodeWithText("card of WEB-1").assertIsDisplayed()
        tap("leave")
        compose.onNodeWithText("My work").assertIsSelected()
    }

    @Test
    fun `a task from elsewhere lies on its project`() {
        compose.setContent { Shell() }
        toOpen = TaskRoute("WEB", "WEB-9")
        compose.waitForIdle()
        compose.onNodeWithText("card of WEB-9").assertIsDisplayed()
        tap("leave")
        compose.onNodeWithText("Projects").assertIsSelected()
    }

    @Test
    fun `a mention opens its message`() {
        compose.setContent { Shell() }
        tap("Tasks")
        tapRow("mention 1")
        compose.onNodeWithText("feed of c1 at 7").assertIsDisplayed()
        // The tab is as it was left.
        tap("Tasks")
        compose.onNodeWithText("My work").assertIsSelected()
    }

    @Test
    fun `a mention in a thread opens the thread`() {
        compose.setContent { Shell() }
        tap("Tasks")
        tapRow("mention 2")
        compose.onNodeWithText("thread root of c1").assertIsDisplayed()
        tap("close")
        compose.onNodeWithText("feed of c1 at null").assertIsDisplayed()
    }
}
