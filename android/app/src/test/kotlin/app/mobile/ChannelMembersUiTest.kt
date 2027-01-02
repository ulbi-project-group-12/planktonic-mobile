package app.mobile

import android.app.Application
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import app.mobile.chats.AcceptResult
import app.mobile.chats.ChannelInviteLink
import app.mobile.chats.ChannelPerson
import app.mobile.chats.Member
import app.mobile.chats.PendingInvitation
import app.mobile.chats.Roster
import app.mobile.chats.Unsent
import app.mobile.data.local.ConversationKind
import app.mobile.ui.chats.ChannelInfoScreen
import app.mobile.ui.chats.ChannelInfoState
import app.mobile.ui.chats.ChannelInviteDialog
import app.mobile.ui.chats.ChannelInviteState
import app.mobile.ui.chats.ChannelMembersState
import app.mobile.ui.chats.CreatedInvitation
import app.mobile.ui.chats.InviteDraft
import app.mobile.ui.chats.InviteForm
import app.mobile.ui.chats.MembersActions
import app.mobile.ui.chats.MembersNotice
import app.mobile.ui.chats.WorkspaceSwitch
import java.time.Instant
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** "About channel" of a project channel, the invite form and an opened invitation (UL-621). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h1200dp")
class ChannelMembersUiTest {
    @get:Rule
    val compose = createComposeRule()

    private val roster = Roster(
        canInvite = true,
        candidates = listOf(Member("g", "Grace"), Member("l", "Linus")),
        people = listOf(ChannelPerson("a", "Ada", isAdmin = true, canRemove = false), ChannelPerson("b", "Alan", isAdmin = false, canRemove = true)),
    )
    private val invitation = PendingInvitation("i", "k", "Ken", Instant.parse("2027-01-01T00:00:00Z"), "https://app.example.com/x")
    private val admin = ChannelMembersState(roster = roster, invitations = listOf(invitation))
    private val info = ChannelInfoState("c", kind = ConversationKind.CHANNEL, isPrivate = true, slug = "team", unsent = Unsent(0, false))
    private val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)

    private fun show(members: ChannelMembersState, info: ChannelInfoState = this.info, onLeave: () -> Unit = {}, actions: MembersActions = MembersActions()) =
        compose.setContent { ChannelInfoScreen(info, onBack = {}, onRetry = {}, onLeave = onLeave, members = members, actions = actions) }

    private fun reach(text: String) = compose.onNode(hasScrollToNodeAction()).performScrollToNode(hasText(text))

    @Test
    fun removingNamesThePersonAndAsksFirst() {
        val removed = mutableListOf<String>()
        show(admin, actions = MembersActions(onRemove = { removed += it }))

        compose.onNodeWithContentDescription("Remove Ada from the channel").assertDoesNotExist()
        compose.onNodeWithContentDescription("Remove Alan from the channel").performClick()
        compose.onNodeWithText("Remove Alan from the channel?").assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(emptyList<String>(), removed)

        compose.onNodeWithContentDescription("Remove Alan from the channel").performClick()
        compose.onAllNodesWithText("Remove").let { it[it.fetchSemanticsNodes().lastIndex].performClick() }
        assertEquals(listOf("b"), removed)
    }

    /** UL-1109. */
    @Test
    fun somebodyBlockedHasAMarkAndCanBeRemoved() {
        val removed = mutableListOf<String>()
        val eve = ChannelPerson("e", "Eve", isAdmin = false, canRemove = true, isBlocked = true)
        val state = mutableStateOf(admin.copy(roster = roster.copy(people = roster.people + eve)))
        compose.setContent { ChannelInfoScreen(info, onBack = {}, onRetry = {}, onLeave = {}, members = state.value, actions = MembersActions(onRemove = { removed += it })) }
        reach("Eve")
        compose.onNodeWithText("Eve").assert(hasText("Member")).assert(hasText("Blocked"))
        compose.onNodeWithText("Alan").assert(!hasText("Blocked"))

        compose.onNodeWithContentDescription("Remove Eve from the channel").performClick()
        val text = "They will lose access to this private channel and its history. They can come back by a new invitation only after their account is unblocked."
        compose.onNodeWithText(text).assertExists()
        // The rows can go while the question is open: it stays true.
        state.value = ChannelMembersState()
        compose.onNodeWithText(text).assertExists()
        state.value = admin
        compose.onAllNodesWithText("Remove").let { it[it.fetchSemanticsNodes().lastIndex].performClick() }
        assertEquals(listOf("e"), removed)

        compose.onNodeWithContentDescription("Remove Alan from the channel").performClick()
        compose.onNodeWithText("They will lose access to this private channel and its history. To come back, they will need a new invitation.").assertExists()
    }

    @Test
    fun revokingNamesThePersonAndAsksFirst() {
        val revoked = mutableListOf<String>()
        show(admin, actions = MembersActions(onRevoke = { revoked += it }))

        compose.onNodeWithContentDescription("Revoke invitation for Ken").performClick()
        assertEquals(emptyList<String>(), revoked)
        compose.onNodeWithText("Revoke the invitation for Ken? The link will stop working.").assertExists()
        compose.onAllNodesWithText("Revoke").let { it[it.fetchSemanticsNodes().lastIndex].performClick() }

        assertEquals(listOf("i"), revoked)
    }

    @Test
    fun aCopiedLinkIsAnnounced() {
        show(admin)
        compose.onNodeWithContentDescription("Share the invitation link for Ken").assertExists()

        compose.onNodeWithContentDescription("Copy the invitation link for Ken").performClick()

        compose.onNodeWithText("Link copied.").assert(polite)
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        assertEquals(invitation.link, clipboard.primaryClip?.getItemAt(0)?.text.toString())
    }

    @Test
    fun aMemberSeesOnlyThePeople() {
        show(ChannelMembersState(roster = roster.withoutRights(), invitations = emptyList()))

        compose.onNodeWithText("Private channel").assertExists()
        compose.onNodeWithText("Alan").assertExists()
        for (text in listOf("Invite someone", "Pending invitations", "Remove")) compose.onAllNodesWithText(text).assertCountEquals(0)
    }

    /** T40, T41 */
    @Test
    fun aPrivateChannelIsLeftAfterAQuestionInItsOwnWords() {
        var leaves = 0
        show(admin, info.copy(unsent = Unsent(2, false)), onLeave = { leaves++ })
        reach("Leave channel")
        compose.onNodeWithText("Leave channel").performClick()
        compose.onNodeWithText("Are you sure you want to leave this channel?").assertExists()
        compose.onNodeWithText("2 unsent messages in this channel will be deleted. You’ll lose access to the channel and its message history.").assertExists()
        assertEquals(0, leaves)

        compose.onNodeWithText("Leave").performClick()

        assertEquals(1, leaves)
    }

    /** T42 */
    @Test
    fun aPublicChannelIsNotLeft() {
        show(ChannelMembersState(roster = roster.withoutRights(), invitations = emptyList()), info.copy(isPrivate = false))

        compose.onNodeWithText("Public channel").assertExists()
        compose.onNodeWithText("Leave channel").assertDoesNotExist()
    }

    @Test
    fun nothingIsClaimedBeforeTheKindIsKnown() {
        compose.setContent { ChannelInfoScreen(ChannelInfoState("c"), onBack = {}, onRetry = {}, onLeave = {}, isKnown = false) }

        compose.onNodeWithText("Leave group").assertDoesNotExist()
        compose.onNodeWithText("Participants").assertDoesNotExist()
    }

    @Test
    fun whatWentWrongIsAnnounced() {
        show(admin.copy(notice = MembersNotice.REMOVE_UNCLEAR, joinedMeanwhile = listOf(invitation, invitation.copy(id = "j", userId = "m", name = "Mia"))))
        for (name in listOf("Ken", "Mia")) {
            compose.onNodeWithText("$name has already accepted the invitation and is in the channel.").assert(polite)
        }

        compose.onNodeWithText("The server’s answer was lost, so the change may have been made. Read the lists again before another try.").assert(polite)
    }

    // The invite form.

    private fun form(state: () -> ChannelMembersState, actions: MembersActions = MembersActions()): StateRestorationTester {
        val tester = StateRestorationTester(compose)
        tester.setContent {
            var draft by rememberSaveable(stateSaver = InviteDraft.Saver) { mutableStateOf(InviteDraft()) }
            androidx.compose.foundation.layout.Column { InviteForm(state(), draft, { draft = it }, actions) }
        }
        return tester
    }

    /** T37 */
    @Test
    fun whatIsTypedAndPickedOutlivesTheProcess() {
        val state = mutableStateOf(admin)
        val sent = mutableListOf<String>()
        val tester = form({ state.value }, MembersActions(onInvite = { id, _ -> sent += id }))
        compose.onNodeWithText("Invite").assertIsNotEnabled()
        compose.onNodeWithText("Search people").performTextInput("lin")
        compose.onNodeWithText("Grace").assertDoesNotExist()
        compose.onNodeWithText("Linus").performClick()

        tester.emulateSavedInstanceStateRestore()

        compose.onNodeWithText("lin").assertExists()
        compose.onNodeWithText("Linus").assertIsSelected()
        compose.onNodeWithText("Invite Linus").assertIsEnabled().performClick()
        assertEquals(listOf("l"), sent)

        state.value = admin.copy(roster = roster.copy(candidates = listOf(Member("g", "Grace"))))
        compose.onNodeWithText("Linus can’t be invited any more: already in the channel or no longer in the project.").assert(polite)
        compose.onNodeWithText("Invite").assertIsNotEnabled()
    }

    @Test
    fun aMadeInvitationShowsItsLink() {
        form({ admin.copy(created = CreatedInvitation("n", "Linus", "https://app.example.com/new")) })

        compose.onNodeWithText("Invitation created. The recipient can join by accepting it.").assert(polite)
        compose.onNodeWithText("https://app.example.com/new").assertExists()
        compose.onNodeWithContentDescription("Copy the invitation link for Linus").assertExists()
    }

    @Test
    fun aRightLostWhileTheFormIsOpenIsSaidOnce() {
        val text = "Only an admin can do this, and only while the channel is not archived."
        val state = mutableStateOf(ChannelMembersState(roster = roster.withoutRights(), invitations = emptyList()))
        form({ state.value })
        compose.onAllNodesWithText(text).assertCountEquals(1)

        state.value = state.value.copy(notice = MembersNotice.INVITE_FORBIDDEN)

        compose.onAllNodesWithText(text).assertCountEquals(1)
        compose.onNodeWithText("Invite").assertDoesNotExist()
    }

    @Test
    fun withoutTheRightsALostAnswerIsNotCalledARefusal() {
        val state = ChannelMembersState(roster = roster.withoutRights(), invitations = emptyList(), notice = MembersNotice.INVITE_UNCLEAR)
        form({ state })

        compose.onNodeWithText("The server’s answer was lost, so the change may have been made. You can’t see the invitations of this channel any more.").assert(polite)
        compose.onNodeWithText("Only an admin can do this, and only while the channel is not archived.").assertDoesNotExist()
    }

    // An opened invitation.

    @Test
    fun anInvitationOffersOnlyWhatCanStillHelp() {
        val link = ChannelInviteLink("team", "c", "i")
        val state = mutableStateOf(ChannelInviteState(link))
        val switch = mutableStateOf(WorkspaceSwitch(null))
        compose.setContent { ChannelInviteDialog(state.value, onAccept = {}, onDismiss = {}, switchesTo = switch.value) }
        compose.onNodeWithText("Accept invitation").assertIsEnabled()
        compose.onNodeWithText("The app will switch to another workspace.").assertExists()
        switch.value = WorkspaceSwitch("Other")
        compose.onNodeWithText("The app will switch to the workspace Other.").assertExists()
        compose.onNodeWithText("Not now").assertIsEnabled()

        state.value = ChannelInviteState(link, busy = true)
        compose.onNodeWithText("Accept invitation").assertIsNotEnabled()
        compose.onNodeWithText("Accepting the invitation…").assert(polite)

        state.value = ChannelInviteState(link, result = AcceptResult.JOINED)
        compose.onNodeWithText("Open channel").assertIsEnabled()

        for (over in listOf(AcceptResult.EXPIRED, AcceptResult.UNAVAILABLE)) {
            state.value = ChannelInviteState(link, result = over)
            compose.onNodeWithText("Accept invitation").assertDoesNotExist()
            compose.onNodeWithText("Close").assertIsEnabled()
            compose.onNodeWithText("The app will switch to the workspace Other.").assertDoesNotExist()
        }
    }
}
