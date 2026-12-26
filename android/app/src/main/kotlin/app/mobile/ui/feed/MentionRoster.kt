package app.mobile.ui.feed

import app.mobile.chats.MentionPeople
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Whom the `@` list of the open channel offers (UL-596), in memory. Read when an `@` is typed, at most every
 * [FRESH_MS]; a failure keeps what is known, and the next `@` asks again. [read] gives null when the server refuses:
 * nobody is offered then, nothing is said, and the next `@` asks again too, since access may be back. All of it runs on the main thread.
 */
internal class MentionRoster(private val scope: CoroutineScope, private val elapsed: () -> Long, private val read: suspend () -> MentionPeople?) {
    private val state = MutableStateFlow<MentionPeople?>(null)

    /** Null until the server has answered. */
    val people: StateFlow<MentionPeople?> = state.asStateFlow()

    private var reading: Job? = null
    private var answeredAt: Long? = null

    fun ask() {
        if (reading?.isActive == true || answeredAt?.let { elapsed() - it < FRESH_MS } == true) return
        reading = scope.launch {
            val answer = try {
                read()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch
            }
            ensureActive()
            answeredAt = if (answer == null) null else elapsed()
            state.value = answer
        }
    }

    /** Another channel or person, or the channel is lost: an answer that is still out is about the past. */
    fun forget() {
        reading?.cancel()
        reading = null
        answeredAt = null
        state.value = null
    }

    companion object {
        /** ROSTER_STALE_MS of the web. */
        const val FRESH_MS = 60_000L
    }
}
