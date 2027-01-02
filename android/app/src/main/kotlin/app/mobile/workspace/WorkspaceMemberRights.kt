package app.mobile.workspace

import java.text.Collator
import java.util.Locale

enum class WorkspaceRole {
    OWNER,
    ADMIN,
    MEMBER;

    companion object {
        /** Null for a role that this app does not know yet: it gives no right, and nobody can take one from it. */
        fun of(name: String): WorkspaceRole? = entries.firstOrNull { it.name == name }
    }
}

/** Somebody in the workspace. [userId] is in lower case; [role] is null when this app does not know it. [isBlocked]: their account is, and they can only be removed. */
data class WorkspaceMember(val userId: String, val name: String, val role: WorkspaceRole?, val isBlocked: Boolean = false)

/** What the menu of a person offers, in its order. */
sealed interface MemberAction {
    data object Message : MemberAction

    /** [isCurrent]: the role that the person has, which is shown and changes nothing. */
    data class SetRole(val role: WorkspaceRole, val isCurrent: Boolean) : MemberAction

    /** Hands the workspace over to them. */
    data object Transfer : MemberAction
    data object Remove : MemberAction
}

/** As `changeMemberRole` of the server decides (`access.service.ts`): only the owner, and only between admin and member. Nobody whose account is blocked. */
fun canChangeRole(viewer: WorkspaceRole?, target: WorkspaceRole?, isBlocked: Boolean, to: WorkspaceRole): Boolean =
    viewer == WorkspaceRole.OWNER && !isBlocked &&
        ((target == WorkspaceRole.ADMIN && to == WorkspaceRole.MEMBER) || (target == WorkspaceRole.MEMBER && to == WorkspaceRole.ADMIN))

/** As `removeMember` of the server decides: the owner removes anybody else, an admin removes members. A blocked account changes nothing. */
fun canRemove(viewer: WorkspaceRole?, target: WorkspaceRole?): Boolean = when (viewer) {
    WorkspaceRole.OWNER -> target == WorkspaceRole.ADMIN || target == WorkspaceRole.MEMBER
    WorkspaceRole.ADMIN -> target == WorkspaceRole.MEMBER
    WorkspaceRole.MEMBER, null -> false
}

/** As `workspace.ownership.transfer` of the server decides: only the owner, and only to an admin or a member whose account is not blocked. */
fun canTransfer(viewer: WorkspaceRole?, target: WorkspaceRole?, isBlocked: Boolean): Boolean =
    viewer == WorkspaceRole.OWNER && !isBlocked && (target == WorkspaceRole.ADMIN || target == WorkspaceRole.MEMBER)

/**
 * Whether the server names somebody with a blocked account to [viewer] (`removableRoles` there, UL-1106): those they may remove, and the owner to
 * whoever may remove anybody. From anybody else it keeps that the account is blocked, and so does the screen with rows of an earlier right.
 */
fun seesBlocked(viewer: WorkspaceRole?, target: WorkspaceRole?): Boolean = canRemove(viewer, if (target == WorkspaceRole.OWNER) WorkspaceRole.MEMBER else target)

/** The people that [viewer] may see. */
fun List<WorkspaceMember>.shownTo(viewer: WorkspaceRole?): List<WorkspaceMember> = filter { !it.isBlocked || seesBlocked(viewer, it.role) }

/** What [viewer], whose own id is [viewerId], may do with [target]. Nothing with themself, and nothing while nobody knows who they are. */
fun actionsFor(viewerId: String?, viewer: WorkspaceRole?, target: WorkspaceMember): List<MemberAction> {
    if (viewerId == null || viewerId.equals(target.userId, ignoreCase = true)) return emptyList()
    return buildList {
        if (!target.isBlocked) add(MemberAction.Message)
        val roles = listOf(WorkspaceRole.ADMIN, WorkspaceRole.MEMBER)
        if (roles.any { canChangeRole(viewer, target.role, target.isBlocked, it) }) roles.forEach { add(MemberAction.SetRole(it, isCurrent = it == target.role)) }
        if (canTransfer(viewer, target.role, target.isBlocked)) add(MemberAction.Transfer)
        if (canRemove(viewer, target.role)) add(MemberAction.Remove)
    }
}

/** The owner first, then by name as [locale] sorts names, without regard to case. */
fun List<WorkspaceMember>.inOrder(locale: Locale): List<WorkspaceMember> {
    val names = Collator.getInstance(locale).apply { strength = Collator.SECONDARY }
    return sortedWith(compareBy<WorkspaceMember> { it.role != WorkspaceRole.OWNER }.thenComparing({ it.name }, names))
}
