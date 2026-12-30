package app.mobile

import app.mobile.chats.ClosedChannels
import app.mobile.chats.ChannelAsk
import kotlinx.coroutines.flow.first
import app.mobile.auth.Tokens
import app.mobile.chats.DepartedChats
import app.mobile.auth.SessionApi
import app.mobile.chats.NewGroups
import app.mobile.chats.ConversationRepository
import app.mobile.chats.Member
import app.mobile.chats.OpenResult
import app.mobile.data.local.ConversationKind
import app.mobile.push.PendingPushOpen
import app.mobile.push.PushTarget
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.ui.chats.NewMessageState
import app.mobile.ui.chats.SectionTitle
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

@OptIn(ExperimentalCoroutinesApi::class)
class ChatsViewModelTest {
    private val workspaceDao = FakeWorkspaceDao()
    private val currentWorkspace = MemoryCurrentWorkspaceStore()
    private val workspaceApi = FakeWorkspaceApi()
    private val workspaces = WorkspaceRepository(workspaceDao, currentWorkspace, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), signedInStore().signIns)
    private val channelsApi = FakeChannelsApi()
    private val conversations = ConversationRepository(FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), signedInStore().signIns)

    private fun newGroups() = NewGroups(SessionApi(channelsApi), signedInStore().signIns)

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private suspend fun signedInto(vararg slugs: String) {
        workspaceApi.list = { slugs.map { workspace(it) } }
        workspaces.refresh()
    }

    /** The lists were off screen for longer than anybody collects them for: the next account does not get the last ones' for a moment. */
    @Test
    fun theListIsOfTheAccountThatLooks() = runTest {
        signedInto("team")
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general")) }
        val tokens = signedInStore()
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), tokens.signIns, newGroups(), DepartedChats())
        val screen = backgroundScope.launch { viewModel.list.collect {} }
        advanceUntilIdle()
        screen.cancel()
        advanceTimeBy(60_000)
        assertEquals("general", viewModel.list.value?.sections?.single()?.rows?.single()?.name)

        tokens.save(null)
        tokens.save(Tokens("next", "next"))
        assertNull(viewModel.list.value)
    }

    @Test
    fun theLostTextsAreOfTheAccountThatLooks() = runTest {
        signedInto("team")
        val tokens = signedInStore()
        val texts = app.mobile.chats.LostTexts()
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), tokens.signIns, newGroups(), DepartedChats(), lostTexts = texts)
        val screen = backgroundScope.launch { viewModel.lost.collect {} }
        texts.press("a")
        texts.add(listOf(app.mobile.chats.LostText("a", "$CHANNEL", rootId = null, signIn = tokens.signIns.current!!, "my text")))
        advanceUntilIdle()
        assertEquals(listOf("my text"), viewModel.lost.value?.map { it.text })
        screen.cancel()
        advanceTimeBy(60_000)

        texts.clear()
        tokens.save(null)
        tokens.save(Tokens("next", "next"))
        assertNull(viewModel.lost.value)
        assertEquals(emptyList<app.mobile.chats.LostText>(), viewModel.lost.first().orEmpty())
    }

    @Test
    fun theWorkspaceListLoadsBySection() = runTest {
        signedInto("team")
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general")) }
        channelsApi.directMessages = { listOf(directMessage("Ada")) }

        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), signedInStore().signIns, newGroups(), DepartedChats())
        backgroundScope.launch { viewModel.list.collect {} }
        advanceUntilIdle()

        assertEquals(
            listOf(
                ChannelSection("project:CORE", SectionTitle.Project("Core"), listOf(ChannelRow(idOf("general").toString(), "general", unread = 0, mentions = 0))),
                ChannelSection(
                    "direct",
                    SectionTitle.Direct,
                    listOf(ChannelRow(idOf("dm:Ada").toString(), "Ada", kind = ConversationKind.DIRECT, unread = 0, mentions = 0)),
                ),
            ),
            viewModel.list.value?.sections,
        )
        assertFalse(viewModel.refreshing.value)
        assertFalse(viewModel.syncFailed.value)
    }

    /** A tapped notification that is ready late does not take the user away from the row they tapped after it. */
    @Test
    fun aRowTappedAfterANotificationIsTheNewerWish() = runTest {
        signedInto("team")
        val pushOpen = PendingPushOpen()
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), pushOpen, signedInStore().signIns, newGroups(), DepartedChats())
        val tapped = pushOpen.openings.ask()
        viewModel.pick("team")
        var isOpen: Boolean? = null
        pushOpen.openings.offer(app.mobile.chats.ChannelOpening("general", 1, "team", tapped) { isOpen = it })
        assertEquals(false, isOpen)
        assertEquals(null, pushOpen.openings.waiting.value)
    }

    /** Its place in the list stays, and nothing in it tells what it is (UL-1055). */
    @Test
    fun aClosedChannelHasARowWithoutAName() = runTest {
        signedInto("team")
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general"), channel("history")) }
        val closed = app.mobile.chats.ClosedChannels()
        val ledger = app.mobile.chats.ReactionLedger(closing = closed)
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), signedInStore().signIns, newGroups(), DepartedChats(), closedChannels = closed)
        var shown: app.mobile.ui.chats.ChatsList? = null
        backgroundScope.launch { viewModel.list.collect { shown = it } }
        advanceUntilIdle()
        fun rows() = shown?.sections?.flatMap { it.rows }.orEmpty().map { Triple(it.name, it.isClosed, it.unread) }

        ledger.refuse(idOf("general").toString(), ChannelAsk.Page)
        // The one that collects is in the background scope.
        runCurrent()
        assertEquals(listOf(Triple("", true, null), Triple("history", false, 0)), rows())
        ledger.take(idOf("general").toString(), emptyList(), ledger.asking())
        runCurrent()
        assertEquals(listOf("general", "history"), rows().map { it.first })
        assertFalse(rows().any { it.second })
    }

    /** The app is away for longer than the list is kept up to date: the first look at it has no name of a channel that was refused meanwhile. */
    @Test
    fun theFirstLookAfterAWhileNamesNoClosedChannel() = runTest {
        signedInto("team")
        workspaceApi.projects = { listOf(project("CORE")) }
        val at = java.time.OffsetDateTime.parse("2026-12-10T10:00:00Z")
        channelsApi.channels = { listOf(channel("general"), channel("history", archivedAt = at)) }
        val closed = app.mobile.chats.ClosedChannels()
        val ledger = app.mobile.chats.ReactionLedger(closing = closed)
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), signedInStore().signIns, newGroups(), DepartedChats(), closedChannels = closed)
        val screen = backgroundScope.launch { viewModel.list.collect {} }
        advanceUntilIdle()
        assertEquals(listOf("general"), viewModel.list.value!!.sections.flatMap { it.rows }.map { it.name })
        screen.cancel()
        kotlinx.coroutines.delay(6_000)

        for (name in listOf("general", "history")) ledger.refuse(idOf(name).toString(), ChannelAsk.Page)
        for (list in listOf(viewModel.list.value!!, viewModel.list.first()!!)) {
            assertEquals(listOf("" to true), list.sections.flatMap { it.rows }.map { it.name to it.isClosed })
            assertEquals(listOf("" to true), list.archived.map { it.name to it.isClosed })
        }
    }

    @Test
    fun archivedChannelsAreNotListedButStayNamed() = runTest {
        signedInto("team")
        workspaceApi.projects = { listOf(project("CORE"), project("OLD")) }
        val at = java.time.OffsetDateTime.parse("2026-12-10T10:00:00Z")
        channelsApi.channels = { key ->
            if (key == "CORE") listOf(channel("general")) else listOf(channel("history", archivedAt = at))
        }
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), signedInStore().signIns, newGroups(), DepartedChats())
        backgroundScope.launch { viewModel.list.collect {} }
        advanceUntilIdle()

        val list = checkNotNull(viewModel.list.value)
        assertEquals(listOf("project:CORE"), list.sections.map { it.key })
        assertEquals(listOf("history" to true), list.archived.map { it.name to it.archived })
    }

    @Test
    fun switchingWorkspaceShowsAndLoadsTheOtherList() = runTest {
        signedInto("team", "other")
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general")) }
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), signedInStore().signIns, newGroups(), DepartedChats())
        backgroundScope.launch { viewModel.list.collect {} }
        advanceUntilIdle()

        channelsApi.channels = { listOf(channel("design")) }
        currentWorkspace.set("other")
        advanceUntilIdle()

        assertEquals(listOf("design"), viewModel.list.value?.sections?.flatMap { it.rows }?.map { it.name })
    }

    @Test
    fun aFailedRefreshKeepsTheStoredListAndSaysSo() = runTest {
        signedInto("team")
        workspaceApi.projects = { listOf(project("CORE")) }
        channelsApi.channels = { listOf(channel("general")) }
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), signedInStore().signIns, newGroups(), DepartedChats())
        backgroundScope.launch { viewModel.list.collect {} }
        advanceUntilIdle()

        workspaceApi.projects = { throw IOException("offline") }
        viewModel.refresh()
        advanceUntilIdle()

        assertTrue(viewModel.syncFailed.value)
        assertEquals(listOf("general"), viewModel.list.value?.sections?.flatMap { it.rows }?.map { it.name })

        workspaceApi.projects = { listOf(project("CORE")) }
        viewModel.refresh()
        advanceUntilIdle()

        assertFalse(viewModel.syncFailed.value)
    }

    @Test
    fun newMessageListsPeopleAndOpensTheDirectMessage() = runTest {
        signedInto("team")
        workspaceApi.members = { listOf(member("Ada")) }
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), signedInStore().signIns, newGroups(), DepartedChats())
        advanceUntilIdle()

        viewModel.startNewMessage()
        advanceUntilIdle()
        val ada = idOf("user:Ada").toString()
        assertEquals(NewMessageState.Ready(listOf(Member(ada, "Ada"))), viewModel.newMessage.value)

        viewModel.togglePerson(ada)
        viewModel.submitNewMessage()
        advanceUntilIdle()

        assertNull(viewModel.newMessage.value)
        assertEquals(idOf("dm:$ada").toString(), viewModel.openedId)

        viewModel.showOpened()
        assertNull(viewModel.openedId)
    }

    @Test
    fun aRefusedDirectMessageStaysInThePickerWithTheReason() = runTest {
        signedInto("team")
        workspaceApi.members = { listOf(member("Ada")) }
        channelsApi.open = { throw httpError(403) }
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), signedInStore().signIns, newGroups(), DepartedChats())
        viewModel.startNewMessage()
        advanceUntilIdle()

        viewModel.togglePerson(idOf("user:Ada").toString())
        viewModel.submitNewMessage()
        advanceUntilIdle()

        val state = viewModel.newMessage.value as NewMessageState.Ready
        assertEquals(OpenResult.Forbidden, state.failed)
        assertFalse(state.opening)
        assertNull(viewModel.openedId)
    }

    @Test
    fun peopleThatCannotLoadCanBeRetried() = runTest {
        signedInto("team")
        workspaceApi.members = { throw IOException("offline") }
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), PendingPushOpen(), signedInStore().signIns, newGroups(), DepartedChats())

        viewModel.startNewMessage()
        advanceUntilIdle()
        assertEquals(NewMessageState.Failed, viewModel.newMessage.value)

        workspaceApi.members = { emptyList() }
        viewModel.startNewMessage()
        advanceUntilIdle()
        assertEquals(NewMessageState.Ready(emptyList()), viewModel.newMessage.value)

        viewModel.dismissNewMessage()
        assertNull(viewModel.newMessage.value)
    }

    @Test
    fun aTappedNotificationOpensItsConversationInItsWorkspace() = runTest {
        signedInto("team", "other")
        val pushOpen = PendingPushOpen()
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), pushOpen, signedInStore().signIns, newGroups(), DepartedChats())
        advanceUntilIdle()

        pushOpen.set(PushTarget(idOf("other").toString(), idOf("general").toString()))
        advanceUntilIdle()

        assertEquals("other", currentWorkspace.slug.value)
        assertEquals(idOf("general").toString(), viewModel.openedId)
        assertNull(pushOpen.opening.value)
    }

    /** UL-621: an accepted invitation waits for the answer. */
    @Test
    fun whoAskedToOpenLearnsWhatBecameOfIt() = runTest {
        signedInto("team")
        val pushOpen = PendingPushOpen()
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), pushOpen, signedInStore().signIns, newGroups(), DepartedChats())
        advanceUntilIdle()
        val here = PushTarget(idOf("team").toString(), idOf("general").toString())

        val opened = pushOpen.set(here)
        advanceUntilIdle()
        assertFalse("the screen has not opened it yet", opened.isOpen.isCompleted)
        viewModel.showOpened()
        assertTrue(opened.isOpen.await())

        val unknown = pushOpen.set(PushTarget(idOf("gone").toString(), idOf("general").toString()))
        advanceUntilIdle()
        assertFalse(unknown.isOpen.await())

        val withdrawn = pushOpen.set(here)
        advanceUntilIdle()
        pushOpen.withdraw(withdrawn)
        advanceUntilIdle()
        assertNull("it does not open later", viewModel.openedId)

        val older = pushOpen.set(here)
        advanceUntilIdle()
        val newer = pushOpen.set(PushTarget(idOf("team").toString(), "newer"))
        advanceUntilIdle()
        assertFalse(older.isOpen.await())
        assertEquals("newer", viewModel.openedId)
        viewModel.showOpened()
        assertTrue(newer.isOpen.await())
    }

    @Test
    fun aNotificationOfAnUnknownWorkspaceOpensNothing() = runTest {
        signedInto("team")
        val pushOpen = PendingPushOpen()
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), pushOpen, signedInStore().signIns, newGroups(), DepartedChats())
        advanceUntilIdle()

        pushOpen.set(PushTarget(idOf("gone").toString(), idOf("general").toString()))
        advanceUntilIdle()

        assertEquals("team", currentWorkspace.slug.value)
        assertNull(viewModel.openedId)
    }

    /** UL-619, from the gate of #109: the answer is about the conversation the screen opened. */
    @Test
    fun anOpeningThatGaveWayToAnotherConversationIsNotReportedAsOpen() = runTest {
        signedInto("team")
        workspaceApi.members = { listOf(member("Ada")) }
        val pushOpen = PendingPushOpen()
        val viewModel = ChatsViewModel(workspaces, conversations, FakeRealtime(), pushOpen, signedInStore().signIns, newGroups(), DepartedChats())
        viewModel.startNewMessage()
        advanceUntilIdle()

        val asked = pushOpen.set(PushTarget(idOf("team").toString(), idOf("general").toString()))
        advanceUntilIdle()
        viewModel.togglePerson(idOf("user:Ada").toString())
        viewModel.submitNewMessage()
        advanceUntilIdle()
        viewModel.showOpened()

        assertFalse(asked.isOpen.await())
    }

    @Test
    fun aSwitchThatTheScreenNeverShowedIsUndone() = runTest {
        signedInto("team", "other")
        val pushOpen = PendingPushOpen()
        ChatsViewModel(workspaces, conversations, FakeRealtime(), pushOpen, signedInStore().signIns, newGroups(), DepartedChats())
        advanceUntilIdle()
        // Still known by its id, but not in the list that the screen shows.
        workspaceDao.hidden = "other"
        workspaceDao.rows.value = workspaceDao.rows.value.reversed()
        // Something opened there long ago has no say.
        pushOpen.openings.go("other")

        pushOpen.set(PushTarget(idOf("other").toString(), idOf("general").toString()))
        advanceUntilIdle()

        assertEquals("team", currentWorkspace.slug.value)
    }

    /** The user chose while the notification still waited for its workspace: also the same one is their own choice. */
    @Test
    fun onlyItsOwnSwitchIsUndone() = runTest {
        signedInto("team", "other", "third")
        val pushOpen = PendingPushOpen()
        ChatsViewModel(workspaces, conversations, FakeRealtime(), pushOpen, signedInStore().signIns, newGroups(), DepartedChats())
        advanceUntilIdle()
        workspaceDao.hidden = "other"
        workspaceDao.rows.value = workspaceDao.rows.value.reversed()
        for (choice in listOf("other", "third")) {
            workspaces.select("team")
            runCurrent()
            pushOpen.set(PushTarget(idOf("other").toString(), idOf("general").toString()))
            runCurrent()
            assertEquals("other", currentWorkspace.slug.value)
            workspaces.select(choice)
            advanceUntilIdle()
            assertEquals(choice, currentWorkspace.slug.value)
        }
    }
}
