package app.mobile

import app.mobile.auth.Tokens
import kotlinx.coroutines.flow.MutableStateFlow
import app.mobile.files.UploadState
import app.mobile.files.UploadItem
import app.mobile.chats.ThreadItems
import app.mobile.chats.Unsent
import app.mobile.chats.DepartedChats
import app.mobile.api.models.ChannelGetById200Response
import app.mobile.api.models.ChannelOpenDirectMessage200Response
import app.mobile.auth.SessionApi
import app.mobile.data.local.ConversationKind
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ConversationRepository
import app.mobile.chats.GroupMembership
import app.mobile.chats.LeaveResult
import app.mobile.chats.MessageRepository
import app.mobile.chats.NewGroups
import app.mobile.chats.OpenResult
import app.mobile.chats.Participant
import app.mobile.chats.SendResult
import app.mobile.data.Clock
import app.mobile.data.local.CurrentUserEntity
import app.mobile.data.local.MessageStatus
import app.mobile.push.PendingPushOpen
import app.mobile.push.PushTarget
import app.mobile.ui.chats.ChannelInfoState
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.chats.ChannelInfoViewModel
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.ui.chats.GroupNotice
import app.mobile.ui.chats.NewMessageState
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import kotlin.coroutines.EmptyCoroutineContext

/** Group conversations: who the "New message" button asks for what, and leaving (UL-625). */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupConversationsTest {
    private val tokens = signedInStore()
    private val currentWorkspace = MemoryCurrentWorkspaceStore()
    private val workspaceApi = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team"), workspace("other")) }
        members = { people.map { member(it) } }
    }
    private var people = listOf("Ada", "Alan", "Grace")
    private val workspaces = WorkspaceRepository(FakeWorkspaceDao(), currentWorkspace, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    private val channelsApi = FakeChannelsApi()
    private val users = FakeCurrentUserDao().apply {
        user.value = CurrentUserEntity(ME.toString(), "me@example.com", "Me", true, null, "UTC")
    }
    private val conversationDao = FakeConversationDao()
    private val access = ChannelAccess()
    private val conversations = ConversationRepository(conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns, access)
    private val messageDao = FakeMessageDao(conversationDao)
    private val messagesApi = FakeMessagesApi()
    private val departed = DepartedChats()
    private val messages = MessageRepository(messageDao, SessionApi(messagesApi), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 1_765_000_000_000L }, tokens.signIns, departed)

    /** Its background work never runs: what a test sees removed, the leave itself removed. */
    private val syncJob = SupervisorJob()
    private val sync = RealtimeSync(
        messages, conversations, workspaces, tokens.signIns,
        CoroutineScope(syncJob + StandardTestDispatcher(TestCoroutineScheduler())),
    )
    private val membership = GroupMembership(SessionApi(channelsApi), SessionApi(channelsApi), sync, messages, tokens.signIns, EmptyCoroutineContext)

    private val group = groupConversation("Ada", "Alan")
    private val groupId = group.channelId.toString()

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun tearDown() {
        syncJob.cancel()
        Dispatchers.resetMain()
    }

    private fun id(name: String) = idOf("user:$name").toString()

    private suspend fun TestScope.picker(vararg picked: String): ChatsViewModel {
        workspaces.refresh()
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), tokens.signIns, NewGroups(SessionApi(channelsApi), tokens.signIns), DepartedChats())
        advanceUntilIdle()
        viewModel.startNewMessage()
        advanceUntilIdle()
        picked.forEach { viewModel.togglePerson(id(it)) }
        return viewModel
    }

    private val ChatsViewModel.ready get() = newMessage.value as NewMessageState.Ready

    @Test
    fun nobodyPickedAsksForNothing() = runTest {
        val viewModel = picker()

        assertFalse(viewModel.ready.canSubmit)
        viewModel.submitNewMessage()
        advanceUntilIdle()

        assertTrue(channelsApi.opened.isEmpty())
        assertTrue(channelsApi.created.isEmpty())
    }

    @Test
    fun onePersonIsADirectMessageAndNeverAGroup() = runTest {
        val viewModel = picker("Ada")

        assertFalse(viewModel.ready.isGroup)
        viewModel.submitNewMessage()
        advanceUntilIdle()

        assertEquals(listOf("team" to idOf("user:Ada")), channelsApi.opened)
        assertTrue(channelsApi.created.isEmpty())
    }

    @Test
    fun twoPeopleAreAGroupThatIsOpenedAndListed() = runTest {
        var reads = 0
        channelsApi.groups = {
            reads++
            listOf(group)
        }
        channelsApi.create = { ChannelOpenDirectMessage200Response(group.channelId) }
        val viewModel = picker("Ada", "Alan")
        val readBefore = reads

        assertTrue(viewModel.ready.isGroup)
        viewModel.submitNewMessage()
        advanceUntilIdle()

        assertEquals(listOf("team" to listOf(idOf("user:Ada"), idOf("user:Alan"))), channelsApi.created)
        assertTrue(channelsApi.opened.isEmpty())
        assertEquals(readBefore + 1, reads)
        assertEquals(groupId, viewModel.openedId)
        assertNull(viewModel.newMessage.value)
    }

    @Test
    fun aListThatFailsAfterTheGroupWasMadeStillOpensIt() = runTest {
        val viewModel = picker("Ada", "Alan")
        channelsApi.groups = { throw IOException("offline") }

        viewModel.submitNewMessage()
        advanceUntilIdle()

        assertEquals(idOf("group:new").toString(), viewModel.openedId)
    }

    @Test
    fun fortyNineOthersAreAllowedAndFiftyAreNot() = runTest {
        people = (1..50).map { "P$it" }
        val viewModel = picker(*people.take(49).toTypedArray())
        assertTrue(viewModel.ready.canSubmit)

        viewModel.togglePerson(id("P50"))

        assertFalse(viewModel.ready.canSubmit)
        viewModel.submitNewMessage()
        advanceUntilIdle()
        assertTrue(channelsApi.created.isEmpty())
    }

    @Test
    fun aSearchNarrowsTheRowsAndKeepsTheHiddenPeoplePicked() = runTest {
        val viewModel = picker("Ada")

        viewModel.searchPeople("gra")

        assertEquals(listOf("Grace"), viewModel.ready.shown.map { it.name })
        assertEquals(setOf(id("Ada")), viewModel.ready.picked)
    }

    @Test
    fun aPersonIsUntickedByASecondTap() = runTest {
        val viewModel = picker("Ada", "Alan")

        viewModel.togglePerson(id("Alan"))

        assertEquals(setOf(id("Ada")), viewModel.ready.picked)
    }

    @Test
    fun oneselfIsNotOfferedInAnyCase() = runTest {
        users.user.value = users.user.value?.copy(id = ME.toString().uppercase())
        workspaceApi.members = { listOf(member("Me"), member("Ada")) }

        assertEquals(listOf("Ada"), conversations.members("team").map { it.name })
    }

    @Test
    fun aSecondTapWhileTheGroupIsAskedForSendsNothing() = runTest {
        val release = CompletableDeferred<Unit>()
        channelsApi.create = {
            release.await()
            ChannelOpenDirectMessage200Response(group.channelId)
        }
        val viewModel = picker("Ada", "Alan")

        viewModel.submitNewMessage()
        viewModel.submitNewMessage()
        viewModel.togglePerson(id("Grace"))
        runCurrent()

        assertEquals(1, channelsApi.created.size)
        assertEquals(setOf(id("Ada"), id("Alan")), viewModel.ready.picked)
        release.complete(Unit)
    }

    @Test
    fun closingTheSheetWhileAGroupIsAskedForDoesNotLetASecondOneBeSent() = runTest {
        val release = CompletableDeferred<Unit>()
        channelsApi.create = {
            release.await()
            throw SocketTimeoutException()
        }
        val viewModel = picker("Ada", "Alan")
        viewModel.submitNewMessage()

        viewModel.dismissNewMessage()
        viewModel.startNewMessage()
        runCurrent()
        viewModel.togglePerson(id("Ada"))
        viewModel.togglePerson(id("Alan"))
        viewModel.submitNewMessage()
        runCurrent()

        assertEquals(1, channelsApi.created.size)
        release.complete(Unit)
        advanceUntilIdle()
        // The warning is there to be seen, and the sheet can be closed again.
        assertEquals(GroupNotice.MayExist, viewModel.ready.notice)
        viewModel.dismissNewMessage()
        assertNull(viewModel.newMessage.value)
    }

    @Test
    fun theSheetIsReleasedWhenThePostEndsNotWhenTheListIsRead() = runTest {
        val held = CompletableDeferred<Unit>()
        channelsApi.create = { throw SocketTimeoutException() }
        val viewModel = picker("Ada", "Alan")
        workspaceApi.projects = { emptyList() }
        channelsApi.channels = { emptyList() }
        conversationDao.beforeReplace = { held.await() }

        viewModel.submitNewMessage()
        advanceUntilIdle()

        assertFalse(viewModel.ready.creating)
        viewModel.dismissNewMessage()
        assertNull(viewModel.newMessage.value)
        held.complete(Unit)
    }

    @Test
    fun aCreatedGroupIsOpenedBeforeTheListIsRead() = runTest {
        val held = CompletableDeferred<Unit>()
        val viewModel = picker("Ada", "Alan")
        conversationDao.beforeReplace = { held.await() }

        viewModel.submitNewMessage()
        advanceUntilIdle()

        assertNull(viewModel.newMessage.value)
        assertEquals(idOf("group:new").toString(), viewModel.openedId)
        held.complete(Unit)
    }

    /** For a direct message and for a group: a newer wish, and a removal noticed while the request was out. */
    @Test
    fun whatIsCreatedOpensOnlyIfNothingNewerWasAskedForAndTheUserIsStillInIt() = runTest {
        for (picked in listOf(listOf("Ada"), listOf("Ada", "Alan"))) for (event in listOf("nothing", "wish", "removal")) {
            val where = "${picked.size} $event"
            val release = CompletableDeferred<Unit>()
            channelsApi.open = { release.await(); ChannelOpenDirectMessage200Response(group.channelId) }
            channelsApi.create = { release.await(); ChannelOpenDirectMessage200Response(group.channelId) }
            conversationDao.clear()
            val pushOpen = PendingPushOpen()
            workspaces.refresh()
            val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), pushOpen, tokens.signIns, NewGroups(SessionApi(channelsApi), tokens.signIns), DepartedChats())
            advanceUntilIdle()
            viewModel.startNewMessage()
            runCurrent()
            picked.forEach { viewModel.togglePerson(id(it)) }
            viewModel.submitNewMessage()
            runCurrent()
            when (event) {
                "wish" -> pushOpen.openings.ask()
                "removal" -> conversations.removeChannels(listOf(groupId))
            }
            release.complete(Unit)
            runCurrent()

            assertEquals(where, groupId.takeIf { event == "nothing" }, viewModel.openedId)
            assertNull(where, viewModel.newMessage.value)
        }
    }

    /** The sheet is locked then, but a tapped notification opens its conversation under it. */
    @Test
    fun aNotificationTappedWhileTheGroupIsAskedForIsNotReplacedByIt() = runTest {
        val release = CompletableDeferred<Unit>()
        channelsApi.create = {
            release.await()
            ChannelOpenDirectMessage200Response(group.channelId)
        }
        val pushOpen = PendingPushOpen()
        workspaces.refresh()
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), pushOpen, tokens.signIns, NewGroups(SessionApi(channelsApi), tokens.signIns), DepartedChats())
        advanceUntilIdle()
        viewModel.startNewMessage()
        runCurrent()
        viewModel.togglePerson(id("Ada"))
        viewModel.togglePerson(id("Alan"))
        viewModel.submitNewMessage()

        pushOpen.set(PushTarget(workspace("team").id.toString(), "tapped"))
        runCurrent()
        assertEquals("tapped", viewModel.openedId)
        viewModel.showOpened()
        release.complete(Unit)
        advanceUntilIdle()

        assertNull(viewModel.openedId)
        assertNull(viewModel.newMessage.value)
    }

    @Test
    fun aProxyThatGaveUpOnTheGroupPostMayHaveLeftItCreated() = runTest {
        val viewModel = picker("Ada", "Alan")
        for (code in listOf(408, 500, 504)) {
            channelsApi.create = { throw httpError(code) }
            viewModel.submitNewMessage()
            advanceUntilIdle()
            assertEquals("$code", GroupNotice.MayExist, viewModel.ready.notice)
        }
    }

    @Test
    fun aWorkspaceSwitchAndASignOutCloseTheSheetWhileAGroupIsAskedFor() = runTest {
        channelsApi.create = {
            CompletableDeferred<Unit>().await()
            error("never")
        }
        val viewModel = picker("Ada", "Alan")
        viewModel.submitNewMessage()

        currentWorkspace.set("other")
        advanceUntilIdle()
        assertNull(viewModel.newMessage.value)

        viewModel.startNewMessage()
        advanceUntilIdle()
        viewModel.togglePerson(id("Ada"))
        viewModel.togglePerson(id("Alan"))
        viewModel.submitNewMessage()
        tokens.save(null)
        advanceUntilIdle()
        assertNull(viewModel.newMessage.value)
    }

    /** As on a device whose lists never loaded: no row is made up to stand for the new group. */
    @Test
    fun aListThatNeverLoadedKeepsItsErrorAfterACreate() = runTest {
        workspaceApi.projects = { throw IOException("offline") }
        val viewModel = picker("Ada", "Alan")

        viewModel.submitNewMessage()
        advanceUntilIdle()

        assertTrue(viewModel.syncFailed.value)
        // Only what is known of the new group, until a list comes.
        assertEquals(listOf(idOf("group:new").toString()), listed())
    }

    /** Refused once, so that the people are being read again when [hold] is reached. */
    private suspend fun TestScope.refusedWithTheReloadHeld(hold: suspend () -> Unit): ChatsViewModel {
        channelsApi.create = { throw httpError(404) }
        val viewModel = picker("Ada", "Alan")
        workspaceApi.beforeMembers = hold
        viewModel.submitNewMessage()
        runCurrent()
        workspaceApi.beforeMembers = {}
        return viewModel
    }

    private suspend fun TestScope.pickerOfTheOtherWorkspace(viewModel: ChatsViewModel) {
        currentWorkspace.set("other")
        advanceUntilIdle()
        people = listOf("Zoe", "Yan")
        viewModel.startNewMessage()
        advanceUntilIdle()
        viewModel.togglePerson(id("Zoe"))
    }

    @Test
    fun aSecondSubmissionStopsTheReloadOfTheFirst() = runTest {
        var stopped = false
        val viewModel = refusedWithTheReloadHeld {
            try {
                awaitCancellation()
            } finally {
                stopped = true
            }
        }
        assertFalse(stopped)
        channelsApi.create = { awaitCancellation() }

        viewModel.submitNewMessage()
        runCurrent()

        assertTrue(stopped)
    }

    /** An answer that no cancellation stops: the picker it was asked for is what drops it. */
    @Test
    fun thePeopleOfAnotherWorkspaceNeverReachThePicker() = runTest {
        val held = CompletableDeferred<Unit>()
        val viewModel = refusedWithTheReloadHeld { withContext(NonCancellable) { held.await() } }
        // Refused again: the first read is no longer the picker's tracked request.
        viewModel.submitNewMessage()
        advanceUntilIdle()
        pickerOfTheOtherWorkspace(viewModel)

        // What the held read answers with.
        people = listOf("Ada")
        held.complete(Unit)
        advanceUntilIdle()

        assertEquals(listOf("Zoe", "Yan").sorted(), viewModel.ready.members.map { it.name }.sorted())
        assertEquals(setOf(id("Zoe")), viewModel.ready.picked)
    }

    @Test
    fun aFirstReadThatOutlivesItsPickerIsDropped() = runTest {
        workspaces.refresh()
        val held = CompletableDeferred<Unit>()
        workspaceApi.beforeMembers = { withContext(NonCancellable) { held.await() } }
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), tokens.signIns, NewGroups(SessionApi(channelsApi), tokens.signIns), DepartedChats())
        advanceUntilIdle()
        viewModel.startNewMessage()

        viewModel.dismissNewMessage()
        held.complete(Unit)
        advanceUntilIdle()

        assertNull(viewModel.newMessage.value)
    }

    /** A POST still waiting for its turn counts too: the client's own limit has not started then. */
    @Test
    fun theGroupPostIsGivenUpAfterHalfAMinuteAsPossiblyCreated() = runTest {
        channelsApi.create = { awaitCancellation() }
        val viewModel = picker("Ada", "Alan")
        viewModel.submitNewMessage()

        advanceTimeBy(29_000)
        assertTrue(viewModel.ready.creating)
        advanceTimeBy(2_000)

        assertEquals(GroupNotice.MayExist, viewModel.ready.notice)
        assertFalse(viewModel.ready.creating)
        assertEquals(1, channelsApi.created.size)
    }

    @Test
    fun theLeavePostGoesThroughTheClientThatNeverResends() = runTest {
        inTheGroup()
        val once = FakeChannelsApi()

        GroupMembership(SessionApi(channelsApi), SessionApi(once), sync, messages, tokens.signIns, EmptyCoroutineContext).leave("team", groupId)

        assertEquals(1, once.leftChannels.size)
        assertTrue(channelsApi.leftChannels.isEmpty())
    }

    /** The leave worked, its answer and the event were lost, and the list no longer has the group. */
    @Test
    fun aFailedLeaveOfAGroupGoneFromTheListKeepsTheScreenForAnotherTry() = runTest {
        inTheGroup()
        groupAnswers()
        val release = CompletableDeferred<Unit>()
        channelsApi.leave = {
            release.await()
            throw SocketTimeoutException()
        }
        val viewModel = infoScreen()
        viewModel.load(groupId)
        runCurrent()
        viewModel.leave()
        runCurrent()

        channelsApi.byId = { throw IOException("offline") }
        channelsApi.groups = { emptyList() }
        conversations.refresh("team")
        viewModel.load(groupId)
        runCurrent()
        release.complete(Unit)
        advanceUntilIdle()
        // The title went with the row: the screen reads again.
        viewModel.load(groupId)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.leaveFailed)
        assertFalse(viewModel.state.value.closed)
        assertEquals(listOf("unsent"), bodies())

        channelsApi.leave = { throw notFound() }
        viewModel.leave()
        advanceUntilIdle()

        assertTrue(viewModel.state.value.left)
        assertGone()
    }

    private suspend fun TestScope.failedLeave(): ChannelInfoViewModel {
        inTheGroup()
        groupAnswers()
        val viewModel = infoScreen()
        viewModel.load(groupId)
        advanceUntilIdle()
        channelsApi.byId = { throw IOException("offline") }
        viewModel.leave()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.leaveFailed)
        return viewModel
    }

    /** The list has dropped the row before, so the removal changes no title that would load again. */
    @Test
    fun aRemovalAfterAFailedLeaveClosesTheScreenByItself() = runTest {
        channelsApi.leave = {
            channelsApi.groups = { emptyList() }
            conversations.refresh("team")
            throw SocketTimeoutException()
        }
        val viewModel = failedLeave()
        assertFalse(viewModel.state.value.closed)

        removedByTheServer()
        advanceUntilIdle()

        assertTrue(viewModel.state.value.closed)
    }

    /** An empty device alone is no removal: the leave may have failed. */
    @Test
    fun aFailedLeaveOfAGroupWithoutMessagesKeepsTheScreenForAnotherTry() = runTest {
        workspaces.refresh()
        channelsApi.groups = { listOf(group) }
        conversations.refresh("team")
        groupAnswers()
        channelsApi.leave = {
            channelsApi.groups = { emptyList() }
            conversations.refresh("team")
            throw SocketTimeoutException()
        }
        val viewModel = infoScreen()
        viewModel.load(groupId)
        advanceUntilIdle()
        channelsApi.byId = { throw IOException("offline") }

        viewModel.leave()
        advanceUntilIdle()

        assertTrue(viewModel.state.value.leaveFailed)
        assertFalse(viewModel.state.value.closed)
    }

    @Test
    fun aLaterRemovalThatCouldNotDeleteKeepsTheScreenForAnotherTry() = runTest {
        channelsApi.leave = { throw SocketTimeoutException() }
        val viewModel = failedLeave()

        messageDao.deleteChannelFailure = IllegalStateException("disk")
        assertTrue(runCatching { removedByTheServer() }.isFailure)
        messageDao.deleteChannelFailure = null
        channelsApi.groups = { emptyList() }
        conversations.refresh("team")
        viewModel.load(groupId)
        advanceUntilIdle()
        assertFalse(viewModel.state.value.closed)
        assertEquals(listOf("unsent"), bodies())

        channelsApi.leave = { throw notFound() }
        viewModel.leave()
        advanceUntilIdle()

        assertTrue(viewModel.state.value.left)
        assertGone()
    }

    /** That removal is part of the failure: what it could not delete waits for another try. */
    @Test
    fun aRemovalBeforeTheLeaveFailedKeepsTheScreenForAnotherTry() = runTest {
        channelsApi.leave = {
            messageDao.deleteChannelFailure = IllegalStateException("disk")
            assertTrue(runCatching { removedByTheServer() }.isFailure)
            messageDao.deleteChannelFailure = null
            channelsApi.groups = { emptyList() }
            conversations.refresh("team")
            throw SocketTimeoutException()
        }
        val viewModel = failedLeave()

        viewModel.load(groupId)
        advanceUntilIdle()

        assertFalse(viewModel.state.value.closed)
        assertTrue(viewModel.state.value.leaveFailed)
    }

    @Test
    fun aFailedLeaveDoesNotKeepTheScreenInAnotherWorkspace() = runTest {
        inTheGroup()
        groupAnswers()
        channelsApi.leave = { throw httpError(403) }
        val viewModel = infoScreen()
        viewModel.load(groupId)
        advanceUntilIdle()
        viewModel.leave()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.leaveFailed)

        currentWorkspace.set("other")
        viewModel.load(groupId)
        advanceUntilIdle()

        assertTrue(viewModel.state.value.closed)
    }

    @Test
    fun aTimeoutSaysTheGroupMayExistReadsTheListOnceAndDoesNotAskAgain() = runTest {
        var reads = 0
        channelsApi.groups = {
            reads++
            emptyList()
        }
        channelsApi.create = { throw SocketTimeoutException() }
        val viewModel = picker("Ada", "Alan")
        val readBefore = reads

        viewModel.submitNewMessage()
        advanceUntilIdle()

        assertEquals(GroupNotice.MayExist, viewModel.ready.notice)
        assertEquals(1, channelsApi.created.size)
        assertEquals(readBefore + 1, reads)
        assertNull(viewModel.openedId)
    }

    @Test
    fun aServerErrorMayHaveCreatedTheGroupAndNoNetworkCannotHave() = runTest {
        val viewModel = picker("Ada", "Alan")
        channelsApi.create = { throw httpError(502) }
        viewModel.submitNewMessage()
        advanceUntilIdle()
        assertEquals(GroupNotice.MayExist, viewModel.ready.notice)

        channelsApi.create = { throw UnknownHostException() }
        viewModel.submitNewMessage()
        advanceUntilIdle()
        assertEquals(OpenResult.Offline, viewModel.ready.failed)
    }

    @Test
    fun aRefusedGroupReadsThePeopleAgainAndUnticksTheOnesWhoLeft() = runTest {
        channelsApi.create = { throw httpError(404) }
        val viewModel = picker("Ada", "Alan")
        people = listOf("Ada", "Grace")

        viewModel.submitNewMessage()
        advanceUntilIdle()

        assertEquals(OpenResult.GroupRefused, viewModel.ready.failed)
        assertEquals(listOf("Ada", "Grace"), viewModel.ready.members.map { it.name })
        assertEquals(setOf(id("Ada")), viewModel.ready.picked)
        assertFalse(viewModel.ready.opening)
    }

    @Test
    fun aSignOutWhileTheGroupIsAskedForOpensAndReadsNothing() = runTest {
        var reads = 0
        channelsApi.groups = {
            reads++
            emptyList()
        }
        val release = CompletableDeferred<Unit>()
        channelsApi.create = {
            release.await()
            ChannelOpenDirectMessage200Response(group.channelId)
        }
        val viewModel = picker("Ada", "Alan")
        viewModel.submitNewMessage()
        val readBefore = reads

        tokens.save(null)
        release.complete(Unit)
        advanceUntilIdle()

        assertNull(viewModel.openedId)
        assertNull(viewModel.newMessage.value)
        assertEquals(readBefore, reads)
    }

    @Test
    fun aWorkspaceSwitchWhileTheGroupIsAskedForOpensNothing() = runTest {
        val release = CompletableDeferred<Unit>()
        channelsApi.create = {
            release.await()
            ChannelOpenDirectMessage200Response(group.channelId)
        }
        val viewModel = picker("Ada", "Alan")
        viewModel.submitNewMessage()

        currentWorkspace.set("other")
        advanceUntilIdle()
        release.complete(Unit)
        advanceUntilIdle()

        assertNull(viewModel.openedId)
        assertNull(viewModel.newMessage.value)
    }

    /** The group listed, with a stored message and an unsent one. */
    private suspend fun inTheGroup() {
        // The shell has closed the chat of a leave before this one.
        departed.closed(departed.ids.value)
        workspaces.refresh()
        channelsApi.groups = { listOf(group) }
        conversations.refresh("team")
        messagesApi.server += serverMessage(1)
        messages.send(groupId, "unsent")
        assertEquals(1, messageDao.messages.value.size)
    }

    private suspend fun listed() = conversations.observe("team").first().map { it.id }

    private suspend fun assertGone() {
        assertEquals(emptyList<String>(), listed())
        assertTrue(messageDao.messages.value.isEmpty())
    }

    private suspend fun assertKept() {
        assertEquals(listOf(groupId), listed())
        assertEquals(1, messageDao.messages.value.size)
    }

    @Test
    fun aListAskedForBeforeTheLeaveDoesNotBringTheGroupBack() = runTest {
        inTheGroup()
        val release = CompletableDeferred<Unit>()
        channelsApi.groups = { listOf(group, group.copy(channelId = idOf("group:other"))) }
        channelsApi.beforeGroups = { release.await() }
        val stale = launch { conversations.refresh("team") }
        runCurrent()
        channelsApi.beforeGroups = {}
        channelsApi.groups = { listOf(group) }
        assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))

        release.complete(Unit)
        stale.join()

        assertEquals(listOf(idOf("group:other").toString()), listed())
        // Invited again: a list asked for afterwards shows it.
        conversations.refresh("team")
        assertEquals(listOf(groupId), listed())
    }

    @Test
    fun aNewGroupWhoseListCannotBeReadHasItsNameAndKind() = runTest {
        workspaceApi.projects = { throw IOException("offline") }
        val viewModel = picker("Ada", "Alan")

        viewModel.submitNewMessage()
        advanceUntilIdle()

        assertEquals(
            listOf("Ada, Alan" to ConversationKind.GROUP),
            conversations.observe("team").first().map { it.name to it.kind },
        )
    }

    /** The answer of a list asked for before the group was made does not have it. */
    @Test
    fun anOlderListDoesNotTakeTheNewGroupAway() = runTest {
        val release = CompletableDeferred<Unit>()
        workspaces.refresh()
        channelsApi.beforeGroups = { release.await() }
        val stale = launch { conversations.refresh("team") }
        runCurrent()

        conversations.addCreated("team", groupId, ConversationKind.GROUP, "Ada, Alan")
        release.complete(Unit)
        stale.join()

        assertEquals(listOf(groupId), listed())
        channelsApi.beforeGroups = {}
        conversations.refresh("team")
        assertEquals(emptyList<String>(), listed())
    }

    @Test
    fun leavingRemovesTheRowAndTheUnsentMessagesAndTheLaterEventDoesNothing() = runTest {
        inTheGroup()
        val before = messages.removals(groupId)

        assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))

        assertGone()
        // A window read before the leave never joins, as after the server's removal.
        assertTrue(messages.removals(groupId) > before)
        sync.onEvent(RealtimeSync.CHANNEL_REMOVED, buildJsonObject { put("channelIds", buildJsonArray { add(groupId) }) })
        assertGone()
        assertEquals(listOf("team" to group.channelId), channelsApi.leftChannels)
    }

    @Test
    fun aRefusedLeaveKeepsEverything() = runTest {
        inTheGroup()
        channelsApi.leave = { throw httpError(403) }
        // Not asked after a clear refusal: a list without the group must not count.
        channelsApi.groups = { emptyList() }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

        assertKept()
    }

    @Test
    fun aNotFoundMeansTheUserIsOutAlready() = runTest {
        inTheGroup()
        channelsApi.leave = { throw notFound() }
        // Not asked about the group: the code says it.
        channelsApi.byId = { throw AssertionError("asked") }

        assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))

        assertGone()
    }

    private fun notFound() = httpError(404, """{"code":"channel.not_found"}""")

    /** Answers that say nothing about the leave. */
    private val unclear: List<() -> Exception> = listOf(
        { httpError(404, "<html>no route</html>") }, { httpError(404) }, { bareError(403) }, { httpError(408) }, { httpError(502) },
        { SocketTimeoutException() }, { IOException("offline") },
    )

    @Test
    fun afterARefusalOrAnUnclearAnswerAGroupThatAListLacksForAMomentKeepsItsUnsentMessages() = runTest {
        inTheGroup()
        groupAnswers()
        for (answer in unclear + { httpError(403) }) {
            channelsApi.leave = { throw answer() }
            channelsApi.groups = { emptyList() }

            assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))
            conversations.refresh("team")
            assertEquals(emptyList<String>(), listed())
            assertEquals(listOf("unsent"), bodies())

            channelsApi.groups = { listOf(group) }
            conversations.refresh("team")
            assertKept()
        }
        assertTrue(departed.ids.value.isEmpty())
        assertEquals(unclear.size + 1, channelsApi.leftChannels.size)
    }

    @Test
    fun afterAnUnclearAnswerAGroupThatIsNotFoundIsALeaveWithoutASecondPost() = runTest {
        // Still in the list: the group's own answer counts.
        for ((index, answer) in unclear.withIndex()) {
            inTheGroup()
            channelsApi.leave = { throw answer() }
            channelsApi.byId = { throw notFound() }

            assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))

            assertGone()
            assertEquals(index + 1, channelsApi.leftChannels.size)
        }
    }

    @Test
    fun aGroupThatCannotBeReadAfterAnUnclearAnswerIsKept() = runTest {
        inTheGroup()
        channelsApi.leave = { throw SocketTimeoutException() }
        channelsApi.groups = { emptyList() }
        for (answer in unclear) {
            channelsApi.byId = { throw answer() }

            assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

            assertKept()
        }
    }

    private suspend fun removedByTheServer() =
        sync.onEvent(RealtimeSync.CHANNEL_REMOVED, buildJsonObject { put("channelIds", buildJsonArray { add(groupId) }) })

    /** Removed, added again, and a new message waits there. */
    private suspend fun removedAndBack() {
        removedByTheServer()
        assertGone()
        conversations.refresh("team")
        messages.send(groupId, "after the return")
    }

    private fun bodies() = messageDao.messages.value.map { it.body }

    @Test
    fun aLateNotFoundOfTheLeaveKeepsWhatWasWrittenAfterTheReturn() = runTest {
        inTheGroup()
        groupAnswers()
        channelsApi.leave = {
            removedAndBack()
            throw notFound()
        }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

        assertKept()
        assertEquals(listOf("after the return"), bodies())
        assertTrue(departed.ids.value.isEmpty())
    }

    @Test
    fun aLateNotFoundOfTheGroupKeepsWhatWasWrittenAfterTheReturn() = runTest {
        inTheGroup()
        channelsApi.leave = { throw SocketTimeoutException() }
        channelsApi.byId = {
            removedAndBack()
            throw notFound()
        }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

        assertKept()
        assertEquals(listOf("after the return"), bodies())
        assertTrue(departed.ids.value.isEmpty())
    }

    /** The list does not have the group again yet, but the server already lets the user into it. */
    @Test
    fun aGroupTheServerShowsAfterARemovalIsNotLeft() = runTest {
        inTheGroup()
        groupAnswers()
        channelsApi.leave = {
            removedByTheServer()
            throw SocketTimeoutException()
        }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

        assertTrue(departed.ids.value.isEmpty())
    }

    /** As after any removal: the chat stays with its draft, since the user may be back, and "About channel" closes. */
    @Test
    fun aRemovalWithoutAnyAnswerClosesTheScreenAndNotTheChat() = runTest {
        channelsApi.leave = {
            removedByTheServer()
            throw SocketTimeoutException()
        }
        val viewModel = failedLeave()

        assertGone()
        assertTrue(departed.ids.value.isEmpty())
        assertTrue(viewModel.state.value.closed)
    }

    /** The user is back and a list says so, or they have written there already. No event tells of it. */
    private val returns: List<suspend () -> Unit> = listOf(
        {
            channelsApi.groups = { emptyList() }
            conversations.refresh("team")
            channelsApi.groups = { listOf(group) }
            conversations.refresh("team")
        },
        { messages.send(groupId, "after the return") },
        { messages.noteWriting(groupId) },
        {
            val unsent = messageDao.messages.value.first()
            messageDao.setStatus(unsent.authorId, unsent.clientMsgId, MessageStatus.FAILED)
            messages.noteWriting(groupId) // As the feed does at the tap.
            messages.retry(unsent.authorId, unsent.clientMsgId)
        },
    )

    @Test
    fun anAnswerFromBeforeTheReturnDeletesNothing() = runTest {
        val answers: List<suspend () -> Unit> = listOf({}, { throw notFound() }, { throw SocketTimeoutException() })
        for (back in returns) for (answer in answers) for (check in listOf(null, IOException("offline"))) {
            inTheGroup()
            groupAnswers()
            val there = channelsApi.byId
            val lost = runCatching { answer() }.exceptionOrNull() is SocketTimeoutException
            var asked = 0
            channelsApi.leave = {
                if (!lost) back()
                answer()
            }
            channelsApi.byId = {
                if (lost && ++asked == 1) {
                    back()
                    throw notFound()
                }
                check?.let { throw it }
                there(it)
            }
            val before = bodies()

            assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

            assertEquals(listOf(groupId), listed())
            assertTrue(bodies().containsAll(before))
            assertTrue(departed.ids.value.isEmpty())
            removedByTheServer()
        }
    }

    /** The answer is in hand and the deletion waits for its turn. */
    @Test
    fun whatIsWrittenWhileTheDeletionWaitsIsKept() = runTest {
        inTheGroup()
        groupAnswers()
        lateinit var leaving: Deferred<LeaveResult>
        tokens.signIns.change {
            leaving = async { membership.leave("team", groupId) }
            runCurrent()
            assertFalse(leaving.isCompleted)
            messages.send(groupId, "just now")
        }

        assertEquals(LeaveResult.FAILED, leaving.await())

        assertEquals(listOf("unsent", "just now"), bodies())
        assertTrue(departed.ids.value.isEmpty())
    }

    @Test
    fun aDeletionThatFailsIsNoLeaveUntilTheNextTry() = runTest {
        val answers: List<() -> Exception?> = listOf({ null }, { notFound() }, { SocketTimeoutException() })
        for (answer in answers) {
            inTheGroup()
            channelsApi.leave = { answer()?.let { throw it } }
            var asked = 0
            channelsApi.byId = {
                asked++
                throw notFound()
            }
            messageDao.deleteChannelFailure = IllegalStateException("disk")

            assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))
            assertEquals(listOf("unsent"), bodies())
            assertTrue("a full disk is no sign of a return", asked <= 1)
            assertTrue(departed.ids.value.isEmpty())

            messageDao.deleteChannelFailure = null
            channelsApi.leave = { throw notFound() }
            assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))
            assertGone()
            departed.closed(setOf(groupId))
        }
    }

    /** The leave's own event often comes before its 204. */
    @Test
    fun aLeaveWhoseEventComesFirstIsALeaveWhateverTheGroupAnswers() = runTest {
        for (answer in listOf(notFound(), IOException("offline"), httpError(502))) {
            inTheGroup()
            departed.closed(setOf(groupId))
            channelsApi.leave = { removedByTheServer() }
            channelsApi.byId = { throw answer }

            assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))

            assertGone()
            assertEquals(setOf(groupId), departed.ids.value)
        }
    }

    /** The 204 comes while the event is still at work on the device. */
    @Test
    fun aLeaveWaitsForItsEventToEmptyTheDevice() = runTest {
        inTheGroup()
        val deleting = CompletableDeferred<Unit>()
        messageDao.afterClear = { deleting.await() }
        channelsApi.leave = {
            backgroundScope.launch { removedByTheServer() }
            runCurrent()
        }
        channelsApi.byId = { throw IOException("offline") }
        val result = async { membership.leave("team", groupId) }
        runCurrent()
        assertFalse(result.isCompleted)

        deleting.complete(Unit)

        assertEquals(LeaveResult.LEFT, result.await())
        assertGone()
    }

    @Test
    fun aLate204KeepsWhatWasWrittenAfterTheReturn() = runTest {
        for (answer in listOf<suspend () -> Unit>({}, { throw IOException("offline") })) {
            inTheGroup()
            groupAnswers()
            val group = channelsApi.byId
            channelsApi.byId = {
                answer()
                group(it)
            }
            channelsApi.leave = { removedAndBack() }

            assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

            assertKept()
            assertEquals(listOf("after the return"), bodies())
            assertTrue(departed.ids.value.isEmpty())
            removedByTheServer()
        }
    }

    /** Nothing of the group is on the device, but no removal came either. */
    @Test
    fun anUnlistedGroupWithoutMessagesIsNotLeftWithoutARemoval() = runTest {
        workspaces.refresh()
        channelsApi.leave = { throw SocketTimeoutException() }
        channelsApi.byId = { throw IOException("offline") }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

        assertTrue(departed.ids.value.isEmpty())
    }

    @Test
    fun aGroupListedAgainWithoutMessagesIsNotLeft() = runTest {
        inTheGroup()
        channelsApi.leave = {
            removedByTheServer()
            conversations.refresh("team")
        }
        channelsApi.byId = { throw IOException("offline") }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

        assertEquals(listOf(groupId), listed())
        assertTrue(departed.ids.value.isEmpty())
    }

    /** Removed and added again while the group is asked for; the list does not have it again yet. */
    @Test
    fun aGroupIsAskedForOnceMoreWhenARemovalOvertookTheAnswer() = runTest {
        inTheGroup()
        groupAnswers()
        val there = channelsApi.byId
        channelsApi.leave = { throw SocketTimeoutException() }
        var asked = 0
        channelsApi.byId = {
            if (++asked == 1) {
                removedByTheServer()
                throw notFound()
            }
            there(it)
        }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

        assertEquals(2, asked)
        assertTrue(departed.ids.value.isEmpty())
    }

    @Test
    fun aGroupIsNotAskedForAThirdTime() = runTest {
        inTheGroup()
        channelsApi.leave = { throw SocketTimeoutException() }
        var asked = 0
        channelsApi.byId = {
            asked++
            removedByTheServer()
            throw notFound()
        }

        // Neither answer is newer than the last removal, and the user may be back since with a draft.
        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

        assertEquals(2, asked)
        assertTrue(departed.ids.value.isEmpty())
    }

    /** The first "not found" is from before the return, and nobody answers after the removal that followed. */
    @Test
    fun anAnswerOlderThanARemovalNeverClosesTheChat() = runTest {
        inTheGroup()
        channelsApi.leave = { throw SocketTimeoutException() }
        var asked = 0
        channelsApi.byId = {
            if (++asked == 2) throw IOException("offline")
            removedByTheServer()
            throw notFound()
        }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

        assertEquals(2, asked)
        assertTrue(departed.ids.value.isEmpty())
    }

    private suspend fun liveEvent() = sync.onEvent("reaction:changed", buildJsonObject { put("channelId", groupId) })

    /** What the group sends while a normal leave runs: one question more, whenever and however often it comes. */
    @Test
    fun aBusyGroupCostsA204OneQuestion() = runTest {
        for (steps in 1..7) {
            inTheGroup()
            var asked = 0
            channelsApi.leave = { if (steps and 1 != 0) repeat(3) { liveEvent() } }
            channelsApi.byId = {
                asked++
                if (steps and 2 != 0) repeat(3) { liveEvent() }
                throw notFound()
            }
            lateinit var leaving: Deferred<LeaveResult>
            tokens.signIns.change {
                leaving = async { membership.leave("team", groupId) }
                runCurrent()
                if (steps and 4 != 0) repeat(3) { liveEvent() }
            }

            assertEquals("$steps", LeaveResult.LEFT, leaving.await())

            assertEquals("$steps", if (steps == 2) 0 else 1, asked)
            assertGone()
        }
    }

    /** The own event overtakes the "not found" that a live event has asked for, after an unclear answer. */
    @Test
    fun theOwnEventOfA204CostsNothingInABusyGroupEither() = runTest {
        inTheGroup()
        var asked = 0
        channelsApi.leave = { liveEvent() }
        channelsApi.byId = {
            if (++asked == 1) {
                liveEvent()
                throw IOException("offline")
            }
            removedByTheServer()
            throw notFound()
        }

        assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))
        assertEquals(2, asked)
        assertGone()
    }

    /** By itself, and not only because the answer is counted as a read. */
    @Test
    fun inTheGroupOutweighsA204() = runTest {
        inTheGroup()
        groupAnswers()
        val answer = channelsApi.byId(group.channelId)
        channelsApi.byId = { answer }
        channelsApi.leave = { removedByTheServer() }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))
        assertTrue(departed.ids.value.isEmpty())
    }

    /** All that a member of the group gets; not what goes to others, too, or tells of a removal. */
    @Test
    fun everyLiveEventOfTheGroupIsASign() = runTest {
        inTheGroup()
        val named = buildJsonObject { put("channelId", groupId.uppercase()) }
        val message = buildJsonObject { put("message", named) }
        for ((name, payload) in listOf(
            "message:new" to message, "message:updated" to message, "message:deleted" to message, "reaction:changed" to named,
            "pin:added" to named, "pin:removed" to named, "read:updated" to named, "mention:new" to named, "file:ready" to named,
        )) {
            val before = sync.membership(groupId)
            // The rest of the event is missing, which stops only what comes after.
            runCatching { sync.onEvent(name, payload) }
            assertFalse(name, sync.membership(groupId).hasNoSignOfReturnSince(before))
        }
        val before = sync.membership(groupId)
        for (name in listOf("channel:changed", "channel:updated", "direct-messages:changed", "channel:removed")) sync.onEvent(name, named)
        sync.onEvent("reaction:changed", buildJsonObject { put("channelId", "another") })
        assertTrue(sync.membership(groupId).hasNoSignOfReturnSince(before))
    }

    private enum class Between { NOTHING, REMOVED, STILL_LISTED, READ, LISTED, SENT, TYPED, EVENT }

    private suspend fun happens(what: Between) = when (what) {
        Between.NOTHING -> Unit
        Between.REMOVED -> removedByTheServer()
        Between.STILL_LISTED -> conversations.refresh("team")
        Between.READ -> access.note(groupId) // As the session client does, see ChannelAccessTest.
        Between.LISTED -> returns.first()()
        Between.SENT -> assertEquals(SendResult.Queued, messages.send(groupId, "written since"))
        Between.TYPED -> messages.noteWriting(groupId)
        Between.EVENT -> liveEvent()
    }

    /**
     * What happens while the POST and then the first GET are out, with every answer. The last answer that
     * nothing overtook decides, and "in the group" does in any case; without one, a 204 does as long as only removals came since.
     * What was written after a removal that was handled goes only with a 204 (UL-889).
     */
    @Test
    fun everyOrderOfAnswersAndEvents() = runTest {
        val out: () -> Exception? = { notFound() }
        val posts: List<() -> Exception?> = listOf({ null }, out, { SocketTimeoutException() })
        val gets: List<Pair<Boolean?, () -> Exception?>> = listOf(true to { null }, false to out, null to { IOException("offline") })
        for (first in Between.entries) for (second in Between.entries) for ((n, post) in posts.withIndex()) for (one in gets) for (two in gets) {
            inTheGroup()
            groupAnswers()
            val there = channelsApi.byId
            var asked = 0
            channelsApi.leave = {
                happens(first)
                post()?.let { throw it }
            }
            channelsApi.byId = {
                asked++
                if (asked == 1) happens(second)
                (if (asked == 1) one else two).second()?.let { throw it }
                there(it)
            }

            val result = membership.leave("team", groupId)

            val posted = if (n == 2) null else false
            // After a 204 and a "not found", live events of the group are what was still on its way.
            val settled = n == 0 && one.first == false
            val decided = when {
                posted != null && first == Between.NOTHING -> posted
                one.first == true -> true
                second == Between.NOTHING || (second == Between.EVENT && settled) -> one.first
                else -> two.first
            }
            val seen = if (asked == 0) listOf(first) else listOf(first, second)
            val onlyRemoved = seen.all { it == Between.NOTHING || it == Between.REMOVED || (it == Between.EVENT && settled) }
            val left = decided == false || (decided == null && n == 0 && onlyRemoved)
            val case = "$first $second post=$n get=${one.first},${two.first}"
            val newer = left && n != 0 && seen == listOf(Between.REMOVED, Between.SENT)
            assertEquals(case, if (newer) LeaveResult.OUT else if (left) LeaveResult.LEFT else LeaveResult.FAILED, result)
            assertEquals(case, if (left && !newer) setOf(groupId) else emptySet<String>(), departed.ids.value)
            if (left && !newer) {
                assertGone()
            } else {
                val removed = seen.lastIndexOf(Between.REMOVED)
                assertEquals(case, removed < 0, "unsent" in bodies())
                assertEquals(case, seen.withIndex().count { it.value == Between.SENT && it.index > removed }, bodies().count { it == "written since" })
            }
            departed.closed(setOf(groupId))
            removedByTheServer()
        }
    }

    /** In a busy group pushes are still on their way after the server took the leave: they cost it nothing (UL-889). */
    @Test
    fun pushesStillOnTheirWayDoNotFailALeaveThatWorked() = runTest {
        for (questions in 0..1) {
            inTheGroup()
            groupAnswers()
            var asked = 0
            channelsApi.leave = {
                access.notePush(groupId)
                // Only this one makes the leave ask.
                if (questions == 1) liveEvent()
            }
            channelsApi.byId = {
                asked++
                access.notePush(groupId)
                throw notFound()
            }

            assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))

            assertEquals(questions, asked)
            assertGone()
            departed.closed(setOf(groupId))
        }
    }

    /** The same while the second GET is out, the last one: no answer comes after it. */
    @Test
    fun everythingThatCanHappenDuringTheLastQuestion() = runTest {
        val answers = mapOf<Boolean?, () -> Exception?>(true to { null }, false to { notFound() }, null to { IOException("offline") })
        for (earlier in listOf(Between.REMOVED, Between.STILL_LISTED, Between.READ)) for (last in Between.entries) for (accepted in listOf(true, false)) for ((inGroup, answer) in answers) {
            inTheGroup()
            groupAnswers()
            val there = channelsApi.byId
            var asked = 0
            channelsApi.leave = {
                happens(earlier)
                if (!accepted) throw SocketTimeoutException()
            }
            channelsApi.byId = {
                if (++asked == 1) {
                    happens(earlier)
                    throw notFound()
                }
                happens(last)
                answer()?.let { throw it }
                there(it)
            }

            val result = membership.leave("team", groupId)

            val case = "$earlier twice, then $last, 204=$accepted, in the group=$inGroup"
            val quiet = last == Between.NOTHING || (last == Between.EVENT && accepted)
            val ownEvent = accepted && earlier == Between.REMOVED && (quiet || last == Between.REMOVED) && inGroup != true
            val left = ownEvent || (quiet && inGroup == false)
            assertEquals(case, 2, asked)
            assertEquals(case, if (left) LeaveResult.LEFT else LeaveResult.FAILED, result)
            if (left) assertGone() else assertEquals(case, earlier != Between.REMOVED && last != Between.REMOVED, "unsent" in bodies())
            departed.closed(setOf(groupId))
            removedByTheServer()
        }
    }

    /** At each place where the leave waits: the POST, both questions, the lock of the deletion, and the question after it. */
    @Test
    fun aSignOutACancellationAndAWorkspaceSwitchWhereverTheLeaveWaits() = runTest {
        for (place in 0..4) for (what in listOf("sign-out", "cancelled", "switch")) {
            val case = "$what at $place"
            currentWorkspace.set("team")
            inTheGroup()
            val waiting = CompletableDeferred<Unit>()
            var requests = 0
            suspend fun request() {
                if (requests++ == minOf(place, 3)) waiting.await()
            }
            channelsApi.leave = {
                request()
                throw SocketTimeoutException()
            }
            channelsApi.byId = {
                request()
                if (requests == 2) access.note(groupId)
                throw notFound()
            }
            lateinit var leaving: Deferred<LeaveResult>
            suspend fun interrupt() {
                runCurrent()
                assertFalse(case, leaving.isCompleted)
                when (what) {
                    "sign-out" -> tokens.save(null)
                    "cancelled" -> leaving.cancel()
                    else -> currentWorkspace.set("other")
                }
            }
            if (place == 3) {
                tokens.signIns.change {
                    leaving = backgroundScope.async { membership.leave("team", groupId) }
                    interrupt()
                }
            } else {
                tokens.signIns.change {
                    leaving = backgroundScope.async { membership.leave("team", groupId) }
                    runCurrent()
                    if (place == 4) access.note(groupId)
                }
                interrupt()
                waiting.complete(Unit)
            }
            leaving.join()

            if (what == "switch") {
                assertEquals(case, LeaveResult.LEFT, leaving.await())
                assertGone()
            } else {
                if (what == "sign-out") assertEquals(case, LeaveResult.ABANDONED, leaving.await()) else assertTrue(case, leaving.isCancelled)
                assertKept()
                assertTrue(case, departed.ids.value.isEmpty())
                if (what == "sign-out") {
                    tokens.save(Tokens("access", "refresh"))
                    tokens.noteUser("$ME")
                }
                removedByTheServer()
            }
        }
    }

    /**
     * The same for what happens while the deletion waits for the sign-in lock, with the last answer in hand.
     * An event and a list that lists the group anew were there first and wait for the same lock; the rest
     * needs none, nor does the answer of another list. Whatever it is,
     * but for the own event of a 204, the group is asked for once more, and that answer decides.
     */
    @Test
    fun everythingThatCanHappenWhileTheDeletionWaits() = runTest {
        val answers = mapOf<String, suspend () -> Exception?>(
            "204" to { null },
            "204 and a sign, then not found" to {
                happens(Between.READ)
                null
            },
            "not found" to { notFound() },
            "unclear, then not found" to { SocketTimeoutException() },
        )
        val extras = mapOf<Boolean?, () -> Exception?>(true to { null }, false to { notFound() }, null to { IOException("offline") })
        for (during in Between.entries) for ((name, answer) in answers) for ((inGroup, extra) in extras) {
            inTheGroup()
            groupAnswers()
            val there = channelsApi.byId
            val before = if ("then" in name) 1 else 0
            var asked = 0
            channelsApi.byId = {
                if (++asked <= before) throw notFound()
                extra()?.let { throw it }
                there(it)
            }
            channelsApi.leave = { answer()?.let { throw it } }
            if (during == Between.LISTED) {
                channelsApi.groups = { emptyList() }
                conversations.refresh("team")
                channelsApi.groups = { listOf(group) }
            }
            lateinit var leaving: Deferred<LeaveResult>
            tokens.signIns.change {
                when (during) {
                    Between.REMOVED -> backgroundScope.launch { removedByTheServer() }
                    Between.LISTED -> backgroundScope.launch { conversations.refresh("team") }
                    else -> Unit
                }
                runCurrent()
                leaving = async { membership.leave("team", groupId) }
                runCurrent()
                assertFalse(leaving.isCompleted)
                if (during != Between.REMOVED && during != Between.LISTED) backgroundScope.launch { happens(during) }
                runCurrent()
            }
            val result = leaving.await()

            val case = "$during $name, then in the group=$inGroup"
            val atOnce = during == Between.NOTHING || (during == Between.REMOVED && name.startsWith("204")) ||
                (during == Between.EVENT && name.startsWith("204 and"))
            val left = atOnce || inGroup == false
            assertEquals(case, if (atOnce) before else before + 1, asked)
            assertEquals(case, if (left) LeaveResult.LEFT else LeaveResult.FAILED, result)
            assertEquals(case, if (left) setOf(groupId) else emptySet<String>(), departed.ids.value)
            if (left) {
                assertGone()
            } else {
                assertEquals(case, during != Between.REMOVED, "unsent" in bodies())
                assertEquals(case, during == Between.SENT, "written since" in bodies())
                channelsApi.leave = { throw notFound() }
                assertEquals("$case, the next try", LeaveResult.LEFT, membership.leave("team", groupId))
            }
            departed.closed(setOf(groupId))
            removedByTheServer()
        }
    }

    /**
     * That one question is the last: what comes while it is out, or while the deletion waits again, stops the
     * leave, but for the own event of a 204 in that second wait. Also after both of the earlier questions.
     */
    @Test
    fun aSecondSignAfterTheDeletionWaitedIsNotAskedAbout() = runTest {
        val locked = setOf(Between.REMOVED, Between.LISTED, Between.STILL_LISTED)
        for (first in listOf(Between.READ, Between.TYPED)) for (second in Between.entries) for (inTheWait in listOf(false, true)) for (accepted in listOf(true, false)) {
            inTheGroup()
            if (second == Between.LISTED) {
                channelsApi.groups = { emptyList() }
                conversations.refresh("team")
                channelsApi.groups = { listOf(group) }
            }
            val before = if (accepted) 0 else 2
            var asked = 0
            val release = CompletableDeferred<Unit>()
            channelsApi.leave = { if (!accepted) throw SocketTimeoutException() }
            channelsApi.byId = {
                asked++
                if (!accepted && asked == 1) happens(Between.READ)
                if (asked > before) {
                    if (inTheWait) {
                        backgroundScope.launch { tokens.signIns.change { release.await() } }
                        runCurrent()
                        // Before the leave, for the same lock; the rest needs none.
                        if (second in locked) backgroundScope.launch { happens(if (second == Between.LISTED) Between.STILL_LISTED else second) }
                        runCurrent()
                    } else {
                        happens(second)
                    }
                }
                throw notFound()
            }
            lateinit var leaving: Deferred<LeaveResult>
            tokens.signIns.change {
                leaving = async { membership.leave("team", groupId) }
                runCurrent()
                assertFalse(leaving.isCompleted)
                happens(first)
            }
            runCurrent()
            if (inTheWait) {
                assertFalse(leaving.isCompleted)
                if (second !in locked) happens(second)
            }
            release.complete(Unit)
            val result = leaving.await()

            val case = "$first, then $second, in the wait=$inTheWait, 204=$accepted"
            val left = second == Between.NOTHING || (second == Between.REMOVED && inTheWait && accepted) || (second == Between.EVENT && accepted)
            assertEquals(case, before + 1, asked)
            assertEquals(case, if (left) LeaveResult.LEFT else LeaveResult.FAILED, result)
            if (left) assertGone() else assertEquals(case, second != Between.REMOVED, "unsent" in bodies())
            departed.closed(setOf(groupId))
            removedByTheServer()
        }
    }

    /** The user is back before anything here changed: the group could be read, or a fresh list still has it. */
    @Test
    fun anAnswerThatTheServerContradictedMeanwhileIsAskedForAgain() = runTest {
        val signs = mapOf<String, suspend () -> Unit>("read" to { access.note(groupId) }, "list" to { conversations.refresh("team") })
        for ((name, sign) in signs) {
            inTheGroup()
            groupAnswers()
            val there = channelsApi.byId
            channelsApi.leave = { throw SocketTimeoutException() }
            var asked = 0
            channelsApi.byId = {
                if (++asked == 1) {
                    sign()
                    runCurrent()
                    throw notFound()
                }
                there(it)
            }

            assertEquals(name, LeaveResult.FAILED, membership.leave("team", groupId))

            assertEquals(name, 2, asked)
            assertTrue(name, "unsent" in bodies())
            assertEquals(name, listOf(groupId), listed())
            removedByTheServer()
        }
    }

    /** "In the group" is the last word, and it counts as a read, as any other: a second question would only ask the same. */
    @Test
    fun aGroupTheServerShowsIsNotAskedForAgain() = runTest {
        inTheGroup()
        groupAnswers()
        val there = channelsApi.byId
        var asked = 0
        channelsApi.byId = {
            asked++
            there(it)
        }
        channelsApi.leave = { throw SocketTimeoutException() }
        val before = access.count(groupId)

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

        assertEquals(1, asked)
        assertEquals("a sign for an older leave of another screen", before + 1, access.count(groupId))
        assertKept()
    }

    /** The groups have answered; another list of the same refresh fails, or a later refresh is stored first. */
    @Test
    fun aListThatNamesTheGroupCountsWhenItAnswersAlsoWhenItIsNeverStored() = runTest {
        for (outdated in listOf(false, true)) {
            workspaceApi.projects = { emptyList() }
            inTheGroup()
            val rest = CompletableDeferred<Unit>()
            workspaceApi.projects = { listOf(project("WEB")) }
            channelsApi.channels = {
                rest.await()
                if (!outdated) throw IOException("offline")
                emptyList()
            }
            var asked = 0
            channelsApi.leave = { throw SocketTimeoutException() }
            channelsApi.byId = {
                if (++asked == 1) {
                    val before = access.count(groupId)
                    val refresh = backgroundScope.launch { runCatching { conversations.refresh("team") } }
                    runCurrent()
                    assertFalse(refresh.isCompleted)
                    assertEquals("outdated=$outdated", before + 1, access.count(groupId))
                    if (outdated) {
                        workspaceApi.projects = { emptyList() }
                        channelsApi.groups = { emptyList() }
                        conversations.refresh("team")
                    }
                    rest.complete(Unit)
                    refresh.join()
                    throw notFound()
                }
                throw IOException("offline")
            }

            assertEquals("outdated=$outdated", LeaveResult.FAILED, membership.leave("team", groupId))

            assertEquals("outdated=$outdated", 2, asked)
            assertTrue("outdated=$outdated", "unsent" in bodies())
            removedByTheServer()
        }
    }

    /** After a 204 too: the read may be from after a return. */
    @Test
    fun a204ThatTheServerContradictedNeedsAClearAnswer() = runTest {
        for (sign in listOf(Between.STILL_LISTED, Between.READ, Between.SENT)) {
            inTheGroup()
            channelsApi.leave = { happens(sign) }
            channelsApi.byId = { throw IOException("offline") }

            assertEquals("$sign", LeaveResult.FAILED, membership.leave("team", groupId))
            assertTrue("$sign", "unsent" in bodies())
            assertTrue(departed.ids.value.isEmpty())

            channelsApi.leave = { throw notFound() }
            assertEquals("$sign", LeaveResult.LEFT, membership.leave("team", groupId))
            assertGone()
        }
    }

    /** While the messages are deleted, and while the row is. */
    @Test
    fun aSendDuringTheDeletionIsRefusedAndLeavesNoRow() = runTest {
        for (step in 0..1) {
            inTheGroup()
            lateinit var sending: Deferred<SendResult>
            val press = suspend {
                sending = backgroundScope.async { messages.send(groupId, "just now") }
                runCurrent()
                assertFalse(sending.isCompleted)
            }
            messageDao.afterClear = { if (step == 0) press() }
            conversationDao.beforeDelete = { if (step == 1) press() }

            assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))

            // Also when the shell has closed the chat before the send gets its turn.
            departed.closed(setOf(groupId))
            assertEquals(SendResult.ChannelRemoved, sending.await())
            assertGone()
            messageDao.afterClear = {}
            conversationDao.beforeDelete = {}
        }
    }

    @Test
    fun aSendDuringADeletionThatFailsIsStored() = runTest {
        inTheGroup()
        lateinit var sending: Deferred<SendResult>
        conversationDao.beforeDelete = {
            sending = backgroundScope.async { messages.send(groupId, "just now") }
            runCurrent()
            throw IllegalStateException("disk")
        }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))

        assertEquals(SendResult.Queued, sending.await())
        assertEquals(listOf("unsent", "just now"), bodies())
        assertTrue(departed.ids.value.isEmpty())
    }

    @Test
    fun nothingIsSentFromAChatThatIsClosingUntilItIsOpenedAnew() = runTest {
        inTheGroup()
        assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))

        val pressed = messages.press(groupId.uppercase())
        departed.closed(setOf(groupId))
        assertEquals(SendResult.ChannelRemoved, messages.send(groupId, "too late", pressed = pressed))
        assertGone()

        assertEquals(SendResult.Queued, messages.send(groupId, "back again"))
        assertEquals(listOf("back again"), bodies())
    }

    @Test
    fun aRowThatCannotBeDeletedIsNoLeaveUntilTheNextTry() = runTest {
        inTheGroup()
        conversationDao.beforeDelete = { throw IllegalStateException("disk") }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))
        assertEquals(listOf(groupId), listed())
        assertEquals("all or nothing", listOf("unsent"), bodies())
        assertTrue(departed.ids.value.isEmpty())
        // The chat is open, so its composer works.
        assertEquals(SendResult.Queued, messages.send(groupId, "still here"))

        conversationDao.beforeDelete = {}
        channelsApi.leave = { throw notFound() }
        assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))
        assertGone()
    }

    /** Nothing of the group is on the device any more, but no `channel:removed` came: the way to try again stays. */
    @Test
    fun aDeletionThatFailsIsNotTakenForARemoval() = runTest {
        workspaces.refresh()
        channelsApi.groups = { listOf(group) }
        conversations.refresh("team")
        groupAnswers()
        val viewModel = infoScreen()
        viewModel.load(groupId)
        advanceUntilIdle()
        channelsApi.leave = {
            channelsApi.groups = { emptyList() }
            conversations.refresh("team")
        }
        conversationDao.beforeDelete = { throw IllegalStateException("disk") }

        viewModel.leave()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.leaveFailed)
        assertFalse(viewModel.state.value.closed)

        conversationDao.beforeDelete = {}
        channelsApi.leave = { throw notFound() }
        viewModel.leave()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.left)
    }

    @Test
    fun aListedGroupWithoutMessagesIsNotEmptied() = runTest {
        workspaces.refresh()
        channelsApi.groups = { listOf(group) }
        conversations.refresh("team")
        assertFalse(sync.isEmptied(groupId))

        removedByTheServer()
        assertTrue(sync.isEmptied(groupId))
    }

    /** The event is counted, its deletion fails, and a list without the group takes the row: the 204 finishes it. */
    @Test
    fun aRemovalThatCouldNotDeleteIsFinishedByTheAnswerItBelongsTo() = runTest {
        inTheGroup()
        channelsApi.leave = {
            messageDao.deleteChannelFailure = IllegalStateException("disk")
            assertTrue(runCatching { removedByTheServer() }.isFailure)
            messageDao.deleteChannelFailure = null
            channelsApi.groups = { emptyList() }
            conversations.refresh("team")
        }
        channelsApi.byId = { throw IOException("offline") }

        assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))

        assertGone()
    }

    /** The same without an answer. */
    @Test
    fun aRemovalThatCouldNotDeleteIsNoFinishedLeaveUntilTheNextTry() = runTest {
        inTheGroup()
        channelsApi.leave = {
            messageDao.deleteChannelFailure = IllegalStateException("disk")
            assertTrue(runCatching { removedByTheServer() }.isFailure)
            messageDao.deleteChannelFailure = null
            channelsApi.groups = { emptyList() }
            conversations.refresh("team")
            throw SocketTimeoutException()
        }
        channelsApi.byId = { throw IOException("offline") }

        assertEquals(LeaveResult.FAILED, membership.leave("team", groupId))
        assertEquals(listOf("unsent"), bodies())
        assertTrue(departed.ids.value.isEmpty())

        channelsApi.leave = { throw notFound() }
        assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))
        assertGone()
    }

    /** The server's word that the user is out finishes what the event could not. */
    @Test
    fun aRemovalThatCouldNotDeleteIsFinishedWhenTheGroupIsNotFound() = runTest {
        inTheGroup()
        channelsApi.leave = {
            messageDao.deleteChannelFailure = IllegalStateException("disk")
            assertTrue(runCatching { removedByTheServer() }.isFailure)
            messageDao.deleteChannelFailure = null
        }
        channelsApi.byId = { throw notFound() }

        assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))

        assertGone()
    }

    @Test
    fun aRemovalBySomebodyElseTakesTheUnsentMessages() = runTest {
        inTheGroup()

        removedByTheServer()

        assertGone()
    }

    @Test
    fun aWorkspaceSwitchWhileLeavingStillRemovesTheGroup() = runTest {
        inTheGroup()
        channelsApi.leave = { currentWorkspace.set("other") }

        assertEquals(LeaveResult.LEFT, membership.leave("team", groupId))

        assertGone()
    }

    private fun infoScreen() = ChannelInfoViewModel(workspaces, membership, conversations, tokens.signIns)

    private fun groupAnswers() {
        channelsApi.byId = {
            access.note(groupId) // As the session client does.
            ChannelGetById200Response(null, false, "", it, "", null, "GROUP", groupParticipants = listOf(peer("Ada")))
        }
    }

    @Test
    fun leaveGoesToTheGroupsWorkspaceAfterASwitchAlsoWhenTheScreenReadsAgain() = runTest {
        inTheGroup()
        groupAnswers()
        val viewModel = infoScreen()
        viewModel.load(groupId)
        advanceUntilIdle()

        currentWorkspace.set("other")
        viewModel.load(groupId)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.closed)

        viewModel.leave()
        advanceUntilIdle()

        assertEquals(listOf("team" to group.channelId), channelsApi.leftChannels)
    }

    @Test
    fun aGroupThatIsNotListedClosesTheScreenAndIsNeverLeft() = runTest {
        workspaces.refresh()
        val viewModel = infoScreen()

        viewModel.load(groupId)
        advanceUntilIdle()
        viewModel.leave()
        advanceUntilIdle()

        assertTrue(viewModel.state.value.closed)
        assertTrue(channelsApi.leftChannels.isEmpty())
    }

    @Test
    fun aSignOutForgetsWhatTheScreenHeld() = runTest {
        inTheGroup()
        groupAnswers()
        val viewModel = infoScreen()
        viewModel.load(groupId)
        advanceUntilIdle()

        tokens.save(null)
        advanceUntilIdle()

        assertEquals(ChannelInfoState(), viewModel.state.value)
    }

    @Test
    fun aSignOutWhileLeavingChangesNothing() = runTest {
        inTheGroup()
        channelsApi.leave = { tokens.save(null) }

        assertEquals(LeaveResult.ABANDONED, membership.leave("team", groupId))

        assertKept()
    }

    @Test
    fun theScreenSendsOnePostPerTapAndSaysWhenTheUserIsOut() = runTest {
        inTheGroup()
        channelsApi.byId = {
            ChannelGetById200Response(null, false, "", it, "", null, "GROUP", groupParticipants = listOf(peer("Ada"), peer("Alan", active = false)))
        }
        val release = CompletableDeferred<Unit>()
        channelsApi.leave = { release.await() }
        val viewModel = infoScreen()
        viewModel.load(groupId)
        advanceUntilIdle()
        assertEquals(listOf(Participant(id("Ada"), "Ada", true), Participant(id("Alan"), "Alan", false)), viewModel.state.value.participants)

        viewModel.leave()
        viewModel.leave()
        // The title changed meanwhile and the people are read again: the request stays one.
        viewModel.load(groupId)
        viewModel.leave()
        advanceUntilIdle()

        assertEquals(1, channelsApi.leftChannels.size)
        assertTrue(viewModel.state.value.leaving)
        // The people were read meanwhile, so the group is asked for once more.
        channelsApi.byId = { throw notFound() }
        release.complete(Unit)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.left)
        assertFalse(viewModel.state.value.leaving)
    }

    @Test
    fun aFailedLeaveSaysSoAndCanBeTriedAgain() = runTest {
        inTheGroup()
        channelsApi.byId = { throw IOException("offline") }
        channelsApi.leave = { throw httpError(403) }
        val viewModel = infoScreen()
        viewModel.load(groupId)
        advanceUntilIdle()
        assertTrue(viewModel.state.value.loadFailed)

        viewModel.leave()
        advanceUntilIdle()

        assertTrue(viewModel.state.value.leaveFailed)
        assertFalse(viewModel.state.value.left)
        channelsApi.leave = {}
        viewModel.leave()
        advanceUntilIdle()
        assertTrue(viewModel.state.value.left)
    }

    private val secret = idOf("secret").toString()

    /** "About channel" of a private channel that the server still lists for the user (UL-621). */
    private suspend fun TestScope.privateChannel(): ChannelInfoViewModel {
        workspaceApi.projects = { slug -> if (slug == "team") listOf(project("WEB")) else emptyList() }
        channelsApi.channels = { listOf(channel("secret", type = "PRIVATE")) }
        workspaces.refresh()
        conversations.refresh("team")
        return infoScreen().also {
            it.load(secret)
            advanceUntilIdle()
        }
    }

    /** T40: the group's rules, UL-625 to UL-941, for a private channel. */
    @Test
    fun aPrivateChannelLeavesTheDeviceWithTheConfirmedLeave() = runTest {
        for (answer in listOf<suspend (UUID) -> Unit>({}, { throw httpError(404, """{"code":"channel.not_found"}""") })) {
            val viewModel = privateChannel()
            assertEquals(ConversationKind.CHANNEL, viewModel.state.value.kind)
            assertTrue(viewModel.state.value.isPrivate)
            assertTrue("its people are not read here", channelsApi.read.isEmpty())
            channelsApi.leave = answer

            viewModel.leave()
            advanceUntilIdle()

            assertFalse(secret in listed())
            assertFalse(viewModel.state.value.leaveFailed)
        }
    }

    @Test
    fun aPrivateChannelStaysWhenItsLeaveFails() = runTest {
        val viewModel = privateChannel()
        channelsApi.leave = { throw httpError(500) }
        channelsApi.byId = { channelDetails("PRIVATE", id = it) }

        viewModel.leave()
        advanceUntilIdle()

        assertTrue(viewModel.state.value.leaveFailed)
        assertTrue(secret in listed())
    }

    /** What the dialog of "Leave group" is told, UL-939. */
    private fun TestScope.shownInfo(files: MutableStateFlow<Map<String, List<UploadItem>>> = MutableStateFlow(emptyMap())): ChannelInfoViewModel {
        val membership = GroupMembership(SessionApi(channelsApi), SessionApi(channelsApi), sync, messages, tokens.signIns, EmptyCoroutineContext, files)
        val viewModel = ChannelInfoViewModel(workspaces, membership, conversations, tokens.signIns)
        backgroundScope.launch { messages.readDrafts() }
        viewModel.load(groupId)
        viewModel.watchUnsent(groupId)
        // Not advanceUntilIdle: a read that keeps failing is tried again for ever.
        runCurrent()
        return viewModel
    }

    /** What was missed is unknown: the people are read again, and go when that fails or takes too long (UL-1122). */
    @Test
    fun whoIsInTheGroupIsReadAgainAtAConnect() = runTest {
        inTheGroup()
        groupAnswers()
        val viewModel = shownInfo()
        val people = { viewModel.state.value.let { state -> state.participants?.map { it.name } to state.loadFailed } }
        fun connect() = conversations.connected(backgroundScope, "team")
        assertEquals(listOf("Ada") to false, people())
        conversations.disconnected()
        var answer = CompletableDeferred<Unit>()
        channelsApi.byId = { answer.await(); ChannelGetById200Response(null, false, "", it, "", null, "GROUP", groupParticipants = listOf(peer("Ada"), peer("Eve"))) }
        connect()
        runCurrent()
        advanceTimeBy(1_999)
        runCurrent()
        assertEquals(listOf("Ada") to false, people())
        advanceTimeBy(1)
        runCurrent()
        assertEquals(null to false, people())
        answer.complete(Unit)
        runCurrent()
        assertEquals(listOf("Ada", "Eve") to false, people())
        // An answer from before the next connect says nothing.
        answer = CompletableDeferred()
        val old = answer
        viewModel.reload(groupId)
        runCurrent()
        channelsApi.byId = { throw httpError(500) }
        connect()
        old.complete(Unit)
        runCurrent()
        assertEquals(null to true, people())
        groupAnswers()
        viewModel.reload(groupId)
        runCurrent()
        assertEquals(listOf("Ada") to false, people())
        // A good answer ends the time.
        connect()
        runCurrent()
        advanceTimeBy(6_000)
        runCurrent()
        assertEquals(listOf("Ada") to false, people())
        // Nobody looks: nothing is asked, what is on its way is worth nothing, and the next look asks.
        answer = CompletableDeferred()
        channelsApi.byId = { answer.await(); ChannelGetById200Response(null, false, "", it, "", null, "GROUP", groupParticipants = listOf(peer("Eve"))) }
        viewModel.reload(groupId)
        runCurrent()
        viewModel.stopWatchingUnsent()
        connect()
        answer.complete(Unit)
        groupAnswers()
        runCurrent()
        assertEquals(null to false, people())
        viewModel.watchUnsent(groupId)
        runCurrent()
        assertEquals(listOf("Ada") to false, people())
        // Without a connection the same failure takes them.
        conversations.disconnected()
        channelsApi.byId = { throw IOException() }
        viewModel.reload(groupId)
        runCurrent()
        assertEquals(null to true, people())
    }

    /** UL-989. Each thing has a name: the question of the dialog is about those that were there. */
    @Test
    fun whatIsWrittenInThreadsIsUnsentToo() = runTest {
        inTheGroup()
        groupAnswers()
        val threads = MutableStateFlow(mapOf(groupId to ThreadItems(unsent = setOf("r1", "r2"))))
        val membership = GroupMembership(
            SessionApi(channelsApi), SessionApi(channelsApi), sync, messages, tokens.signIns, EmptyCoroutineContext,
            MutableStateFlow(mapOf(groupId to listOf(file()))), threads,
        )
        val viewModel = ChannelInfoViewModel(workspaces, membership, conversations, tokens.signIns)
        viewModel.load(groupId)
        viewModel.watchUnsent(groupId)
        runCurrent()
        assertTrue("until the drafts are read nobody knows", viewModel.state.value.unsentFailed)
        messages.readDrafts()
        runCurrent()
        assertFalse(viewModel.state.value.unsentFailed)
        val row = messageDao.messages.value.single().clientMsgId
        assertEquals(Unsent(3, true, texts = false, names = setOf(row, "f", "r1", "r2")), viewModel.state.value.unsent)
        threads.value = mapOf(groupId to ThreadItems(drafts = setOf("d")))
        runCurrent()
        assertEquals(Unsent(1, true, texts = true, names = setOf(row, "f", "d")), viewModel.state.value.unsent)
        threads.value = mapOf(groupId to ThreadItems(edits = setOf("e")))
        runCurrent()
        assertEquals(true, viewModel.state.value.unsent?.texts)
    }

    private fun file(state: UploadState = UploadState.Preparing) = UploadItem("f", "a.txt", null, state)

    @Test
    fun aQueuedAFailedAndASendingMessageAreUnsentUntilTheServerHasThem() = runTest {
        inTheGroup()
        groupAnswers()
        val viewModel = shownInfo()
        assertEquals("queued", Unsent(1, false), viewModel.state.value.unsent?.copy(names = emptySet()))

        val row = messageDao.messages.value.single()
        // A message of the group that the server has: not one of the unsent.
        messageDao.upsert(listOf(row.copy(clientMsgId = "delivered", id = "delivered", seq = 1, status = MessageStatus.SENT)))
        messageDao.setStatus(row.authorId, row.clientMsgId, MessageStatus.FAILED)
        advanceUntilIdle()
        assertEquals("failed", Unsent(1, false), viewModel.state.value.unsent?.copy(names = emptySet()))

        messages.retry(row.authorId, row.clientMsgId)
        val answer = CompletableDeferred<Unit>()
        messagesApi.beforeAnswer = { answer.await() }
        val drain = launch { messages.drain(groupId) }
        advanceUntilIdle()
        assertEquals("being sent", Unsent(1, false), viewModel.state.value.unsent?.copy(names = emptySet()))

        messages.send(groupId, "another")
        advanceUntilIdle()
        assertEquals("written meanwhile", Unsent(2, false), viewModel.state.value.unsent?.copy(names = emptySet()))

        messagesApi.beforeAnswer = null
        answer.complete(Unit)
        drain.join()
        messages.drain(groupId)
        advanceUntilIdle()
        assertEquals("sent", Unsent(0, false), viewModel.state.value.unsent?.copy(names = emptySet()))
    }

    @Test
    fun chosenFilesCountForTheirChatOnly() = runTest {
        inTheGroup()
        groupAnswers()
        messages.send(UUID.randomUUID().toString(), "of another chat")
        val files = MutableStateFlow(mapOf("elsewhere" to listOf(file())))
        val viewModel = shownInfo(files)
        assertEquals(Unsent(1, false), viewModel.state.value.unsent?.copy(names = emptySet()))

        files.value = mapOf(groupId.lowercase() to listOf(file()))
        advanceUntilIdle()

        assertEquals(Unsent(1, true), viewModel.state.value.unsent?.copy(names = emptySet()))
    }

    /** Not known is not "nothing": the screen warns. The leave does not ask. */
    @Test
    fun whatCannotBeReadIsNotTakenForNothingAndHoldsNoLeave() = runTest {
        inTheGroup()
        groupAnswers()
        messageDao.observeFailure = IOException("disk")
        // Or the retries would go on for ever at the end of a test that fails.
        try {
            val viewModel = shownInfo()
            assertNull(viewModel.state.value.unsent)
            assertTrue(viewModel.state.value.unsentFailed)

            channelsApi.byId = { throw notFound() }
            viewModel.leave()
            runCurrent()
            assertTrue(viewModel.state.value.left)
        } finally {
            messageDao.observeFailure = null
        }
    }

    @Test
    fun aFailedReadIsTriedAgainAfterAGrowingPause() = runTest {
        inTheGroup()
        groupAnswers()
        messageDao.observeFailure = IOException("disk")
        // Or the retries would go on for ever at the end of a test that fails.
        try {
            val viewModel = shownInfo()
            assertTrue(viewModel.state.value.unsentFailed)

            advanceTimeBy(ChannelInfoViewModel.UNSENT_RETRY_MS + 1)
            messageDao.observeFailure = null
            // The second pause is twice as long.
            advanceTimeBy(ChannelInfoViewModel.UNSENT_RETRY_MS)
            assertTrue(viewModel.state.value.unsentFailed)
            advanceTimeBy(ChannelInfoViewModel.UNSENT_RETRY_MS + 1)

            assertEquals(Unsent(1, false), viewModel.state.value.unsent?.copy(names = emptySet()))
            assertFalse(viewModel.state.value.unsentFailed)
        } finally {
            messageDao.observeFailure = null
        }
    }

    /** The model lives as long as the activity: a screen that is not shown is not followed. */
    @Test
    fun aClosedScreenStopsFollowingAndStartsAgainOnReturn() = runTest {
        inTheGroup()
        groupAnswers()
        val files = MutableStateFlow<Map<String, List<UploadItem>>>(emptyMap())
        val viewModel = shownInfo(files)
        assertEquals(1, files.subscriptionCount.value)

        viewModel.stopWatchingUnsent()
        runCurrent()
        assertEquals(0, files.subscriptionCount.value)
        assertNull(viewModel.state.value.unsent)

        messages.send(groupId, "written meanwhile")
        viewModel.watchUnsent(groupId)
        runCurrent()
        assertEquals(Unsent(2, false), viewModel.state.value.unsent?.copy(names = emptySet()))
    }

    @Test
    fun anotherGroupOnScreenIsNotToldOfThisOnesMessages() = runTest {
        inTheGroup()
        groupAnswers()
        val viewModel = shownInfo()
        val other = UUID.randomUUID().toString()
        viewModel.load(other)
        viewModel.watchUnsent(other)
        advanceUntilIdle()

        messages.send(groupId, "written meanwhile")
        advanceUntilIdle()

        assertEquals(Unsent(0, false), viewModel.state.value.unsent?.copy(names = emptySet()))
    }

    @Test
    fun theWarningEndsWithItsSignIn() = runTest {
        inTheGroup()
        groupAnswers()
        val files = MutableStateFlow<Map<String, List<UploadItem>>>(emptyMap())
        val viewModel = shownInfo(files)

        tokens.save(null)
        advanceUntilIdle()
        files.value = mapOf(groupId.lowercase() to listOf(file()))
        advanceUntilIdle()

        assertEquals(ChannelInfoState(), viewModel.state.value)
    }
}
