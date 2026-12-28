package app.mobile.ui.chats

import androidx.lifecycle.SavedStateHandle
import app.mobile.ui.feed.SavedTexts
import app.mobile.ui.tasks.NewTaskDrafts
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Whose text it is and where it belongs: [owner] is the id of the sign-in, which survives the process. */
data class NewChannelKey(val owner: String, val slug: String, val projectKey: String)

/** A request whose answer is not known: the name sent, and the channels the project had before it. */
@Serializable
data class ChannelAttempt(val name: String, val before: List<String>)

/**
 * What the sheet holds. [doubts] are the requests whose answers were lost; [sending] is the one that is out. [cut]:
 * the end of a text was lost with the last process.
 */
data class ChannelForm(
    val name: String = "",
    val description: String = "",
    val isPrivate: Boolean = false,
    val doubts: List<ChannelAttempt> = emptyList(),
    val sending: ChannelAttempt? = null,
    val cut: Boolean = false,
)

@Serializable
private data class SavedChannel(
    val owner: String,
    val slug: String,
    val projectKey: String,
    val name: String,
    val description: String,
    val isPrivate: Boolean,
    val doubts: List<ChannelAttempt>,
    val open: Boolean,
    val cut: Boolean,
)

/**
 * The texts of the "New channel" sheets that were neither sent nor dismissed (UL-619), one for each project, also after
 * the process ended. They share the room of [SavedTexts]; a text without room is saved by its beginning and marked, as
 * those of new tasks are. On the main thread only.
 */
class NewChannelDrafts(
    private val savedState: SavedStateHandle,
    private val texts: SavedTexts,
    /** Whether all of a text is saved. */
    private val onFits: (NewChannelKey, Boolean) -> Unit,
) {
    private class Draft(val form: ChannelForm, val open: Boolean) {
        val name = NewTaskDrafts.beginning(form.name, NewTaskDrafts.TITLE_BEGINNING)
        val description = NewTaskDrafts.beginning(form.description, NewTaskDrafts.DETAILS_BEGINNING)
        val length = form.name.length + form.description.length
        var fits = true
    }

    /** The oldest change first. */
    private val drafts = LinkedHashMap<NewChannelKey, Draft>()
    private var released = false

    init {
        saved().forEach {
            val form = ChannelForm(it.name, it.description, it.isPrivate, it.doubts, cut = it.cut)
            put(NewChannelKey(it.owner, it.slug, it.projectKey), form, it.open)
        }
    }

    /** What a sheet opened again starts with. */
    fun find(key: NewChannelKey): ChannelForm? = drafts[key]?.form

    /** The sheet that was on screen in this workspace when the process ended. */
    fun openIn(owner: String, slug: String): NewChannelKey? =
        drafts.entries.lastOrNull { (key, draft) -> draft.open && key.owner == owner && key.slug == slug }?.key

    /** Keeps [form]; false when the saved state has no room for all of it. */
    fun put(key: NewChannelKey, form: ChannelForm, open: Boolean): Boolean {
        if (released) return true
        if (!open && form.name.isBlank() && form.description.isBlank() && form.doubts.isEmpty() && form.sending == null) {
            remove(key)
            return true
        }
        val draft = Draft(form, open)
        if (drafts[key] == null) {
            while (drafts.size >= NewTaskDrafts.MAX_DRAFTS) remove(drafts.keys.first())
        }
        drafts[key] = draft
        val least = draft.name.length + draft.description.length
        val wanted = if (draft.length <= NewTaskDrafts.MAX_LENGTH) draft.length else least
        texts.put(this to key, form.name to form.description, wanted, least) {
            draft.fits = it && wanted == draft.length
            save()
            onFits(key, draft.fits)
        }
        // [SavedTexts] tells only of a change of its answer; the other fields of the form change without one.
        save()
        return draft.fits
    }

    fun remove(key: NewChannelKey) {
        if (drafts.remove(key) == null) return
        texts.remove(this to key)
        save()
    }

    /** Another account never sees a text, and a sign-out wipes it. */
    fun keepOnly(owner: String?) = drafts.keys.filter { it.owner != owner }.forEach(::remove)

    /** The view model is gone: its texts take no room any more, and what is saved stays. */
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
        val rows = drafts.map { (key, draft) ->
            val form = draft.form
            SavedChannel(
                key.owner, key.slug, key.projectKey,
                name = if (draft.fits) form.name else draft.name,
                description = if (draft.fits) form.description else draft.description,
                isPrivate = form.isPrivate,
                doubts = form.doubts + listOfNotNull(form.sending),
                open = draft.open,
                cut = form.cut || !draft.fits,
            )
        }
        savedState[SAVED] = Json.encodeToString(ListSerializer(SavedChannel.serializer()), rows)
    }

    private fun saved(): List<SavedChannel> = savedState.get<String>(SAVED)?.let {
        try {
            Json.decodeFromString(ListSerializer(SavedChannel.serializer()), it)
        } catch (_: IllegalArgumentException) {
            null
        }
    }.orEmpty()

    companion object {
        const val SAVED = "chats.newChannel"
    }
}
