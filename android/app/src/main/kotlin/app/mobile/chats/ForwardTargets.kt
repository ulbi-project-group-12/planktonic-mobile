package app.mobile.chats

import app.mobile.data.local.ConversationKind
import app.mobile.tasks.Project

/** Where a message can be forwarded to (UL-608). [label] is the name, empty for a group everyone else has left. */
data class ForwardTarget(
    val id: String,
    val kind: ConversationKind,
    val isPrivate: Boolean,
    /** Of a project channel. Only the key is unique. */
    val projectKey: String?,
    val projectName: String?,
    val label: String,
) {
    val isPublic: Boolean get() = kind == ConversationKind.CHANNEL && !isPrivate
}

/** [hidesPublic]: public channels were left out, because the message is not from one. */
data class ForwardTargets(val rows: List<ForwardTarget> = emptyList(), val hidesPublic: Boolean = false)

internal enum class ForwardUnavailable { CLOSED_TO_PUBLIC, OTHER_PROJECT }

private val Conversation.isPublic: Boolean get() = kind == ConversationKind.CHANNEL && !isPrivate

/**
 * The server's rule, `forwardUnavailable` of the web: a public channel is open to its project's members, so a message goes
 * to one only from a public channel of the same project. The server still decides.
 */
internal fun forwardUnavailable(source: Conversation, target: Conversation): ForwardUnavailable? = when {
    !target.isPublic -> null
    !source.isPublic -> ForwardUnavailable.CLOSED_TO_PUBLIC
    source.projectKey == target.projectKey -> null
    else -> ForwardUnavailable.OTHER_PROJECT
}

/**
 * Whatever of the workspace's [rows] the reader can post to: the open channels of the [projects] they are a member of (where
 * they may create channels, as on the web), direct messages with somebody who is still there, groups. Never [sourceId], and
 * nothing without its row. [closed]: channels that the server refuses now, in lower case.
 */
fun forwardTargets(rows: List<Conversation>, projects: List<Project>, sourceId: String, closed: Set<String> = emptySet()): ForwardTargets {
    val source = rows.firstOrNull { it.id.equals(sourceId, ignoreCase = true) } ?: return ForwardTargets()
    val open = projects.filter { it.canCreateChannel }.mapTo(mutableSetOf()) { it.key }
    val able = rows.filter {
        it !== source && !it.archived && it.id.lowercase() !in closed && when (it.kind) {
            ConversationKind.CHANNEL -> it.projectKey in open
            ConversationKind.DIRECT -> it.active
            ConversationKind.GROUP -> true
        }
    }
    val judged = able.map { it to forwardUnavailable(source, it) }
    return ForwardTargets(
        judged.filter { it.second == null }.map { (row) -> ForwardTarget(row.id, row.kind, row.isPrivate, row.projectKey, row.projectName, row.name) },
        hidesPublic = judged.any { it.second == ForwardUnavailable.CLOSED_TO_PUBLIC },
    )
}
