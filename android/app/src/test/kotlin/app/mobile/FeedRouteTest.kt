package app.mobile

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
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
import app.mobile.ui.feed.FeedViewModel
import app.mobile.ui.theme.AppTheme
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import org.junit.Assert.assertEquals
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

    @Test
    fun aReconnectReadsAChannelAgainOnlyWhileItIsOnScreen() {
        val tokens = signedInStore()
        val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team")) } }
        val api = FakeMessagesApi(pageSize = 20).apply { seed(5) }
        val users = FakeCurrentUserDao().apply {
            user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
        }
        val realtime = FakeRealtime()
        val clock = Clock { 1_765_000_000_000L }
        val owner = object : ViewModelStoreOwner, HasDefaultViewModelProviderFactory {
            override val viewModelStore = ViewModelStore()
            override val defaultViewModelProviderFactory: ViewModelProvider.Factory = viewModelFactory {
                initializer {
                    FeedViewModel(
                        MessageRepository(
                            FakeMessageDao(), SessionApi(api), SessionApi(workspaceApi), users, FakeSendScheduler(), clock, tokens.signIns,
                        ),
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
        var shown by mutableStateOf(true)
        compose.setContent {
            CompositionLocalProvider(LocalViewModelStoreOwner provides owner) {
                AppTheme { if (shown) ChannelFeedRoute(CHANNEL.toString()) }
            }
        }
        fun rereads() = api.listArgs.count { it.third != null }
        fun reconnect() {
            for (state in listOf(ConnectionState.RECONNECTING, ConnectionState.CONNECTED)) {
                realtime.state.value = state
                compose.waitForIdle()
            }
        }
        compose.waitForIdle()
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
        compose.runOnUiThread { owner.viewModelStore.clear() }
    }
}
