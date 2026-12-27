package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertHasNoClickAction
import androidx.compose.ui.test.assertHeightIsAtLeast
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeDown
import androidx.compose.ui.unit.dp
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.ThreadChange
import app.mobile.chats.ThreadFailure
import app.mobile.chats.ThreadRepository
import app.mobile.data.Clock
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.tasks.TaskRoute
import app.mobile.ui.chats.ChannelKey
import app.mobile.ui.chats.ChannelListKey
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.chats.ThreadKey
import app.mobile.ui.chats.openChannel
import app.mobile.ui.chats.openThread
import app.mobile.ui.chats.removeChannel
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedThread
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.feed.ThreadActions
import app.mobile.ui.feed.ThreadPane
import app.mobile.ui.feed.ThreadRoute
import app.mobile.ui.feed.ThreadUi
import app.mobile.ui.feed.ThreadViewModel
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.tasks.TaskKey
import app.mobile.ui.theme.AppTheme
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The line under a message and the thread it opens (UL-600). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = PHONE)
class ThreadUiTest {
    @get:Rule
    val compose = createComposeRule()

    private fun item(n: Long, body: String = "msg $n", thread: FeedThread? = null) = FeedItem(
        authorId = "ada", clientMsgId = "k$n", authorName = "Ada Lovelace", body = body, deleted = false, deletedByModerator = false,
        createdAt = 0, edited = false, status = MessageStatus.SENT, own = false, seq = n, id = "m$n", thread = thread,
    )

    private fun thread(count: Int = 3, minutes: Long = 5) = FeedThread(count, System.currentTimeMillis() - minutes * 60_000, listOf("Ada Lovelace", null))

    private val opened = mutableListOf<String?>()
    private var seen = emptySet<Long>()
    private var items by mutableStateOf(emptyList<FeedItem>())

    private fun feed(vararg shown: FeedItem, dark: Boolean = false, opens: Boolean = true, starts: Boolean = false) {
        items = shown.toList()
        compose.setContent {
            AppTheme(darkTheme = dark) {
                ChannelFeed(
                    FeedUi(items), onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {}, onVisibleSeqs = { rows, _ -> seen = rows },
                    actions = MessageActions(onOpenThread = if (opens) ({ opened += it.id }) else null, onStartThread = if (starts) ({ opened += it.id }) else null),
                )
            }
        }
        compose.waitForIdle()
    }

    private fun described(text: String) = compose.onNodeWithContentDescription(text)

    // The line.

    @Test
    fun theLineSaysHowManyAndWhenAndOpensTheThread() {
        feed(item(1, thread = thread()), item(2))
        described("3 replies, last reply 5 minutes ago. Open thread").assertIsDisplayed().assertHasClickAction().assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(listOf<String?>("m1"), opened)
        for (text in listOf("AL", "3 replies", "Last reply 5 minutes ago")) compose.onNodeWithText(text, useUnmergedTree = true).assertExists()
    }

    @Test
    fun aReplyOfThisMinuteAndOneOfAClockAheadAreJustNow() {
        feed(item(1, thread = thread(1, minutes = 0)), item(2, thread = thread(2, minutes = -30)))
        described("1 reply, last reply just now. Open thread").assertExists()
        described("2 replies, last reply just now. Open thread").assertExists()
    }

    @Test
    @Config(qualifiers = "ru-$PHONE")
    fun theLineIsRussianToo() {
        feed(item(1, thread = thread(1)), item(2, thread = thread(3)), item(3, thread = thread(5)))
        described("1 ответ, последний ответ 5 минут назад. Открыть ветку").assertExists()
        described("3 ответа, последний ответ 5 минут назад. Открыть ветку").assertExists()
        described("5 ответов, последний ответ 5 минут назад. Открыть ветку").assertExists()
    }

    @Test
    fun aDeletedMessageKeepsItsLine() {
        feed(item(1, thread = thread()).copy(deleted = true), dark = true)
        described("3 replies, last reply 5 minutes ago. Open thread").performClick()
        assertEquals(listOf<String?>("m1"), opened)
    }

    @Test
    fun withoutAPlaceForAThreadTheLineIsNoButton() {
        feed(item(1, thread = thread()), opens = false)
        described("3 replies, last reply 5 minutes ago").assertHasNoClickAction()
    }

    /** What TalkBack offers on the message with [text]. */
    private fun customActions(text: String) = compose.onNode(
        SemanticsMatcher("message") { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } && node.config.getOrNull(SemanticsActions.CustomActions) != null
        },
    ).fetchSemanticsNode().config[SemanticsActions.CustomActions]

    @Test
    fun aMessageWithoutRepliesOpensAThreadFromItsMenuAndFromTalkBack() {
        feed(item(1), item(2, thread = thread()), starts = true)
        compose.onNodeWithText("msg 1").performTouchInput { longClick() }
        compose.onNodeWithText("Reply in thread").performClick()
        val action = customActions("msg 1").first { it.label == "Reply in thread" }
        compose.runOnIdle { action.action() }
        assertEquals(listOf<String?>("m1", "m1"), opened)
    }

    /** Whoever sees the line and the last pixels of the text has not read the message. */
    @Test
    fun theLineAloneDoesNotReadItsMessage() {
        feed(*(1L..40L).map { item(it, thread = if (it == 20L) thread() else null) }.toTypedArray())
        val list = compose.onNode(hasScrollToIndexAction())
        val top = list.fetchSemanticsNode().boundsInRoot.top
        val line = { described("3 replies, last reply 5 minutes ago. Open thread").fetchSemanticsNode().boundsInRoot.top }
        val dp = with(compose.density) { 1.dp.toPx() }
        fun up(distance: Float) {
            list.performSemanticsAction(SemanticsActions.ScrollBy) { it(0f, distance) }
            compose.waitForIdle()
        }
        while (compose.onAllNodes(hasContentDescription("Open thread", substring = true)).fetchSemanticsNodes().isEmpty()) up(40 * dp)
        // `boundsInRoot` is cut off at the edge, so first the line has to be whole.
        up(48 * dp)
        up(top + 20 * dp - line())
        assertEquals(20f, (line() - top) / dp, 2f)
        assertTrue("$seen", 21L in seen && 20L !in seen)
        up(40 * dp)
        assertTrue("$seen", 20L in seen)
    }

    // The pane.

    private var ui by mutableStateOf(ThreadUi())
    private val done = mutableListOf<String>()

    private fun pane(beside: Boolean = false, dark: Boolean = false, connection: ConnectionState = ConnectionState.CONNECTED) = compose.setContent {
        AppTheme(darkTheme = dark) {
            Box(Modifier.size(400.dp, 600.dp)) {
                ThreadPane(
                    ui, beside, onClose = { done += "close" }, connection = connection,
                    actions = ThreadActions(onRetry = { done += "retry" }, onLoadMore = { done += "more" }, onGoToEnd = { done += "end" }, onMoved = { atEnd, back -> moved += atEnd to back }),
                )
            }
        }
    }

    private val moved = mutableListOf<Pair<Boolean, Boolean>>()

    private fun replies(range: LongRange) = range.map { item(it, body = "reply $it").copy(seq = null) }

    @Test
    fun theThreadShowsTheMessageTheCountAndTheReplies() {
        ui = ThreadUi(root = item(1), replies = replies(1L..2L) + item(3).copy(deleted = true, seq = null), replyCount = 3)
        pane(dark = true)
        for (text in listOf("Thread", "msg 1", "3 replies", "reply 1", "reply 2")) compose.onNodeWithText(text).assertIsDisplayed()
        compose.onNodeWithText("Message deleted", substring = true, ignoreCase = true).assertExists()
        compose.onNodeWithText("Load more replies").assertDoesNotExist()
        described("Back").performClick()
        ui = ThreadUi(root = item(1))
        compose.onNodeWithText("No replies yet").assertIsDisplayed()
        assertEquals(listOf("close"), done)
    }

    @Test
    fun besideItsConversationItHasACloseButton() {
        ui = ThreadUi(root = item(1))
        pane(beside = true)
        described("Back").assertDoesNotExist()
        described("Close thread").performClick()
        assertEquals(listOf("close"), done)
    }

    @Test
    fun aThreadThatIsLoadingGoneOrFailedSaysSo() {
        pane()
        described("Loading thread").assertExists()
        ui = ThreadUi(failure = ThreadFailure.NOT_AVAILABLE)
        compose.onNodeWithText("This message is not available.").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        ui = ThreadUi(failure = ThreadFailure.NOT_LOADED)
        compose.onNodeWithText("Couldn't load the thread.").assertIsDisplayed()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("retry"), done)
    }

    @Test
    fun moreRepliesAreAskedForByButton() {
        ui = ThreadUi(root = item(1), replies = replies(1L..2L), replyCount = 70, hasMore = true, moreFailed = true)
        pane()
        compose.onNodeWithText("Couldn't load the thread.").assertIsDisplayed()
        compose.onNodeWithText("Load more replies").performClick()
        assertEquals(listOf("more"), done)
        ui = ui.copy(loadingMore = true, moreFailed = false)
        compose.onNodeWithText("Load more replies").assertDoesNotExist()
    }

    @Test
    fun aFollowerSeesTheNewestReply() {
        ui = ThreadUi(root = item(1), replies = replies(1L..40L), replyCount = 40)
        pane()
        compose.onNodeWithText("reply 40").assertDoesNotExist()
        assertEquals("it opens at the message", false to false, moved.first())
        ui = ui.copy(following = true)
        compose.onNodeWithText("reply 40").assertIsDisplayed()
        compose.waitForIdle()
        assertEquals(true, moved.last().first)
        ui = ui.copy(replies = replies(1L..41L), replyCount = 41)
        compose.onNodeWithText("reply 41").assertIsDisplayed()

        moved.clear()
        compose.onNode(hasScrollToIndexAction()).performTouchInput { swipeDown() }
        compose.waitForIdle()
        assertTrue("a drag back is told", moved.any { it.second } && moved.none { it.first && it.second })
    }

    @Test
    fun thePillCountsAndLeadsToTheEnd() {
        ui = ThreadUi(root = item(1), replies = replies(1L..40L), replyCount = 42, newCount = 2)
        pane()
        compose.onNodeWithText("2 new replies").performClick()
        assertEquals(listOf("end"), done)
        ui = ui.copy(following = true)
        compose.onNodeWithText("2 new replies").assertDoesNotExist()
    }

    // In the app.

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
    private val tokens = signedInStore()
    private val api = FakeMessagesApi().apply { seed(2) }
    private val threadsApi = FakeThreadsApi(api)
    private val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team")) } }
    private val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
    private val messages = MessageRepository(FakeMessageDao(), SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1L }, tokens.signIns)
    private val conversations = ConversationRepository(FakeConversationDao(), SessionApi(FakeChannelsApi()), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns)
    private val threads = ThreadRepository(messages, conversations, SessionApi(threadsApi), tokens.signIns, scope)
    private val owner = object : ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
        override val viewModelStore = ViewModelStore()
        override val defaultViewModelProviderFactory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ThreadViewModel(
                    threads, messages,
                    WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns),
                    FakeRealtime(),
                )
            }
        }
    }

    @After
    fun clear() {
        compose.runOnUiThread { owner.viewModelStore.clear() }
        scope.cancel()
    }

    /** What an accepted invitation (UL-621) or a tapped notification asks the shell to open, and how often it did. */
    private var toOpen by mutableStateOf<String?>(null)
    private var handled = 0
    private var taskToOpen by mutableStateOf<TaskRoute?>(null)

    /** The shell with a stand-in for the feed, which has one button for each message. */
    @Composable
    private fun Shell() = CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
        AppTheme {
            MainScaffold(
                chats = ChatsUi(listOf(ChannelSection("direct", SectionTitle.Direct, listOf(ChannelRow("$CHANNEL", "general", kind = ConversationKind.CHANNEL), ChannelRow("c2", "mobile"))))),
                profile = {},
                conversation = { id, onOpenThread ->
                    androidx.compose.foundation.layout.Column {
                        androidx.compose.material3.Text("feed of ${if (id == "$CHANNEL") "general" else id}")
                        for (n in 1..2) androidx.compose.material3.TextButton(onClick = { onOpenThread("${idOf("message:$n")}") }) { androidx.compose.material3.Text("open $n") }
                    }
                },
                thread = { channelId, rootId, beside, onClose -> ThreadRoute(channelId, rootId, beside, onClose) },
                channelInfo = { id, _, _ -> androidx.compose.material3.Text("about ${if (id == "$CHANNEL") "general" else id}") },
                openedChannel = toOpen,
                onOpenedHandled = {
                    handled += 1
                    toOpen = null
                },
                openedTask = taskToOpen,
                onOpenedTaskHandled = { taskToOpen = null },
                tasks = { stack, _, openChannel ->
                    androidx.compose.material3.TextButton(onClick = { openChannel("$CHANNEL") }) {
                        androidx.compose.material3.Text("tasks: ${stack.filterIsInstance<TaskKey>().map { it.taskKey }}")
                    }
                },
            )
        }
    }

    private fun tap(text: String) {
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    private fun has(text: String) = compose.onNodeWithText(text).assertIsDisplayed()

    private fun lacks(text: String) = compose.onNodeWithText(text).assertDoesNotExist()

    @Test
    fun onAPhoneTheThreadCoversItsConversation() {
        threadsApi.put(serverReply(1))
        compose.setContent { Shell() }
        tap("general")
        tap("open 1")
        has("m1")
        has("reply 1")
        lacks("feed of general")
        // Live, without a request.
        val next = serverReply(2)
        threadsApi.put(next)
        runBlocking { threads.apply(ThreadChange(next, summaryOf(2))) }
        has("reply 2")
        has("2 replies")
        assertEquals(1, threadsApi.asked.size)
        described("Back").performClick()
        has("feed of general")
        lacks("reply 1")
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun onATabletTheThreadStandsBesideItsConversation() {
        threadsApi.put(serverReply(1))
        threadsApi.put(serverReply(1, body = "elsewhere", root = 2), root = 2)
        compose.setContent { Shell() }
        tap("general")
        tap("open 1")
        has("feed of general")
        has("reply 1")
        described("Back").assertDoesNotExist()
        // One thread at a time.
        tap("open 2")
        has("elsewhere")
        lacks("reply 1")
        described("Close thread").performClick()
        compose.waitForIdle()
        lacks("elsewhere")
        has("feed of general")
        has("mobile")
    }

    private fun opensFromOutside() {
        threadsApi.put(serverReply(1))
        compose.setContent { Shell() }
        fun ask(id: String) {
            toOpen = id
            compose.waitForIdle()
        }
        fun about() {
            described("About channel").performClick()
            compose.waitForIdle()
        }
        tap("general")
        tap("open 1")
        has("reply 1")
        ask("c2")
        has("feed of c2")
        lacks("reply 1")
        lacks("feed of general")
        threads.noteConnection(ConnectionState.CONNECTED)
        compose.waitForIdle()
        assertEquals("nobody reads the closed thread", 1, threadsApi.asked.size)

        about()
        has("about c2")
        ask("$CHANNEL")
        has("feed of general")
        lacks("about c2")

        // Its own conversation: the thread and "About channel" make way too, and stand in for each other.
        tap("open 1")
        ask("$CHANNEL")
        has("feed of general")
        lacks("reply 1")
        about()
        lacks("reply 1")
        ask("$CHANNEL")
        has("feed of general")
        lacks("about general")
        assertEquals(4, handled)
    }

    @Test
    fun aConversationOpenedFromOutsideReplacesTheThreadAndAboutChannel() = opensFromOutside()

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aConversationOpenedFromOutsideReplacesThemOnATabletToo() = opensFromOutside()

    /** From a notification or a new conversation, with a thread open. */
    @Test
    fun anotherConversationClosesTheThread() {
        val stack = NavBackStack<NavKey>(ChannelListKey)
        stack.openChannel("a")
        stack.openThread("a", "m")
        stack.openThread("a", "n")
        assertEquals(listOf(ChannelListKey, ChannelKey("a"), ThreadKey("a", "n")), stack.toList())
        stack.openThread("b", "m")
        assertEquals("its conversation is not open", 3, stack.size)
        stack.openChannel("b")
        assertEquals(listOf(ChannelListKey, ChannelKey("b")), stack.toList())
        stack.openThread("b", "m")
        stack.removeChannel("b")
        assertEquals(listOf<NavKey>(ChannelListKey), stack.toList())
    }

    /** What a rotation, a fold or the end of the process does: save, recreate, restore. */
    @Test
    fun theOpenThreadSurvivesRecreation() {
        threadsApi.put(serverReply(1))
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Shell() }
        tap("general")
        tap("open 1")
        restoration.emulateSavedInstanceStateRestore()
        has("reply 1")
        described("Back").performClick()
        has("feed of general")
    }

    /** Each tab keeps its place: the thread waits under the task, the task under the conversation (UL-635). */
    private fun aTaskOverAThread() {
        threadsApi.put(serverReply(1))
        val restoration = StateRestorationTester(compose)
        restoration.setContent { Shell() }
        tap("general")
        tap("open 1")
        has("reply 1")
        taskToOpen = TaskRoute("WEB", "WEB-1")
        compose.waitForIdle()
        has("tasks: [WEB-1]")
        lacks("reply 1")

        restoration.emulateSavedInstanceStateRestore()
        has("tasks: [WEB-1]")
        tap("Chats")
        has("reply 1")

        // The message that the task was made from: its conversation, not the thread that was open there.
        tap("Tasks")
        tap("tasks: [WEB-1]")
        has("feed of general")
        lacks("reply 1")
        tap("Tasks")
        has("tasks: [WEB-1]")
        toOpen = "c2"
        compose.waitForIdle()
        has("feed of c2")
    }

    @Test
    fun aTaskAndAThreadKeepTheirPlaces() = aTaskOverAThread()

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aTaskAndAThreadKeepTheirPlacesOnATablet() = aTaskOverAThread()
}

private const val PHONE = "w411dp-h891dp"
