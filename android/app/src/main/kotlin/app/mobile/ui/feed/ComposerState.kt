package app.mobile.ui.feed

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import app.mobile.chats.HERE_PICK_ID
import app.mobile.chats.MentionCandidate
import app.mobile.chats.MentionPick
import app.mobile.chats.MentionTrigger
import app.mobile.chats.decodeMerged
import app.mobile.chats.encodeMentions
import app.mobile.chats.findMentionTrigger
import app.mobile.chats.insertMention
import app.mobile.chats.keepPresentPicks
import kotlinx.serialization.Serializable

/** What a field holds (UL-596): the text with names, the caret, and which of the names were picked. */
@Immutable
data class ComposerText(val value: TextFieldValue = TextFieldValue(), val picks: List<MentionPick> = emptyList()) {
    constructor(text: String, picks: List<MentionPick> = emptyList()) : this(TextFieldValue(text, TextRange(text.length)), picks)

    val text: String get() = value.text

    /** What the server gets, and what its limit counts. */
    val body: String by lazy(LazyThreadSafetyMode.NONE) { encodeMentions(text, picks) }

    /** The `@…` being typed at the caret. */
    val trigger: MentionTrigger? by lazy(LazyThreadSafetyMode.NONE) {
        if (value.selection.collapsed) findMentionTrigger(text, value.selection.end) else null
    }

    /** The field reports a caret that only moved too; it is another text that forgets the picks which left it. */
    fun typed(next: TextFieldValue): ComposerText =
        ComposerText(next, if (next.text == text) picks else keepPresentPicks(next.text, picks))

    /** [person] in place of the `@…` at the caret. The keyboard composes nothing there any more: it would write its word again. */
    fun picked(person: MentionCandidate): ComposerText {
        val trigger = trigger ?: return this
        val (text, caret) = insertMention(text, trigger, value.selection.end, person.label)
        val all = picks.filter { it.label != person.label } + MentionPick(person.label, person.userId)
        return ComposerText(TextFieldValue(text, TextRange(caret)), keepPresentPicks(text, all))
    }
}

/** A [ComposerText] in the saved state. */
@Serializable
internal data class SavedText(val text: String, val picks: List<MentionPick>, val start: Int, val end: Int) {
    constructor(from: ComposerText) : this(from.text, from.picks, from.value.selection.start, from.value.selection.end)

    fun restored() = ComposerText(TextFieldValue(text, TextRange(start.coerceIn(0, text.length), end.coerceIn(0, text.length))), picks)
}

/** The drafts by channel, written in the sign-in with the id [signIn]. */
@Serializable
internal data class SavedDrafts(val signIn: String, val drafts: Map<String, SavedText>)

/**
 * The draft of one channel (UL-596). [FeedViewModel] holds it, so it outlives the screen; an open edit is
 * [MessageEdit]'s and never touches it. Compose state and not a flow: the field must not lag behind the keyboard.
 * On the main thread only.
 */
@Stable
class ComposerState(draft: ComposerText = ComposerText(), private val onChange: () -> Unit = {}) {
    var draft: ComposerText by mutableStateOf(draft)
        private set

    /** How much of the start of the draft was given back and is as it was: what comes back next goes after it. */
    private var givenBack = 0

    fun set(next: ComposerText) {
        if (next.text != draft.text) givenBack = 0
        draft = next
        onChange()
    }

    /** Empties the field for a send, before it: a refusal may give the text back at once. */
    fun take(): ComposerText = draft.also { set(ComposerText()) }

    /**
     * A message that could not be stored: before what was typed since, with whose text the caret stays. What the server
     * would get is the two bodies one after the other: what was a mention stays one of the same person, and nothing else
     * becomes one ([decodeMerged]).
     */
    fun giveBack(sent: ComposerText) {
        val now = draft
        val typedFrom = if (givenBack == 0) 0 else givenBack + 1
        val earlier = now.text.take(givenBack)
        val typedSince = now.text.drop(typedFrom)
        val isTyping = typedSince.isNotBlank()
        // A name has no line break, so a body has the lines of its text.
        val lines = if (givenBack == 0) 0 else earlier.lineCount()
        val bodyFrom = now.body.lineStart(lines)
        fun joined(earlier: String, back: String, typed: String) =
            listOfNotNull(earlier.takeIf { givenBack > 0 }, back, typed.takeIf { isTyping }).joinToString("\n")

        val merged = joined(earlier, sent.text, typedSince)
        val body = joined(now.body.take((bodyFrom - 1).coerceAtLeast(0)), sent.body, now.body.drop(bodyFrom))
        val all = (now.picks + sent.picks).distinct()
        val (text, picks) = if (encodeMentions(merged, all) == body) merged to all else decodeMerged(body, all)
        val head = if (isTyping) text.lineStart(lines + sent.text.lineCount()) - 1 else text.length
        fun moved(offset: Int) =
            if (offset < typedFrom) offset.coerceAtMost(text.length) else head + 1 + movedOffset(typedSince, text.substring(head + 1), offset - typedFrom)
        val caret = if (isTyping) TextRange(moved(now.value.selection.start), moved(now.value.selection.end)) else TextRange(text.length)
        draft = ComposerText(TextFieldValue(text, caret), picks)
        givenBack = head
        onChange()
    }

    /** The keyboard that composes a word goes with the screen; the next one must not go on with it. */
    fun endComposition() {
        if (draft.value.composition != null) draft = draft.copy(value = draft.value.copy(composition = null))
    }
}

private fun String.lineCount() = count { it == '\n' } + 1

/** Where the line with the index [line] starts, after its line break; after the end when there is none. */
private fun String.lineStart(line: Int): Int {
    var start = 0
    repeat(line) { start = indexOf('\n', start).let { if (it < 0) return length + 1 else it + 1 } }
    return start
}

/** The place [offset] of [old] in [new], where some names are written otherwise: never inside one of them. */
private fun movedOffset(old: String, new: String, offset: Int): Int {
    val after = old.commonSuffixWith(new).length
    return if (offset <= old.commonPrefixWith(new).length) offset else new.length - minOf(after, old.length - offset)
}
