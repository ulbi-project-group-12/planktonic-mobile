package app.mobile

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.longClick
import androidx.compose.ui.test.performTouchInput
import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.text.TextRange
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelOpening
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.ui.feed.ChannelFeedRoute
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import androidx.lifecycle.SavedStateHandle
import androidx.compose.runtime.Composable
import java.io.IOException
import app.mobile.ui.feed.rememberComposerDrafts
import app.mobile.ui.feed.ComposerDrafts
import androidx.compose.ui.test.junit4.StateRestorationTester
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.feed.composerTexts
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChannelRow
import app.mobile.data.local.ConversationKind
import androidx.compose.ui.test.performTextClearance
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.theme.AppTheme
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.TimeUnit

/** The view model of a channel outlives its screen: a reconnect must not read a channel that was left (UL-831). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class FeedRouteTest {
    @get:Rule
    val compose = createComposeRule()

    private val tokens = signedInStore()
    private val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team")) } }
    private val api = FakeMessagesApi(pageSize = 20).apply { seed(5) }
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val realtime = FakeRealtime()
    private val clock = Clock { 1_765_000_000_000L }
    private val dao = FakeMessageDao()
    private val messages = MessageRepository(
        dao, SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), clock, tokens.signIns,
    )
    /** Outlives the view models, as over the end of a process. */
    private val savedState = SavedStateHandle()
    private val owner = object : ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
        override val viewModelStore = ViewModelStore()
        override val defaultViewModelProviderFactory: ViewModelProvider.Factory = viewModelFactory {
            initializer {
                FeedViewModel(
                    messages,
                    WorkspaceRepository(
                        FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi),
                        SessionApi(FakeInviteApi()), tokens.signIns,
                    ),
                    realtime,
                    ConversationRepository(
                        FakeConversationDao(), SessionApi(FakeChannelsApi()), SessionApi(workspaceApi), users,
                        SessionApi(FakeReadStateApi()), tokens.signIns,
                    ),
                    tokens, clock,
                    savedState = savedState,
                )
            }
        }
    }
    private var shown by mutableStateOf(true)

    private fun show() {
        compose.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                AppTheme { if (shown) ChannelFeedRoute(CHANNEL.toString()) }
            }
        }
        compose.waitForIdle()
    }

    /** Its thread has a field now (UL-989). */
    @Test
    fun aMessageWithoutRepliesLeadsToItsThread() {
        val opened = mutableListOf<String>()
        compose.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) { AppTheme { ChannelFeedRoute(CHANNEL.toString(), onOpenThread = { opened += it }) } }
        }
        compose.waitForIdle()
        compose.onNodeWithText("m5").assertExists().performTouchInput { longClick() }
        compose.onNodeWithText("Reply in thread").performClick()
        assertEquals(listOf("${idOf("message:5")}"), opened)
        compose.onAllNodes(
            SemanticsMatcher("starts a thread") { node -> node.config.getOrNull(SemanticsActions.CustomActions).orEmpty().any { it.label == "Reply in thread" } },
        ).fetchSemanticsNodes().let { assertTrue(it.isNotEmpty()) }
    }

    /** The feed is left with an unsent message, [between] happens after [seconds], and it is shown again: the texts of its very first frame. */
    private fun firstFrameAfter(seconds: Long, between: () -> Unit): List<String> {
        dao.messages.value += MessageEntity("$ME", "mine", channel, null, null, "not sent yet", 1, null, false, false, 0, MessageStatus.PENDING)
        show()
        compose.onNodeWithText("not sent yet").assertExists()
        compose.runOnUiThread { shown = false }
        compose.waitForIdle()
        ShadowLooper.idleMainLooper(seconds, TimeUnit.SECONDS)
        compose.runOnUiThread(between)
        compose.mainClock.autoAdvance = false
        compose.runOnUiThread { shown = true }
        // The first frame that has the feed, whatever is in it.
        while (compose.onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isEmpty()) compose.mainClock.advanceTimeByFrame()
        return listOf("m5", "not sent yet").filter { compose.onAllNodes(hasText(it)).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test
    fun theNextAccountNeverSeesAFrameOfTheLastOnes() {
        assertEquals(
            emptyList<String>(),
            firstFrameAfter(6) {
                tokens.save(null)
                tokens.save(Tokens("next", "next"))
                tokens.noteUser("$BOB")
            },
        )
    }

    /** Nobody collects any more, and nothing is lost by that. */
    @Test
    fun theSamePersonIsBackAfterAMinuteWithoutABlankFrame() = assertEquals(listOf("m5", "not sent yet"), firstFrameAfter(60) {})

    @After
    fun clear() = compose.runOnUiThread { owner.viewModelStore.clear() }

    private val channel = CHANNEL.toString()

    /** The shell with a group open, and an "About channel" that only says what [composerTexts] does. */
    private fun showShell(restoration: StateRestorationTester? = null) {
        val chats = ChatsUi(listOf(ChannelSection("direct", SectionTitle.Direct, listOf(ChannelRow(channel, "Ada", kind = ConversationKind.GROUP)))))
        // Handled once, as in the app: a restored shell does not open it again over "About channel".
        var opened by mutableStateOf<ChannelOpening?>(openingOf(channel))
        val content: @Composable () -> Unit = {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                AppTheme {
                    MainScaffold(
                        chats = chats,
                        profile = {},
                        openedChannel = opened,
                        takeOpened = { opened = null; true },
                        conversation = { id, _ -> ChannelFeedRoute(id) },
                        channelInfo = { id, _, onBack -> TextButton(onClick = onBack) { Text("draft: ${composerTexts(id).isNotEmpty()}") } },
                    )
                }
            }
        }
        if (restoration == null) compose.setContent(content) else restoration.setContent(content)
        compose.waitForIdle()
    }

    private fun about() {
        compose.onNodeWithContentDescription("About channel").performClick()
        compose.waitForIdle()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
    }

    private fun tap(text: String) {
        compose.onNodeWithText(text).performClick()
        compose.waitForIdle()
    }

    private fun feed() = ViewModelProvider(owner)["feed:$channel", FeedViewModel::class.java]

    /** UL-939: "About channel" covers the composer, and still knows that it holds text. */
    @Test
    fun aDraftIsKnownWhileAboutChannelCoversTheComposer() {
        showShell()
        about()
        tap("draft: false")

        compose.onNode(hasSetTextAction()).performTextInput("half a thought")
        about()
        tap("draft: true")

        compose.onNode(hasSetTextAction()).performTextClearance()
        about()
        compose.onNodeWithText("draft: false").assertExists()
    }

    @Test
    fun anOpenEditCountsAsADraft() {
        api.server += serverMessage(6, author = ME)
        showShell()
        about()
        compose.onNodeWithText("draft: false").assertExists()

        compose.runOnUiThread { feed().startEdit(feed().items.value!!.first { it.canEdit }) }

        compose.onNodeWithText("draft: true").assertExists()
    }

    /** After the process ended, the new model has the edit only once it knows who is signed in. */
    @Test
    fun anEditNotRestoredYetCountsAsADraft() {
        api.server += serverMessage(6, author = ME)
        val restoration = StateRestorationTester(compose)
        showShell(restoration)
        compose.runOnUiThread { feed().startEdit(feed().items.value!!.first { it.canEdit }) }
        compose.waitForIdle()
        about()
        val me = users.user.value

        compose.runOnUiThread {
            owner.viewModelStore.clear()
            users.user.value = null
        }
        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertNull(feed().editing.value) }
        compose.onNodeWithText("draft: true").assertExists()

        users.user.value = me
        compose.waitForIdle()
        compose.runOnIdle { assertNotNull(feed().editing.value) }
        compose.onNodeWithText("draft: true").assertExists()
    }

    @Test
    fun textGivenBackAfterAFailedSendCountsAsADraft() {
        showShell()
        about()
        dao.upsertFailure = IOException("disk")

        compose.runOnUiThread { assertTrue(feed().send("not stored")) }

        compose.waitUntil { feed().draftOf(channel) == "not stored" }
        compose.onNodeWithText("draft: true").assertExists()
    }

    /** The view model holds the text (UL-596), so another tab no longer costs it, and the question names it. */
    @Test
    fun aDraftOutlivesAnotherTabAndIsNamed() {
        showShell()
        compose.onNode(hasSetTextAction()).performTextInput("half a thought")
        about()

        tap("Profile")
        tap("Chats")

        compose.onNodeWithText("draft: true").assertExists()
        tap("draft: true")
        compose.onNodeWithText("half a thought").assertIsDisplayed()
    }

    @Test
    fun theDraftAndItsCaretOutliveTheChatAndTheActivity() {
        val restoration = StateRestorationTester(compose)
        showShell(restoration)
        compose.onNode(hasSetTextAction()).performTextInput("half a thought")
        compose.onNode(hasSetTextAction()).performTextInputSelection(TextRange(4))
        about()
        tap("draft: true")
        assertEquals(TextRange(4), compose.onNode(hasSetTextAction()).fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])

        restoration.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("half a thought").assertIsDisplayed()
        assertEquals(TextRange(4), compose.onNode(hasSetTextAction()).fetchSemanticsNode().config[SemanticsProperties.TextSelectionRange])
    }

    @Test
    fun theNoteOfAnOpenEditIsSavedState() {
        val restoration = StateRestorationTester(compose)
        lateinit var drafts: ComposerDrafts
        restoration.setContent { drafts = rememberComposerDrafts() }
        compose.runOnIdle { drafts.noteEdit(channel, true, "model") }

        restoration.emulateSavedInstanceStateRestore()

        compose.runOnIdle { assertTrue(drafts.editedBefore(channel, "another model")) }
    }

    /** A leave that was asked for before must not take the draft (UL-938). */
    @Test
    fun typingInTheComposerCountsAsWritingInTheChannel() {
        show()
        val before = messages.writings(CHANNEL.toString())

        compose.onNode(hasSetTextAction()).performTextInput("half a thought")

        compose.runOnIdle { assertTrue(messages.writings(CHANNEL.toString()) > before) }
    }

    /** At the tap: the picker is open for long, and its result says nothing about the group. */
    @Test
    fun openingAPickerCountsAsWritingInTheChannel() {
        show()
        val before = messages.writings(CHANNEL.toString())

        compose.onNodeWithContentDescription("Attach a file").performClick()
        compose.runOnIdle { assertEquals(before, messages.writings(CHANNEL.toString())) }
        compose.onNodeWithText("Files").performClick()

        compose.runOnIdle { assertEquals(before + 1, messages.writings(CHANNEL.toString())) }
    }

    @Test
    fun aReconnectReadsAChannelAgainOnlyWhileItIsOnScreen() {
        show()
        fun rereads() = api.listArgs.count { it.third != null }
        fun reconnect() {
            for (state in listOf(ConnectionState.RECONNECTING, ConnectionState.CONNECTED)) {
                realtime.state.value = state
                compose.waitForIdle()
            }
        }
        assertEquals("opened", listOf(Triple(null, null, null)), api.listArgs)

        reconnect()
        assertEquals(1, rereads())

        shown = false
        compose.waitForIdle()
        reconnect()
        assertEquals("left", 1, rereads())

        shown = true
        compose.waitForIdle()
        assertEquals("back", 2, rereads())
    }
}
