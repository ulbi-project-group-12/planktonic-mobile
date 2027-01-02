package app.mobile

import androidx.compose.ui.test.assert
import android.app.Application
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.mobile.chats.ChannelClosure
import app.mobile.chats.ChannelOpening
import app.mobile.chats.SavedEntry
import app.mobile.chats.SavedListState
import app.mobile.chats.SavedNotice
import app.mobile.data.Clock
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.feed.ChannelFeed
import app.mobile.ui.feed.ChannelFeedRoute
import app.mobile.ui.feed.ComposerText
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.FeedUi
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.feed.LocalOpenRequests
import app.mobile.ui.feed.MessageActions
import app.mobile.ui.feed.OpenRequest
import app.mobile.ui.feed.OpenRequests
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.markdown.MentionNames
import app.mobile.ui.saved.SavedActions
import app.mobile.ui.saved.SavedRoute
import app.mobile.ui.saved.SavedScreen
import app.mobile.ui.saved.SavedViewModel
import app.mobile.ui.theme.AppTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestScope
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.io.IOException
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** The "Saved" screen, the mark and the menu of a message, and the way from the list to the message (UL-606). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [36], application = Application::class, qualifiers = PHONE)
class SavedScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val done = mutableListOf<String>()
    private val actions = SavedActions(
        onBack = { done += "back" }, onReload = { done += "reload" }, onOlder = { done += "older" }, onOpen = { done += "open ${it.channelId} ${it.seq}" },
        onRemove = { done += "remove ${it.messageId}" }, onDismissNotice = { done += "close" },
    )
    private val mentions = MentionNames(mapOf("$ADA" to "Ada Lovelace"), me = "$ME", unknown = "Former member")

    private fun entry(seq: Long, body: String = "msg $seq", kind: ConversationKind? = ConversationKind.CHANNEL, name: String? = "general", deleted: Boolean = false) = SavedEntry(
        MessageEntity(
            authorId = "$ADA", clientMsgId = "c$seq", channelId = "c1", id = "m$seq", seq = seq, body = body, createdAt = 0, editedAt = null,
            deleted = deleted, deletedByModerator = false, version = 1, status = MessageStatus.SENT,
        ),
        name, kind, isPrivate = false, savedAt = seq,
    )

    private var state by mutableStateOf<SavedListState?>(null)
    private var notice by mutableStateOf<SavedNotice.Kind?>(null)

    private fun show(dark: Boolean = false, fontScale: Float = 1f, content: @Composable () -> Unit) {
        compose.setContent {
            AppTheme(darkTheme = dark) {
                CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) { Surface(content = content) }
            }
        }
        compose.waitForIdle()
    }

    private fun screen(dark: Boolean = false, fontScale: Float = 1f, name: (String) -> String? = { null }) =
        show(dark, fontScale) { SavedScreen(state, mentions, notice, name, actions) }

    private fun described(text: String) = compose.onNodeWithContentDescription(text, substring = true)

    @Test
    fun eachStateOfTheListIsItsOwn() {
        screen()
        described("Loading saved messages").assertIsDisplayed()
        state = SavedListState("team", loading = true)
        described("Loading saved messages").assertIsDisplayed()
        state = SavedListState("team", failed = true)
        compose.onNodeWithText("Couldn't load saved messages.").assertIsDisplayed()
        // The rows may have gone with it (UL-1122).
        compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion)).assertExists()
        compose.onNodeWithText("Try again").performClick()
        described("Loading saved messages").assertDoesNotExist()
        state = SavedListState("team", emptyList())
        compose.onNodeWithText("Nothing saved yet.", substring = true).assertIsDisplayed()
        // The rest of it may have some.
        state = SavedListState("team", emptyList(), hasOlder = true)
        compose.onNodeWithText("Nothing saved yet.", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Show older").performClick()
        state = SavedListState("team", listOf(entry(1)), failed = true, hasOlder = true, loadingOlder = true)
        compose.onNodeWithText("msg 1", useUnmergedTree = true).assertExists()
        compose.onNodeWithText("Couldn't load saved messages.").assertIsDisplayed()
        compose.onNodeWithText("Show older").assertDoesNotExist()
        state = SavedListState("team", listOf(entry(1)), hasOlder = true, olderFailed = true)
        compose.onNodeWithText("Try again").performClick()
        compose.onNodeWithContentDescription("Back").performClick()
        assertEquals(listOf("reload", "older", "older", "back"), done)
    }

    @Test
    fun aRowLeadsToItsMessageAndCanBeRemoved() {
        state = SavedListState("team", listOf(entry(7, "**hello**")))
        screen()
        val row = described("# general. Ada Lovelace,").fetchSemanticsNode()
        assertTrue(row.config.getOrNull(SemanticsProperties.ContentDescription)!!.single().endsWith(". hello"))
        assertEquals("Open in channel", row.config.getOrNull(SemanticsActions.OnClick)!!.label)
        described("# general. Ada").performClick()
        described("Remove from saved the message by Ada Lovelace: hello").assertIsEnabled().performClick()
        assertEquals(listOf("open c1 7", "remove m7"), done)
        state = SavedListState("team", listOf(entry(7).copy(isRemoving = true)))
        described("Remove from saved the message").assertExists()
        compose.onNode(SemanticsMatcher("button") { it.config.getOrNull(SemanticsProperties.Role) == Role.Button && SemanticsProperties.Disabled in it.config }).assertIsNotEnabled()
    }

    @Test
    fun aConversationIsNamedByItsPeopleAndADeletedMessageSaysSo() {
        state = SavedListState(
            "team",
            listOf(
                entry(1, kind = ConversationKind.DIRECT, name = null), entry(2, kind = ConversationKind.GROUP, name = null), entry(3, kind = null, name = null),
                entry(4, body = "", deleted = true),
            ),
        )
        var known by mutableStateOf<String?>(null)
        screen(name = { known })
        for (label in listOf("Direct message. Ada", "Group conversation. Ada", "Conversation. Ada")) compose.onNodeWithContentDescription(label, substring = true).assertExists()
        described(". Message deleted").assertExists()
        compose.onNodeWithText("Message deleted", useUnmergedTree = true).assertExists()
        known = "Bob"
        described("Direct message").assertDoesNotExist()
        assertEquals(3, compose.onAllNodes(hasContentDescription("Bob. Ada", substring = true)).fetchSemanticsNodes().size)
    }

    @Test
    fun aNoticeIsShownUntilItIsClosed() {
        state = SavedListState("team", listOf(entry(1)))
        screen()
        val texts = mapOf(
            SavedNotice.Kind.REMOVE_FAILED to "Couldn't remove it from saved. Try again.",
            SavedNotice.Kind.UNCLEAR to "No answer from the server. The list may be out of date.",
            SavedNotice.Kind.SAVE_FAILED to "Couldn't update your saved messages. Try again.",
        )
        for ((kind, text) in texts) {
            notice = kind
            compose.onNodeWithText(text).assertIsDisplayed()
        }
        compose.onNodeWithText("Close").performClick()
        assertEquals(listOf("close"), done)
    }

    @Test
    @Config(qualifiers = "ru-w320dp-h568dp")
    fun aNarrowDarkScreenWithLargeRussianTextKeepsTheButton() {
        state = SavedListState("team", listOf(entry(1, body = "очень длинное сообщение ".repeat(20), name = "канал-с-очень-длинным-названием")), hasOlder = true)
        notice = SavedNotice.Kind.REMOVE_FAILED
        screen(dark = true, fontScale = 2f)
        compose.onNodeWithText("Избранное").assertIsDisplayed()
        val button = described("Убрать из избранного сообщение (Ada Lovelace): ").getUnclippedBoundsInRoot()
        assertTrue("$button", button.right <= 320.dp && button.right - button.left >= 40.dp)
        compose.onNodeWithText("Не удалось убрать из избранного. Попробуйте ещё раз.").assertIsDisplayed()
    }

    // The menu of a message.

    private fun item(seq: Long, saved: Boolean?) = FeedItem(
        authorId = "$ADA", clientMsgId = "c$seq", authorName = "Ada", body = "msg $seq", createdAt = 0, edited = false, deleted = false,
        deletedByModerator = false, status = MessageStatus.SENT, seq = seq, id = "m$seq", saved = saved,
    )

    private fun spoken(text: String) = compose.onAllNodes(SemanticsMatcher("actions of $text") { node ->
        SemanticsActions.CustomActions in node.config && node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == text }
    }).fetchSemanticsNodes().flatMap { it.config[SemanticsActions.CustomActions] }

    @Test
    fun theMenuOffersWhatIsNotSoYetAndBothWhenThatIsNotKnown() {
        show {
            ChannelFeed(
                FeedUi(items = listOf(item(1, saved = true), item(2, saved = false), item(3, saved = null))),
                onLoadOlder = {}, onRefresh = {}, onSend = { true }, onRetry = {},
                actions = MessageActions(onSave = { item, on -> done += "${item.seq} $on" }),
            )
        }
        fun labels(seq: Int) = spoken("msg $seq").map { it.label }.filter { "saved" in it }
        assertEquals(listOf("Remove from saved"), labels(1))
        assertEquals(listOf("Add to saved"), labels(2))
        assertEquals(listOf("Add to saved", "Remove from saved"), labels(3))
        assertEquals(1, compose.onAllNodes(hasContentDescription("saved")).fetchSemanticsNodes().size)
        compose.onNodeWithText("msg 1").performTouchInput { longClick() }
        compose.onNodeWithText("Remove from saved").performClick()
        compose.onNodeWithText("msg 2").performTouchInput { longClick() }
        compose.onNodeWithText("Add to saved").performClick()
        compose.onNodeWithText("msg 3").performTouchInput { longClick() }
        compose.onNodeWithText("Remove from saved").performClick()
        compose.runOnUiThread { spoken("msg 2").first { it.label == "Add to saved" }.action() }
        assertEquals(listOf("1 false", "2 true", "3 false", "2 true"), done)
    }

    // The request to open a message.

    @Test
    fun theLastRequestCountsAndIsTakenOnce() {
        val requests = OpenRequests()
        requests.ask(OpenRequest("a", 5))
        requests.ask(OpenRequest("b", 6))
        assertNull(requests.take("a"))
        assertEquals(6L, requests.take("B"))
        assertNull(requests.take("b"))
        // A conversation opened by itself leads to no message asked for before.
        requests.ask(OpenRequest("a", 5))
        requests.ask(OpenRequest("a"))
        assertNull(requests.take("a"))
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

    private var opened by mutableStateOf<ChannelOpening?>(null)
    private var isListed by mutableStateOf(true)

    private fun shell(vararg saved: Long): SavedWorld {
        val world = SavedWorld(TestScope(), CoroutineScope(job + Dispatchers.Main), count = 99)
        saved.forEach { world.server.set(it, on = true) }
        world.listChannel()
        runBlocking { world.workspaces.refresh() }
        owner.defaultViewModelProviderFactory = viewModelFactory {
            initializer { FeedViewModel(world.messages, world.workspaces, FakeRealtime(), world.conversations, world.tokens, Clock { 1L }, saved = world.saved) }
            initializer { SavedViewModel(world.saved, world.messages, world.workspaces, world.tokens.signIns) }
        }
        return world
    }

    private val content: @Composable () -> Unit = {
        CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
            AppTheme {
                val row = ChannelRow("$CHANNEL", "general", kind = ConversationKind.CHANNEL)
                MainScaffold(
                    chats = ChatsUi(listOf(ChannelSection("project:CORE", SectionTitle.Project("Core"), listOf(row).filter { isListed }))),
                    profile = { open ->
                        SavedRoute({ null }, open, onBack = { done += "left" })
                        TextButton(onClick = { open(OpenRequest("$CHANNEL", 3)); open(OpenRequest("$CHANNEL", 4)) }, Modifier.padding(top = 400.dp)) { Text("two") }
                    },
                    openedChannel = opened, takeOpened = { opened = null; true },
                    conversation = { id, _ -> ChannelFeedRoute(id) },
                )
            }
        }
    }

    private fun model() = ViewModelProvider(owner)["feed:$CHANNEL", FeedViewModel::class.java]

    private fun tap(text: String) {
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    @Test
    fun rotationDoesNotJumpAgain() {
        shell(5)
        val restoration = StateRestorationTester(compose)
        restoration.setContent(content)
        tap("Profile")
        described("general. ").performClick()
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(5L, model().jumpSeq.value) }
        compose.onNodeWithText("m5").assertIsDisplayed()
        val token = model().jumpToken.value
        restoration.emulateSavedInstanceStateRestore()
        compose.runOnIdle { assertEquals(token, model().jumpToken.value) }
        // Left and entered again: the newest messages, as always.
        compose.onNodeWithContentDescription("Back").performClick()
        tap("general")
        compose.onNodeWithText("m99").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp")
    fun aChannelThatIsOpenGoesToTheMessage() {
        shell(5, 40)
        compose.setContent(content)
        tap("general")
        compose.onNodeWithText("m99").assertIsDisplayed()
        tap("Profile")
        described(". m5").performClick()
        compose.onNodeWithText("m5").assertIsDisplayed()
        tap("Profile")
        tap("two")
        compose.runOnIdle { assertEquals(4L, model().jumpSeq.value) }
        // A notification leads to the channel, not to a message.
        opened = openingOf("$CHANNEL")
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(4L, model().jumpSeq.value) }
    }

    /** Nobody collects the rows any more: they and the place are there at once all the same. */
    @Test
    fun theSamePersonIsBackAtTheirPlaceAfterAMinute() {
        shell(5)
        compose.setContent(content)
        tap("Profile")
        described(". m5").performClick()
        compose.onNodeWithText("m5").assertIsDisplayed()
        tap("Profile")
        compose.onNodeWithText("m5").assertDoesNotExist()
        ShadowLooper.idleMainLooper(60, TimeUnit.SECONDS)
        compose.mainClock.autoAdvance = false
        compose.onNodeWithText("Chats").performClick()
        while (compose.onAllNodesWithText("m6").fetchSemanticsNodes().isEmpty() && compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty()) compose.mainClock.advanceTimeByFrame()
        compose.onNodeWithText("m5").assertIsDisplayed()
    }

    /** Asked for by something beside the feed. */
    @Test
    fun aRequestReachesAFeedThatIsOnScreen() {
        shell()
        val requests = OpenRequests()
        compose.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner, LocalOpenRequests provides requests) { AppTheme { ChannelFeedRoute("$CHANNEL") } }
        }
        compose.onNodeWithText("m99").assertIsDisplayed()
        compose.runOnUiThread { requests.ask(OpenRequest("$CHANNEL", 5)) }
        compose.waitForIdle()
        compose.onNodeWithText("m5").assertIsDisplayed()
        compose.runOnIdle { assertNull(requests.waiting) }
    }

    @Test
    fun aTargetInALostChannelShowsNotFound() {
        val world = shell(5)
        compose.setContent(content)
        tap("Profile")
        described("general. ").assertExists()
        isListed = false
        world.api.listFailure = { noChannel() }
        described("general. ").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Conversation not found").assertIsDisplayed()
        compose.onNodeWithText("m5").assertDoesNotExist()
    }

    /** A notice stays over a rotation, and is of the workspace where the button was pressed. */
    @Test
    fun aNoticeStaysAfterARotationAndOnlyInItsWorkspace() {
        val world = shell(5)
        val text = "Couldn't remove it from saved. Try again."
        val restoration = StateRestorationTester(compose)
        restoration.setContent(content)
        tap("Profile")
        world.server.writes += httpError(400) to false
        described("Remove from saved the message by").performClick()
        compose.onNodeWithText(text).assertIsDisplayed()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(text).assertIsDisplayed()
        // Left by "Back" it is over.
        compose.onNodeWithContentDescription("Back").performClick()
        compose.onNodeWithText(text).assertDoesNotExist()
        assertEquals(listOf("left"), done)
        world.server.writes += httpError(400) to false
        described("Remove from saved the message by").performClick()
        compose.onNodeWithText(text).assertIsDisplayed()
        runBlocking { world.workspaces.switchTo("other") }
        compose.waitForIdle()
        compose.onNodeWithText(text).assertDoesNotExist()
        // Pressed here, refused in the other workspace.
        world.server.writes += httpError(400) to false
        val next = world.server.asked.size
        world.server.holds = true
        described("Remove from saved the message by").performClick()
        runBlocking { world.workspaces.switchTo("team") }
        compose.waitForIdle()
        world.server.holds = false
        world.server.asked.drop(next).forEach { it.gate.complete(Unit) }
        compose.waitForIdle()
        compose.onNodeWithText(text).assertDoesNotExist()
        described("Remove from saved the message by").assertExists()
        assertEquals(listOf(5L), world.server.all())
    }

    /** Left by a tap on another tab, and nobody closed the notice. */
    @Test
    fun aNoticeEndsWithTheSignInAlsoWhenTheListIsClosed() {
        val world = shell(5)
        val text = "Couldn't remove it from saved. Try again."
        compose.setContent(content)
        tap("Profile")
        world.server.writes += httpError(400) to false
        described("Remove from saved the message by").performClick()
        compose.onNodeWithText(text).assertIsDisplayed()
        tap("Chats")
        tap("Profile")
        compose.onNodeWithText(text).assertIsDisplayed()
        tap("Chats")
        runBlocking {
            world.signOut()
            world.signIn("next")
        }
        tap("Profile")
        described("general. ").assertExists()
        compose.onNodeWithText(text).assertDoesNotExist()
        // Nor with the list on screen.
        world.server.writes += httpError(400) to false
        described("Remove from saved the message by").performClick()
        compose.onNodeWithText(text).assertIsDisplayed()
        runBlocking {
            world.signOut()
            world.signIn("third")
        }
        compose.onNodeWithText(text).assertDoesNotExist()
    }

    /** Until the loss is certain; the rows of the last frame do not show either. */
    @Test
    fun aRefusedChannelHasTryAgain() {
        var closure by mutableStateOf(ChannelClosure.REFUSED)
        show { ChannelFeed(FeedUi(items = listOf(item(1, saved = false)), closure = closure), onLoadOlder = {}, onRefresh = { done += "again" }, onSend = { true }, onRetry = {}) }
        compose.onNodeWithText("This channel is not available to you.").assertIsDisplayed()
        compose.onNodeWithText("msg 1").assertDoesNotExist()
        tap("Try again")
        assertEquals(listOf("again"), done)
        closure = ChannelClosure.LOST
        compose.onNodeWithText("This channel is not available to you.").assertIsDisplayed()
        compose.onNodeWithText("Try again").assertDoesNotExist()
    }

    /** No text goes without a word: the closed channel says that it is kept, and the feed shows it once it is back. */
    @Test
    fun aTextSentAfterARefusedOpeningShows() {
        val world = shell(5)
        compose.setContent(content)
        world.api.listFailure = { noChannel() }
        world.api.accessAnswer = { IOException() }
        world.api.createFailure = { noChannel() }
        tap("Profile")
        described("general. ").performClick()
        compose.waitForIdle()
        compose.runOnUiThread { model().send(ComposerText("my long text")) }
        compose.waitForIdle()
        runBlocking { world.messages.drain(world.channel) }
        // Hidden with the channel, and said so.
        compose.onNodeWithText("my long text").assertDoesNotExist()
        compose.onNodeWithText("What you have not sent is kept on this device.", substring = true).assertIsDisplayed()
        world.api.listFailure = null
        world.api.accessAnswer = { null }
        world.api.createFailure = null
        tap("Try again")
        compose.waitForIdle()
        compose.onNodeWithText("my long text").assertIsDisplayed()
        // It waited for the channel (UL-1077), and has gone out with it, without the worker (UL-1079).
        assertEquals("my long text", world.api.server.last().body)
    }

    /** "Try again" stays: nothing of the channel is stored, and no list says what became of it. */
    @Test
    fun aSavedMessageOfARefusedChannelCanBeTriedAgain() {
        val world = shell(5)
        compose.setContent(content)
        world.api.listFailure = { noChannel() }
        world.channelsApi.directMessages = { throw httpError(404) }
        tap("Profile")
        described("general. ").performClick()
        compose.waitForIdle()
        val text = "This channel is not available to you."
        compose.onNodeWithText(text).assertIsDisplayed()
        compose.onNodeWithText("No messages yet", substring = true).assertDoesNotExist()
        tap("Try again")
        compose.onNodeWithText(text).assertIsDisplayed()
        world.api.listFailure = null
        tap("Try again")
        compose.onNodeWithText(text).assertDoesNotExist()
        compose.onNodeWithText("Try again").assertDoesNotExist()
        compose.onNodeWithText("m5").assertIsDisplayed()
    }

    @Test
    fun aRemovedRowLeavesTheList() {
        val world = shell(5, 101)
        compose.setContent(content)
        tap("Profile")
        described("Direct message. ").assertExists()
        described("Remove from saved the message by Former member: m5").performClick()
        compose.waitForIdle()
        described("general. ").assertDoesNotExist()
        described("Direct message. ").assertExists()
        assertEquals(listOf(101L), world.server.all())
        world.server.writes += httpError(400) to false
        world.saved.set("$DM", "${world.server.row(102).id}", on = true)
        compose.waitForIdle()
        compose.onNodeWithText("Couldn't update your saved messages. Try again.").assertDoesNotExist()
        world.server.writes += httpError(400) to false
        described("Remove from saved the message by").performClick()
        compose.onNodeWithText("Couldn't remove it from saved. Try again.").assertIsDisplayed()
        tap("Close")
        compose.onNodeWithText("Couldn't remove it from saved. Try again.").assertDoesNotExist()
    }
}

private const val PHONE = "w411dp-h891dp"
