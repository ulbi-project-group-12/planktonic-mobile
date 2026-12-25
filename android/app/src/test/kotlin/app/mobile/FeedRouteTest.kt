package app.mobile

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.HasDefaultViewModelProviderFactory
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.viewmodel.compose.LocalViewModelStoreOwner
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.ConnectionState
import app.mobile.ui.feed.ChannelFeedRoute
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.feed.hasComposerDraft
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
    private val messages = MessageRepository(
        FakeMessageDao(), SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), clock, tokens.signIns,
    )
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

    @After
    fun clear() = compose.runOnUiThread { owner.viewModelStore.clear() }

    /** UL-939: "About channel" covers the composer, and still knows that it holds text. */
    @Test
    fun aDraftIsKnownWhileAboutChannelCoversTheComposer() {
        val id = CHANNEL.toString()
        val chats = ChatsUi(listOf(ChannelSection("direct", SectionTitle.Direct, listOf(ChannelRow(id, "Ada", kind = ConversationKind.GROUP)))))
        compose.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                AppTheme {
                    MainScaffold(
                        chats = chats,
                        profile = {},
                        openedChannel = id,
                        conversation = { ChannelFeedRoute(it) },
                        channelInfo = { channel, _, onBack -> TextButton(onClick = onBack) { Text("draft: ${hasComposerDraft(channel)}") } },
                    )
                }
            }
        }
        fun about() {
            compose.onNodeWithContentDescription("About channel").performClick()
            compose.waitForIdle()
        }
        fun back(text: String) {
            compose.onNodeWithText(text).performClick()
            compose.waitForIdle()
        }
        about()
        back("draft: false")

        compose.onNode(hasSetTextAction()).performTextInput("half a thought")
        about()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        back("draft: true")

        compose.onNode(hasSetTextAction()).performTextClearance()
        about()
        compose.onNodeWithText("draft: false").assertExists()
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
