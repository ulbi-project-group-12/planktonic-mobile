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
import app.mobile.chats.encodeMentions
import app.mobile.chats.findMentionTrigger
import app.mobile.chats.insertMention
import app.mobile.chats.keepPresentPicks
import app.mobile.chats.replaceMentions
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

    /** A message that could not be stored: before what was typed since, with whose text the caret stays. */
    fun giveBack(sent: ComposerText) {
        val now = draft
        val back = sent.withLabelsApartFrom(now.picks)
        val head = (if (givenBack == 0) "" else now.text.take(givenBack) + "\n") + back.text
        val typedSince = now.text.drop(if (givenBack == 0) 0 else givenBack + 1)
        val text = if (typedSince.isBlank()) head else "$head\n$typedSince"
        fun moved(offset: Int) = (offset + text.length - now.text.length).coerceIn(0, text.length)
        val caret = if (typedSince.isBlank()) TextRange(text.length) else TextRange(moved(now.value.selection.start), moved(now.value.selection.end))
        draft = ComposerText(TextFieldValue(text, caret), (now.picks + back.picks).distinct())
        givenBack = head.length
        onChange()
    }

    /** The keyboard that composes a word goes with the screen; the next one must not go on with it. */
    fun endComposition() {
        if (draft.value.composition != null) draft = draft.copy(value = draft.value.copy(composition = null))
    }
}

/** A label that [others] have for somebody else gets a number: in one text it is one person. */
private fun ComposerText.withLabelsApartFrom(others: List<MentionPick>): ComposerText {
    val owners = others.associate { it.label to it.userId }
    fun isTaken(pick: MentionPick) = owners[pick.label].let { it != null && it != pick.userId }
    if (picks.none(::isTaken)) return this
    val taken = (picks + others).mapTo(mutableSetOf()) { it.label }
    val renamed = picks.associateWith { pick ->
        if (!isTaken(pick)) return@associateWith pick
        val free = generateSequence(1) { it + 1 }.map { "${pick.label} ($it)" }.first { it !in taken }
        taken += free
        pick.copy(label = free)
    }
    return ComposerText(replaceMentions(text, picks) { "@${renamed.getValue(it).label}" }, renamed.values.toList())
}
