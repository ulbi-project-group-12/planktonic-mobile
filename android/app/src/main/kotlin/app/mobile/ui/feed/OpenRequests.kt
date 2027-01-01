package app.mobile.ui.feed

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf

/** Another screen asks for the conversation [channelId], at the message [seq] if that is given, with the thread of [threadRootId] on top of it (UL-661). */
data class OpenRequest(val channelId: String, val seq: Long? = null, val threadRootId: String? = null)

/**
 * The message that the conversation about to open is to show (UL-606), in the saved state of the signed-in shell. The
 * feed takes it once, so neither a rotation nor the way back leads there again. The last request counts.
 */
class OpenRequests(waiting: OpenRequest? = null) {
    var waiting: OpenRequest? by mutableStateOf(waiting)
        private set

    fun ask(request: OpenRequest) {
        waiting = request.takeIf { it.seq != null }
    }

    fun take(channelId: String): Long? {
        val seq = waiting?.takeIf { it.channelId.equals(channelId, ignoreCase = true) }?.seq ?: return null
        waiting = null
        return seq
    }

    companion object {
        val Saver = Saver<OpenRequests, ArrayList<String>>(
            { requests -> ArrayList(requests.waiting?.let { listOf(it.channelId, "${it.seq}") }.orEmpty()) },
            { saved -> OpenRequests(if (saved.isEmpty()) null else OpenRequest(saved[0], saved[1].toLongOrNull())) },
        )
    }
}

val LocalOpenRequests = staticCompositionLocalOf<OpenRequests?> { null }

@Composable
fun rememberOpenRequests(): OpenRequests = rememberSaveable(saver = OpenRequests.Saver) { OpenRequests() }
