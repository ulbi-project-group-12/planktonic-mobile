package app.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelMembers
import app.mobile.chats.ConversationRepository
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.ui.chats.ChannelMembersViewModel
import app.mobile.ui.chats.MembersNotice
import app.mobile.ui.chats.MembersVisit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** T53: what ends a visit of "About channel" (UL-621). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class ChannelMembersVisitTest {
    @get:Rule
    val compose = createAndroidComposeRule<ComponentActivity>()

    private val tokens = signedInStore()
    private val api = FakeChannelsApi().apply {
        roster = { throw httpError(500) }
        remove = { throw httpError(429) }
    }
    private val conversations = ConversationRepository(
        FakeConversationDao(), SessionApi(api), SessionApi(FakeWorkspaceApi()), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns,
    )
    private val viewModel = ChannelMembersViewModel(
        ChannelMembers(SessionApi(api), tokens.signIns, AppConfiguration.Ready(AppEnvironment.PROD, "https://app.example.com")), conversations, tokens.signIns,
    )

    private fun show() {
        compose.runOnUiThread { compose.activity.setContent { MembersVisit(viewModel, "team", idOf("secret").toString()) } }
        compose.waitForIdle()
    }

    @Test
    fun aNoticeOutlivesARotationAndTheBackgroundButNotTheScreen() {
        show()
        compose.runOnUiThread { viewModel.remove(idOf("user:Alan").toString()) }
        compose.waitUntil { viewModel.state.value.notice != null }
        assertEquals(MembersNotice.REMOVE_FAILED, viewModel.state.value.notice)

        compose.activityRule.scenario.recreate()
        show()
        assertEquals("rotation", MembersNotice.REMOVE_FAILED, viewModel.state.value.notice)

        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        compose.waitForIdle()
        assertEquals("background", MembersNotice.REMOVE_FAILED, viewModel.state.value.notice)

        compose.runOnUiThread { compose.activity.setContent { } }
        compose.waitForIdle()
        assertNull(viewModel.state.value.notice)
    }
}
