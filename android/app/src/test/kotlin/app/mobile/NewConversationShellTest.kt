package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.Button
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.lifecycle.SavedStateHandle
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import app.mobile.ui.feed.SavedTexts
import app.mobile.ui.chats.NewChannelViewModel
import app.mobile.tasks.ProjectRepository
import app.mobile.chats.NewChannels
import app.mobile.api.models.ChannelList200ResponseInner
import app.mobile.api.models.ChannelOpenDirectMessage200Response
import app.mobile.api.models.ChannelUpdate200Response
import app.mobile.auth.SessionApi
import app.mobile.chats.ChannelOpening
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.GroupMembership
import app.mobile.chats.MessageRepository
import app.mobile.chats.NewGroups
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.push.PendingPushOpen
import app.mobile.push.PushTarget
import app.mobile.ui.chats.MadeChannelHost
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.ui.chats.rememberChatsHost
import app.mobile.ui.feed.LocalOpenRequests
import app.mobile.ui.feed.OpenRequest
import app.mobile.ui.main.MainScaffold
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlin.coroutines.EmptyCoroutineContext

/** The shell and answers that come late (UL-625): a new conversation, a leave. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class NewConversationShellTest {
    @get:Rule
    val compose = createComposeRule()

    private val tokens = signedInStore()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team")) }
        members = { listOf(member("Ada"), member("Alan")) }
    }
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val channelsApi = FakeChannelsApi()
    private val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC") }
    private val conversationDao = FakeConversationDao()
    private val conversations = ConversationRepository(conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns)

    private val departed = DepartedChats()

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private fun shell(): ChatsViewModel {
        runBlocking { workspaces.refresh() }
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), tokens.signIns, NewGroups(SessionApi(channelsApi), tokens.signIns), departed)
        compose.setContent {
            val host = rememberChatsHost(viewModel)
            MainScaffold(
                chats = host.chats,
                profile = { Text("the profile") },
                openedChannel = host.opened,
                takeOpened = host.takeOpened,
                departed = host.departed,
                onDepartedClosed = host.onDepartedClosed,
                conversation = { id, _ -> Text("feed of $id") },
            )
        }
        compose.waitForIdle()
        return viewModel
    }

    private val made = mutableListOf<ChannelList200ResponseInner>()
    private var hasTaskSheet by mutableStateOf(false)
    private val savedMessages = listOf("general", "design").map { OpenRequest(idOf(it).toString(), 5) }

    private class ChannelShell(val chats: ChatsViewModel, val channels: NewChannelViewModel, val pushOpen: PendingPushOpen)

    /** The shell with "New channel" in it (UL-619). */
    private fun channelShell(): ChannelShell {
        workspaceApi.projects = { listOf(project("CORE"), project("WEB")) }
        channelsApi.createChannel = { ChannelUpdate200Response(archivedAt = null, description = "", id = idOf(it.name), name = it.name, type = "PUBLIC").also { made += channel(it.name) } }
        channelsApi.channels = { key -> if (key == "CORE") made.toList() else emptyList() }
        val projects = ProjectRepository()
        val listed = ConversationRepository(conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns, projects = projects)
        runBlocking { workspaces.refresh() }
        val pushOpen = PendingPushOpen()
        val chats = ChatsViewModel(workspaces, listed, FakeRealtime(), pushOpen, tokens.signIns, NewGroups(SessionApi(channelsApi), tokens.signIns), departed, projects)
        val channels = NewChannelViewModel(
            workspaces, listed, projects, NewChannels(SessionApi(channelsApi), tokens.signIns), pushOpen, tokens.signIns, SavedStateHandle(), SavedTexts(),
        )
        compose.setContent {
            val host = rememberChatsHost(chats, channels)
            MainScaffold(
                chats = host.chats,
                profile = { open -> Column { savedMessages.forEach { Button({ open(it) }) { Text("saved in ${it.channelId}") } } } },
                openedChannel = host.opened,
                takeOpened = host.takeOpened,
                departed = host.departed,
                onDepartedClosed = host.onDepartedClosed,
                onPlace = host.onPlace,
                onOpen = host.onOpen,
                onPick = host.onPick,
                tasks = { _, _, shell -> Button({ shell.open(OpenRequest(idOf("general").toString())) }) { Text("channel of a task") } },
                conversation = { id, _ ->
                    // As the feed does, once.
                    val requests = LocalOpenRequests.current
                    waiting = { requests?.waiting }
                    val at = remember(id) { if (takesRequests) requests?.take(id) else null }
                    Text("feed of $id")
                    Text("at $at")
                },
            )
            MadeChannelHost(channels, chats, hasOtherSheet = hasTaskSheet)
        }
        compose.waitForIdle()
        return ChannelShell(chats, channels, pushOpen)
    }

    private fun showsFeedOf(name: String) = compose.onNodeWithText("feed of ${idOf(name)}").assertExists()

    /** UL-619: the shell opens a channel that was just created, over whatever tab it is on. */
    @Test
    fun aCreatedChannelIsOpenedOnce() {
        val shell = channelShell()
        compose.onNodeWithContentDescription("New channel in Core").performClick()
        compose.runOnIdle {
            shell.channels.updateName("design")
            shell.channels.submit()
        }

        showsFeedOf("design")
        assertNull(shell.chats.opened.value)
        compose.onNodeWithText("created", substring = true).assertDoesNotExist()
    }

    /** UL-608: "Open original" and "Open" of a forwarded message go to a message, not to where the reader was. */
    @Test
    fun anOpeningWithAMessageAsksTheFeedForIt() {
        val shell = channelShell()
        compose.runOnIdle {
            shell.channels.start("CORE")
            shell.channels.updateName("design")
            shell.channels.submit()
        }
        showsFeedOf("design")
        val opening = compose.runOnIdle {
            val openings = shell.pushOpen.openings
            ChannelOpening(idOf("design").toString(), tokens.current.signIn, "team", openings.ask(), yields = true, seq = 7).also(openings::offer)
        }
        compose.runOnIdle { assertEquals(OpenRequest(opening.channelId, 7), waiting()) }
    }

    /** Both wait for the shell in the same frame; then another channel is created. */
    @Test
    fun aNotificationOfTheNewChannelIsAnsweredWithItAndNothingStaysBehind() {
        val shell = channelShell()
        val tapped = compose.runOnIdle {
            shell.channels.start("CORE")
            shell.channels.updateName("design")
            shell.channels.submit()
            assertEquals("the shell has not taken it yet", idOf("design").toString(), shell.chats.openedId)
            shell.pushOpen.set(PushTarget(workspace("team").id.toString(), idOf("design").toString()))
        }
        showsFeedOf("design")
        compose.onNodeWithText("created", substring = true).assertDoesNotExist()
        assertEquals(true, runBlocking { tapped.isOpen.await() })

        compose.runOnIdle {
            shell.channels.start("CORE")
            shell.channels.updateName("later")
            shell.channels.submit()
        }
        showsFeedOf("later")
        assertNull(shell.chats.opened.value)
    }

    @Test
    fun aNotificationOfAnotherChannelWinsAndTheNewOneIsTold() {
        val shell = channelShell()
        val tapped = compose.runOnIdle {
            shell.channels.start("CORE")
            shell.channels.updateName("design")
            shell.channels.submit()
            shell.pushOpen.set(PushTarget(workspace("team").id.toString(), idOf("general").toString()))
        }
        showsFeedOf("general")
        assertEquals(true, runBlocking { tapped.isOpen.await() })

        compose.onNodeWithText("Channel “design” created").assertExists()
        compose.onNodeWithText("Open").performClick()
        showsFeedOf("design")
        compose.onNodeWithText("Channel “design” created").assertDoesNotExist()
    }

    /** A notification led to the channel while its creation was out: told only if the user is somewhere else by then. */
    @Test
    fun aChannelThatWasOpenedAndLeftBeforeItsAnswerIsTold() {
        val shell = channelShell()
        for (isLeft in listOf(false, true)) {
            val name = "left $isLeft"
            val held = CompletableDeferred<Unit>()
            channelsApi.createChannel = {
                made += channel(it.name)
                held.await()
                ChannelUpdate200Response(archivedAt = null, description = "", id = idOf(it.name), name = it.name, type = "PUBLIC")
            }
            compose.runOnIdle {
                shell.channels.start("CORE")
                shell.channels.updateName(name)
                shell.channels.submit()
                shell.pushOpen.set(PushTarget(workspace("team").id.toString(), idOf(name).toString()))
            }
            showsFeedOf(name)
            if (isLeft) compose.onNodeWithText("Profile").performClick()
            compose.waitForIdle()
            compose.runOnIdle { held.complete(Unit) }
            compose.waitForIdle()
            val notice = compose.onNodeWithText("Channel “$name” created")
            if (isLeft) notice.assertExists() else notice.assertDoesNotExist()
        }
        compose.onNodeWithText("Open").performClick()
        showsFeedOf("left true")
    }

    @Test
    fun anOpeningThatIsOutOfDateWhenTheShellGetsToItOpensNothing() {
        val shell = channelShell()
        compose.runOnIdle {
            shell.channels.start("CORE")
            shell.channels.updateName("design")
            shell.channels.submit()
            assertEquals(idOf("design").toString(), shell.chats.openedId)
            shell.chats.leave()
        }
        compose.onNodeWithText("Channel “design” created").assertExists()
        compose.onNodeWithText("feed of", substring = true).assertDoesNotExist()
    }

    /** The list is slow to take the new row, and the user goes on. */
    @Test
    fun aNewChannelDoesNotTakeTheUserFromWhereTheyWentAndIsToldOnceNoSheetCoversIt() {
        for (way in listOf("tab", "channel sheet", "people sheet", "task sheet")) {
            val shell = if (way == "tab") channelShell().also { last = it } else last!!
            val held = CompletableDeferred<Unit>()
            conversationDao.beforeRows = { held.await() }
            compose.runOnIdle {
                shell.channels.start("CORE")
                shell.channels.updateName("n of $way")
                shell.channels.submit()
            }
            when (way) {
                "tab" -> compose.onNodeWithText("Profile").performClick()
                "task sheet" -> hasTaskSheet = true
                "channel sheet" -> compose.runOnIdle { shell.channels.start("WEB") }
                else -> compose.runOnIdle { shell.chats.startNewMessage() }
            }
            compose.waitForIdle()
            compose.runOnIdle { conversationDao.beforeRows = {}; held.complete(Unit) }
            compose.waitForIdle()

            compose.onNodeWithText("feed of", substring = true).assertDoesNotExist()
            val notice = compose.onNodeWithText("Channel “n of $way” created")
            if (way != "tab") notice.assertDoesNotExist()
            compose.runOnIdle {
                hasTaskSheet = false
                shell.channels.dismiss()
                shell.chats.dismissNewMessage()
            }
            notice.assertExists()
            compose.onNodeWithContentDescription("Close").performClick()
            notice.assertDoesNotExist()
        }
    }

    /** A notification tapped before the press is ready while the request is out: the shell shows it, and then what was asked for last. */
    @Test
    fun whatIsCreatedOpensOverAnOlderNotificationThatWasSlow() {
        val shell = channelShell()
        val openings = shell.pushOpen.openings
        for (kind in listOf("direct", "group", "channel")) {
            val held = CompletableDeferred<Unit>()
            channelsApi.open = { held.await(); ChannelOpenDirectMessage200Response(idOf("new $kind")) }
            channelsApi.create = { held.await(); ChannelOpenDirectMessage200Response(idOf("new $kind")) }
            channelsApi.createChannel = { held.await(); made += channel(it.name).copy(id = idOf("new $kind")); ChannelUpdate200Response(archivedAt = null, description = "", id = idOf("new $kind"), name = it.name, type = "PUBLIC") }
            val older = compose.runOnIdle { openings.ask() }
            compose.runOnIdle {
                if (kind == "channel") {
                    shell.channels.start("CORE")
                    shell.channels.updateName("design")
                    shell.channels.submit()
                } else {
                    shell.chats.startNewMessage()
                    (if (kind == "group") listOf("Ada", "Alan") else listOf("Ada")).forEach { shell.chats.togglePerson(idOf("user:$it").toString()) }
                    shell.chats.submitNewMessage()
                }
            }
            compose.runOnIdle { openings.offer(ChannelOpening(idOf("tapped $kind").toString(), tokens.signIns.current!!, "team", older)) }
            showsFeedOf("tapped $kind")
            // Nor is it a wish of the user that a conversation left elsewhere closes.
            compose.runOnIdle { departed.add(idOf("tapped $kind").toString()) }
            compose.onNodeWithText("feed of", substring = true).assertDoesNotExist()

            compose.runOnIdle { held.complete(Unit) }
            showsFeedOf("new $kind")
        }
    }

    private var waiting: () -> OpenRequest? = { null }
    private var takesRequests = true

    /** The channel of a task is asked for last in the same way. */
    @Test
    fun theChannelOfATaskIsNewerThanAnOlderNotification() {
        val openings = channelShell().pushOpen.openings
        val older = compose.runOnIdle { openings.ask() }
        compose.onNodeWithText("Tasks").performClick()
        compose.onNodeWithText("channel of a task").performClick()
        showsFeedOf("general")
        compose.runOnIdle { openings.offer(ChannelOpening(idOf("tapped").toString(), tokens.signIns.current!!, "team", older)) }
        showsFeedOf("general")
    }

    /** The feed has not come to it, and the user asked for something else: the message is not to wait for a later visit. */
    @Test
    fun anOpeningDropsTheSavedMessageThatWasNotTakenYet() {
        val shell = channelShell()
        takesRequests = false
        compose.onNodeWithText("Profile").performClick()
        openSaved("general")
        compose.runOnIdle { assertEquals(savedMessages[0], waiting()) }
        compose.runOnIdle { shell.pushOpen.set(PushTarget(workspace("team").id.toString(), idOf("design").toString())) }
        showsFeedOf("design")
        compose.runOnIdle { assertNull(waiting()) }
    }

    private fun openSaved(name: String) = compose.onNodeWithText("saved in ${idOf(name)}").performClick()

    /** A saved message (UL-606) was asked for last: an older notification or a channel still being created does not open over it. */
    @Test
    fun aSavedMessageIsNewerThanWhatWasStillOnItsWay() {
        val shell = channelShell()
        val openings = shell.pushOpen.openings
        val held = CompletableDeferred<Unit>()
        conversationDao.beforeRows = { held.await() }
        val answers = mutableListOf<Boolean>()
        val older = compose.runOnIdle { openings.ask() }
        compose.runOnIdle {
            shell.channels.start("CORE")
            shell.channels.updateName("fresh")
            shell.channels.submit()
        }
        compose.onNodeWithText("Profile").performClick()
        openSaved("general")
        showsFeedOf("general")
        compose.onNodeWithText("at 5").assertExists()

        // It would not even switch the workspace.
        compose.runOnIdle { assertTrue(openings.isOvertaken(older)) }
        compose.runOnIdle { openings.offer(ChannelOpening(idOf("tapped").toString(), tokens.signIns.current!!, "team", older) { answers += it }) }
        compose.runOnIdle { conversationDao.beforeRows = {}; held.complete(Unit) }
        showsFeedOf("general")
        assertEquals(listOf(false), answers)
        compose.onNodeWithText("Channel “fresh” created").assertExists()

        // What is asked for after it opens over it, at the end.
        compose.runOnIdle { shell.pushOpen.set(PushTarget(workspace("team").id.toString(), idOf("design").toString())) }
        showsFeedOf("design")
        compose.onNodeWithText("at null").assertExists()
    }

    /** The rows of the last workspace are still there under the name of the next one: a tap on one of them is not of the next. */
    @Test
    fun aRowOfTheLastWorkspacePicksThatOne() {
        workspaceApi.list = { listOf(workspace("team"), workspace("other")) }
        made += channel("general")
        val shell = channelShell()
        val openings = shell.pushOpen.openings
        val asked = compose.runOnIdle { openings.ask() }
        val held = CompletableDeferred<Unit>()
        conversationDao.beforeObserve = { held.await() }
        runBlocking { workspaces.switchTo("other") }
        compose.waitForIdle()
        compose.onNodeWithText("general").performClick()
        compose.runOnIdle {
            assertTrue(openings.isAdopted("team", asked))
            assertFalse(openings.isAdopted("other", asked))
        }
        held.complete(Unit)
    }

    /** The workspace is theirs by a conversation of its list, not by another tab nor by the way back. */
    @Test
    fun aConversationOfTheListIsPicked() {
        made += channel("general")
        val shell = channelShell()
        val openings = shell.pushOpen.openings
        var asked = compose.runOnIdle { openings.ask() }
        fun isPicked() = compose.runOnIdle { openings.isAdopted("team", asked) }
        compose.onNodeWithText("Profile").performClick()
        compose.onNodeWithText("Chats").performClick()
        assertFalse(isPicked())
        compose.onNodeWithText("general").performClick()
        showsFeedOf("general")
        assertTrue(isPicked())
        asked = compose.runOnIdle { openings.ask() }
        compose.onNodeWithText("Profile").performClick()
        compose.onNodeWithText("Chats").performClick()
        showsFeedOf("general")
        compose.onNodeWithContentDescription("Back").performClick()
        assertFalse(isPicked())
    }

    /** In the frame of the tap the shell has an older opening waiting. */
    @Test
    fun anOpeningThatWaitsGivesWayToASavedMessage() {
        val shell = channelShell()
        val openings = shell.pushOpen.openings
        val answers = mutableListOf<Boolean>()
        compose.onNodeWithText("Profile").performClick()
        compose.runOnUiThread {
            openings.offer(ChannelOpening(idOf("tapped").toString(), tokens.signIns.current!!, "team", openings.ask()) { answers += it })
            shell.chats.go()
        }
        compose.waitForIdle()
        compose.onNodeWithText("feed of", substring = true).assertDoesNotExist()
        assertEquals(listOf(false), answers)
    }

    /** The notice stands over the Saved list: "Open" is the newer wish, and the saved message of that channel is as good. */
    @Test
    fun theNoticeOfANewChannelOverTheSavedList() {
        val shell = channelShell()
        for (way in listOf("notice", "saved message")) {
            made.clear()
            val held = CompletableDeferred<Unit>()
            conversationDao.beforeRows = { held.await() }
            compose.runOnIdle {
                shell.channels.start("CORE")
                shell.channels.updateName("design")
                shell.channels.submit()
            }
            compose.onNodeWithText("Profile").performClick()
            compose.runOnIdle { conversationDao.beforeRows = {}; held.complete(Unit) }
            val notice = compose.onNodeWithText("Channel “design” created")
            notice.assertExists()
            compose.onNodeWithText("feed of", substring = true).assertDoesNotExist()
            if (way == "notice") compose.onNodeWithText("Open").performClick() else openSaved("design")
            showsFeedOf("design")
            compose.onNodeWithText(if (way == "notice") "at null" else "at 5").assertExists()
            notice.assertDoesNotExist()

            // Back leads to the list of chats, and the message is not asked for again.
            compose.onNodeWithContentDescription("Back").performClick()
            compose.onNodeWithText("feed of", substring = true).assertDoesNotExist()
        }
    }

    private var last: ChannelShell? = null

    private fun leavesTheUserWhereTheyWent(vararg picked: String) {
        val viewModel = shell()
        val held = CompletableDeferred<Unit>()
        conversationDao.beforeReplace = { held.await() }
        compose.runOnIdle {
            viewModel.startNewMessage()
            picked.forEach { viewModel.togglePerson(idOf("user:$it").toString()) }
            viewModel.submitNewMessage()
        }
        compose.waitForIdle()

        // The list is still being read: the user goes elsewhere.
        compose.onNodeWithText("Profile").performClick()
        compose.waitForIdle()
        held.complete(Unit)
        compose.waitForIdle()

        compose.onNodeWithText("the profile").assertExists()
    }

    private fun leaveWith(open: String): GroupMembership {
        val viewModel = shell()
        val messages = MessageRepository(FakeMessageDao(conversationDao), SessionApi(FakeMessagesApi()), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 0L }, tokens.signIns, departed)
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, CoroutineScope(SupervisorJob() + StandardTestDispatcher(TestCoroutineScheduler())))
        compose.runOnIdle { viewModel.startNewMessage() }
        compose.runOnIdle {
            viewModel.togglePerson(idOf("user:$open").toString())
            viewModel.submitNewMessage()
        }
        compose.onNodeWithText("feed of ${idOf("dm:${idOf("user:$open")}")}").assertExists()
        return GroupMembership(SessionApi(channelsApi), SessionApi(channelsApi), sync, messages, tokens.signIns, EmptyCoroutineContext)
    }

    /** The user went back from "About channel" to the chat while the leave was out. */
    @Test
    fun aConfirmedLeaveClosesItsChat() {
        val membership = leaveWith("Ada")

        compose.runOnIdle { runBlocking { membership.leave("team", idOf("dm:${idOf("user:Ada")}").toString()) } }

        compose.onNodeWithText("feed of", substring = true).assertDoesNotExist()
        assertEquals(emptySet<String>(), departed.ids.value)
    }

    @Test
    fun aConfirmedLeaveClosesNoOtherChat() {
        val membership = leaveWith("Ada")

        compose.runOnIdle { runBlocking { membership.leave("team", "other") } }

        compose.onNodeWithText("feed of", substring = true).assertExists()
    }

    @Test
    fun aNewGroupWhoseListIsSlowDoesNotTakeTheUserBack() = leavesTheUserWhereTheyWent("Ada", "Alan")

    @Test
    fun aDirectMessageWhoseListIsSlowDoesNotTakeTheUserBack() = leavesTheUserWhereTheyWent("Ada")
}
