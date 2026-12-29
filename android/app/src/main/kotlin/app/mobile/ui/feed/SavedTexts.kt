package app.mobile.ui.feed

import javax.inject.Inject
import javax.inject.Singleton

/**
 * The room that unsent texts have in the saved state (UL-596), shared by the open edits, the texts of tasks and the forms for
 * a new channel, a new task and a forward; the drafts of messages are in Room ([Drafts], UL-612). The system ends an app whose
 * saved state is too large (about 1 MB for everything), and one paste may be of any length. The texts changed last come first;
 * the others stay in memory only, and are saved again when there is room. The texts of a former process count from when their
 * screen is opened: until then the system keeps them beside, so each process that ends can add [MAX_LENGTH] at most of
 * screens that are not opened after it. On the main thread only.
 */
@Singleton
class SavedTexts @Inject constructor() {
    private class Text(val content: Any, val length: Int, val least: Int, val save: (fits: Boolean) -> Unit) {
        var saved: Boolean? = null
    }

    /** The oldest change first. */
    private val texts = LinkedHashMap<Any, Text>()

    /**
     * [save] is called at once, and again whenever its answer changes. Only another [content] is a change: a caret that
     * moved is saved too, but makes the text no newer than the others. [least] of the [length] is saved in any case, so
     * the others do not get it.
     */
    fun put(slot: Any, content: Any, length: Int, least: Int = 0, save: (fits: Boolean) -> Unit) {
        if (texts[slot]?.content != content) texts.remove(slot)
        texts[slot] = Text(content, length, least, save)
        share()
    }

    fun remove(slot: Any) {
        if (texts.remove(slot) != null) share()
    }

    private fun share() {
        var left = MAX_LENGTH - texts.values.sumOf { it.least }
        for (text in texts.values.toList().asReversed()) {
            val more = text.length - text.least
            val fits = more <= left
            if (fits) left -= more
            if (text.saved != fits) {
                text.saved = fits
                text.save(fits)
            }
        }
    }

    companion object {
        /** In characters of two bytes: some fifteen messages of the greatest length. */
        const val MAX_LENGTH = 60_000
    }
}
