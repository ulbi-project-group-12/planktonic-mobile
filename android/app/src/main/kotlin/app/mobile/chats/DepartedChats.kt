package app.mobile.chats

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/**
 * The conversations the user has just left (UL-625), until the shell has closed them. The leave's
 * answer may come when its own screen is long gone. Until then their composers take nothing more
 * (UL-938): a message or a file from there would wait on the device out of sight. A group the user is
 * back in is opened anew, after that.
 */
@Singleton
class DepartedChats @Inject constructor() {
    private val state = MutableStateFlow<Set<String>>(emptySet())
    val ids: StateFlow<Set<String>> = state.asStateFlow()

    operator fun contains(channelId: String): Boolean = ids.value.any { it.equals(channelId, ignoreCase = true) }

    fun add(channelId: String) = state.update { it + channelId }

    fun closed(channelIds: Set<String>) = state.update { it - channelIds }
}
