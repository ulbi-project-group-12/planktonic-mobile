package app.mobile.ui.tasks

import androidx.lifecycle.SavedStateHandle
import app.mobile.tasks.NewTaskFailure
import app.mobile.tasks.NewTaskState
import app.mobile.ui.feed.SavedTexts
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Whose text it is and where it belongs: [owner] is the id of the sign-in, which survives the process. */
data class NewTaskKey(val owner: String, val slug: String, val projectKey: String)

@Serializable
private data class SavedNewTask(
    val owner: String,
    val slug: String,
    val projectKey: String,
    val title: String,
    val details: String,
    val mayExist: Boolean,
    val open: Boolean,
    val cut: Boolean,
)

/**
 * The texts of the "New task" sheets that were neither sent nor dismissed (UL-635), one for each workspace
 * and project, also after the process ended. At most [MAX_DRAFTS]: one more drops the text changed longest ago.
 * The saved state shares the bounded room of [SavedTexts], and all of them together take [MAX_TOTAL] of it at most, so
 * that parked tasks do not push unsent messages out; of a text that has no room there only the beginning is
 * saved, with a mark, so what could not be kept is told and never just missing. On the main thread only.
 */
class NewTaskDrafts(private val savedState: SavedStateHandle, private val room: SavedTexts) {
    private class Draft(val state: NewTaskState, val open: Boolean) {
        var fits = true
    }

    /** The oldest change first. */
    private val drafts = LinkedHashMap<NewTaskKey, Draft>()
    private var released = false

    /** What these texts may take of [room] together: the one changed last comes first here too. */
    private val share = SavedTexts(MAX_TOTAL)

    init {
        saved().forEach { put(NewTaskKey(it.owner, it.slug, it.projectKey), restored(it), it.open) }
    }

    /** What a sheet opened again starts with. Whether an unanswered request made a task is not known. */
    fun find(key: NewTaskKey): NewTaskState? = drafts[key]?.state?.let {
        val mayExist = it.mayExist || it.submitting
        NewTaskState(it.title, it.details, failure = if (mayExist) NewTaskFailure.MAY_HAVE_BEEN_CREATED else null, mayExist = mayExist, cut = it.cut)
    }

    /** The sheet that was on screen in this workspace when the process ended. */
    fun openIn(owner: String, slug: String): NewTaskKey? =
        drafts.entries.lastOrNull { (key, draft) -> draft.open && key.owner == owner && key.slug == slug }?.key

    /** Keeps [state]; false when the saved state has no room for all of it. */
    fun put(key: NewTaskKey, state: NewTaskState, open: Boolean): Boolean {
        if (released) return true
        if (!open && state.title.isBlank() && state.details.isBlank() && !state.mayExist && !state.submitting) {
            remove(key)
            return true
        }
        drafts.remove(key)
        while (drafts.size >= MAX_DRAFTS) remove(drafts.keys.first())
        val draft = Draft(state, open)
        drafts[key] = draft
        val length = state.title.length + state.details.length
        if (length > MAX_LENGTH) {
            draft.fits = false
            share.remove(key)
            room.remove(this to key)
        } else {
            val text = state.title to state.details
            share.put(key, text, length) { hasShare ->
                if (hasShare) {
                    room.put(this to key, text, length) { fits ->
                        draft.fits = fits
                        save()
                    }
                } else {
                    draft.fits = false
                    room.remove(this to key)
                    save()
                }
            }
        }
        save()
        return draft.fits
    }

    fun remove(key: NewTaskKey) {
        if (drafts.remove(key) == null) return
        share.remove(key)
        room.remove(this to key)
        save()
    }

    /** Another account never sees a text, and a sign-out wipes it. */
    fun keepOnly(owner: String?) = drafts.keys.filter { it.owner != owner }.forEach(::remove)

    /** The view model is gone: its texts take no room any more, and what is saved stays. */
    fun release() {
        released = true
        drafts.keys.forEach { room.remove(this to it) }
    }

    private fun save() {
        if (released) return
        if (drafts.isEmpty()) {
            savedState.remove<String>(SAVED)
            return
        }
        val rows = drafts.map { (key, draft) ->
            val state = draft.state
            SavedNewTask(
                key.owner, key.slug, key.projectKey,
                title = if (draft.fits) state.title else beginning(state.title, TITLE_BEGINNING),
                details = if (draft.fits) state.details else beginning(state.details, DETAILS_BEGINNING),
                mayExist = state.mayExist || state.submitting,
                open = draft.open,
                cut = state.cut || !draft.fits,
            )
        }
        savedState[SAVED] = Json.encodeToString(ListSerializer(SavedNewTask.serializer()), rows)
    }

    private fun saved(): List<SavedNewTask> = savedState.get<String>(SAVED)?.let {
        try {
            Json.decodeFromString(ListSerializer(SavedNewTask.serializer()), it)
        } catch (_: IllegalArgumentException) {
            null
        }
    }.orEmpty()

    private fun restored(saved: SavedNewTask) = NewTaskState(saved.title, saved.details, mayExist = saved.mayExist, cut = saved.cut)

    /** Never half of a surrogate pair. */
    private fun beginning(text: String, length: Int): String =
        text.take(length).let { if (it.length < text.length && it.lastOrNull()?.isHighSurrogate() == true) it.dropLast(1) else it }

    companion object {
        const val SAVED = "tasks.newTask"
        const val MAX_DRAFTS = 10

        /** Title and description together: far above what the server takes (1080). */
        const val MAX_LENGTH = 10_000

        /** All texts together, a third of what the app keeps of unsent texts. */
        const val MAX_TOTAL = 20_000
        const val TITLE_BEGINNING = 200
        const val DETAILS_BEGINNING = 1_000
    }
}
