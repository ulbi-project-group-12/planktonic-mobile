package app.mobile.workspace

import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Puts the stored workspace [target] on screen for a wish of the user, [shown] being the slug of the one there. False when it did not come in time or the
 * wish [isWanted] no more: then the workspace of before is back, or it would switch later, when [target] is listed again.
 */
internal suspend fun WorkspaceRepository.enter(target: String, shown: StateFlow<String?>, isWanted: () -> Boolean, isAdopted: () -> Boolean): Boolean {
    val before = shown.value
    if (before == target) return true
    val choice = switchTo(target)
    val isThere = withTimeoutOrNull(SWITCH_TIMEOUT_MS) { shown.first { it == target } } != null
    // The user may have asked for something else while the switch waited its turn.
    if (isThere && isWanted()) return true
    if (before != null) undoSwitch(choice, before, isAdopted)
    return false
}

private const val SWITCH_TIMEOUT_MS = 5_000L
