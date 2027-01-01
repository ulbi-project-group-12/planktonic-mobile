package app.mobile

import android.app.Application
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.navigation3.runtime.rememberNavBackStack
import app.mobile.chats.MentionListState
import app.mobile.chats.MyMention
import app.mobile.data.local.ConversationKind
import app.mobile.realtime.ConnectionState
import app.mobile.tasks.MyTask
import app.mobile.tasks.MyTasks
import app.mobile.tasks.TaskColumn
import app.mobile.tasks.TaskFailure
import app.mobile.tasks.WorkspaceTasks
import app.mobile.ui.feed.OpenRequest
import app.mobile.ui.tasks.MyWorkActions
import app.mobile.ui.tasks.TaskKey
import app.mobile.ui.tasks.TaskListKey
import app.mobile.ui.tasks.TasksListDetail
import app.mobile.ui.tasks.TasksSection
import app.mobile.ui.tasks.TasksUiState
import app.mobile.ui.theme.AppTheme
import com.github.takahirom.roborazzi.captureRoboImage
import java.time.OffsetDateTime
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** "My work" as it is drawn and read aloud (UL-661). `-Proborazzi.test.record=true` puts its images into app/screenshots. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
class MyWorkScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val now = OffsetDateTime.parse("2026-12-30T12:00:00Z")

    private fun mine(project: String, name: String, number: Int, title: String, category: String = "TODO", priority: String = "MEDIUM", due: String? = null) =
        MyTask("$project-$number", "$project-$number", project, name, title, priority, due?.let(OffsetDateTime::parse), TaskColumn(category, if (category == "TODO") "To do" else "In progress", category))

    private val rows = listOf(
        mine("WEB", "Website", 12, "Fix the colours of the dark theme in the list of channels", "IN_PROGRESS", "HIGH", "2026-12-28T12:00:00Z"),
        mine("WEB", "Website", 7, "Write the release notes", due = "2027-01-04T12:00:00Z"),
        mine("CORE", "Core services", 3, "Look at the slow query", priority = "URGENT"),
    )

    private fun mention(n: Int, name: String?, kind: ConversationKind, text: String, isOfAll: Boolean = false, isReply: Boolean = false) =
        MyMention("m$n", "message$n", "channel$n", name, kind, "Ada Lovelace", text, isOfAll, n.toLong().takeUnless { isReply }, "root$n".takeIf { isReply }, 1_798_600_000_000 + n)

    private val mentions = listOf(
        mention(1, "general", ConversationKind.CHANNEL, "@Me could you look at the build, please?"),
        mention(2, "general", ConversationKind.CHANNEL, "@here we release at four", isOfAll = true),
        mention(3, null, ConversationKind.DIRECT, "@Me this one is only for you", isReply = true),
    )

    private fun full(mentions: List<MyMention>? = this.mentions) = MentionListState("team", mentions, loading = false, failed = false, hasOlder = true, loadingOlder = false, olderFailed = false, hidesClosed = false, isClosed = false)

    private var tasks by mutableStateOf(WorkspaceTasks(mine = MyTasks(items = rows)))
    private var list by mutableStateOf<MentionListState?>(full())
    private val pressed = mutableListOf<String>()
    private val opened = mutableListOf<OpenRequest>()

    private fun screen(openTask: String? = null) = compose.setContent {
        AppTheme {
            Surface {
                val stack = if (openTask == null) rememberNavBackStack(TaskListKey) else rememberNavBackStack(TaskListKey, TaskKey(openTask.substringBefore('-'), openTask))
                TasksListDetail(
                    stack, TasksUiState(tasks = tasks), now, ConnectionState.CONNECTED, currentWindowAdaptiveInfo(),
                    title = { Text("Team") }, onPickProject = {}, onRefresh = {}, onNewTask = {},
                    card = { route, _, _ -> Text("card of ${route.taskKey}") },
                    section = TasksSection.MY_WORK, onSection = {}, mentions = list,
                    myWork = MyWorkActions(
                        onRefresh = { pressed += "all" }, onRetryTasks = { pressed += "tasks" }, onRetryMentions = { pressed += "mentions" }, onOlder = { pressed += "older" },
                        onOpenMessage = { opened += it }, conversationName = { "Grace".takeIf { _ -> it == "channel3" } },
                    ),
                )
            }
        }
    }

    private fun scrollTo(text: String) = compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text) or hasContentDescription(text, substring = true))

    private fun image(name: String) = compose.onRoot().captureRoboImage("screenshots/my-work-$name.png")

    @Test
    fun `rows are read as one`() {
        screen()
        image("phone")
        compose.onNode(hasContentDescription("WEB-12, Fix the colours of the dark theme in the list of channels", substring = true) and hasContentDescription("overdue", substring = true)).assertIsDisplayed()
        for (title in listOf("Website", "Core services")) compose.onNodeWithText(title).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        scrollTo("this one is only for you")
        compose.onNode(hasContentDescription("Grace. Ada Lovelace", substring = true) and hasContentDescription("In a thread", substring = true)).assertIsDisplayed()
        compose.onNode(hasContentDescription("Mentioned everyone in the channel", substring = true)).assertExists()
    }

    @Test
    fun `a tap opens the message with its thread`() {
        screen()
        scrollTo("could you look at the build")
        compose.onNode(hasContentDescription("could you look at the build", substring = true)).performClick()
        scrollTo("this one is only for you")
        compose.onNode(hasContentDescription("this one is only for you", substring = true)).performClick()
        assertEquals(listOf(OpenRequest("channel1", 1), OpenRequest("channel3", null, "root3")), opened)
        scrollTo("Show older mentions")
        compose.onNodeWithText("Show older mentions").performClick()
        assertEquals(listOf("older"), pressed)
    }

    @Test
    fun `a failed half does not hide the other`() {
        tasks = WorkspaceTasks(mine = MyTasks(failure = TaskFailure.UNAVAILABLE))
        screen()
        image("tasks-failed")
        compose.onNodeWithText("Couldn’t load your tasks.").assertIsDisplayed().assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.Heading))
        compose.onNodeWithText("Tasks").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        compose.onNode(hasContentDescription("could you look at the build", substring = true)).assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("tasks"), pressed)

        tasks = WorkspaceTasks(mine = MyTasks(items = rows))
        list = full(null).copy(failed = true, hasOlder = false)
        compose.waitForIdle()
        compose.onNode(hasContentDescription("WEB-12", substring = true)).assertIsDisplayed()
        scrollTo("Couldn’t load your mentions.")
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("tasks", "mentions"), pressed)
    }

    @Test
    fun `a failed refresh keeps the rows and says so`() {
        tasks = WorkspaceTasks(mine = MyTasks(items = rows, failure = TaskFailure.OFFLINE, loading = true))
        list = full().copy(failed = true)
        screen()
        compose.onNodeWithText("Couldn’t refresh your tasks").assertIsDisplayed()
        compose.onAllNodesWithText("Try again")[0].assertIsNotEnabled()
        compose.onNode(hasContentDescription("WEB-12", substring = true)).assertIsDisplayed()
        scrollTo("Couldn’t refresh your mentions")
        scrollTo("could you look at the build")
    }

    @Test
    fun `a failed refresh moves nothing`() {
        screen()
        fun tops() = listOf("WEB-12", "CORE-3", "could you look at the build").map { compose.onNode(hasContentDescription(it, substring = true)).fetchSemanticsNode().positionInRoot }
        val before = tops()
        compose.onNodeWithText("Couldn’t refresh your tasks").assertDoesNotExist()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        tasks = WorkspaceTasks(mine = MyTasks(items = rows, failure = TaskFailure.OFFLINE))
        list = full().copy(failed = true)
        compose.waitForIdle()
        image("refresh-failed")
        compose.onNodeWithText("Couldn’t refresh your tasks").assertIsDisplayed()
        compose.onNodeWithText("Couldn’t refresh your mentions").assertIsDisplayed()
        // Each stands for the title of its half, which TalkBack steps through by headings (UL-1110).
        for (title in listOf("Couldn’t refresh your tasks", "Couldn’t refresh your mentions")) compose.onNodeWithText(title).assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        assertEquals(before, tops())
        compose.onAllNodesWithText("Try again")[0].performClick()
        assertEquals(listOf("tasks"), pressed)
    }

    @Test
    @Config(fontScale = 2f)
    fun `a failed refresh moves nothing with large text`() {
        screen()
        val before = compose.onNode(hasContentDescription("WEB-12", substring = true)).fetchSemanticsNode().positionInRoot
        tasks = WorkspaceTasks(mine = MyTasks(items = rows, failure = TaskFailure.OFFLINE))
        compose.waitForIdle()
        image("refresh-failed-200")
        assertEquals(before, compose.onNode(hasContentDescription("WEB-12", substring = true)).fetchSemanticsNode().positionInRoot)
    }

    @Test
    fun `an empty half says why`() {
        tasks = WorkspaceTasks(mine = MyTasks(items = emptyList()))
        list = full(emptyList()).copy(hasOlder = false)
        screen()
        image("empty")
        compose.onNodeWithText("No open tasks assigned to you in this workspace yet.").assertIsDisplayed()
        compose.onNodeWithText("Nobody has mentioned you in this workspace yet.").assertIsDisplayed()
        list = list!!.copy(hidesClosed = true)
        compose.onNodeWithText("The messages that mention you are in channels that are not available to you.").assertIsDisplayed()
        list = list!!.copy(loading = true)
        tasks = WorkspaceTasks()
        compose.onNodeWithText("Loading your tasks").assertIsDisplayed()
        compose.onNodeWithText("Loading your mentions").assertIsDisplayed()
    }

    /** Whatever the state still held, the screen would not name it. */
    @Test
    fun `a refused workspace names nothing`() {
        tasks = WorkspaceTasks(mine = MyTasks(items = rows), isRefused = true)
        screen()
        image("refused")
        compose.onNode(hasContentDescription("WEB-12", substring = true)).assertDoesNotExist()
        compose.onNode(hasContentDescription("could you look", substring = true)).assertDoesNotExist()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("all"), pressed)
    }

    @Test
    @Config(qualifiers = "w1000dp-h800dp")
    fun `a tablet shows the task beside the list`() {
        screen("WEB-7")
        image("tablet")
        compose.onNodeWithText("card of WEB-7").assertIsDisplayed()
        compose.onNode(hasContentDescription("WEB-7", substring = true)).assertIsSelected()
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-night", fontScale = 2f)
    fun `large text in the dark theme`() {
        screen()
        image("dark-200")
        scrollTo("this one is only for you")
        image("dark-200-mentions")
    }

    @Test
    @Config(qualifiers = "ru-w411dp-h891dp")
    fun `in Russian`() {
        list = full().copy(failed = true)
        screen()
        image("ru")
        compose.onNodeWithText("Моя работа").assertIsDisplayed()
    }
}
