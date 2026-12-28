package app.mobile.ui.chats

import androidx.lifecycle.SavedStateHandle
import app.mobile.chats.Conversation
import app.mobile.ui.feed.SavedTexts
import app.mobile.ui.tasks.NewTaskDrafts
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** Whose text it is and where it belongs: [owner] is the id of the sign-in, which survives the process. */
data class NewChannelKey(val owner: String, val slug: String, val projectKey: String)

/**
 * The requests of a sheet whose answers are not known: the [names] sent, and the channels that none of them made, by id.
 * One list for all of them, those the project had before the first. Null when it was too long to be saved: then no channel
 * is named, and it stays true that one may exist.
 */
@Serializable
data class ChannelDoubt(val names: List<String>, val before: List<String>?) {
    fun has(name: String): Boolean = names.any { it.equals(name, ignoreCase = true) }

    companion object {
        const val MAX_NAMES = 10

        /** One more request, for [name]; the project has [channels] now. */
        fun after(former: ChannelDoubt?, name: String, channels: List<Conversation>): ChannelDoubt {
            val now = channels.map { it.id }
            if (former == null) return ChannelDoubt(listOf(name), now)
            if (former.has(name)) return former.copy(before = former.before ?: now)
            // A channel that has the new name by now is of nobody's request from here.
            val others = channels.filter { it.name.equals(name, ignoreCase = true) }.map { it.id }
            return ChannelDoubt((former.names + name).takeLast(MAX_NAMES), ((former.before ?: now) + others).distinct())
        }
    }
}

/**
 * What the sheet holds. [doubt] is of the requests whose answers were lost; [sending] is the same with the one that is
 * out. [nameCut] and [descriptionCut]: the end of that text was lost with the last process.
 */
data class ChannelForm(
    val name: String = "",
    val description: String = "",
    val isPrivate: Boolean = false,
    val doubt: ChannelDoubt? = null,
    val sending: ChannelDoubt? = null,
    val nameCut: Boolean = false,
    val descriptionCut: Boolean = false,
)

@Serializable
private data class SavedChannel(
    val owner: String,
    val slug: String,
    val projectKey: String,
    val name: String,
    val description: String,
    val isPrivate: Boolean,
    val doubt: ChannelDoubt?,
    val open: Boolean,
    val nameCut: Boolean,
    val descriptionCut: Boolean,
)

/**
 * The texts of the "New channel" sheets that were neither sent nor dismissed (UL-619), one for each project, also after
 * the process ended. They share the room of [SavedTexts]; a text without room is saved by its beginning and marked, as
 * those of new tasks are. All of a record is counted there: the keys and the names of a [ChannelDoubt] with the text, and
 * its list of channels apart, with [BASELINES_MAX] for the lists of all drafts together. On the main thread only.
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
        val text = form.name to form.description
        val length = form.name.length + form.description.length
        val doubt = form.sending ?: form.doubt
        val baseline = doubt?.before.orEmpty().sumOf { it.length + SEPARATORS }
        var fits = true
    }

    /** The oldest change first. */
    private val drafts = LinkedHashMap<NewChannelKey, Draft>()
    private var released = false

    init {
        saved().forEach {
            val form = ChannelForm(it.name, it.description, it.isPrivate, it.doubt, nameCut = it.nameCut, descriptionCut = it.descriptionCut)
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
        if (!open && form.name.isBlank() && form.description.isBlank() && form.doubt == null && form.sending == null) {
            remove(key)
            return true
        }
        val draft = Draft(form, open)
        val former = drafts[key]
        if (former == null) {
            while (drafts.size >= NewTaskDrafts.MAX_DRAFTS) remove(drafts.keys.first())
        } else if (former.text != draft.text) {
            // Only another text is a change: one that was looked at is no newer than the others.
            drafts.remove(key)
        }
        drafts[key] = draft
        shareBaselines()
        val fixed = key.owner.length + key.slug.length + key.projectKey.length + draft.doubt?.names.orEmpty().sumOf { it.length + SEPARATORS }
        val least = draft.name.length + draft.description.length + fixed
        val isShort = draft.length <= NewTaskDrafts.MAX_LENGTH
        texts.put(this to key, draft.text, if (isShort) draft.length + fixed else least, least) {
            draft.fits = it && isShort
            save()
            onFits(key, draft.fits)
        }
        return draft.fits
    }

    fun remove(key: NewChannelKey) {
        if (drafts.remove(key) == null) return
        texts.remove(this to key)
        shareBaselines()
        save()
    }

    /** The drafts whose list of channels is saved, the newest first. */
    private var withBaseline = emptySet<NewChannelKey>()

    private fun shareBaselines() {
        var left = BASELINES_MAX
        withBaseline = drafts.entries.toList().asReversed().filter { (_, draft) ->
            (draft.baseline in 1..left).also { if (it) left -= draft.baseline }
        }.mapTo(mutableSetOf()) { it.key }
        val taken = BASELINES_MAX - left
        if (taken > 0) texts.put(this to BASELINES, taken, taken, least = taken) {} else texts.remove(this to BASELINES)
    }

    /** Another account never sees a text, and a sign-out wipes it. */
    fun keepOnly(owner: String?) = drafts.keys.filter { it.owner != owner }.forEach(::remove)

    /** The view model is gone: its texts take no room any more, and what is saved stays. */
    fun release() {
        released = true
        drafts.keys.forEach { texts.remove(this to it) }
        texts.remove(this to BASELINES)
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
                // An empty list is one too: the project had no channels.
                doubt = draft.doubt?.let { if (key in withBaseline || it.before?.isEmpty() == true) it else it.copy(before = null) },
                open = draft.open,
                nameCut = form.nameCut || (!draft.fits && draft.name.length < form.name.length),
                descriptionCut = form.descriptionCut || (!draft.fits && draft.description.length < form.description.length),
            )
        }
        savedState[SAVED] = Json.encodeToString(ListSerializer(SavedChannel.serializer()), rows)
    }

    private fun saved(): List<SavedChannel> = savedState.get<String>(SAVED)?.let {
        try {
            json.decodeFromString(ListSerializer(SavedChannel.serializer()), it)
        } catch (_: IllegalArgumentException) {
            null
        }
    }.orEmpty()

    companion object {
        const val SAVED = "chats.newChannel"

        /** In characters: some 150 channels. A longer list stays in memory only. */
        const val BASELINES_MAX = 6_000
        private const val BASELINES = "baselines"

        /** The quotes and the comma of a string in a list. */
        private const val SEPARATORS = 3

        /** A later version may have written more. */
        private val json = Json { ignoreUnknownKeys = true }
    }
}
