package app.mobile

import android.app.Application
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.test.espresso.Espresso
import app.mobile.chats.ForwardTarget
import app.mobile.chats.ForwardTargets
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.ForwardedOriginal
import app.mobile.data.local.MessageStatus
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.ForwardActions
import app.mobile.ui.feed.ForwardFailure
import app.mobile.ui.feed.ForwardHidden
import app.mobile.ui.feed.ForwardNoticeHost
import app.mobile.ui.feed.ForwardSheet
import app.mobile.ui.feed.ForwardState
import app.mobile.ui.feed.ForwardViewModel
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.feed.ThreadActions
import app.mobile.ui.feed.ThreadPane
import app.mobile.ui.feed.ThreadUi
import app.mobile.ui.theme.AppTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The "Forward" sheet, the menu's item, the card of a forwarded message and what is told afterwards (UL-608). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = "w360dp-h740dp-mdpi")
class ForwardSheetTest {
    @get:Rule
    val compose = createComposeRule()

    private val done = mutableListOf<String>()
    private var dismissed = 0

    private fun row(id: String, kind: ConversationKind = ConversationKind.CHANNEL, key: String? = "WEB", name: String? = "Site", isPrivate: Boolean = false) =
        ForwardTarget(id, kind, isPrivate, key.takeIf { kind == ConversationKind.CHANNEL }, name.takeIf { kind == ConversationKind.CHANNEL }, id)

    private val rows = listOf(
        row("general"), row("closed", isPrivate = true), row("news", key = "NEW"), row("Ada", ConversationKind.DIRECT), row("", ConversationKind.GROUP),
    )
    private var state by mutableStateOf(ForwardState(preview = "**hello** you", targets = ForwardTargets(rows)))
    private val actions = ForwardActions(
        onSearch = { done += "search $it"; state = state.copy(query = it) }, onPick = { done += "pick $it" }, onNote = { done += "note $it"; state = state.copy(note = it) }, onSubmit = { done += "submit" },
        onCheck = { done += "check" }, onReadLists = { done += "lists" },
    )

    private fun show(fontScale: Float = 1f, dark: Boolean = false, content: @Composable () -> Unit = { ForwardSheet(state, emptyMap(), actions) { dismissed++ } }) {
        compose.setContent {
            AppTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale), content = content)
            }
        }
        compose.waitForIdle()
    }

    private fun scrollTo(text: String) = compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))

    private val submit get() = compose.onAllNodesWithText("Forward")[0]

    @Test
    fun theTargetsAreGroupedAndReadAsChoices() {
        show()
        compose.onNodeWithText("Forward message").assert(isHeading())
        compose.onNodeWithText("hello you").assertIsDisplayed()
        // Two projects have the name: their keys tell them apart.
        for (title in listOf("Site (WEB)", "Site (NEW)", "Direct messages", "Groups")) {
            scrollTo(title)
            compose.onNodeWithText(title).assert(isHeading())
        }
        compose.onNodeWithText("Group conversation").assertExists()
        scrollTo("closed")
        compose.onNodeWithText("closed").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)).performClick()
        assertEquals(listOf("pick closed"), done)
        compose.onNodeWithContentDescription("Private channel").assertExists()
        state = state.copy(picked = rows[1], canSubmit = true)
        compose.onNodeWithText("closed").assertIsSelected()
        submit.assertIsEnabled().performClick()
        assertEquals("submit", done.last())
    }

    @Test
    fun theSheetSaysWhyThereAreNoTargets() {
        state = state.copy(targets = null)
        show()
        compose.onNodeWithText("Loading channels…").assertExists()
        state = state.copy(listsFailed = true)
        compose.onNodeWithText("Couldn’t load the channels.").assertExists().assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("lists"), done)
        state = state.copy(targets = ForwardTargets(rows, hidesPublic = true), listsFailed = false, query = "nothing like it")
        compose.onNodeWithText("No channels or conversations found.").assertExists()
        compose.onNodeWithText("Public channels are not offered", substring = true).assertExists()
    }

    @Test
    fun aFailureIsReadAloudAndShownAboveTheTargets() {
        state = state.copy(targets = ForwardTargets(List(40) { row("channel $it") }))
        show()
        scrollTo("channel 39")
        for ((failure, text) in mapOf(
            ForwardFailure.UNCLEAR to "Trying again with the same target and note makes no second copy.",
            ForwardFailure.UNCLEAR_TARGET_GONE to "is not available to you any more",
            ForwardFailure.UNCLEAR_TARGET_ARCHIVED to "is archived now",
            ForwardFailure.UNCLEAR_TARGET_CLOSED to "cannot take this message now",
            ForwardFailure.UNCLEAR_SOURCE_GONE to "It cannot be sent again.",
            ForwardFailure.SEND_FORBIDDEN to "You cannot send messages to this channel.",
            ForwardFailure.FORWARD_FORBIDDEN to "cannot be forwarded to a public channel.",
            ForwardFailure.TARGET_GONE to "The chosen channel is not available to you.",
            ForwardFailure.TOO_MANY_DOUBTS to "Repeat one of them",
            ForwardFailure.RATE_LIMITED to "You are going too fast.",
        )) {
            state = state.copy(failure = failure)
            compose.waitForIdle()
            compose.onNodeWithText(text, substring = true).assertIsDisplayed()
                .assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assert(hasText("Couldn’t forward the message.", substring = true))
        }
        state = state.copy(failure = null, otherMayExist = true)
        compose.onNodeWithText("An earlier try", substring = true).assertExists()
    }

    @Test
    fun aHiddenMessageSaysWhyAndOffersTryAgainWhereThatHelps() {
        state = state.copy(preview = null, hidden = ForwardHidden.CHANNEL, canCheck = true)
        show()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(listOf("check"), done)
        state = state.copy(checking = true)
        compose.onNodeWithText("Try again").assertIsNotEnabled()
        state = state.copy(checking = false, hidden = ForwardHidden.MESSAGE)
        compose.onNodeWithText("Try again").assertDoesNotExist()
        state = state.copy(hidden = ForwardHidden.UNCONFIRMED)
        compose.onNodeWithText("The message is hidden until the channel can be checked.").assertExists()
    }

    @Test
    fun theNoteAndTheTargetAreLockedAndTheSheetStaysWhileTheRequestIsOut() {
        state = state.copy(sending = true, note = "typed", picked = rows[0])
        show()
        compose.onNode(hasText("typed")).assertIsNotEnabled()
        compose.onNodeWithText("general").assertIsNotEnabled()
        compose.onNodeWithText("Sending…").assertIsNotEnabled()
        Espresso.pressBack()
        compose.waitForIdle()
        assertEquals(0, dismissed)
        state = state.copy(sending = false)
        compose.waitForIdle()
        Espresso.pressBack()
        compose.waitForIdle()
        assertEquals(1, dismissed)
    }

    @Test
    fun aLongNoteIsCounted() {
        state = state.copy(note = "x".repeat(ForwardViewModel.NOTE_MAX - 200))
        show()
        compose.onNodeWithText(" / 4000", substring = true).assertDoesNotExist()
        state = state.copy(note = "x".repeat(ForwardViewModel.NOTE_MAX))
        compose.onNodeWithText("4000 / 4000", useUnmergedTree = true).assertExists()
        state = state.copy(note = "x".repeat(ForwardViewModel.NOTE_MAX + 1))
        compose.onNodeWithText("Shorten the note to 4000 characters", substring = true, useUnmergedTree = true).assertExists()
        state = state.copy(note = "", cut = true, keptInFull = false)
        compose.onNodeWithText("Only the beginning of your text was kept when the app closed.").assertExists()
    }

    private fun hasRoom(fontScale: Float, button: String, dark: Boolean = false) {
        state = state.copy(targets = ForwardTargets(List(40) { row("channel $it") }), failure = ForwardFailure.UNCLEAR_TARGET_CLOSED, note = "a\nb\nc\nd\ne", picked = rows[0], canSubmit = true)
        show(fontScale, dark)
        compose.onAllNodesWithText(button)[0].assertIsDisplayed()
        scrollTo("channel 39")
        compose.onNodeWithText("channel 39").assertIsDisplayed()
        compose.onAllNodesWithText(button)[0].assertIsDisplayed()
    }

    @Test
    fun theButtonAndTheTargetsHaveRoomWithLargeText() = hasRoom(2f, "Forward")

    @Test
    @Config(qualifiers = "ru-w320dp-h640dp-night-mdpi")
    fun theButtonAndTheTargetsHaveRoomInRussianInTheDark() = hasRoom(1f, "Переслать", dark = true)

    // The menu and the card.

    private val original = ForwardedOriginal("m0", "c0", "the *first* text", 0)
    private val item = feedItem(body = "hello")
    private var ui by mutableStateOf(FeedUi(listOf(item)))
    private val feedActions = MessageActions(onForward = { done += "forward ${it.id}" }, onOpenOriginal = { done += "original ${it.messageId}" })

    private fun feed(actions: MessageActions = feedActions) = show { ChannelFeed(ui, onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {}, actions = actions) }

    private fun offers(): Boolean {
        fun all(node: SemanticsNode): List<String> = node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().map { it.label } + node.children.flatMap(::all)
        compose.waitForIdle()
        return "Forward" in all(compose.onRoot().fetchSemanticsNode())
    }

    @Test
    fun theMenuForwardsAlsoInAnArchivedChannel() {
        ui = FeedUi(listOf(item.copy(archived = true)), archived = true)
        feed()
        assertTrue("for TalkBack", offers())
        compose.onNodeWithText("hello").performTouchInput { longClick() }
        compose.onNodeWithText("Forward").performClick()
        assertEquals(listOf("forward ${item.id}"), done)
        for (not in listOf(item.copy(deleted = true, body = ""), item.copy(status = MessageStatus.PENDING), item.copy(id = null, seq = null), item.copy(isSettled = false))) {
            ui = FeedUi(listOf(not))
            assertFalse("$not", offers())
        }
    }

    @Test
    fun whereNothingIsForwardedTheMenuHasNoSuchItem() {
        feed(MessageActions())
        assertFalse(offers())
    }

    @Test
    fun aForwardedMessageShowsItsOriginal() {
        ui = FeedUi(listOf(item.copy(forwarded = original)))
        feed()
        compose.onNodeWithText("hello").assertExists()
        compose.onNodeWithText("Forwarded · ", substring = true).assertExists()
        compose.onNodeWithText("the first text").assertExists()
        compose.onNodeWithText("Open original").performClick()
        assertEquals(listOf("original m0"), done)
    }

    /** A line without a text would be a gap between the author and the card. */
    @Test
    fun withoutANoteTheCardFollowsTheAuthor() {
        ui = FeedUi(listOf(item.copy(forwarded = original)))
        feed()
        fun gap() = compose.onNodeWithText("Forwarded · ", substring = true, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.top - compose.onNodeWithText("Ada", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.bottom
        val withNote = gap()
        ui = FeedUi(listOf(item.copy(body = "", forwarded = original)))
        compose.waitForIdle()
        assertTrue("${gap()} of $withNote", gap() <= withNote - 16)
    }

    @Test
    fun theFirstMessageOfAThreadShowsItsOriginalToo() {
        show {
            ThreadPane(
                ThreadUi(root = item.copy(forwarded = original), replies = emptyList()), beside = false, onClose = {},
                actions = ThreadActions(writing = feedActions),
            )
        }
        compose.onNodeWithText("the first text").assertExists()
        compose.onNodeWithText("Open original").performClick()
        assertEquals(listOf("original m0"), done)
        assertFalse("no forward from a thread", offers())
    }

    // Afterwards.

    @Test
    fun theNoticeWaitsForWhatCoversItAndOpensTheCopy() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        val process = ForwardProcess()
        try {
            process.messagesApi.seed(1)
            runBlocking { process.arrive() }
            var covered by mutableStateOf(true)
            var isShown = false
            show { isShown = ForwardNoticeHost(process.model, covered) }
            compose.runOnIdle {
                process.model.start("$CHANNEL", feedItem())
                process.model.pick("$DESIGN")
                process.model.submit()
            }
            compose.waitForIdle()
            compose.onNodeWithText("Message forwarded").assertDoesNotExist()
            covered = false
            compose.onNodeWithText("Message forwarded").assertExists()
            assertTrue(isShown)
            compose.onNodeWithText("Open").performClick()
            compose.runOnIdle { assertEquals("$DESIGN", process.openings.waiting.value?.channelId) }
            compose.onNodeWithText("Message forwarded").assertDoesNotExist()
            // A channel that went away has nothing to open.
            compose.runOnIdle {
                process.messagesApi.aroundAnswer = { _, _ -> ForwardServer.noChannel() }
                process.model.openOriginal(ForwardedOriginal("${idOf("message:1")}", "$SECRET", "", 0))
            }
            compose.waitForIdle()
            compose.onNodeWithText("Open").assertDoesNotExist()
            assertTrue(isShown)
        } finally {
            process.end()
            Dispatchers.resetMain()
        }
    }

    @Test
    fun aNoteIsTyped() {
        show()
        compose.onNode(hasText("Note") and hasSetTextAction()).performTextInput("a")
        compose.onNode(hasText("Choose a channel or conversation") and hasSetTextAction()).performTextInput("b")
        assertEquals(listOf("note a", "search b"), done)
    }
}
