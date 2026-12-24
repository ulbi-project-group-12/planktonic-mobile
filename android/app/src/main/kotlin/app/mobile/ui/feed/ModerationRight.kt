package app.mobile.ui.feed

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/**
 * Whether the reader may delete other people's messages in the open channel (UL-613), in memory for one
 * visit. It only decides what the menu offers: the server decides about each deletion. All of it runs on
 * the main thread. [read] gives null when it could not find out.
 */
internal class ModerationRight(private val scope: CoroutineScope, private val read: suspend () -> Boolean?) {
    private val state = MutableStateFlow(false)

    /** False until the server has said otherwise. */
    val held: StateFlow<Boolean> = state.asStateFlow()

    private var reading: Job? = null
    private var wanted = false

    /** Reads it, one request at a time: asked meanwhile, once more after that. A failure keeps what is known. */
    fun ask() {
        wanted = true
        if (reading?.isActive == true) return
        reading = scope.launch {
            while (wanted) {
                wanted = false
                val answer = read()
                ensureActive()
                if (answer != null) state.value = answer
            }
        }
    }

    /** Another visit, channel, workspace or person, or a refusal: an answer that is still out is about the past. */
    fun forget() {
        reading?.cancel()
        reading = null
        wanted = false
        state.value = false
    }
}
