package app.mobile.chats

import android.content.Context
import app.mobile.auth.PreferencesSecretFile
import app.mobile.auth.SecretFile
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Channels the user lost whose messages may still be on the device (UL-902): noted before the deletion, and gone
 * once it has worked. Outside Room, since it is Room that failed, and for the next process too.
 *
 * A note only says what to ask about. Before `RealtimeSync` deletes by one it asks the server again, so nothing
 * here has to say how sure the removal was. Every sign of the user in the channel after the note takes it away,
 * and the messages stay: an answer to a request that was sent after it ([drop], [returned]), a live event, and
 * what they write there ([forget]).
 *
 * [file] null: the notes end with the process.
 */
@Singleton
class PendingRemovals(private val file: SecretFile? = null) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(PreferencesSecretFile(context, "channels", file = "pending_removals"))

    /** One removal: a later one of the same channel is another note. Only the sign-in [signInId] acts on it. */
    class Note(val signInId: String, val channelId: String)

    /** Replaced as a whole, under the lock of this object. */
    @Volatile
    var notes: List<Note> = read()
        private set

    /** The last write did not reach the disk. */
    private var unwritten = false

    fun of(channelId: String): Note? = notes.firstOrNull { it.channelId.equals(channelId, ignoreCase = true) }

    @Synchronized
    fun note(signInId: String, channelIds: List<String>) =
        write(notes.filterNot { it.isOf(channelIds) } + channelIds.distinctBy { it.lowercase() }.map { Note(signInId, it) })

    /** Nothing when a later removal has replaced [note]. */
    fun drop(note: Note) = remove { it === note }

    /** An answer names [channelIds]; [asked] are the notes from when it was asked for: a later one it says nothing about. */
    fun returned(asked: List<Note>, channelIds: List<String>) {
        if (asked.isNotEmpty()) remove { it in asked && it.isOf(channelIds) }
    }

    fun forget(channelIds: List<String>) = remove { it.isOf(channelIds) }

    fun clear() = remove { true }

    /** Once more what did not reach the disk. */
    @Synchronized
    fun retryWrite() {
        if (unwritten) write(notes)
    }

    private fun Note.isOf(channelIds: List<String>) = channelIds.any { it.equals(channelId, ignoreCase = true) }

    /** Without the lock and the disk when there is nothing to remove: it is asked at every key press and event. */
    private fun remove(which: (Note) -> Boolean) {
        if (notes.none(which)) return
        synchronized(this) { write(notes.filterNot(which)) }
    }

    /** Under the lock. */
    private fun write(next: List<Note>) {
        notes = next
        val lines = next.joinToString("\n") { "${it.signInId} ${it.channelId}" }
        unwritten = file?.write(if (next.isEmpty()) null else lines.toByteArray()) == false
    }

    private fun read(): List<Note> = file?.read()?.decodeToString()?.split('\n').orEmpty().mapNotNull { line ->
        line.split(' ').takeIf { it.size == 2 }?.let { (signInId, channelId) -> Note(signInId, channelId) }
    }
}
