package app.mobile.chats

import android.content.Context
import app.mobile.auth.PreferencesSecretFile
import app.mobile.auth.SecretFile
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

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

    /** The user is out of the channel: its work goes, or, of it, what [only] names. What was sent or saved in it is told, see [LostTexts]. */
    suspend fun removeChannel(channelId: String, only: Set<String>? = null)

    /**
     * Sends the replies of the channel that an ended process left on their way, and waits until none is (UL-1046). With
     * [last] those that cannot go yet say "not sent".
     */
    suspend fun sendReplies(channelId: String, last: Boolean): DrainResult
}

fun ThreadWork?.of(channelId: String): ThreadItems = this?.items?.value?.get(channelId.lowercase()) ?: ThreadItems()

/**
 * What removals took from the threads of each channel, for a saved copy of their texts that is older (UL-989): the copy is
 * the system's, so a removal cannot reach it, and the process may end, or its note be done, before a new copy is saved.
 * Outside Room and in the file of [PendingRemovals], so when a write fails here, the commit that takes the removal's note
 * off the disk brings it: until then the next process has the note, and removes again. For one sign-in. [file] null: for this process only.
 */
@Singleton
class ThreadRemovals(private val file: SecretFile? = null) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(PreferencesSecretFile(context, "threads", file = "pending_removals"))

    /** [count]: the removals that took everything. [names]: what the others took since the last of those. */
    @Serializable
    private data class Taken(val count: Int = 0, val names: Set<String> = emptySet())

    /** By channel id in lower case. Replaced as a whole, under the lock of this object. */
    @Volatile
    private var taken: Map<String, Taken> = try {
        file?.read()?.let { Json.decodeFromString<Map<String, Taken>>(it.decodeToString()) }.orEmpty()
    } catch (_: IllegalArgumentException) {
        emptyMap()
    }

    /** Saved with the texts, see [took]. */
    fun count(channelId: String): Int = of(channelId).count

    /** Whether the text [name] went, saved when [count] was [countThen]. A lower count now is one that did not reach the disk. */
    fun took(channelId: String, countThen: Int, name: String?): Boolean = of(channelId).let { countThen < it.count || name in it.names }

    /** Before the work goes, so that what is written after it is saved with the new count. See [ThreadWork.removeChannel]. */
    @Synchronized
    fun note(channelId: String, only: Set<String>?) {
        val now = of(channelId)
        write(taken + (channelId.lowercase() to if (only == null) Taken(now.count + 1) else now.copy(names = now.names + only)))
    }

    @Synchronized
    fun clear() {
        if (taken.isNotEmpty()) write(emptyMap())
    }

    private fun of(channelId: String): Taken = taken[channelId.lowercase()] ?: Taken()

    private fun write(next: Map<String, Taken>) {
        taken = next
        file?.write(if (next.isEmpty()) null else Json.encodeToString(next).toByteArray())
    }
}
