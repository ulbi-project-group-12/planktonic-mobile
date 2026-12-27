package app.mobile.chats

import kotlinx.coroutines.flow.StateFlow

/**
 * What the user has in the threads of a channel and only on this device (UL-989), by names that no later one gets again:
 * a reply's `clientMsgId`, and an id for each draft and each open edit, from its first letter to its end.
 */
data class ThreadItems(
    /** Replies the server has not confirmed. */
    val unsent: Set<String> = emptySet(),
    val drafts: Set<String> = emptySet(),
    val edits: Set<String> = emptySet(),
) {
    val names: Set<String> get() = unsent + drafts + edits
}

/** The user's work in the threads, for those who decide what goes with a channel. */
interface ThreadWork {
    /** By channel id in lower case; a channel without any is not in it. */
    val items: StateFlow<Map<String, ThreadItems>>

    /** The user is out of the channel: its work goes, or, of it, what [only] names. */
    suspend fun removeChannel(channelId: String, only: Set<String>? = null)
}

fun ThreadWork?.of(channelId: String): ThreadItems = this?.items?.value?.get(channelId.lowercase()) ?: ThreadItems()
