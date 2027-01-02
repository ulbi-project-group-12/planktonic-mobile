package app.mobile

import android.app.Application
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTouchHeightIsEqualTo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTouchWidthIsEqualTo
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import app.mobile.chats.OpenResult
import app.mobile.push.PendingPushOpen
import app.mobile.ui.chats.ChannelRow
import app.mobile.ui.chats.ChannelSection
import app.mobile.ui.chats.ChatsUi
import app.mobile.ui.chats.LocalOnlinePeople
import app.mobile.ui.chats.OnlinePeople
import app.mobile.ui.chats.ProjectScreens
import app.mobile.ui.chats.SectionTitle
import app.mobile.ui.main.MainScaffold
import app.mobile.ui.theme.AppTheme
import app.mobile.ui.workspace.MemberConversation
import app.mobile.ui.workspace.WorkspaceMembersActions
import app.mobile.ui.workspace.WorkspaceMembersRoute
import app.mobile.ui.workspace.WorkspaceMembersScreen
import app.mobile.ui.workspace.WorkspaceMembersViewModel
import app.mobile.ui.workspace.WorkspaceSwitcher
import app.mobile.ui.workspace.WorkspacesState
import app.mobile.workspace.MemberChange
import app.mobile.workspace.MemberNotice
import app.mobile.workspace.MemberProblem
import app.mobile.workspace.MembersFailure
import app.mobile.workspace.Workspace
import app.mobile.workspace.WorkspaceMember
import app.mobile.workspace.WorkspaceMembersState
import app.mobile.workspace.WorkspaceRole
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The people of a workspace on screen and in the shell (UL-627). */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class, qualifiers = "w411dp-h891dp")
class WorkspaceMembersScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val me = WorkspaceMember("me", "Me", WorkspaceRole.OWNER)
    private val ann = WorkspaceMember("ann", "Ann", WorkspaceRole.ADMIN)
    private val bob = WorkspaceMember("bob", "Bob", WorkspaceRole.MEMBER)
    private val gus = WorkspaceMember("gus", "Gus", null)
    private val read = WorkspaceMembersState(listOf(bob, me, gus, ann), WorkspaceRole.OWNER)
    private val removal = MemberChange.Remove("bob", "Bob")

    private var state by mutableStateOf(read)
    private var conversation by mutableStateOf<MemberConversation?>(null)
    private val done = mutableListOf<String>()
    private val actions = WorkspaceMembersActions(
        onRefresh = { done += "refresh" },
        onMessage = { done += "message ${it.name}" },
        onSetRole = { id, role -> done += "$id $role" },
        onRemove = { done += "remove $it" },
        onTransfer = { done += "transfer $it" },
        onTransferEnded = { done += "end" },
    )

    @Before
    fun mainDispatcher() = Dispatchers.setMain(UnconfinedTestDispatcher())

    @After
    fun resetMainDispatcher() = Dispatchers.resetMain()

    private fun node(text: String) = compose.onNodeWithText(text)
    private fun menuOf(name: String, label: String = "Actions") = compose.onNodeWithContentDescription("$label: $name")
    private fun inDialog(text: String) = compose.onNode(hasText(text) and hasAnyAncestor(isDialog()))

    private fun show(online: Set<String>? = null, isDark: Boolean = false, height: Int? = null): StateRestorationTester = StateRestorationTester(compose).also { tester ->
        tester.setContent {
            AppTheme(darkTheme = isDark) {
                CompositionLocalProvider(LocalOnlinePeople provides OnlinePeople(mutableStateOf(online), mutableStateOf(emptyMap()))) {
                    Box(if (height == null) Modifier else Modifier.requiredSize(411.dp, height.dp)) { WorkspaceMembersScreen(state, "me", conversation, actions, onBack = {}) }
                }
            }
        }
    }

    @Test
    fun theRowsHaveRolesAndPresence() {
        show(online = setOf("bob"))
        val tops = listOf("Me", "Ann", "Bob", "Gus").map { node(it).assertIsDisplayed().getUnclippedBoundsInRoot().top }
        assertEquals("the owner first, then by name", tops.sorted(), tops)
        node("Owner").assertIsDisplayed()
        node("Admin").assertIsDisplayed()
        node("Member").assertIsDisplayed()
        compose.onNodeWithContentDescription("Online").assertIsDisplayed()
        menuOf("Me").assertDoesNotExist()
        menuOf("Ann").assertTouchHeightIsEqualTo(48.dp).assertTouchWidthIsEqualTo(48.dp)
    }

    @Test
    fun nothingIsSaidWhenPresenceIsNotKnown() {
        show(online = null)
        node("Bob").assertIsDisplayed()
        compose.onNodeWithContentDescription("Online").assertDoesNotExist()
    }

    @Test
    fun theOwnerSetsARole() {
        show()
        menuOf("Ann").performClick()
        node("Role: Admin").assertIsSelected().performClick()
        assertEquals("the role that it is", emptyList<String>(), done)
        menuOf("Ann").performClick()
        node("Role: Member").performClick()
        assertEquals(listOf("ann MEMBER"), done)
        node("Role: Member").assertDoesNotExist()
    }

    @Test
    fun whoMayNotIsOfferedNothing() {
        state = read.copy(viewerRole = WorkspaceRole.ADMIN)
        show()
        menuOf("Bob").performClick()
        node("Remove").assertIsDisplayed()
        node("Role: Admin").assertDoesNotExist()
        node("Transfer the workspace…").assertDoesNotExist()
        node("Message").performClick()
        assertEquals(listOf("message Bob"), done)
        for (viewer in listOf(WorkspaceRole.MEMBER, null)) {
            compose.runOnIdle { state = read.copy(viewerRole = viewer) }
            menuOf("Bob").performClick()
            node("Remove").assertDoesNotExist()
            node("Message").performClick()
        }
        // A role that the app does not know.
        compose.runOnIdle { state = read }
        menuOf("Gus").performClick()
        node("Remove").assertDoesNotExist()
        node("Role: Member").assertDoesNotExist()
        node("Transfer the workspace…").assertDoesNotExist()
    }

    /** The right is lost while the menu is open: no item moves, and none of them can be pressed any more. */
    @Test
    fun anOpenMenuStaysAsItIs() {
        show()
        menuOf("Bob").performClick()
        val top = node("Remove").assertIsEnabled().getUnclippedBoundsInRoot().top
        compose.runOnIdle { state = read.copy(viewerRole = null) }
        node("Remove").assertIsNotEnabled()
        node("Role: Admin").assertIsNotEnabled()
        node("Message").assertIsEnabled()
        assertEquals(top, node("Remove").getUnclippedBoundsInRoot().top)
    }

    @Test
    fun oneChangeAtATime() {
        state = read.copy(busy = removal)
        conversation = MemberConversation.Opening
        show()
        menuOf("Ann").performClick()
        for (item in listOf("Message", "Role: Member", "Transfer the workspace…", "Remove")) node(item).assertIsNotEnabled()
    }

    @Test
    fun aRemovalIsAskedAboutFirst() {
        val tester = show()
        menuOf("Bob").performClick()
        node("Remove").performClick()
        node("Remove from the workspace?").assertIsDisplayed()
        node("Bob will lose access to the workspace, its projects and channels, and their tasks will have no assignee. They can come back by a new invitation.").assertIsDisplayed()
        assertEquals(emptyList<String>(), done)
        tester.emulateSavedInstanceStateRestore()
        inDialog("Cancel").performClick()
        node("Remove from the workspace?").assertDoesNotExist()
        assertEquals(emptyList<String>(), done)
        menuOf("Bob").performClick()
        node("Remove").performClick()
        inDialog("Remove").performClick()
        assertEquals(listOf("remove bob"), done)
        node("Remove from the workspace?").assertDoesNotExist()
    }

    @Test
    fun theQuestionGoesWithThePersonOrTheRight() {
        show()
        for (without in listOf(read.copy(people = listOf(me, ann)), read.copy(viewerRole = null), WorkspaceMembersState(), WorkspaceMembersState(failure = MembersFailure.WORKSPACE_GONE))) {
            menuOf("Bob").performClick()
            node("Remove").performClick()
            node("Remove from the workspace?").assertIsDisplayed()
            compose.runOnIdle { state = without }
            node("Remove from the workspace?").assertDoesNotExist()
            compose.runOnIdle { state = read }
            compose.waitForIdle()
            node("Remove from the workspace?").assertDoesNotExist()
        }
    }

    // Blocked people (UL-1109)

    private val eve = WorkspaceMember("eve", "Eve", WorkspaceRole.MEMBER, isBlocked = true)

    @Test
    fun somebodyBlockedHasAMarkAndCanOnlyBeRemoved() {
        state = read.copy(people = read.people!! + eve)
        show()
        // One stop of TalkBack, with the name.
        node("Eve").assertIsDisplayed().assert(hasText("Member")).assert(hasText("Blocked"))
        for (name in listOf("Me", "Ann", "Bob", "Gus")) node(name).assert(!hasText("Blocked"))
        menuOf("Eve").performClick()
        for (item in listOf("Message", "Role: Admin", "Role: Member", "Transfer the workspace…")) node(item).assertDoesNotExist()
        node("Remove").performClick()
        node("Eve will lose access to the workspace, its projects and channels, and their tasks will have no assignee. They can come back by a new invitation only after their account is unblocked.").assertIsDisplayed()
        inDialog("Remove").performClick()
        assertEquals(listOf("remove eve"), done)
    }

    @Test
    fun aBlockedOwnerHasTheMarkAndNoButton() {
        state = WorkspaceMembersState(listOf(me.copy(role = WorkspaceRole.ADMIN), ann.copy(role = WorkspaceRole.OWNER, isBlocked = true)), WorkspaceRole.ADMIN)
        show()
        node("Ann").assertIsDisplayed().assert(hasText("Owner")).assert(hasText("Blocked"))
        menuOf("Ann").assertDoesNotExist()
    }

    /** The rows are of an earlier right until they are read again. */
    @Test
    fun whoMayNotRemoveDoesNotSeeTheBlocked() {
        state = read.copy(people = read.people!! + eve)
        show()
        menuOf("Eve").performClick()
        node("Remove").performClick()
        for (viewer in listOf(WorkspaceRole.MEMBER, null)) {
            compose.runOnIdle { state = state.copy(viewerRole = viewer) }
            node("Eve").assertDoesNotExist()
            node("Blocked").assertDoesNotExist()
            node("Remove from the workspace?").assertDoesNotExist()
            node("Bob").assertIsDisplayed()
        }
    }

    /** Blocked while the menu or the dialog is open: what is over cannot be pressed. */
    @Test
    fun somebodyBlockedMeanwhileGetsNothing() {
        val now = read.copy(people = listOf(me, ann, bob.copy(isBlocked = true)))
        show()
        menuOf("Bob").performClick()
        compose.runOnIdle { state = now }
        for (item in listOf("Message", "Role: Admin", "Transfer the workspace…")) node(item).assertIsNotEnabled()
        node("Remove").assertIsEnabled().performClick()
        inDialog("Cancel").performClick()
        compose.runOnIdle { state = read }
        askAboutTransfer()
        compose.runOnIdle { state = now }
        node(transferTitle).assertDoesNotExist()
    }

    @Test
    @Config(qualifiers = "ru-w411dp-h891dp")
    fun theBlockedInRussian() {
        state = read.copy(people = read.people!! + eve)
        show()
        node("Eve").assert(hasText("Участник")).assert(hasText("Заблокирован"))
        menuOf("Eve", "Действия").performClick()
        node("Убрать").performClick()
        node("Eve потеряет доступ к пространству, его проектам и каналам, а задачи этого человека останутся без исполнителя. Вернуться можно будет по новому приглашению и только после разблокировки аккаунта.").assertIsDisplayed()
    }

    private val toBob = MemberChange.Transfer("bob", "Bob")
    private val transferTitle = "Transfer the workspace"

    private fun askAboutTransfer() {
        menuOf("Bob").performClick()
        node("Transfer the workspace…").performClick()
        node(transferTitle).assertIsDisplayed()
        done.clear()
    }

    @Test
    fun aTransferSaysWhoCanGiveItBackAndStaysUntilItIsDone() {
        val tester = show()
        menuOf("Bob").performClick()
        node("Transfer the workspace…").performClick()
        node("Bob will become the owner. You will stay in the workspace as an admin.").assertIsDisplayed()
        node("Only the new owner can give the workspace back.").assertIsDisplayed()
        assertEquals("what an earlier one was told goes, and nothing is sent", listOf("end"), done)
        done.clear()
        tester.emulateSavedInstanceStateRestore()
        inDialog("Transfer").performClick()
        assertEquals(listOf("transfer bob"), done)
        compose.runOnIdle { state = read.copy(busy = toBob) }
        inDialog("Transferring…").assertIsNotEnabled()
        // Rows that are in doubt, or a right that is read again, close nothing that is out.
        compose.runOnIdle { state = WorkspaceMembersState(busy = toBob) }
        inDialog("Transferring…").assertIsDisplayed()
        compose.runOnIdle { state = read.copy(people = listOf(me.copy(role = WorkspaceRole.ADMIN), ann, bob.copy(role = WorkspaceRole.OWNER)), viewerRole = WorkspaceRole.ADMIN, handedOver = toBob) }
        node(transferTitle).assertDoesNotExist()
        node("Bob is now the owner. You are an admin.").assertIsDisplayed().assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
        menuOf("Ann").performClick()
        node("Transfer the workspace…").assertDoesNotExist()
        node("Role: Member").assertDoesNotExist()
    }

    @Test
    fun aClosedTransferSendsNothing() {
        show()
        askAboutTransfer()
        inDialog("Cancel").performClick()
        node(transferTitle).assertDoesNotExist()
        assertEquals(listOf("end"), done)
        // An answer after that is told in the list.
        compose.runOnIdle { state = read.copy(notice = MemberNotice(toBob, MemberProblem.CHANGED)) }
        node(transferTitle).assertDoesNotExist()
        node("The workspace was not transferred. Someone has just changed this member’s role. Check it and try again.").assertIsDisplayed()
    }

    @Test
    fun theDialogSaysWhyAndWhetherARepeatHelps() {
        show()
        askAboutTransfer()
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        for ((problem, text) in listOf(
            MemberProblem.UNKNOWN to "No answer from the server: the workspace may already have a new owner. Check your connection and try again: if it has already been transferred, nothing will change.",
            MemberProblem.CHANGED to "The workspace was not transferred. Someone has just changed this member’s role. Check it and try again.",
            MemberProblem.OFFLINE to "The workspace was not transferred. No connection to the server. Check the network and try again.",
            MemberProblem.NOT_CONFIRMED to "The workspace was not transferred. The server still asks to confirm it’s you. Try again.",
            MemberProblem.FAILED to "The workspace was not transferred. The server cannot do this right now. Try again later.",
        )) {
            compose.runOnIdle { state = read.copy(notice = MemberNotice(toBob, problem)) }
            // In the dialog only, and not behind it too.
            node(text).assertIsDisplayed().assert(polite).assert(hasAnyAncestor(isDialog()))
            inDialog("Transfer").assertIsEnabled()
        }
        // An earlier try may have been done: why this one was not, and not a word of the workspace.
        for ((problem, text) in listOf(
            MemberProblem.FORBIDDEN to "Only the owner can transfer the workspace, and you are not the owner now.",
            MemberProblem.NOT_CONFIRMED to "The server still asks to confirm it’s you. Try again.",
        )) {
            compose.runOnIdle { state = read.copy(notice = MemberNotice(toBob, problem, isUnclear = true)) }
            node(text).assertIsDisplayed()
        }
        compose.runOnIdle { state = read.copy(isResting = true, notice = MemberNotice(toBob, MemberProblem.RATE_LIMITED)) }
        inDialog("Transfer").assertIsNotEnabled()
        // Nobody knows the right now: it may come back.
        compose.runOnIdle { state = read.copy(viewerRole = null, notice = MemberNotice(toBob, MemberProblem.UNKNOWN)) }
        inDialog("Transfer").assertIsNotEnabled()
        val gone = read.copy(people = listOf(me, ann))
        val noOwner = read.copy(viewerRole = WorkspaceRole.ADMIN)
        for ((over, text) in listOf(
            read.copy(viewerRole = null, notice = MemberNotice(toBob, MemberProblem.FORBIDDEN)) to "The workspace was not transferred. Only the owner can transfer the workspace, and you are not the owner now.",
            gone.copy(notice = MemberNotice(toBob, MemberProblem.LEFT)) to "The workspace was not transferred. This person is no longer a member of the workspace.",
            noOwner.copy(notice = MemberNotice(toBob, MemberProblem.UNKNOWN)) to null,
        )) {
            compose.runOnIdle { state = over }
            text?.let { node(it).assertIsDisplayed() }
            inDialog("Transfer").assertDoesNotExist()
            inDialog("Close").assertIsDisplayed()
        }
        done.clear()
        inDialog("Close").performClick()
        assertEquals(listOf("end"), done)
        node(transferTitle).assertDoesNotExist()
    }

    @Test
    fun theTransferIsNotAskedAboutWithoutThePersonOrTheRight() {
        show()
        for (without in listOf(read.copy(people = listOf(me, ann)), read.copy(viewerRole = null), WorkspaceMembersState(), WorkspaceMembersState(failure = MembersFailure.WORKSPACE_GONE))) {
            askAboutTransfer()
            compose.runOnIdle { state = without }
            node(transferTitle).assertDoesNotExist()
            compose.runOnIdle { state = read }
            compose.waitForIdle()
            node(transferTitle).assertDoesNotExist()
        }
    }

    @Test
    fun whatWentWrongIsToldWhereItIsSeen() {
        // As low as a landscape phone, with more rows than it has room for.
        state = read.copy(people = read.people!! + (1..30).map { WorkspaceMember("p$it", "Person $it", WorkspaceRole.MEMBER) })
        show(height = 300)
        val polite = SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        val role = MemberChange.SetRole("bob", "Bob", WorkspaceRole.ADMIN)
        val top = node("Me").getUnclippedBoundsInRoot().top
        for ((notice, text) in listOf(
            MemberNotice(removal, MemberProblem.FORBIDDEN) to "You don’t have the right to make this change, or the member’s role is already different.",
            MemberNotice(role, MemberProblem.CHANGED) to "Someone has just changed this member’s role. Your change was not made.",
            MemberNotice(role, MemberProblem.LEFT) to "This person is no longer a member of the workspace.",
            MemberNotice(role, MemberProblem.UNKNOWN) to "No answer from the server: the role may have changed (Bob). Check the list before you try again.",
            MemberNotice(removal, MemberProblem.UNKNOWN) to "No answer from the server: the member may have been removed (Bob). Check the list before you try again.",
            MemberNotice(role, MemberProblem.OFFLINE) to "No connection to the server. Check the network and try again.",
            MemberNotice(role, MemberProblem.RATE_LIMITED) to "Too many attempts. Wait a moment and try again.",
            MemberNotice(role, MemberProblem.FAILED) to "Couldn’t change the role",
            MemberNotice(removal, MemberProblem.FAILED) to "Couldn’t remove the member",
        )) {
            compose.runOnIdle { state = state.copy(notice = notice) }
            node(text).assertIsDisplayed().assert(polite)
            assertEquals("no row moves", top, node("Me").getUnclippedBoundsInRoot().top)
        }
        compose.runOnIdle { state = state.copy(notice = null) }
        for ((result, text) in listOf(OpenResult.Forbidden to "You cannot write to this person.", OpenResult.Unavailable to "Could not open the conversation")) {
            compose.runOnIdle { conversation = MemberConversation.Failed(result) }
            node(text).assertIsDisplayed().assert(polite)
        }
    }

    @Test
    fun aListThatIsMissingSaysWhy() {
        state = WorkspaceMembersState()
        show()
        compose.onNodeWithContentDescription("Loading members").assertIsDisplayed()
        compose.runOnIdle { state = WorkspaceMembersState(failure = MembersFailure.FAILED) }
        compose.onNodeWithContentDescription("Loading members").assertDoesNotExist()
        node("Couldn’t load members").assertIsDisplayed()
        node("Try again").performClick()
        compose.runOnIdle { state = WorkspaceMembersState(failure = MembersFailure.WORKSPACE_GONE) }
        node("Workspace not found").assertIsDisplayed()
        node("Try again").performClick()
        assertEquals(listOf("refresh", "refresh"), done)
        compose.runOnIdle { state = read.copy(failure = MembersFailure.FAILED) }
        node("Bob").assertIsDisplayed()
        node("Couldn’t load members").assertIsDisplayed()
    }

    @Test
    @Config(qualifiers = "ru-w411dp-h891dp")
    fun inRussianAndInTheDark() {
        show(isDark = true)
        node("Участники").assertIsDisplayed()
        node("Владелец").assertIsDisplayed()
        menuOf("Bob", "Действия").performClick()
        node("Роль: Участник").assertIsSelected()
        node("Передать пространство…").performClick()
        node("Новым владельцем станет Bob. Вы останетесь в пространстве администратором.").assertIsDisplayed()
        node("Вернуть владение сможет только новый владелец.").assertIsDisplayed()
        inDialog("Отмена").performClick()
        done.clear()
        menuOf("Bob", "Действия").performClick()
        node("Убрать").performClick()
        node("Убрать из пространства?").assertIsDisplayed()
        inDialog("Убрать").performClick()
        assertEquals(listOf("remove bob"), done)
        compose.runOnIdle { state = read.copy(notice = MemberNotice(removal, MemberProblem.UNKNOWN)) }
        node("Сервер не ответил: возможно, участник уже убран (Bob). Проверьте список, прежде чем пробовать ещё раз.").assertIsDisplayed()
        compose.runOnIdle { state = read.copy(handedOver = toBob) }
        node("Новый владелец — Bob. Вы теперь администратор.").assertIsDisplayed()
    }

    // The shell

    private fun shell(): Triple<MembersWorld, WorkspaceMembersViewModel, StateRestorationTester> {
        val world = MembersWorld(CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()))
        runBlocking { world.workspaces.refresh() }
        val model = WorkspaceMembersViewModel(world.workspaces, world.members, world.conversations, PendingPushOpen(), world.tokens.signIns)
        val tester = StateRestorationTester(compose)
        tester.setContent {
            val workspace by world.workspaces.current.collectAsState(null)
            val wish by model.wish.collectAsState()
            AppTheme {
                MainScaffold(
                    chats = ChatsUi(listOf(ChannelSection("direct", SectionTitle.Direct, listOf(ChannelRow("c1", "general", ""))))),
                    profile = { Text("the profile") },
                    workspaceSlug = workspace?.slug,
                    conversation = { id, _ -> Text("feed of $id") },
                    tasks = { _, _, _ -> Text("the tasks") },
                    projects = ProjectScreens(workspace?.slug, { _, _, _, _ -> }, { _, _ -> }, { _, _ -> }, members = { onBack -> WorkspaceMembersRoute(model, onBack) }),
                    members = wish,
                    takeMembers = model::takeWish,
                )
            }
        }
        compose.waitForIdle()
        return Triple(world, model, tester)
    }

    @Test
    fun theListOpensFromAnyTabAndStaysThroughARotation() {
        val (world, model, tester) = shell()
        node("Tasks").performClick()
        node("the tasks").assertIsDisplayed()
        compose.runOnIdle { model.wishOpen() }
        node("Ann").assertIsDisplayed()
        assertEquals(1, world.count("people"))
        tester.emulateSavedInstanceStateRestore()
        node("Ann").assertIsDisplayed()
        compose.onNodeWithContentDescription("Back").performClick()
        node("Ann").assertDoesNotExist()
        node("general").assertIsDisplayed()
        // Nobody looks any more.
        world.asked.clear()
        compose.runOnIdle { world.connect() }
        compose.waitForIdle()
        assertEquals(0, world.count("people"))
    }

    @Test
    fun anotherWorkspaceClosesTheList() {
        val (world, model) = shell()
        compose.runOnIdle { model.wishOpen() }
        node("Ann").assertIsDisplayed()
        runBlocking { world.workspaces.select("other") }
        compose.waitForIdle()
        node("Ann").assertDoesNotExist()
        node("general").assertIsDisplayed()
    }

    /** As long as the shell has not closed the list: the next workspace has the same person, and the question was not about that one. */
    @Test
    fun theQuestionGoesWithItsWorkspace() {
        val world = MembersWorld(CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher()))
        runBlocking { world.workspaces.refresh() }
        val model = WorkspaceMembersViewModel(world.workspaces, world.members, world.conversations, PendingPushOpen(), world.tokens.signIns)
        world.members.show(world.other)
        compose.setContent { AppTheme { WorkspaceMembersRoute(model, onBack = {}) } }
        menuOf("Bob").performClick()
        node("Remove").performClick()
        node("Remove from the workspace?").assertIsDisplayed()
        runBlocking { world.workspaces.select("other") }
        compose.waitForIdle()
        assertEquals(world.other, model.shown.value.place)
        node("Bob").assertIsDisplayed()
        node("Remove from the workspace?").assertDoesNotExist()
        // The same of a transfer.
        menuOf("Bob").performClick()
        node("Transfer the workspace…").performClick()
        node(transferTitle).assertIsDisplayed()
        runBlocking { world.workspaces.select("team") }
        compose.waitForIdle()
        assertEquals(world.team, model.shown.value.place)
        node("Bob").assertIsDisplayed()
        node(transferTitle).assertDoesNotExist()
    }

    @Test
    fun theMenuOfTheWorkspacesOffersIt() {
        var wishes = 0
        val team = Workspace("team", "Team")
        compose.setContent { AppTheme { WorkspaceSwitcher(WorkspacesState(listOf(team), team, synced = true, syncFailed = false), {}, {}, {}, onMembers = { wishes++ }) } }
        node("Team").performClick()
        node("Members").performClick()
        assertEquals(1, wishes)
        node("Members").assertDoesNotExist()
        assertTrue(done.isEmpty())
    }
}
