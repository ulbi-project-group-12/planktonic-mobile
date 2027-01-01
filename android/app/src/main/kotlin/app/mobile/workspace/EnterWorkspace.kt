package app.mobile.workspace

import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Puts the stored workspace [target] on screen for a wish of the user, [shown] being the slug of the one there. False when it did not come in time, the
 * wish [isWanted] no more or is [over], after which nobody waits for it: then the workspace of before is back, or it would switch later, when [target] is
 * listed again.
 *
 * Also a workspace that is there already is chosen: an older wish that brought it may still have to take it back, and [undoSwitch] leaves a newer choice alone.
 */
internal suspend fun WorkspaceRepository.enter(
    target: String,
    shown: StateFlow<String?>,
    isWanted: () -> Boolean,
    over: Job? = null,
    isAdopted: () -> Boolean,
): Boolean {
    val before = shown.value
    val choice = switchTo(target, isWanted) ?: return false
    var isIn = false
    try {
        val arrivals = shown.filter { it == target }.map { true }
        val isThere = withTimeoutOrNull(SWITCH_TIMEOUT_MS) { (if (over == null) arrivals else merge(arrivals, flow { over.join(); emit(false) })).first() } == true
        // The user may have asked for something else while the switch waited for the screen.
        isIn = isThere && isWanted()
        return isIn
    } finally {
        // Also when a newer wish cancels this one: that may lead nowhere, and the user stays where they were.
        if (!isIn && before != null) withContext(NonCancellable) { undoSwitch(choice, before, isAdopted) }
    }
}

private const val SWITCH_TIMEOUT_MS = 5_000L
