package app.mobile.chats

import android.content.Context
import app.mobile.auth.PreferencesSecretFile
import app.mobile.auth.SecretFile
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Channels the user lost whose messages may still be on the device (UL-902): noted before the deletion, and gone
 * once it has worked. Outside Room, since it is Room that failed, and for the next process too.
 *
 * A note only says what to ask about. Before `RealtimeSync` deletes by one it asks the server again, so nothing
 * here has to say how sure the removal was. Only the server takes a note away without a deletion, with the
 * answer to a read that was sent after it ([drop], [returned]).
 *
 * [file] null: the notes end with the process.
 */
@Singleton
class PendingRemovals(private val file: SecretFile? = null) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(PreferencesSecretFile(context, "channels", file = "pending_removals"))

    /** One removal: a later one of the same channel is another note. Only the sign-in [signInId] acts on it. */
    class Note(val signInId: String, val channelId: String) {
        /** The leave that it is for is still out, see [hold]. For this process only: the next one asks about it. */
        internal var held = false

        /** It took the place of a removal that was noted already. */
        internal var overAnother = false
    }

    /** Replaced as a whole, under the lock of this object. */
    @Volatile
    var notes: List<Note> = read()
        private set

    /** See [changes], by lowercase id. */
    private val counts = ConcurrentHashMap<String, Int>()

    /** The last write did not reach the disk. */
    private var unwritten = false

    fun of(channelId: String): Note? = notes.firstOrNull { it.channelId.equals(channelId, ignoreCase = true) }

    /**
     * Grows with every leave of the channel that begins or ends, every removal that is noted and every note that goes, and
     * never goes back, though the notes may be as before: what the server was asked before says nothing about the time after. For this process
     * and sign-in only, as a question is.
     */
    fun changes(channelId: String): Int = counts[channelId.lowercase()] ?: 0

    private fun count(channelId: String) = counts.merge(channelId.lowercase(), 1, Int::plus)

    @Synchronized
    fun note(signInId: String, channelIds: List<String>) {
        channelIds.forEach(::count)
        write(notes.filterNot { it.isOf(channelIds) } + channelIds.distinctBy { it.lowercase() }.map { Note(signInId, it) })
    }

    /**
     * A leave is about to be asked for: the server may take it and the answer be lost, or the process end (UL-941).
     * Until [release] no read or list drops the note and nothing is asked about it: the server may not have come to
     * the leave yet, and still say "in the group".
     *
     * [signInOfLeave] is asked under the lock and throws when that sign-in is over: a later one notes only under the
     * same lock, so its note of the channel is never replaced by an older leave.
     */
    @Synchronized
    fun hold(channelId: String, signInOfLeave: () -> String): Note {
        val signInId = signInOfLeave()
        count(channelId)
        val note = Note(signInId, channelId)
        note.held = true
        note.overAnother = of(channelId)?.signInId == signInId
        write(notes.filterNot { it.isOf(listOf(channelId)) } + note)
        return note
    }

    /**
     * The leave is over. [open]: how it ended is not known, and it is noted anew, so that an answer to what was asked
     * for before now does not drop it. Nothing when the channel is removed by now, or its removal noted since.
     */
    @Synchronized
    fun release(note: Note, open: Boolean) {
        count(note.channelId)
        if (note !in notes) return
        val again = if (open || note.overAnother) listOf(Note(note.signInId, note.channelId)) else emptyList()
        write(notes - note + again)
    }

    /** Nothing when a later removal has replaced [note]. */
    fun drop(note: Note) = remove { it === note }

    /** The answer to a read names [channelIds]; [asked] are the notes from when it was asked for: a later one it says nothing about. */
    fun returned(asked: List<Note>, channelIds: List<String>) {
        if (asked.isNotEmpty()) remove { it in asked && !it.held && it.isOf(channelIds) }
    }

    fun forget(channelIds: List<String>) = remove { it.isOf(channelIds) }

    /** The sign-in is over, and every question with it. */
    fun clear() {
        remove { true }
        counts.clear()
    }

    /** What a leave noted while its sign-in was ending. [current] is asked under the lock, as in [hold]; null: signed out, nothing goes. */
    @Synchronized
    fun forgetOthers(current: () -> String?) {
        val signInId = current() ?: return
        remove { it.signInId != signInId }
    }

    /** Once more what did not reach the disk. */
    @Synchronized
    fun retryWrite() {
        if (unwritten) write(notes)
    }

    private fun Note.isOf(channelIds: List<String>) = channelIds.any { it.equals(channelId, ignoreCase = true) }

    /** Without the lock and the disk when there is nothing to remove: it is asked at every answer. */
    private fun remove(which: (Note) -> Boolean) {
        if (notes.none(which)) return
        synchronized(this) {
            val (gone, left) = notes.partition(which)
            gone.forEach { count(it.channelId) }
            write(left)
        }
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
