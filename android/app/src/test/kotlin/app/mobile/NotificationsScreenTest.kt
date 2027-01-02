package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.adaptive.Posture
import androidx.compose.material3.adaptive.WindowAdaptiveInfo
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertWidthIsAtLeast
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.dp
import app.mobile.chats.ChannelOpening
import app.mobile.data.local.ConversationKind
import app.mobile.notifications.NotificationListState
import app.mobile.notifications.NotificationRow
import app.mobile.notifications.NotificationTarget
import app.mobile.notifications.NotificationText
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.feed.LocalOpenRequests
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.notifications.NotificationOpening
import app.mobile.ui.notifications.NotificationsActions
import app.mobile.ui.notifications.NotificationsScreen
import app.mobile.ui.theme.AppTheme
import androidx.window.core.layout.WindowSizeClass
import com.github.takahirom.roborazzi.captureRoboImage
import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The notification centre as it is drawn and read aloud, and the way into it through the real shell (UL-671). `-Proborazzi.test.record=true` puts its images into app/screenshots. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
class NotificationsScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private fun row(n: Int, text: NotificationText, leads: Boolean = true, isUnread: Boolean = false) =
        NotificationRow("$n", 1_798_600_000_000 - n * 3_600_000L, isUnread, text, NotificationTarget.Message("team", "c1", "message$n", isThread = false).takeIf { leads })

    private val rows = listOf(
        row(1, NotificationText.MentionInChannel("Ada Lovelace", "general"), isUnread = true),
        row(2, NotificationText.RepliesInChannel(1, "design"), isUnread = true),
        row(3, NotificationText.TaskAssigned(null, "WEB-12", "Fix the colours of the dark theme in the list of channels")),
        row(4, NotificationText.TaskDue("CORE-3", "Look at the slow query", Instant.parse("2027-01-04T12:00:00Z"))),
        row(5, NotificationText.MentionHidden, leads = false),
        row(6, NotificationText.Standup("WEB", LocalDate.of(2026, 12, 30)), leads = false),
        row(7, NotificationText.Other, leads = false),
    )
    private var state by mutableStateOf(NotificationListState(rows, hasOlder = true))
    private var opening by mutableStateOf<NotificationOpening?>(null)
    private val pressed = mutableListOf<String>()
    private val actions = NotificationsActions({ pressed += "back" }, { pressed += "reload" }, { pressed += "older" }, { pressed += "open ${it.id}" }, { pressed += "read ${it.id}" }, { pressed += "read all" }, { pressed += "retry read" })

    private fun screen() = compose.setContent { AppTheme { Surface { NotificationsScreen(state, opening, actions) } } }

    private fun scrollTo(text: String) = compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text) or hasContentDescription(text, substring = true))

    private fun node(text: String) = compose.onNode(hasContentDescription(text, substring = true))

    private fun image(name: String) = compose.onRoot().captureRoboImage("screenshots/notifications-$name.png")

    @Test
    fun `a row is read as one and has one action`() {
        screen()
        image("phone")
        compose.onNodeWithText("Notifications").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading))
        node("Unread. Ada Lovelace mentioned you in #general. ").assertIsDisplayed().assert(hasClickAction())
        node("Unread. 1 new reply in a thread in #design").assertIsDisplayed()
        node("Someone assigned you WEB-12: Fix the colours").performClick()
        assertEquals(listOf("open 3"), pressed)
        assertFalse("Unread" in node("Someone assigned you").fetchSemanticsNode().config[SemanticsProperties.ContentDescription].single())
        for (text in listOf("Someone mentioned you in a channel you can no longer see", "Time to fill in the standup: WEB", "New notification")) {
            scrollTo(text)
            node(text).assert(SemanticsMatcher.keyNotDefined(SemanticsActions.OnClick))
        }
        // The texts under a row are in its one node.
        compose.onAllNodesWithText("Ada Lovelace", substring = true).assertCountEquals(0)
        scrollTo("Show older")
        compose.onNodeWithText("Show older").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(listOf("open 3", "older", "back"), pressed)
    }

    @Test
    fun `a row that is being opened says so, and a failure offers another try`() {
        opening = NotificationOpening("1")
        screen()
        image("opening")
        node("Ada Lovelace mentioned you").assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Opening"))
        opening = NotificationOpening("1", hasFailed = true)
        compose.onNodeWithText("Couldn’t open the notification.").assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        node("Ada Lovelace mentioned you").assert(SemanticsMatcher.keyNotDefined(SemanticsProperties.StateDescription))
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("open 1"), pressed)
        // It leads nowhere by now.
        state = state.copy(rows = rows.map { if (it.id == "1") it.hidden else it })
        compose.onNodeWithText("Couldn’t open the notification.").assertDoesNotExist()
    }

    @Test
    fun `loading, empty and failed`() {
        state = NotificationListState(loading = true)
        screen()
        compose.onNodeWithText("Loading notifications").assertIsDisplayed()
        state = NotificationListState(emptyList())
        compose.onNodeWithText("No notifications yet. Mentions and replies in your threads show up here.").assertIsDisplayed()
        state = NotificationListState(failed = true)
        compose.onNodeWithText("Loading notifications").assertDoesNotExist()
        compose.onNodeWithText("Couldn’t load notifications.").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        state = NotificationListState(rows, failed = true, loading = true)
        compose.onNodeWithText("Try again").assertIsNotEnabled()
        node("Ada Lovelace mentioned you").assertIsDisplayed()
        state = NotificationListState(rows, hasOlder = true, olderFailed = true)
        scrollTo("Couldn’t load older notifications.")
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("reload", "older"), pressed)
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-night", fontScale = 2f)
    fun `large text in the dark theme`() {
        state = state.copy(failed = true)
        screen()
        image("dark-200")
        scrollTo("Show older")
        image("dark-200-end")
        compose.onNodeWithText("Show older").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "ru-w411dp-h891dp")
    fun `all forms in Russian`() {
        val forms = listOf(1 to "1 новый ответ", 2 to "2 новых ответа", 5 to "5 новых ответов", 11 to "11 новых ответов", 21 to "21 новый ответ", 22 to "22 новых ответа")
        state = NotificationListState(rows + forms.map { (count, _) -> row(100 + count, NotificationText.RepliesInDirect(count)) })
        screen()
        image("ru")
        node("Непрочитано. Ada Lovelace: упоминание в #general").assertIsDisplayed()
        for ((_, text) in forms) {
            scrollTo("$text в ветке в личных сообщениях")
            node("$text в ветке в личных сообщениях").assertExists()
        }
    }

    // New rows, and what failed.

    private fun numbered(numbers: IntProgression) = NotificationListState(numbers.map { row(100 - it, NotificationText.MentionInChannel("Ada", "channel-$it.")) }, hasOlder = true)

    private fun scrolled(offset: Int) = compose.onNode(hasScrollToNodeAction()).performScrollToIndex(offset).also { compose.waitForIdle() }

    private fun top(n: Int) = node("channel-$n.").fetchSemanticsNode().positionInRoot.y

    private fun show(next: NotificationListState) {
        state = next
        compose.waitForIdle()
    }

    @Test
    fun `new rows are seen at once by whoever is at the top`() {
        state = numbered(30 downTo 1)
        screen()
        show(state.copy(loading = true))
        show(numbered(33 downTo 4))
        node("channel-33.").assertIsDisplayed()
        compose.onNodeWithText("New notifications").assertDoesNotExist()
    }

    @Test
    fun `further down nothing moves, and the way to what is new is shown`() {
        state = numbered(40 downTo 1)
        screen()
        scrolled(10)
        val before = top(28)
        show(numbered(43 downTo 4))
        assertEquals(before, top(28))
        image("newer")
        compose.onNodeWithText("New notifications").assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).performClick()
        node("channel-43.").assertIsDisplayed()
        compose.onNodeWithText("New notifications").assertDoesNotExist()
        // The same rows again are no news.
        scrolled(10)
        show(numbered(43 downTo 4).copy(loading = true))
        compose.onNodeWithText("New notifications").assertDoesNotExist()
    }

    @Test
    fun `whoever scrolls to the top needs no way there`() {
        state = numbered(40 downTo 1)
        screen()
        scrolled(10)
        show(numbered(43 downTo 4))
        scrolled(0)
        scrolled(10)
        compose.onNodeWithText("New notifications").assertDoesNotExist()
    }

    /** After a connect that brought no answer in time. Not for a single frame, or TalkBack says it. */
    @Test
    fun `a list that went is no news`() {
        state = numbered(40 downTo 1)
        screen()
        scrolled(10)
        compose.mainClock.autoAdvance = false
        state = NotificationListState(loading = true)
        repeat(4) {
            compose.mainClock.advanceTimeByFrame()
            compose.onNodeWithText("New notifications").assertDoesNotExist()
        }
        compose.mainClock.autoAdvance = true
        show(numbered(43 downTo 4))
        node("channel-43.").assertIsDisplayed()
        compose.onNodeWithText("New notifications").assertDoesNotExist()
    }

    @Test
    fun `a failure is seen wherever the reader is, and moves no row`() {
        state = numbered(40 downTo 1)
        screen()
        val first = top(40)
        show(state.copy(failed = true))
        compose.onNodeWithText("Couldn’t load notifications.").assertIsDisplayed()
        assertEquals(first, top(40))
        scrolled(10)
        val before = top(28)
        opening = NotificationOpening("72", hasFailed = true)
        compose.waitForIdle()
        image("failures")
        compose.onNodeWithText("Couldn’t load notifications.").assertIsDisplayed()
        compose.onNodeWithText("Couldn’t open the notification.").assertIsDisplayed()
        assertEquals(before, top(28))
    }

    @Test
    fun `a failure covers nothing for good`() {
        state = numbered(40 downTo 1).copy(failed = true)
        opening = NotificationOpening("72", hasFailed = true)
        screen()
        scrollTo("Show older")
        compose.onNode(hasScrollToNodeAction()).performTouchInput { swipeUp() }
        compose.waitForIdle()
        val end = compose.onNodeWithText("Show older").fetchSemanticsNode().boundsInRoot.bottom
        // Of all that stands there, the texts and the higher buttons beside them.
        val problems = listOf("Couldn’t open the notification.", "Couldn’t load notifications.").map(compose::onNodeWithText) + List(2) { compose.onAllNodesWithText("Try again")[it] }
        val top = problems.minOf { it.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top }
        assertTrue("$end is under $top", end <= top)
    }

    // The shell.

    private var toOpen by mutableStateOf<ChannelOpening?>(null)
    private val places = mutableListOf<Boolean>()

    private var unread by mutableStateOf<Int?>(null)

    private var window by mutableStateOf<WindowAdaptiveInfo?>(null)

    private val again by lazy { StateRestorationTester(compose) }

    private fun shell() = again.setContent {
        AppTheme {
            MainScaffold(
                chats = ChatsUi(listOf(ChannelSection("direct", SectionTitle.Direct, listOf(ChannelRow("c1", "general", kind = ConversationKind.CHANNEL))))),
                profile = {},
                adaptiveInfo = window ?: currentWindowAdaptiveInfo(),
                openedChannel = toOpen,
                takeOpened = { opening -> true.also { opening.end(true); toOpen = null } },
                onPlace = { _, isWish -> places += isWish },
                conversation = { id, _ -> Text("feed of $id at ${LocalOpenRequests.current?.waiting?.seq}") },
                thread = { id, root, _, onClose -> Column { Text("thread $root of $id"); TextButton(onClose) { Text("close") } } },
                unreadNotifications = unread,
                notifications = { onBack -> NotificationsScreen(state, opening, actions.copy(onBack = onBack)) },
            )
        }
    }

    private fun tapBell() = compose.onNodeWithContentDescription("Notifications").performClick().also { compose.waitForIdle() }

    /** The button merges its label into itself, so only the unmerged tree finds it by the text. */
    private fun newMessage() = compose.onNodeWithText("New message", useUnmergedTree = true)

    private fun opens(seq: Long? = null, root: String? = null) {
        toOpen = ChannelOpening("c1", 1, "team", 1, yields = true, seq = seq, threadRootId = root)
        compose.waitForIdle()
    }

    @Test
    fun `the bell leads to the list, a row to its message, and back leads the same way`() {
        shell()
        newMessage().assertExists()
        tapBell()
        node("Ada Lovelace mentioned you").assertIsDisplayed()
        // The "New message" button is not over the list on a phone.
        newMessage().assertDoesNotExist()
        assertEquals("the way into it is a wish", true, places.last())
        opens(seq = 7)
        compose.onNodeWithText("feed of c1 at 7").assertIsDisplayed()
        assertEquals("the opening is none of its own", false, places.last())
        compose.onNodeWithContentDescription("Back").performClick()
        node("Ada Lovelace mentioned you").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText("general").assertIsDisplayed()
    }

    @Test
    fun `coming back leads to the same place, and new rows are told`() {
        state = numbered(40 downTo 1)
        shell()
        tapBell()
        scrolled(10)
        opens(seq = 7)
        node("channel-30.").assertDoesNotExist()
        state = numbered(41 downTo 2)
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        node("channel-41.").assertDoesNotExist()
        node("channel-31.").assertIsDisplayed()
        compose.onNodeWithText("New notifications").assertIsDisplayed().performClick()
        node("channel-41.").assertIsDisplayed()
        compose.onNodeWithText("New notifications").assertDoesNotExist()
    }

    @Test
    fun `replies open the thread over its conversation`() {
        shell()
        tapBell()
        opens(root = "root")
        compose.onNodeWithText("thread root of c1").assertIsDisplayed()
        compose.onNodeWithText("close").performClick()
        compose.onNodeWithText("feed of c1 at null").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1000dp-h800dp")
    fun `on a tablet the list stands beside the conversation`() {
        shell()
        compose.onNodeWithText("general").performClick()
        compose.waitForIdle()
        tapBell()
        compose.onNodeWithText("feed of c1 at null").assertIsDisplayed()
        node("Ada Lovelace mentioned you").assertIsDisplayed()
        opens(seq = 7)
        image("tablet")
        compose.onNodeWithText("feed of c1 at 7").assertIsDisplayed()
        node("Ada Lovelace mentioned you").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        node("Ada Lovelace mentioned you").assertDoesNotExist()
        compose.onNodeWithContentDescription("Notifications").assertIsDisplayed()
        compose.onNodeWithText("feed of c1 at 7").assertIsDisplayed()
    }

    /** A phone on its side: two panes, and the button floats above a bottom bar, where the end of the list is. */
    @Test
    @Config(qualifiers = "w1000dp-h400dp")
    fun `on a short wide screen the new message button goes with the list`() {
        shell()
        newMessage().assertExists()
        tapBell()
        node("Ada Lovelace mentioned you").assertIsDisplayed()
        newMessage().assertDoesNotExist()
        compose.onNodeWithContentDescription("Back").performClick()
        compose.waitForIdle()
        newMessage().assertExists()
    }

    /** A tablet that is turned, or a window made narrow. */
    @Test
    @Config(qualifiers = "w1000dp-h800dp")
    fun `with one pane again the conversation is on top, and back leads to the list`() {
        shell()
        compose.onNodeWithText("general").performClick()
        compose.waitForIdle()
        tapBell()
        window = WindowAdaptiveInfo(WindowSizeClass(0, 480), Posture())
        again.emulateSavedInstanceStateRestore()
        node("Ada Lovelace mentioned you").assertDoesNotExist()
        compose.onNodeWithText("feed of c1 at null").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        node("Ada Lovelace mentioned you").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1000dp-h800dp-night")
    fun `on a tablet nothing is open beside it at first`() {
        shell()
        tapBell()
        image("tablet-dark")
        compose.onNodeWithText("Select a conversation", substring = true).assertExists()
    }

    // Reading (UL-1005).

    private fun isLive(node: androidx.compose.ui.test.SemanticsNodeInteraction) = SemanticsProperties.LiveRegion in node.fetchSemanticsNode().config

    @Test
    fun `the bell has the number, spoken with it, and up to 99`() {
        shell()
        compose.onNodeWithContentDescription("Notifications").assertIsDisplayed()
        unread = 1
        val first = compose.onNodeWithContentDescription("Notifications, 1 unread notification").assertIsDisplayed()
        assertFalse("the first number is no news", isLive(first))
        // Where a finger finds it, and what TalkBack calls it.
        first.assertHeightIsAtLeast(48.dp).assertWidthIsAtLeast(48.dp)
        assertEquals(Role.Button, first.fetchSemanticsNode().config[SemanticsProperties.Role])
        unread = 99
        compose.onNodeWithText("99", useUnmergedTree = true).assertIsDisplayed()
        assertTrue("more are", isLive(compose.onNodeWithContentDescription("Notifications, 99 unread notifications")))
        unread = 100
        image("bell")
        assertWhole("99+")
        compose.onNodeWithContentDescription("Notifications, 100 unread notifications").assertIsDisplayed()
        unread = 2
        assertFalse("fewer are none", isLive(compose.onNodeWithContentDescription("Notifications, 2 unread notifications")))
        unread = 0
        compose.onNodeWithContentDescription("Notifications").assertIsDisplayed().performClick()
        node("Ada Lovelace mentioned you").assertIsDisplayed()
    }

    /** Nothing around it cuts it off. */
    private fun assertWhole(text: String) = compose.onNodeWithText(text, useUnmergedTree = true).fetchSemanticsNode().let {
        assertEquals(it.size.width.toFloat() to it.size.height.toFloat(), it.boundsInRoot.width to it.boundsInRoot.height)
    }

    @Test
    @Config(qualifiers = "ru-w411dp-h891dp-night", fontScale = 2f)
    fun `the bell in Russian, with large text in the dark theme`() {
        shell()
        for ((count, text) in listOf(1 to "1 непрочитанное уведомление", 3 to "3 непрочитанных уведомления", 5 to "5 непрочитанных уведомлений", 21 to "21 непрочитанное уведомление", 120 to "120 непрочитанных уведомлений")) {
            unread = count
            compose.onNodeWithContentDescription("Уведомления, $text").assertIsDisplayed()
        }
        image("bell-ru-dark-200")
        assertWhole("99+")
        state = state.copy(hasUnread = true, readFailed = true)
        compose.onNodeWithContentDescription("Уведомления, 120 непрочитанных уведомлений").performClick()
        compose.waitForIdle()
        image("read-ru-dark-200")
        compose.onNodeWithText("Прочитать все").assertIsDisplayed()
        compose.onNodeWithText("Не удалось отметить уведомления прочитанными.").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1000dp-h800dp")
    fun `the number on a tablet`() {
        unread = 7
        shell()
        image("bell-tablet")
        compose.onNodeWithContentDescription("Notifications, 7 unread notifications").assertIsDisplayed()
    }

    @Test
    fun `a row is marked by its button, by an action of TalkBack, or by a tap when it leads nowhere`() {
        state = state.copy(rows = rows.map { if (it.id in listOf("5", "7")) it.copy(isUnread = true) else it })
        screen()
        val row = node("Ada Lovelace mentioned you")
        // The button is no stop of its own, which would have no name.
        compose.onAllNodes(hasClickAction() and SemanticsMatcher.keyNotDefined(SemanticsProperties.ContentDescription) and SemanticsMatcher.keyNotDefined(SemanticsProperties.Text)).assertCountEquals(0)
        row.fetchSemanticsNode().config[SemanticsActions.CustomActions].single().let {
            assertEquals("Mark read", it.label)
            compose.runOnUiThread { it.action() }
        }
        row.performTouchInput { click(centerRight - androidx.compose.ui.geometry.Offset(28.dp.toPx(), 0f)) }
        row.performTouchInput { click(centerLeft + androidx.compose.ui.geometry.Offset(60.dp.toPx(), 0f)) }
        assertEquals(listOf("read 1", "read 1", "open 1"), pressed)
        node("Unread. Someone mentioned you in a channel").assert(SemanticsMatcher("is called by what it does") { it.config[SemanticsActions.OnClick].label == "Mark read" }).performClick()
        assertEquals("the tap says that the reader is done with the one before", "open 5", pressed.last())
        node("Unread. Someone mentioned you in a channel").performTouchInput { click(centerRight - androidx.compose.ui.geometry.Offset(28.dp.toPx(), 0f)) }
        assertEquals("read 5", pressed.last())
        // Read ones have none of it.
        assertFalse(SemanticsActions.CustomActions in node("Someone assigned you").fetchSemanticsNode().config)
    }

    @Test
    fun `a row that is read moves nothing`() {
        screen()
        node("Unread. Ada Lovelace").assertExists()
        node("Unread. 1 new reply").assertExists()
        val before = top("WEB-12") to width("Ada Lovelace")
        show(state.copy(rows = rows.map { it.copy(isUnread = false) }))
        assertEquals(before, top("WEB-12") to width("Ada Lovelace"))
        node("Ada Lovelace mentioned you").assertExists()
        node("Unread").assertDoesNotExist()
    }

    private fun top(text: String) = node(text).fetchSemanticsNode().positionInRoot.y

    private fun width(text: String) = node(text).fetchSemanticsNode().size

    @Test
    fun `read all tells whoever pressed it what came of it`() {
        state = state.copy(hasUnread = true)
        screen()
        val button = compose.onNodeWithText("Read all").assertIsDisplayed()
        assertFalse(isLive(button))
        button.performClick()
        assertEquals(listOf("read all"), pressed)
        show(state.copy(isReadingAll = true))
        button.assertIsNotEnabled().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Marking as read"))
        show(state.copy(isReadingAll = false, hasUnread = false, rows = rows.map { it.copy(isUnread = false) }))
        image("all-read")
        button.assertIsNotEnabled().assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "No unread notifications"))
        assertTrue(isLive(button))
    }

    @Test
    @Config(qualifiers = "w640dp-h320dp-land", fontScale = 2f)
    fun `each of three failures can be repeated in a short window`() {
        state = state.copy(hasUnread = true, readFailed = true, failed = true)
        opening = NotificationOpening("1", hasFailed = true)
        screen()
        image("short-200")
        val window = compose.onRoot().fetchSemanticsNode().boundsInRoot
        for ((index, press) in listOf("open 1", "retry read", "reload").withIndex()) {
            val retry = compose.onAllNodesWithText("Try again")[index].performScrollTo()
            val bounds = retry.fetchSemanticsNode().boundsInRoot
            assertTrue("$bounds", bounds.top >= 0 && bounds.bottom <= window.bottom && bounds.height > 0)
            retry.performClick()
            assertEquals(press, pressed.last())
        }
        assertEquals(3, pressed.size)
        // Some of the list is always there.
        assertTrue(compose.onNode(hasScrollToNodeAction()).fetchSemanticsNode().boundsInRoot.top < compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange) and !hasScrollToNodeAction()).fetchSemanticsNode().boundsInRoot.top)
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp", fontScale = 2f)
    fun `a failure that joins two others comes into view`() {
        state = state.copy(hasUnread = true, readFailed = true)
        opening = NotificationOpening("1", hasFailed = true)
        screen()
        state = state.copy(failed = true)
        image("narrow-200")
        val window = compose.onRoot().fetchSemanticsNode().boundsInRoot
        val bounds = compose.onNodeWithText("Couldn’t load notifications.").assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).fetchSemanticsNode().boundsInRoot
        assertTrue("$bounds", bounds.height > 0 && bounds.bottom <= window.bottom)
    }

    @Test
    fun `a reading that failed is told and can be repeated`() {
        state = state.copy(hasUnread = true, readFailed = true)
        screen()
        image("read-failed")
        compose.onNodeWithText("Couldn’t mark notifications as read.").assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("retry read"), pressed)
    }
}
