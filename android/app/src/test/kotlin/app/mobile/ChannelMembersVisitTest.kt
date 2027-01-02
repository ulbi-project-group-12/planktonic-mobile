package app.mobile

import android.app.Application
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelAsk
import app.mobile.chats.ChannelMembers
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.chats.GroupMembership
import app.mobile.chats.MessageRepository
import app.mobile.config.AppConfiguration
import app.mobile.config.AppEnvironment
import app.mobile.data.Clock
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.chats.ChannelInfoRoute
import app.mobile.ui.chats.ChannelInfoViewModel
import app.mobile.ui.chats.ChannelMembersViewModel
import app.mobile.ui.chats.MembersNotice
import app.mobile.ui.chats.MembersVisit
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlin.coroutines.EmptyCoroutineContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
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
        compose.runOnUiThread { compose.activity.setContent { MembersVisit(viewModel, "team", idOf("secret").toString(), isPrivate = true) } }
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

    /** UL-1077: each visit asks again for the people of a group that were given up, also one that comes back; a rotation and the background do not. */
    @Test
    fun aVisitAsksAgainForPeopleThatWereGivenUp() {
        val group = groupConversation("Ada")
        val id = group.channelId.toString()
        var asked = 0
        api.groups = { listOf(group) }
        api.byId = { asked++; throw httpError(500) }
        val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team")) } }
        val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
        val rows = FakeConversationDao()
        val messages = MessageRepository(FakeMessageDao(rows), SessionApi(FakeMessagesApi()), SessionApi(workspaceApi), FakeCurrentUserDao(), FakeSendScheduler(), Clock { 0 }, tokens.signIns)
        val conversations = ConversationRepository(rows, SessionApi(api), SessionApi(workspaceApi), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns, closed = messages.closedChannels)
        runBlocking {
            workspaces.refresh()
            conversations.refresh("team")
        }
        val job = SupervisorJob()
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, CoroutineScope(job + StandardTestDispatcher()))
        val about = ChannelInfoViewModel(
            workspaces, GroupMembership(SessionApi(api), SessionApi(api), sync, messages, tokens.signIns, EmptyCoroutineContext), conversations, tokens.signIns, messages.closedChannels,
        )
        // Refused with the whole channel, and a page is let in, until nobody asks any more.
        fun giveUp() {
            repeat(ClosedChannels.REFUSED_TRIES) {
                messages.reactions.refuse(id, ChannelAsk.PARTICIPANTS)
                messages.reactions.take(id, emptyList(), messages.reactions.nextMoment())
            }
            compose.waitForIdle()
            asked = 0
        }
        fun open(isShown: Boolean = true) {
            compose.runOnUiThread { compose.activity.setContent { if (isShown) ChannelInfoRoute(id, title = "Ada", onBack = {}, viewModel = about) } }
            compose.waitForIdle()
        }
        try {
            giveUp()
            open()
            assertEquals("opened", 1, asked)
            giveUp()
            compose.activityRule.scenario.recreate()
            open()
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            compose.waitForIdle()
            assertEquals("a rotation, the background", 0, asked)
            open(isShown = false)
            // Its model goes on without a screen, and that is no visit.
            messages.reactions.refuse(id, ChannelAsk.Press)
            compose.waitForIdle()
            messages.reactions.take(id, emptyList(), messages.reactions.nextMoment())
            compose.waitForIdle()
            assertEquals(0, asked)
            open()
            assertEquals("opened again", 1, asked)
        } finally {
            job.cancel()
        }
    }
}
