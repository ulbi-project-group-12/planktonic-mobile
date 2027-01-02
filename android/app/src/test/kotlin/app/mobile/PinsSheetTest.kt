package app.mobile

import androidx.compose.ui.test.assert
import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.mobile.chats.ChannelOpening
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelPin
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.chats.PinRepository
import app.mobile.chats.PinsState
import app.mobile.data.Clock
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.ChannelFeedRoute
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedNotice
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.feed.PinnedMessages
import app.mobile.ui.feed.PinsActions
import app.mobile.ui.feed.PinsButton
import app.mobile.ui.feed.PinsRoute
import app.mobile.ui.feed.ThreadPane
import app.mobile.ui.feed.ThreadActions
import app.mobile.ui.feed.ThreadUi
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.markdown.MentionNames
import app.mobile.ui.markdown.plainText
import app.mobile.ui.theme.AppTheme
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The list of pinned messages, its button, and the mark and the menu of a message (UL-604). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = PHONE)
class PinsSheetTest {
    @get:Rule
    val compose = createComposeRule()

    private val done = mutableListOf<String>()
    private val actions = PinsActions(
        onReload = { done += "reload" }, onJump = { done += "jump $it" }, onUnpin = { done += "unpin $it" }, onDismissNotice = { done += "close" },
    )
    private val mentions = MentionNames(mapOf("$ADA" to "Ada Lovelace", "$BOB" to "Bob"), me = "$ME", unknown = "Former member")

    private fun message(seq: Long, body: String = "msg $seq", author: String = "$ADA") = MessageEntity(
        authorId = author, clientMsgId = "c$seq", channelId = "$CHANNEL", id = "m$seq", seq = seq, body = body, createdAt = 0, editedAt = null,
        deleted = false, deletedByModerator = false, version = 1, status = MessageStatus.SENT,
    )

    private fun pins(vararg rows: MessageEntity) = rows.map { ChannelPin(it, 0) }

    private var state by mutableStateOf<PinsState?>(null)
    private var archived by mutableStateOf(false)
    private var notice by mutableStateOf<FeedNotice?>(null)

    private fun show(dark: Boolean = false, fontScale: Float = 1f, content: @Composable () -> Unit) {
        compose.setContent {
            AppTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) { Surface(content = content) }
            }
        }
        compose.waitForIdle()
    }

    private fun list(dark: Boolean = false, fontScale: Float = 1f) =
        show(dark, fontScale) { Box(Modifier.testTag("sheet")) { PinnedMessages(state, mentions, archived, notice, actions) } }

    private fun described(text: String) = compose.onNodeWithContentDescription(text, substring = true)

    private fun loaded(vararg rows: MessageEntity) = PinsState("$CHANNEL", pins(*rows))

    /** What TalkBack stops at, in its order. */
    private fun spoken(): List<String> {
        val out = mutableListOf<String>()
        fun walk(node: SemanticsNode) {
            val config = node.config
            val words = config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() + config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            if (words.isNotEmpty()) out += words.joinToString("|")
            node.children.forEach(::walk)
        }
        walk(compose.onNodeWithTag("sheet").fetchSemanticsNode())
        return out
    }

    // The button and the sheet.

    private fun button() = show { PinsButton(state, mentions, archived, notice, actions) }

    @Test
    fun theTitleCountFollowsTheList() {
        button()
        compose.onNodeWithContentDescription("Pinned").assertIsDisplayed()
        state = loaded()
        compose.onNodeWithContentDescription("Pinned").assertExists()
        state = loaded(message(1), message(2))
        compose.onNodeWithContentDescription("Pinned (2)").assertExists().assertTouchHeightIsEqualTo(48.dp)
        compose.onNodeWithText("2", useUnmergedTree = true).assertExists()
        // Its number is not spoken twice.
        compose.onNodeWithText("2").assertDoesNotExist()
        state = loaded(*(1L..120L).map { message(it) }.toTypedArray())
        compose.onNodeWithContentDescription("Pinned (120)").assertExists()
        compose.onNodeWithText("99+", useUnmergedTree = true).assertExists()
        state = PinsState("$CHANNEL", failed = true)
        compose.onNodeWithContentDescription("Pinned").assertExists()
        assertEquals(emptyList<String>(), done)
    }

    @Test
    fun aTapOnAPinClosesTheSheetAndJumpsToItsSeq() {
        state = loaded(message(7), message(3))
        button()
        compose.onNodeWithContentDescription("Pinned (2)").performClick()
        compose.onNodeWithText("Pinned messages").assertExists()
        assertEquals(listOf("reload"), done)
        described("msg 3").let { compose.onNode(hasContentDescription("Ada Lovelace", substring = true).and(hasContentDescription("msg 3", substring = true)).and(isRow())).performClick() }
        compose.waitForIdle()
        assertEquals(listOf("reload", "jump 3"), done)
        compose.onNodeWithText("Pinned messages").assertDoesNotExist()
    }

    /** The node that leads to a message, not its "Unpin". */
    private fun isRow() = SemanticsMatcher("leads to the message") { it.config.getOrNull(SemanticsActions.OnClick)?.label?.startsWith("Go to") == true || it.config.getOrNull(SemanticsActions.OnClick)?.label?.startsWith("Перейти") == true }

    // The list.

    @Test
    fun theListSaysWhatItIs() {
        list()
        described("Loading pinned messages").assertExists()
        state = PinsState("$CHANNEL", loading = true)
        described("Loading pinned messages").assertExists()
        state = PinsState("$CHANNEL", failed = true)
        compose.onNodeWithText("Couldn't load the pinned messages.").assertIsDisplayed().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        described("Loading pinned messages").assertDoesNotExist()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("reload"), done)
        state = PinsState("$CHANNEL", failed = true, loading = true)
        described("Loading pinned messages").assertExists()
        state = loaded()
        compose.onNodeWithText("No pinned messages yet. Pin one from its menu to keep it here for everyone in the channel.").assertIsDisplayed()
        // An old list stays, and says that it may be old.
        state = loaded(message(1)).copy(failed = true)
        compose.onNodeWithText("Couldn't load the pinned messages.").assertIsDisplayed()
        described("msg 1").let { compose.onNode(isRow()).assertIsDisplayed() }
        compose.onNodeWithText("Try again").assertIsEnabled()
        state = state!!.copy(loading = true)
        compose.onNodeWithText("Try again").assertIsNotEnabled()
    }

    @Test
    fun talkBackHearsWhoWhenWhatAndThenUnpin() {
        state = loaded(message(2, "**Ship** it, <@$BOB>\n- [plan](https://example.com)"), message(1, author = "gone"))
        list()
        val spoken = spoken()
        assertEquals("Pinned messages", spoken.first())
        compose.onNode(isHeading()).assertExists()
        assertTrue("$spoken", spoken[1].startsWith("Ada Lovelace, ") && spoken[1].endsWith(". Ship it, @Bob plan"))
        assertEquals("Unpin the message by Ada Lovelace: Ship it, @Bob plan", spoken[2])
        assertTrue("$spoken", spoken[3].startsWith("Former member, ") && spoken[3].endsWith("msg 1"))
        assertEquals("Unpin the message by Former member: msg 1", spoken[4])
        assertEquals(5, spoken.size)
        val labels = compose.onAllNodes(isRow()).fetchSemanticsNodes().map { it.config[SemanticsActions.OnClick].label }
        assertEquals(listOf<String?>("Go to the message by Ada Lovelace", "Go to the message by Former member"), labels)
    }

    @Test
    fun unpinIsThereOnlyWhereItIsAllowedAndOnce() {
        state = loaded(message(1))
        list()
        described("Unpin the message by Ada Lovelace: msg 1").assertTouchHeightIsEqualTo(48.dp).assertTouchWidthIsEqualTo(48.dp).performClick()
        assertEquals(listOf("unpin m1"), done)
        state = state!!.copy(changing = setOf("m1"))
        described("Unpin the message by Ada Lovelace: msg 1").assertIsNotEnabled()
        archived = true
        described("Unpin").assertDoesNotExist()
        compose.onNode(isRow()).performClick()
        assertEquals(listOf("unpin m1", "jump 1"), done)
    }

    @Test
    fun aFailureIsToldInTheSheet() {
        state = loaded(message(1))
        notice = FeedNotice.UNPIN_FAILED
        list()
        compose.onNodeWithText("Couldn't unpin the message.").assertIsDisplayed()
        compose.onNodeWithText("Close").performClick()
        assertEquals(listOf("close"), done)
        for ((kind, text) in listOf(
            FeedNotice.PIN_FAILED to "Couldn't pin the message.",
            FeedNotice.PIN_FORBIDDEN to "You cannot pin or unpin messages in this channel.",
            FeedNotice.PINS_UNCLEAR to "No answer from the server. Open the pinned messages to check.",
        )) {
            notice = kind
            compose.onNodeWithText(text).assertIsDisplayed()
        }
    }

    /** A tap on a link or in a block of code still leads to the message, and a long text is cut. */
    @Test
    fun aLongMessageIsCutAndIsOneTarget() {
        state = loaded(message(2, (1..40).joinToString("\n") { "line $it [a](https://example.com)" }), message(1))
        list()
        // Only under the long one.
        compose.onNodeWithText("…", useUnmergedTree = true).assertExists()
        val rows = compose.onAllNodes(isRow()).fetchSemanticsNodes()
        val density = compose.density
        val height = with(density) { rows[0].size.height.toDp() }
        assertTrue("$height", height > 100.dp && height < 220.dp)
        compose.onNode(isRow().and(hasContentDescription("line 40", substring = true))).performTouchInput { down(center.copy(y = top + 60.dp.toPx())); up() }
        assertEquals(listOf("jump 2"), done)
    }

    @Test
    fun filesAndForwardedMessagesHaveWords() {
        val file = """[{"fileId":"f","mime":"application/pdf","name":"plan.pdf","size":1,"status":"READY"}]"""
        val original = """{"body":"original","channelId":"$CHANNEL","createdAt":"2026-12-10T10:00:00Z","messageId":"${idOf("message:9")}"}"""
        state = loaded(message(2, "").copy(attachmentsJson = file), message(1, "").copy(forwardedJson = original))
        list()
        described("Unpin the message by Ada Lovelace: plan.pdf").assertExists()
        described("Unpin the message by Ada Lovelace: original").assertExists()
    }

    @Test
    fun thePlainTextHasNoSigns() {
        val body = "# Title\n> quote\n\n1. one `code`\n\n```\nblock\n```\n\n| a | b |\n|---|---|\n| c | ~~d~~ |\n\n---\n\n*x* <!here>"
        assertEquals("Title quote one code block a b c d x @here", plainText(body, mentions))
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun everythingFitsANarrowScreenWithLargeText() {
        state = loaded(*(1L..12L).map { message(it, "A rather long text of message number $it that wraps") }.toTypedArray()).copy(failed = true)
        notice = FeedNotice.PIN_FORBIDDEN
        list(fontScale = 2f)
        val width = compose.onNodeWithTag("sheet").fetchSemanticsNode().boundsInRoot.width
        val unpins = compose.onAllNodes(hasContentDescription("Unpin the message", substring = true)).fetchSemanticsNodes()
        assertTrue("$width", unpins.isNotEmpty() && unpins.all { it.boundsInRoot.right <= width && it.boundsInRoot.width > 0 })
        compose.onNodeWithText("Try again").assertIsDisplayed()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasContentDescription("number 12", substring = true))
        compose.onNode(isRow().and(hasContentDescription("number 12", substring = true))).assertIsDisplayed().performClick()
        assertEquals(listOf("jump 12"), done)
    }

    private fun background(dark: Boolean): Pair<Color, Color> {
        state = loaded(message(1, "MMMMMMMM"))
        list(dark)
        val pixels = compose.onNodeWithTag("sheet").captureToImage().toPixelMap()
        val all = (0 until pixels.width step 2).flatMap { x -> (0 until pixels.height step 2).map { y -> pixels[x, y] } }
        return all.minBy { it.luminance() } to all.maxBy { it.luminance() }
    }

    @Test
    fun theLightThemeHasDarkText() = background(dark = false).let { (darkest, lightest) -> assertTrue(darkest.luminance() < 0.1f && lightest.luminance() > 0.8f) }

    @Test
    fun theDarkThemeHasLightText() {
        background(dark = true).let { (darkest, lightest) -> assertTrue(darkest.luminance() < 0.05f && lightest.luminance() > 0.6f) }
        val middle = compose.onNodeWithTag("sheet").captureToImage().toPixelMap().let { it[it.width / 2, 2] }
        assertTrue("$middle", middle.luminance() < 0.1f)
    }

    @Test
    @Config(qualifiers = "ru-$PHONE")
    fun theTextsAreRussianToo() {
        state = loaded(message(1), message(2))
        button()
        compose.onNodeWithContentDescription("Закреплённые (2)").performClick()
        compose.onNodeWithText("Закреплённые сообщения").assertExists()
        described("Открепить сообщение (Ada Lovelace): msg 1").assertExists()
        assertEquals("Перейти к сообщению: Ada Lovelace", compose.onAllNodes(isRow()).fetchSemanticsNodes().first().config[SemanticsActions.OnClick].label)
        state = loaded()
        compose.onNodeWithText("Закреплённых сообщений пока нет.", substring = true).assertExists()
        state = PinsState("$CHANNEL", failed = true)
        compose.onNodeWithText("Не удалось загрузить закреплённые сообщения.").assertExists()
        for ((kind, text) in listOf(
            FeedNotice.PIN_FAILED to "Не удалось закрепить сообщение.",
            FeedNotice.UNPIN_FAILED to "Не удалось открепить сообщение.",
            FeedNotice.PIN_FORBIDDEN to "В этом канале нельзя закреплять и откреплять сообщения.",
            FeedNotice.PINS_UNCLEAR to "Сервер не ответил. Проверьте список закреплённых сообщений.",
        )) {
            notice = kind
            compose.onNodeWithText(text).assertExists()
        }
    }

    // The message in the feed.

    private fun item(n: Long, pinned: Boolean = false, name: String = "Ada Lovelace") = FeedItem(
        authorId = "ada", clientMsgId = "k$n", authorName = name, body = "msg $n", deleted = false, deletedByModerator = false,
        createdAt = 0, edited = true, status = MessageStatus.SENT, own = false, seq = n, id = "m$n", pinned = pinned,
    )

    private fun feed(vararg items: FeedItem, fontScale: Float = 1f) = show(fontScale = fontScale) {
        ChannelFeed(
            FeedUi(items.toList()), onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {},
            actions = MessageActions(onPin = { item, on -> done += "${item.id} $on" }),
        )
    }

    private fun customActions(text: String) = compose.onNode(
        SemanticsMatcher("message") { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text } && node.config.getOrNull(SemanticsActions.CustomActions) != null
        },
    ).fetchSemanticsNode().config[SemanticsActions.CustomActions]

    /** Nothing else is offered on these messages: the item alone opens the menu. */
    @Test
    fun aMessageIsPinnedAndUnpinnedFromItsMenuAndFromTalkBack() {
        feed(item(1), item(2, pinned = true), item(3).copy(archived = true), item(4).copy(deleted = true))
        compose.onNodeWithText("msg 1").performTouchInput { longClick() }
        compose.onNodeWithText("Pin").performClick()
        compose.onNodeWithText("msg 2").performTouchInput { longClick() }
        compose.onNodeWithText("Unpin").performClick()
        assertEquals(listOf("m1 true", "m2 false"), done)
        assertEquals(listOf("Pin"), customActions("msg 1").map { it.label })
        assertEquals(listOf("Unpin"), customActions("msg 2").map { it.label })
        compose.runOnIdle { customActions("msg 2").single().action() }
        assertEquals("m2 false", done.last())
        assertEquals(emptyList<String>(), customActions("msg 3").map { it.label })
        compose.onNodeWithText("msg 3").performTouchInput { longClick() }
        compose.onNodeWithText("Pin").assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "w320dp-h640dp")
    fun theMarkIsSpokenAndStaysBesideALongNameAndLargeText() {
        feed(item(1, pinned = true, name = "A very long name that does not fit the line at all"), item(2), fontScale = 2f)
        val mark = compose.onNodeWithContentDescription("pinned", useUnmergedTree = true).assertIsDisplayed().fetchSemanticsNode()
        assertTrue("${mark.boundsInRoot}", mark.boundsInRoot.width > 20 * compose.density.density && mark.boundsInRoot.left >= 0)
        compose.onNode(hasText("msg 1").and(hasContentDescription("pinned"))).assertExists()
        compose.onNode(hasText("msg 2").and(hasContentDescription("pinned"))).assertDoesNotExist()
    }

    @Test
    fun aThreadHasNoPinsOfItsOwn() {
        show {
            Box(Modifier.size(400.dp, 600.dp)) {
                ThreadPane(
                    ThreadUi(root = item(1), replies = listOf(item(2).copy(seq = null)), replyCount = 1), beside = false, onClose = {},
                    connection = ConnectionState.CONNECTED, actions = ThreadActions(),
                )
            }
        }
        val labels = compose.onAllNodes(SemanticsMatcher("actions") { it.config.getOrNull(SemanticsActions.CustomActions) != null }).fetchSemanticsNodes()
            .flatMap { it.config[SemanticsActions.CustomActions] }.map { it.label }
        assertTrue("$labels", "Pin" !in labels && "Unpin" !in labels)
        compose.onNodeWithContentDescription("pinned").assertDoesNotExist()
    }

    // All of it together, in the shell.

    private val job = SupervisorJob()
    private val owner = object : ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
        override val viewModelStore = ViewModelStore()
        override lateinit var defaultViewModelProviderFactory: ViewModelProvider.Factory
    }

    @After
    fun clear() {
        compose.runOnUiThread { owner.viewModelStore.clear() }
        job.cancel()
    }

    private fun shell(kind: ConversationKind): FakePinsApi {
        val tokens = signedInStore()
        val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team")) } }
        val api = FakeMessagesApi(pageSize = 20).apply { seed(5) }
        val server = FakePinsApi(api).apply { set(2, on = true) }
        val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
        val messages = MessageRepository(FakeMessageDao(), SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1L }, tokens.signIns)
        val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
        val conversations = ConversationRepository(FakeConversationDao(), SessionApi(FakeChannelsApi()), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns)
        val pins = PinRepository(messages, conversations, SessionApi(server), tokens.signIns, CoroutineScope(job + Dispatchers.Main))
        owner.defaultViewModelProviderFactory = viewModelFactory {
            initializer { FeedViewModel(messages, workspaces, FakeRealtime(), conversations, tokens, Clock { 1L }, pinned = pins) }
        }
        val chats = ChatsUi(listOf(ChannelSection("direct", SectionTitle.Direct, listOf(ChannelRow("$CHANNEL", "Ada", kind = kind)))))
        var opened by mutableStateOf<ChannelOpening?>(openingOf("$CHANNEL"))
        show {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                MainScaffold(
                    chats = chats, profile = {}, openedChannel = opened, takeOpened = { opened = null; true },
                    conversation = { id, _ -> ChannelFeedRoute(id) },
                    channelInfo = { _, _, _ -> },
                    pins = { PinsRoute(it) },
                )
            }
        }
        return server
    }

    private fun model() = ViewModelProvider(owner)["feed:$CHANNEL", FeedViewModel::class.java]

    @Test
    fun theTitleBarOpensTheListAndTheListLeadsToTheMessage() {
        shell(ConversationKind.GROUP)
        val pinned = compose.onNodeWithContentDescription("Pinned (1)").fetchSemanticsNode().boundsInRoot
        val about = compose.onNodeWithContentDescription("About channel").fetchSemanticsNode().boundsInRoot
        assertTrue("About channel is the last", pinned.right <= about.left)
        compose.onNodeWithContentDescription("Pinned (1)").performClick()
        compose.onNode(isRow()).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Pinned messages").assertDoesNotExist()
        compose.runOnIdle { assertEquals(2L, model().jumpSeq.value) }
    }

    @Test
    fun aMessagePinnedFromItsMenuIsInTheListAndLeavesItByUnpin() {
        val server = shell(ConversationKind.DIRECT)
        compose.onNodeWithText("m5").performTouchInput { longClick() }
        compose.onNodeWithText("Pin").performClick()
        compose.onNodeWithContentDescription("Pinned (2)").performClick()
        compose.onNode(hasContentDescription("Unpin the message by", substring = true).and(hasContentDescription("m2", substring = true))).performClick()
        compose.waitForIdle()
        compose.onNodeWithContentDescription("Pinned (1)").assertExists()
        assertEquals(listOf("pin 5", "unpin 2"), server.writeNames())
    }
}

private const val PHONE = "w411dp-h891dp"
