package app.mobile.ui.feed

import androidx.lifecycle.SavedStateHandle
import app.mobile.chats.ForwardDoubt
import app.mobile.ui.tasks.NewTaskDrafts
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Whose sheet it is and where: [owner] is the id of the sign-in, which survives the process. */
data class ForwardKey(val owner: String, val slug: String)

/** The sheet of one message (UL-608) as it is saved: nothing of the message itself. [doubts]: pairs whose copy may exist, with their keys. */
data class ForwardDraft(
    val channelId: String,
    val messageId: String,
    val note: String,
    val target: String?,
    val doubts: List<ForwardDoubt>,
    /** The end of the note was lost with the last process. */
    val cut: Boolean,
    /** The server has said that the message is not there; Room may still have its text. */
    val isGone: Boolean = false,
    /** The channel was closed, or may be: Room's text shows only after another read. */
    val isDoubted: Boolean = false,
)

@Serializable
private data class SavedForward(
    val owner: String,
    val slug: String,
    val channelId: String,
    val messageId: String,
    val note: String,
    val target: String?,
    val doubts: List<ForwardDoubt>,
    val cut: Boolean,
    val isGone: Boolean = false,
    /** The channel was closed, or may be: Room's text shows only after another read. */
    val isDoubted: Boolean = false,
)

/**
 * The open "Forward" sheets, one for each workspace, also after the process ended. They share the room of [SavedTexts];
 * a longer note than can be sent is saved by its beginning, or it would push out what the reader typed elsewhere. On the
 * main thread only.
 */
class ForwardDrafts(private val savedState: SavedStateHandle, private val texts: SavedTexts) {
    private class Kept(val draft: ForwardDraft) {
        val beginning = NewTaskDrafts.beginning(draft.note, ForwardViewModel.NOTE_MAX)
        val doubts = draft.doubts.takeLast(MAX_DOUBTS)
        val fits = beginning.length == draft.note.length
    }

    private val drafts = LinkedHashMap<ForwardKey, Kept>()
    private var released = false

    init {
        saved().forEach { put(ForwardKey(it.owner, it.slug), ForwardDraft(it.channelId, it.messageId, it.note, it.target, it.doubts, it.cut, it.isGone, it.isDoubted)) }
    }

    fun find(key: ForwardKey): ForwardDraft? = drafts[key]?.draft

    /** Keeps [draft]; false when only the beginning of the note is saved. */
    fun put(key: ForwardKey, draft: ForwardDraft): Boolean {
        if (released) return true
        val kept = Kept(draft)
        drafts[key] = kept
        val length = kept.beginning.length + FIXED + kept.doubts.size * DOUBT
        texts.put(this to key, draft.note, length, least = length) { save() }
        return kept.fits
    }

    fun remove(key: ForwardKey) {
        if (drafts.remove(key) == null) return
        texts.remove(this to key)
        save()
    }

    /** Another account never sees a note, and a sign-out wipes it. */
    fun keepOnly(owner: String?) = drafts.keys.filter { it.owner != owner }.forEach(::remove)

    /** The view model is gone: its notes take no room any more, and what is saved stays. */
    fun release() {
        released = true
        drafts.keys.forEach { texts.remove(this to it) }
    }

    private fun save() {
        if (released) return
        if (drafts.isEmpty()) {
            savedState.remove<String>(SAVED)
            return
        }
        val rows = drafts.map { (key, kept) ->
            val draft = kept.draft
            SavedForward(
                key.owner, key.slug, draft.channelId, draft.messageId,
                note = kept.beginning,
                target = draft.target,
                doubts = kept.doubts,
                cut = draft.cut || !kept.fits,
                isGone = draft.isGone,
                isDoubted = draft.isDoubted,
            )
        }
        savedState[SAVED] = Json.encodeToString(ListSerializer(SavedForward.serializer()), rows)
    }

    private fun saved(): List<SavedForward> = savedState.get<String>(SAVED)?.let {
        try {
            json.decodeFromString(ListSerializer(SavedForward.serializer()), it)
        } catch (_: IllegalArgumentException) {
            null
        }
    }.orEmpty()

    companion object {
        const val SAVED = "feed.forward"

        /** Nobody loses that many answers in one sheet; the newest are kept. */
        const val MAX_DOUBTS = 20

        /** The ids and the names of the fields, and those of one doubt, in characters. */
        private const val FIXED = 300
        private const val DOUBT = 180

        /** A later version may have written more. */
        private val json = Json { ignoreUnknownKeys = true }
    }
}
