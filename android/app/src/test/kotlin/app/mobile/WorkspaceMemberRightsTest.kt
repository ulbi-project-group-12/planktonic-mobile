package app.mobile

import app.mobile.workspace.MemberAction
import app.mobile.workspace.WorkspaceMember
import app.mobile.workspace.WorkspaceRole
import app.mobile.workspace.WorkspaceRole.ADMIN
import app.mobile.workspace.WorkspaceRole.MEMBER
import app.mobile.workspace.WorkspaceRole.OWNER
import app.mobile.workspace.actionsFor
import app.mobile.workspace.canChangeRole
import app.mobile.workspace.canRemove
import app.mobile.workspace.canTransfer
import app.mobile.workspace.inOrder
import app.mobile.workspace.shownTo
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

/** What the server decides in `access.service.ts`, by viewer and target (UL-627). Null is a role that the app does not know. */
class WorkspaceMemberRightsTest {
    private val all = WorkspaceRole.entries + null

    @Test
    fun onlyTheOwnerChangesRolesAndOnlyBetweenAdminAndMember() {
        val allowed = buildSet { for (viewer in all) for (target in all) for (to in WorkspaceRole.entries) if (canChangeRole(viewer, target, isBlocked = false, to)) add(Triple(viewer, target, to)) }
        assertEquals(setOf(Triple(OWNER, ADMIN, MEMBER), Triple(OWNER, MEMBER, ADMIN)), allowed)
    }

    @Test
    fun theOwnerRemovesOthersAndAnAdminMembers() {
        val allowed = buildSet { for (viewer in all) for (target in all) if (canRemove(viewer, target)) add(viewer to target) }
        assertEquals(setOf(OWNER to ADMIN, OWNER to MEMBER, ADMIN to MEMBER), allowed)
    }

    @Test
    fun onlyTheOwnerHandsTheWorkspaceOver() {
        val allowed = buildSet { for (viewer in all) for (target in all) if (canTransfer(viewer, target, isBlocked = false)) add(viewer to target) }
        assertEquals(setOf(OWNER to ADMIN, OWNER to MEMBER), allowed)
    }

    @Test
    fun theMenuHasWhatIsAllowed() {
        fun menu(viewer: WorkspaceRole?, target: WorkspaceRole?, viewerId: String? = "me", targetId: String = "ann") =
            actionsFor(viewerId, viewer, WorkspaceMember(targetId, "Ann", target))
        val roles = { role: WorkspaceRole -> listOf(MemberAction.SetRole(ADMIN, role == ADMIN), MemberAction.SetRole(MEMBER, role == MEMBER)) }
        assertEquals(listOf(MemberAction.Message) + roles(MEMBER) + MemberAction.Transfer + MemberAction.Remove, menu(OWNER, MEMBER))
        assertEquals(listOf(MemberAction.Message) + roles(ADMIN) + MemberAction.Transfer + MemberAction.Remove, menu(OWNER, ADMIN))
        assertEquals(listOf(MemberAction.Message, MemberAction.Remove), menu(ADMIN, MEMBER))
        for ((viewer, target) in listOf(ADMIN to ADMIN, ADMIN to OWNER, MEMBER to MEMBER, MEMBER to OWNER, null to MEMBER, OWNER to null, ADMIN to null)) {
            assertEquals("$viewer $target", listOf(MemberAction.Message), menu(viewer, target))
        }
        // Oneself, whatever the two answers say of one's role, and while nobody knows who that is.
        assertEquals(emptyList<MemberAction>(), menu(OWNER, MEMBER, targetId = "ME"))
        assertEquals(emptyList<MemberAction>(), menu(OWNER, MEMBER, viewerId = null))
    }

    /** UL-1109. */
    @Test
    fun somebodyBlockedCanOnlyBeRemoved() {
        for (viewer in all) for (target in all) {
            val case = "$viewer $target"
            assertFalse(case, canTransfer(viewer, target, isBlocked = true))
            for (to in WorkspaceRole.entries) assertFalse(case, canChangeRole(viewer, target, isBlocked = true, to))
            val expected = if (canRemove(viewer, target)) listOf(MemberAction.Remove) else emptyList()
            assertEquals(case, expected, actionsFor("me", viewer, WorkspaceMember("ann", "Ann", target, isBlocked = true)))
        }
    }

    /** As `removableRoles` of the server: who removes nobody does not learn that an account is blocked. */
    @Test
    fun theBlockedAreShownToWhomTheServerNamesThem() {
        fun shown(viewer: WorkspaceRole?) = all.filter { listOf(WorkspaceMember("ann", "Ann", it, isBlocked = true)).shownTo(viewer).isNotEmpty() }
        assertEquals(listOf(OWNER, ADMIN, MEMBER), shown(OWNER))
        assertEquals(listOf(OWNER, MEMBER), shown(ADMIN))
        for (viewer in listOf(MEMBER, null)) assertEquals("$viewer", emptyList<WorkspaceRole?>(), shown(viewer))
        val others = all.map { WorkspaceMember("$it", "$it", it) }
        for (viewer in all) assertEquals("$viewer", others, others.shownTo(viewer))
    }

    @Test
    fun aRoleOfANewerServerIsNone() {
        assertNull(WorkspaceRole.of("GUEST"))
        assertEquals(WorkspaceRole.entries, listOf("OWNER", "ADMIN", "MEMBER").map(WorkspaceRole::of))
    }

    @Test
    fun theOwnerIsFirstAndTheOthersByNameInTheLanguage() {
        fun order(locale: String, vararg names: String) = (names.map { WorkspaceMember(it, it, MEMBER) } + WorkspaceMember("z", "Zed", OWNER)).inOrder(Locale.forLanguageTag(locale)).map { it.name }
        assertEquals(listOf("Zed", "anna", "Bob", "Cid"), order("en", "Cid", "Bob", "anna"))
        assertEquals(listOf("Zed", "Ёлка", "Жанна"), order("ru", "Жанна", "Ёлка"))
        // Same names stay as the server sent them.
        assertEquals(listOf("Zed", "ann", "Ann"), order("en", "ann", "Ann"))
    }
}
