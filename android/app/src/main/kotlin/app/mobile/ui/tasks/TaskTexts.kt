package app.mobile.ui.tasks

import androidx.lifecycle.SavedStateHandle
import app.mobile.tasks.SentValue
import app.mobile.tasks.TaskBase
import app.mobile.tasks.TaskField
import app.mobile.tasks.TaskFieldValue
import app.mobile.tasks.UnsavedText
import app.mobile.ui.feed.SavedTexts
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The part of [SavedTexts] that all unsaved texts of tasks have together (UL-1048): the "New task" sheets and the edits
 * of cards. The beginning of each is counted first, the rest goes to the texts changed last. On the main thread only.
 */
class TaskTextRoom(private val room: SavedTexts) {
    private class Text(val content: Any, val length: Int, val least: Int, val save: (fits: Boolean) -> Unit) {
        var fits = true
        var told: Boolean? = null
    }

    /** The oldest change first. */
    private val texts = LinkedHashMap<Any, Text>()
    private var sharing = false

    /** Like [SavedTexts.put]: [least] of the [length] is saved in any case, and [save] is told whether the rest is. */
    fun put(slot: Any, content: Any, length: Int, least: Int, save: (fits: Boolean) -> Unit) {
        if (texts[slot]?.content != content) texts.remove(slot)
        texts[slot] = Text(content, length, least, save)
        share()
    }

    fun remove(slot: Any) {
        if (texts.remove(slot) == null) return
        room.remove(this to slot)
        share()
    }

    /** The view model is gone: its texts take no room any more. */
    fun release() {
        texts.keys.forEach { room.remove(this to it) }
        texts.clear()
    }

    private fun share() {
        sharing = true
        var left = NewTaskDrafts.MAX_TOTAL - texts.values.sumOf { it.least }
        for ((slot, text) in texts.entries.toList().asReversed()) {
            val more = text.length - text.least
            val whole = text.length <= NewTaskDrafts.MAX_LENGTH && more <= left
            if (whole) left -= more
            room.put(this to slot, text.content, if (whole) text.length else text.least, text.least) { fits ->
                text.fits = whole && fits
                if (!sharing) tell(text)
            }
        }
        sharing = false
        texts.values.toList().forEach(::tell)
    }

    private fun tell(text: Text) {
        if (text.told == text.fits) return
        text.told = text.fits
        text.save(text.fits)
    }
}

@Serializable
private data class SavedEditText(
    val slug: String,
    val taskKey: String,
    val field: TaskField,
    val text: String,
    val baseVersion: Int,
    val base: String,
    /** The reader's last text that the server may have, and the version it was sent for. */
    val sent: String? = null,
    val sentVersion: Int = 0,
    val cut: Boolean = false,
)

@Serializable
private data class SavedEditTexts(val owner: String, val process: String, val texts: List<SavedEditText>)

/**
 * The typed titles and descriptions that the server does not have (UL-1048), in the saved state for a process that ends.
 * The repository has them; here they are only written down, within [room]. Of a long one only the beginning is kept, and
 * of the ones changed longest ago nothing when the beginnings of all take more than [MAX_BEGINNINGS]: [notKept] names
 * both. On the main thread only.
 */
class TaskEditTexts(private val savedState: SavedStateHandle, private val room: TaskTextRoom, private val process: String) {
    data class Key(val slug: String, val taskKey: String, val field: TaskField)

    private class Entry(val content: UnsavedText) {
        val beginning = NewTaskDrafts.beginning(
            content.text,
            if (content.field == TaskField.TITLE) NewTaskDrafts.TITLE_BEGINNING else NewTaskDrafts.DETAILS_BEGINNING,
        )
        val base = content.base.value.typed.orEmpty()
        val least = beginning.length + base.length
        val length = content.text.length + base.length + content.sent?.value?.typed.orEmpty().length
        var isSaved = false
        var fits = false

        /** Without room for all, what is left out can also be only [UnsavedText.sent]. */
        val isCut get() = !fits && beginning != content.text
    }

    /** The oldest change first. */
    private val entries = LinkedHashMap<Key, Entry>()
    private var owner: String? = null
    private var released = false

    private val notKeptState = MutableStateFlow<Set<Key>>(emptySet())
    val notKept: StateFlow<Set<Key>> = notKeptState.asStateFlow()

    /** What a former process of [owner] left; nothing when this process wrote it, which knows better what became of it. */
    fun former(owner: String?): List<UnsavedText> {
        val saved = savedState.get<String>(SAVED)?.let {
            try {
                Json.decodeFromString(SavedEditTexts.serializer(), it)
            } catch (_: IllegalArgumentException) {
                null
            }
        }
        if (saved == null || saved.owner != owner) savedState.remove<String>(SAVED)
        return saved?.takeIf { it.owner == owner && it.process != process }?.texts.orEmpty().map {
            UnsavedText(
                it.slug, it.taskKey, it.field, it.text, TaskBase(it.baseVersion, TaskFieldValue.typed(it.field, it.base)),
                it.sent?.let { sent -> SentValue(TaskFieldValue.typed(it.field, sent), it.sentVersion) }, it.cut,
            )
        }
    }

    /** These, and only these, are not saved now; without an [owner] none are kept. */
    fun keep(owner: String?, texts: List<UnsavedText>) {
        if (released) return
        this.owner = owner
        val now = if (owner == null) emptyMap() else texts.associateBy { Key(it.slug, it.taskKey, it.field) }
        (entries.keys - now.keys).forEach { entries.remove(it); room.remove(it) }
        for ((key, text) in now) if (entries[key]?.content != text) {
            entries.remove(key)
            entries[key] = Entry(text)
        }
        var left = MAX_BEGINNINGS
        val saved = mutableSetOf<Key>()
        for ((key, entry) in entries.entries.toList().asReversed()) if (entry.least <= left) {
            left -= entry.least
            saved += key
        }
        for ((key, entry) in entries.entries.toList()) {
            val isSaved = key in saved
            if (isSaved && !entry.isSaved) {
                entry.isSaved = true
                room.put(key, entry.content, entry.length, entry.least) {
                    entry.fits = it
                    save()
                }
            } else if (!isSaved) {
                entry.isSaved = false
                entry.fits = false
                room.remove(key)
            }
        }
        save()
    }

    /** What is saved stays for the next process. */
    fun release() {
        released = true
    }

    private fun save() {
        val owner = owner
        if (released) return
        notKeptState.value = entries.filterValues { !it.isSaved || it.isCut }.keys.toSet()
        val saved = entries.values.filter { it.isSaved }.map { entry ->
            val text = entry.content
            val sent = text.sent.takeIf { entry.fits }
            SavedEditText(
                text.slug, text.taskKey, text.field, if (entry.isCut) entry.beginning else text.text, text.base.version, entry.base,
                sent?.value?.typed, sent?.version ?: 0, text.cut || entry.isCut,
            )
        }
        if (owner == null || saved.isEmpty()) savedState.remove<String>(SAVED)
        else savedState[SAVED] = Json.encodeToString(SavedEditTexts.serializer(), SavedEditTexts(owner, process, saved))
    }

    companion object {
        const val SAVED = "tasks.edits"

        /** With the beginnings of ten new tasks it is what all texts of tasks may take. */
        const val MAX_BEGINNINGS = NewTaskDrafts.MAX_TOTAL - NewTaskDrafts.MAX_DRAFTS * (NewTaskDrafts.TITLE_BEGINNING + NewTaskDrafts.DETAILS_BEGINNING)
    }
}
