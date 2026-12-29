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
import app.mobile.chats.offsetInBody
import app.mobile.chats.offsetInText
import app.mobile.ui.markdown.MarkdownFormat
import app.mobile.ui.markdown.applyMarkdownFormat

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

    /** The keyboard's word is ended first, or it would write it again over the markers. */
    fun formatted(format: MarkdownFormat): ComposerText {
        val (text, start, end) = applyMarkdownFormat(text, value.selection.start, value.selection.end, format)
        return typed(TextFieldValue(text, TextRange(start, end)))
    }

    /** [person] in place of the `@…` at the caret. The keyboard composes nothing there any more: it would write its word again. */
    fun picked(person: MentionCandidate): ComposerText {
        val trigger = trigger ?: return this
        val (text, caret) = insertMention(text, trigger, value.selection.end, person.label)
        val all = picks.filter { it.label != person.label } + MentionPick(person.label, person.userId)
        return ComposerText(TextFieldValue(text, TextRange(caret)), keepPresentPicks(text, all))
    }
}

/**
 * The draft of one channel or thread (UL-596). [Drafts] holds it, so it outlives the screen; an open edit is
 * [MessageEdit]'s and never touches it. Compose state and not a flow: the field must not lag behind the keyboard.
 * On the main thread only.
 */
@Stable
class ComposerState(
    draft: ComposerText = ComposerText(),
    /** Another text, or the same with other picks: a caret that moved is neither. */
    private val onChange: (ComposerText) -> Unit = {},
    private val onTake: () -> Unit = {},
) {
    var draft: ComposerText by mutableStateOf(draft)
        private set

    /** How much of the start of the draft was given back and is as it was: what comes back next goes after it. */
    private var givenBack = 0

    /** After every change of what is written, also by [show]. */
    internal var listener: () -> Unit = {}

    fun set(next: ComposerText) {
        val isChange = next.text != draft.text || next.picks != draft.picks
        if (next.text != draft.text) givenBack = 0
        draft = next
        if (isChange) noteChange()
    }

    private fun noteChange() {
        onChange(draft)
        listener()
    }

    /** What the disk has for this field, or nothing for the next user: not a change that is to be written. */
    internal fun show(stored: ComposerText) {
        givenBack = 0
        draft = stored
        listener()
    }

    /** Empties the field for a send, before it: a refusal may give the text back at once. */
    fun take(): ComposerText = draft.also {
        if (it.text.isEmpty()) return@also
        onTake()
        show(ComposerText())
    }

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
        val bodyFrom = offsetInBody(now.text, now.picks, typedFrom)
        fun joined(earlier: String, back: String, typed: String) =
            listOfNotNull(earlier.takeIf { givenBack > 0 }, back, typed.takeIf { isTyping }).joinToString("\n")

        val merged = joined(earlier, sent.text, typedSince)
        val body = joined(now.body.take((bodyFrom - 1).coerceAtLeast(0)), sent.body, now.body.drop(bodyFrom))
        val all = (now.picks + sent.picks).distinct()
        val asItWas = encodeMentions(merged, all) == body
        val (text, picks) = if (asItWas) merged to all else decodeMerged(body, all)
        // The body is the same whatever the names are written as, so a place is found by its place there.
        fun moved(offset: Int): Int {
            val isBefore = offset < typedFrom
            if (asItWas) return if (isBefore) offset else offset + merged.length - now.text.length
            val inBody = offsetInBody(now.text, now.picks, offset)
            return offsetInText(text, picks, if (isBefore) inBody else inBody + body.length - now.body.length).coerceIn(0, text.length)
        }
        val head = if (isTyping) moved(typedFrom) - 1 else text.length
        val caret = if (isTyping) TextRange(moved(now.value.selection.start), moved(now.value.selection.end)) else TextRange(text.length)
        draft = ComposerText(TextFieldValue(text, caret), picks)
        givenBack = head
        noteChange()
    }

    /** The keyboard that composes a word goes with the screen; the next one must not go on with it. */
    fun endComposition() {
        if (draft.value.composition != null) draft = draft.copy(value = draft.value.copy(composition = null))
    }
}
