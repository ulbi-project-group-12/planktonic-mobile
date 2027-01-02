package app.mobile

import android.app.Application
import androidx.compose.material3.adaptive.currentWindowAdaptiveInfo
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performSemanticsAction
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.test.espresso.Espresso
import app.mobile.chats.DepartedChats
import app.mobile.api.apis.ChannelsApi
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.GroupMembership
import app.mobile.chats.Member
import app.mobile.chats.OpenResult
import app.mobile.chats.MessageRepository
import kotlinx.coroutines.flow.MutableStateFlow
import app.mobile.files.UploadItem
import app.mobile.chats.Unsent
import app.mobile.data.Clock
import app.mobile.data.local.ConversationKind
import app.mobile.realtime.RealtimeSync
import app.mobile.ui.chats.ChannelInfoKey
import app.mobile.ui.chats.ChannelInfoRoute
import app.mobile.ui.chats.ChannelInfoScreen
import app.mobile.ui.chats.ChannelInfoState
import app.mobile.ui.chats.ChannelInfoViewModel
import app.mobile.ui.chats.ChannelKey
import app.mobile.ui.chats.ChannelListKey
import app.mobile.ui.chats.ChannelPane
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsListDetail
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.GroupNotice
import app.mobile.ui.MORE_BELOW
import app.mobile.ui.chats.NewMessageContent
import app.mobile.ui.chats.NewMessageSheet
import app.mobile.ui.chats.NewMessageState
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.chats.closeChannel
import app.mobile.ui.chats.openChannel
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.coroutines.EmptyCoroutineContext

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class GroupConversationUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val checkbox = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Checkbox)

    @Test
    fun peopleWhoCouldNotBeReadAreToldOf() {
        compose.setContent { ChannelInfoScreen(ChannelInfoState("g", slug = "team", loadFailed = true), onBack = {}, onRetry = {}, onLeave = {}) }
        compose.onNodeWithText("Could not load the participants.").assert(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
    }

    @Test
    fun peopleAreCheckboxesAndTheButtonSaysWhatItWillDo() {
        val state = mutableStateOf(NewMessageState.Ready(listOf(Member("a", "Ada"), Member("b", "Alan"))))
        compose.setContent {
            NewMessageContent(
                state.value,
                onToggle = { id -> state.value = state.value.let { it.copy(picked = if (id in it.picked) it.picked - id else it.picked + id) } },
                onSearch = {},
                onSubmit = {},
                onRetry = {},
            )
        }

        compose.onNodeWithText("Ada").assert(checkbox).assertIsOff()
        compose.onNodeWithText("Message").assertIsNotEnabled()

        compose.onNodeWithText("Ada").performClick()
        compose.onNodeWithText("Ada").assertIsOn()
        compose.onNodeWithText("Message").assertIsEnabled()

        compose.onNodeWithText("Alan").performClick()
        compose.onNodeWithText("Create group").assertIsEnabled()
        compose.onNodeWithText("Choose two to 49 people from this workspace.").assertExists()
    }

    @Test
    fun theSheetCannotBeClosedWhileAGroupIsAskedFor() {
        val state = mutableStateOf(NewMessageState.Ready(listOf(Member("a", "Ada"), Member("b", "Alan")), opening = true, picked = setOf("a", "b")))
        var closed = 0
        compose.setContent { NewMessageSheet(state.value, onToggle = {}, onSearch = {}, onSubmit = {}, onRetry = {}, onDismiss = { closed++ }) }
        compose.onNodeWithText("Creating…").assertIsNotEnabled()

        closeEveryWay()

        assertEquals(0, closed)
        compose.onNodeWithText("Creating…").assertExists()
        state.value = state.value.copy(opening = false)
        compose.waitForIdle()
        closeEveryWay()
        assertTrue(closed > 0)
    }

    /** The words stand above the button, which stays where it is; so do the people while they are ticked (UL-1061). */
    @Test
    fun theButtonDoesNotMoveWhenSomethingIsSaidOfAnEarlierGroup() {
        val plain = NewMessageState.Ready(listOf(Member("a", "Ada"), Member("b", "Alan")), picked = setOf("a", "b"))
        val state = mutableStateOf(plain)
        compose.setContent { NewMessageSheet(state.value, onToggle = {}, onSearch = {}, onSubmit = {}, onRetry = {}, onDismiss = {}) }
        fun top(text: String) = compose.onNodeWithText(text).fetchSemanticsNode().boundsInRoot.top
        fun show(next: NewMessageState.Ready): Float {
            state.value = next
            compose.waitForIdle()
            return top("Create group")
        }
        val button = top("Create group")
        val doubt = plain.copy(hasDoubt = true, notice = GroupNotice.MayExist)

        assertEquals(button, show(doubt), 0.5f)
        val row = top("Ada")
        val words = top("The conversation may already be created. “Create group” repeats the same request, so it should open that one, not make another.")
        assertTrue("$row $words $button", words in row..button)
        assertEquals(button, show(doubt.copy(notice = GroupNotice.EarlierMayExist)), 0.5f)
        assertEquals(row, top("Ada"), 0.5f)
        compose.onNodeWithText("The conversation may already", substring = true).assertDoesNotExist()
        assertEquals(button, show(doubt.copy(notice = null)), 0.5f)
        assertEquals("the room is kept", row, top("Ada"), 0.5f)
        compose.onNodeWithText("A conversation with the people", substring = true).assertDoesNotExist()
        assertEquals(button, show(plain.copy(notice = GroupNotice.EarlierExists("Ada, Alan"), failed = OpenResult.Offline)), 0.5f)
        assertTrue(top("Open conversation") < button)
    }

    /** Whatever is said, the button keeps its height and place, and all of the words can be reached (UL-1061). */
    private fun everythingFits(fontScale: Float) {
        val people = List(12) { Member("$it", "Person $it") }
        val plain = NewMessageState.Ready(people, picked = setOf("0", "1"))
        val state = mutableStateOf(plain)
        var opened = 0
        // A sheet is a window of its own: it takes the size of the text from the configuration only.
        RuntimeEnvironment.setFontScale(fontScale)
        compose.setContent {
            NewMessageSheet(state.value, onToggle = {}, onSearch = {}, onSubmit = {}, onRetry = {}, onDismiss = {}, onOpenEarlier = { opened++ })
        }
        val density = compose.density.density
        val window = RuntimeEnvironment.getApplication().resources.configuration.screenHeightDp
        fun button() = compose.onNodeWithText("Create group").fetchSemanticsNode().let { it.boundsInRoot to it.size.height / density }
        val (bounds, height) = button()
        val title = compose.onNodeWithText("New message").fetchSemanticsNode().size.height / density
        assertEquals("the size of the text is used: $title", fontScale > 1f, title > 40f)
        assertTrue("$height", height >= 40f * minOf(fontScale, 1.2f))
        assertEquals("nothing of it is cut", height, bounds.height / density, 0.5f)
        val list = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.CollectionInfo).and(hasScrollToIndexAction()))
        val doubt = "The conversation may already be created. “Create group” repeats the same request, so it should open that one, not make another."
        val cases = listOf(
            plain to "Choose two to 49 people from this workspace.",
            plain.copy(notice = GroupNotice.EarlierExists("Person 0, Person 1")) to "Open conversation",
            plain.copy(notice = GroupNotice.EarlierExists("Person 0, Person 1"), failed = OpenResult.Offline) to "Open conversation",
            plain.copy(hasDoubt = true, notice = GroupNotice.MayExist) to doubt,
            plain.copy(failed = OpenResult.GroupRefused) to compose.text(R.string.new_message_group_failed),
        )
        for ((next, last) in cases) {
            state.value = next
            compose.waitForIdle()
            val where = "$window dp x $fontScale, ${next.notice} ${next.failed}"
            val now = button()
            assertEquals(where, bounds, now.first)
            assertEquals(where, height, now.second, 0.5f)
            val rows = list.fetchSemanticsNode().boundsInRoot.height / density
            // A whole row; most of one in the lowest window with large text.
            assertTrue("$where: list $rows", rows >= if (fontScale > 1f && window == 360) 40f else 55.5f)
            if (next.failed != null) {
                val error = compose.onNodeWithText(compose.text(if (next.failed == OpenResult.Offline) R.string.error_offline else R.string.new_message_group_failed))
                assertTrue("$where: a line of the error is seen at once", error.fetchSemanticsNode().boundsInRoot.height / density >= if (fontScale > 1f) 33f else 19.5f)
            }
            // An arrow says that there is more, exactly while there is.
            fun arrows() = compose.onAllNodesWithTag(MORE_BELOW).fetchSemanticsNodes().size
            val scroll = compose.onNode(SemanticsMatcher.keyIsDefined(SemanticsProperties.VerticalScrollAxisRange).and(hasAnyDescendant(hasText(last))).and(hasScrollToIndexAction().not()))
            fun rest() = scroll.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].let { it.maxValue() - it.value() }
            assertEquals("$where: ${rest()}", if (rest() > 0f) 1 else 0, arrows())
            if (window < 400 && last == "Open conversation") assertEquals("$where: it starts below", 1, arrows())
            compose.onNodeWithText("Choose two to 49 people from this workspace.").performScrollTo()
            compose.waitForIdle()
            assertEquals("$where: ${rest()}", if (rest() > 0f) 1 else 0, arrows())
            assertEquals("$where: the button stays", bounds, button().first)
            val words = compose.onNodeWithText(last).performScrollTo()
            assertTrue(where, words.fetchSemanticsNode().boundsInRoot.let { it.height > 0 && it.bottom <= bounds.top + 0.5f })
            if (last == "Open conversation") {
                val before = opened
                words.performClick()
                assertEquals(where, before + 1, opened)
            }
        }
    }

    @Test @Config(qualifiers = "w640dp-h360dp-land") fun everythingFitsAt360() = everythingFits(1f)

    @Test @Config(qualifiers = "w640dp-h360dp-land") fun everythingFitsAt360WithLargeText() = everythingFits(2f)

    @Test @Config(qualifiers = "w800dp-h387dp-land") fun everythingFitsAt387() = everythingFits(1f)

    @Test @Config(qualifiers = "w800dp-h387dp-land") fun everythingFitsAt387WithLargeText() = everythingFits(2f)

    @Test @Config(qualifiers = "w891dp-h411dp-land") fun everythingFitsAt411() = everythingFits(1f)

    @Test @Config(qualifiers = "w891dp-h411dp-land") fun everythingFitsAt411WithLargeText() = everythingFits(2f)

    /** Narrow and low, as a split screen: the words take more lines. */
    @Test @Config(qualifiers = "w360dp-h360dp") fun everythingFitsInASplitScreen() = everythingFits(1f)

    @Test @Config(qualifiers = "w360dp-h360dp") fun everythingFitsInASplitScreenWithLargeText() = everythingFits(2f)

    @Test @Config(qualifiers = "w411dp-h891dp") fun everythingFitsInATallWindow() = everythingFits(1f)

    @Test @Config(qualifiers = "w411dp-h891dp") fun everythingFitsInATallWindowWithLargeText() = everythingFits(2f)

    /** Everybody else has left the workspace: what is known of an earlier group has the room. */
    @Test @Config(qualifiers = "w640dp-h360dp-land")
    fun anEmptyWorkspaceShowsTheEarlierGroupInALowWindow() {
        val state = NewMessageState.Ready(emptyList(), notice = GroupNotice.EarlierExists(null))
        var opened = 0
        compose.setContent { NewMessageSheet(state, onToggle = {}, onSearch = {}, onSubmit = {}, onRetry = {}, onDismiss = {}, onOpenEarlier = { opened++ }) }
        val button = compose.onNodeWithText("Open conversation").fetchSemanticsNode()
        assertEquals("all of it is seen at once", button.size.height.toFloat(), button.boundsInRoot.height, 0.5f)
        compose.onNodeWithText("Open conversation").performClick()
        assertEquals(1, opened)
        compose.onNodeWithText(compose.text(R.string.new_message_nobody)).performScrollTo().assertExists()
    }

    private fun ComposeContentTestRule.text(id: Int): String = RuntimeEnvironment.getApplication().getString(id)

    @Test
    fun anEarlierGroupIsOpenedByItsOwnButton() {
        val ready = NewMessageState.Ready(listOf(Member("a", "Ada"), Member("b", "Alan")), picked = setOf("a", "b"))
        val state = mutableStateOf(ready.copy(notice = GroupNotice.EarlierExists("Ada, Alan")))
        var opened = 0
        var sent = 0
        compose.setContent { NewMessageContent(state.value, onToggle = {}, onSearch = {}, onSubmit = { sent++ }, onRetry = {}, onOpenEarlier = { opened++ }) }
        compose.onNodeWithText("A conversation with your earlier choice already exists: Ada, Alan. A new one will be a separate conversation.")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        compose.onNodeWithText("Open conversation").performClick()
        assertEquals(1 to 0, opened to sent)

        // Both wait while it is looked for.
        state.value = state.value.copy(opening = true, finding = true)
        compose.onNodeWithText("Open conversation").assertIsNotEnabled()
        compose.onNodeWithText("Create group").assertIsNotEnabled()

        for ((notice, text) in listOf(
            GroupNotice.EarlierExists(null) to "A conversation with your earlier choice already exists. A new one will be a separate conversation.",
            GroupNotice.JustMade to "This conversation has just been created. A new one will be a separate conversation.",
        )) {
            state.value = ready.copy(notice = notice)
            compose.onNodeWithText(text).assertExists()
            compose.onNodeWithText("Open conversation").assertIsEnabled()
        }
        state.value = ready.copy(notice = GroupNotice.EarlierLeft)
        compose.onNodeWithText("The conversation was already created, and you are no longer in it. If you create it now, it will be a new conversation.").assertExists()
        compose.onNodeWithText("Open conversation").assertDoesNotExist()
        state.value = ready.copy(waits = true)
        compose.onNodeWithText("Creating…").assertIsNotEnabled()
    }

    /** Back, then whatever offers to dismiss: the scrim and the drag handle. */
    private fun closeEveryWay() {
        Espresso.pressBack()
        compose.waitForIdle()
        val dismissible = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsActions.Dismiss))
        for (index in 0 until dismissible.fetchSemanticsNodes().size) {
            if (index < dismissible.fetchSemanticsNodes().size) dismissible[index].performSemanticsAction(SemanticsActions.Dismiss)
            compose.waitForIdle()
        }
    }

    @Test
    fun leavingIsAskedForAgainBeforeItHappens() {
        var leaves = 0
        compose.setContent { ChannelInfoScreen(ChannelInfoState("g", slug = "team", participants = emptyList()), onBack = {}, onRetry = {}, onLeave = { leaves++ }) }

        compose.onNodeWithText("Leave group").performClick()
        compose.onNodeWithText("Are you sure you want to leave this group conversation?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(0, leaves)

        compose.onNodeWithText("Leave group").performClick()
        compose.onNodeWithText("Leave").performClick()
        assertEquals(1, leaves)
    }

    @Test
    fun leaveWaitsForTheGroupsWorkspaceAndNotForTheParticipants() {
        val state = mutableStateOf(ChannelInfoState("g"))
        compose.setContent { ChannelInfoScreen(state.value, onBack = {}, onRetry = {}, onLeave = {}) }
        compose.onNodeWithText("Leave group").assertIsNotEnabled()

        state.value = ChannelInfoState("g", slug = "team", loadFailed = true)

        compose.onNodeWithText("Leave group").assertIsEnabled()
    }

    @Test
    fun everythingButADirectMessageHasAboutChannel() {
        val kind = mutableStateOf(ConversationKind.GROUP)
        var asked = 0
        compose.setContent { ChannelPane(ChannelRow("c", "Name", kind = kind.value), showBack = false, onBack = {}, onInfo = { asked++ }) }

        compose.onNodeWithContentDescription("About channel").performClick()
        assertEquals(1, asked)
        kind.value = ConversationKind.CHANNEL
        compose.onNodeWithContentDescription("About channel").performClick()
        assertEquals(2, asked)

        kind.value = ConversationKind.DIRECT
        compose.onAllNodesWithContentDescription("About channel").assertCountEquals(0)
    }

    @Test
    fun aSecondTapDuringTheTransitionDoesNotStackAboutChannelTwice() {
        val backStack = NavBackStack<NavKey>(ChannelListKey, ChannelKey("c"))
        val chats = ChatsUi(listOf(ChannelSection("direct", SectionTitle.Direct, listOf(ChannelRow("c", "Ada, Alan", kind = ConversationKind.GROUP)))))
        compose.setContent {
            ChatsListDetail(backStack, chats, currentWindowAdaptiveInfo(), info = { _, _, _ -> })
        }
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false

        val button = compose.onNodeWithContentDescription("About channel")
        button.performSemanticsAction(SemanticsActions.OnClick)
        button.performSemanticsAction(SemanticsActions.OnClick)

        assertEquals(1, backStack.count { it is ChannelInfoKey })
    }

    private val access = "You’ll lose access to the conversation and its message history. Only a new group conversation can bring you back."

    /** UL-939: what is lost stands before the usual text, in the one text of the dialog, and follows changes. */
    @Test
    fun theQuestionNamesWhatALeaveDeletes() {
        val state = mutableStateOf(ChannelInfoState("g", slug = "team", participants = emptyList(), unsent = Unsent(0, false)))
        val draft = mutableStateOf(false)
        var leaves = 0
        compose.setContent { ChannelInfoScreen(state.value, onBack = {}, onRetry = {}, onLeave = { leaves++ }, typed = if (draft.value) setOf("draft") else emptySet()) }
        compose.onNodeWithText("Leave group").performClick()
        fun says(text: String) =
            compose.onNodeWithText(text).assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        fun set(unsent: Unsent?, typed: Boolean = false, failed: Boolean = false) {
            state.value = state.value.copy(unsent = unsent, unsentFailed = failed)
            draft.value = typed
        }
        says(access)

        set(Unsent(1, false))
        says("1 unsent message in this group will be deleted. $access")
        set(Unsent(3, false))
        says("3 unsent messages in this group will be deleted. $access")
        set(Unsent(2, false), typed = true)
        says("Your draft and 2 unsent messages in this group will be deleted. $access")
        set(Unsent(1, true))
        says("Your draft and 1 unsent message in this group will be deleted. $access")
        set(Unsent(0, false), typed = true)
        says("Your unsent draft in this group will be deleted. $access")
        set(Unsent(0, true))
        says("Your unsent draft in this group will be deleted. $access")
        // Not read yet: nothing is claimed, but what is known without the read is said.
        set(null)
        says(access)
        set(null, typed = true)
        says("Your unsent draft in this group will be deleted. $access")
        set(null, failed = true)
        says("Unsent messages and drafts in this group will be deleted. $access")

        compose.onNodeWithText("Leave").performClick()
        assertEquals(1, leaves)
    }

    /** UL-989: an answer is about what was there when the question was read; more text in one of them changes nothing. */
    @Test
    fun aNewItemShowsTheQuestionAgain() {
        val state = mutableStateOf(ChannelInfoState("g", slug = "team", participants = emptyList(), unsent = null))
        val typed = mutableStateOf(emptySet<String>())
        var leaves = 0
        compose.setContent { ChannelInfoScreen(state.value, onBack = {}, onRetry = {}, onLeave = { leaves++ }, typed = typed.value) }
        fun set(vararg names: String) {
            state.value = state.value.copy(unsent = Unsent(names.size, false, names = names.toSet()))
        }
        fun press() = compose.onNodeWithText("Leave").performClick()
        compose.onNodeWithText("Leave group").performClick()
        compose.waitForIdle()
        // The first read is what the question is about.
        set("a")
        compose.waitForIdle()
        set("a", "b")
        press()
        assertEquals(0, leaves)
        compose.onNodeWithText("Something new was written here after this question opened. 2 unsent messages in this group will be deleted. $access").assertExists()
        // One of them has gone out.
        set("b")
        typed.value = setOf("draft")
        press()
        assertEquals(0, leaves)
        press()
        assertEquals(1, leaves)

        // Asked anew, it is about what is there.
        compose.onNodeWithText("Leave group").performClick()
        compose.onNodeWithText("Something new", substring = true).assertDoesNotExist()
        press()
        assertEquals(2, leaves)
    }

    @Test
    fun aDraftInAThreadIsNamed() {
        compose.setContent {
            ChannelInfoScreen(ChannelInfoState("g", slug = "team", participants = emptyList(), unsent = Unsent(0, false, texts = true)), onBack = {}, onRetry = {}, onLeave = {})
        }
        compose.onNodeWithText("Leave group").performClick()
        compose.onNodeWithText("Your unsent draft in this group will be deleted. $access").assertExists()
    }

    /** As after a process death: "About channel" is restored and its group is in no list. */
    @Test
    fun aboutChannelOfAGroupThatIsNotListedCloses() {
        val tokens = signedInStore()
        val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team")) } }
        val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
        runBlocking { workspaces.refresh() }
        val users = FakeCurrentUserDao()
        val channelsApi = SessionApi<ChannelsApi>(FakeChannelsApi())
        val conversationDao = FakeConversationDao()
        val conversations = ConversationRepository(conversationDao, channelsApi, SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns)
        val messages = MessageRepository(FakeMessageDao(conversationDao), SessionApi(FakeMessagesApi()), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 0 }, tokens.signIns)
        val job = SupervisorJob()
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, CoroutineScope(job + StandardTestDispatcher()))
        val viewModel = ChannelInfoViewModel(workspaces, GroupMembership(channelsApi, channelsApi, sync, messages, tokens.signIns, EmptyCoroutineContext), conversations, tokens.signIns)
        var closed = 0

        compose.setContent { ChannelInfoRoute("gone", title = null, onBack = { closed++ }, viewModel = viewModel) }

        compose.waitUntil { closed > 0 }
        job.cancel()
    }

    /** UL-939: the model lives on after its screen, the following of the unsent messages does not. */
    @Test
    fun unsentStateIsFollowedOnlyWhileAboutChannelIsShown() {
        val tokens = signedInStore()
        val workspaceApi = FakeWorkspaceApi().apply { list = { listOf(workspace("team")) } }
        val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore(), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
        val users = FakeCurrentUserDao()
        val channelsApi = SessionApi<ChannelsApi>(FakeChannelsApi())
        val conversationDao = FakeConversationDao()
        val conversations = ConversationRepository(conversationDao, channelsApi, SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns)
        val messages = MessageRepository(FakeMessageDao(conversationDao), SessionApi(FakeMessagesApi()), SessionApi(workspaceApi), users, FakeSendScheduler(), Clock { 0 }, tokens.signIns)
        val job = SupervisorJob()
        val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, CoroutineScope(job + StandardTestDispatcher()))
        val files = MutableStateFlow<Map<String, List<UploadItem>>>(emptyMap())
        val membership = GroupMembership(channelsApi, channelsApi, sync, messages, tokens.signIns, EmptyCoroutineContext, files)
        val viewModel = ChannelInfoViewModel(workspaces, membership, conversations, tokens.signIns)
        val shown = mutableStateOf(true)

        compose.setContent { if (shown.value) ChannelInfoRoute("g", title = null, onBack = {}, viewModel = viewModel) }
        fun followers(count: Int) {
            compose.waitForIdle()
            assertEquals(count, files.subscriptionCount.value)
        }
        followers(1)
        shown.value = false
        followers(0)
        shown.value = true
        followers(1)
        job.cancel()
    }

    @Test
    fun aConversationNotListedYetIsNotCalledMissingWhileTheListIsRead() {
        val loading = mutableStateOf(true)
        compose.setContent { ChannelPane(null, showBack = false, onBack = {}, loading = loading.value) }
        compose.onNodeWithText("Conversation not found").assertDoesNotExist()

        loading.value = false

        compose.onNodeWithText("Conversation not found").assertExists()
    }

    @Test
    fun closingTheConversationClosesItsAboutScreenToo() {
        val backStack = NavBackStack<NavKey>(ChannelListKey, ChannelKey("c"), ChannelInfoKey("c"))

        backStack.closeChannel()

        assertEquals(listOf<NavKey>(ChannelListKey), backStack.toList())
    }
}
