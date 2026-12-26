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

    /**
     * One removal: a later one of the same channel is another note. Only the sign-in [signInId] acts on it. [only]: the
     * unsent messages (`clientMsgId`) and attached files that it is to take, for one that nobody was told of
     * ([LostChannels]); what the user adds after it stays. Null, for an event or a leave: whatever is there. A leave over
     * such a note keeps the names until the server confirms it, so that the disk never allows more than was decided.
     */
    class Note(val signInId: String, val channelId: String, only: Set<String>? = null) {
        @Volatile
        var only: Set<String>? = only
            internal set

        /** The leave that it is for is still out, see [hold]. For this process only: the next one asks about it. */
        internal var held = false

        /** The removal whose place it took, as long as that one is not done. For this process only. */
        internal var over: Note? = null

        /** The same removal, noted anew. */
        internal fun again() = Note(signInId, channelId, only).also { it.over = over }

        internal fun isOver(note: Note): Boolean = generateSequence(over) { it.over }.any { it === note }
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
     * never goes back, though the notes may be as before: what the server was asked before says nothing about the time
     * after. For this process and sign-in only, as a question is.
     */
    fun changes(channelId: String): Int = counts[channelId.lowercase()] ?: 0

    /** [changes] of every channel, by lowercase id. Not `toMap()`, which throws when [clear] comes in between. */
    fun allChanges(): Map<String, Int> = HashMap(counts)

    private fun count(channelId: String) = counts.merge(channelId.lowercase(), 1, Int::plus)

    /** The new notes, for [finish]. */
    @Synchronized
    fun note(signInId: String, channelIds: List<String>, only: Set<String>? = null): List<Note> {
        channelIds.forEach(::count)
        val added = channelIds.distinctBy { it.lowercase() }.map { Note(signInId, it, only) }
        write(notes.filterNot { it.isOf(channelIds) } + added)
        return added
    }

    /**
     * As [note], for a removal that nobody was told of. It may begin only with its names on the disk, or the next process
     * would decide again and take more: null, and nothing is noted, when they did not get there.
     */
    @Synchronized
    fun noteOnDisk(signInId: String, channelId: String, only: Set<String>): Note? {
        val before = notes
        val note = note(signInId, listOf(channelId), only).single()
        if (!unwritten) return note
        write(before)
        return null
    }

    /**
     * A leave is about to be asked for: the server may take it and the answer be lost, or the process end (UL-941).
     * Until [release] no read or list drops the note and nothing is asked about it: the server may not have come to
     * the leave yet, and still say "in the group".
     *
     * [signInOfLeave] is asked under the lock and throws when that sign-in is over: a later one notes only under the
     * same lock, so its note of the channel is never replaced by an older leave. [isDone]: the channel was removed from the
     * device before, and what is there came later; without a note the leave names nothing of it then.
     */
    @Synchronized
    fun hold(channelId: String, isDone: () -> Boolean = { false }, signInOfLeave: () -> String): Note {
        val signInId = signInOfLeave()
        count(channelId)
        val over = of(channelId)?.takeIf { it.signInId == signInId }
        val note = Note(signInId, channelId, if (over == null && isDone()) emptySet() else over?.only)
        note.held = true
        note.over = over
        write(notes.filterNot { it.isOf(listOf(channelId)) } + note)
        return note
    }

    /**
     * The leave is over. [open]: how it ended is not known, and it is noted anew, so that an answer to what was asked
     * for before now does not drop it. Else the removal that was noted before the leave is, as it was. Nothing when
     * the channel is removed by now, or its removal noted since.
     */
    @Synchronized
    fun release(note: Note, open: Boolean) {
        count(note.channelId)
        if (note !in notes) return
        val again = if (open || note.over != null) listOf(note.again()) else emptyList()
        write(notes - note + again)
    }

    /**
     * The removal of [note] is done. A later note of the channel stays: a leave may have begun meanwhile. What is there from
     * now on came after the removal, so a leave over it, also one that has ended, names nothing of that, as one that begins
     * now (see [hold]).
     */
    @Synchronized
    fun finish(note: Note) {
        count(note.channelId)
        val over = notes.filter { it.isOver(note) }
        over.forEach {
            if (it.over === note) it.over = null
            it.only = it.only ?: emptySet()
        }
        if (note in notes || over.isNotEmpty()) write(notes - note)
    }

    /** Nothing when a later removal has replaced [note]. */
    fun drop(note: Note) = remove { it === note }

    /** The answer to a read names [channelIds]; [asked] are the notes from when it was asked for: a later one it says nothing about. */
    fun returned(asked: List<Note>, channelIds: List<String>) {
        if (asked.isNotEmpty()) remove { it in asked && !it.held && it.isOf(channelIds) }
    }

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
        val lines = next.joinToString("\n") { note ->
            "${note.signInId} ${note.channelId}" + note.only?.joinToString(",", prefix = " ").orEmpty()
        }
        unwritten = file?.write(if (next.isEmpty()) null else lines.toByteArray()) == false
    }

    /** Lines of `sign-in channel`, as before the names, or `sign-in channel name,name`. */
    private fun read(): List<Note> = file?.read()?.decodeToString()?.split('\n').orEmpty().mapNotNull { line ->
        val parts = line.split(' ')
        if (parts.size !in 2..3) return@mapNotNull null
        Note(parts[0], parts[1], parts.getOrNull(2)?.split(',')?.filterTo(mutableSetOf()) { it.isNotEmpty() })
    }
}
