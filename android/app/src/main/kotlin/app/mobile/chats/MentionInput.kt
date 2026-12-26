package app.mobile.chats

import kotlinx.serialization.Serializable
import org.intellij.markdown.MarkdownElementTypes
import org.intellij.markdown.ast.ASTNode
import org.intellij.markdown.flavours.gfm.GFMFlavourDescriptor
import org.intellij.markdown.parser.MarkdownParser

/**
 * The composer side of mentions (UL-596), a port of the web's `mention-input.ts` with what the iOS port (UL-595)
 * added: the field shows `@Name` and remembers which of them were picked; only those turn into tokens on send.
 * Offsets are UTF-16, as on the web and in the server's length limit. Words are found by hand and not by regular
 * expressions, whose `\s` and `\w` mean other characters on Android than on the JVM of the tests.
 */
const val HERE_PICK_ID = "here"

/** `@here` in a body. */
const val HERE_MENTION = "<!here>"

/** One person in a body; the id is a UUID in any letter case. */
val USER_MENTION = Regex("<@([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})>")

private const val MAX_QUERY_LENGTH = 40
private const val MAX_SUGGESTIONS = 8
private const val MAX_LABEL_TRIES = 9

/** What may stand right before `@`, besides white space and the start. */
private const val OPENING = "([{\"'«"

/** A mention picked from the list: what the field shows after `@`, and whom. */
@Serializable
data class MentionPick(val label: String, val userId: String)

/** [label] is what `@` inserts, unique among the candidates: the name unless two people share it. */
data class MentionCandidate(val userId: String, val name: String, val label: String = name)

/** The `@…` being typed: where its `@` is, and the text after it up to the caret. */
data class MentionTrigger(val start: Int, val query: String)

/** Whom a conversation offers, the reader included; [offersHere] is false in a direct message. */
data class MentionPeople(val people: List<MentionCandidate>, val offersHere: Boolean)

/**
 * Gives every candidate a label nobody else has: two people named `Ann` become `Ann (1)` and `Ann (2)`, in the
 * order of the list. A generated label skips the names of others, and `here` is taken. Whoever is in [picks]
 * keeps the label that the text has already.
 */
fun withMentionLabels(candidates: List<MentionCandidate>, picks: List<MentionPick> = emptyList()): List<MentionCandidate> {
    val owned = picks.associate { it.userId.lowercase() to it.label }
    val pickLabels = picks.map { it.label }.toSet()
    val counts = candidates.groupingBy { it.name }.eachCount()
    fun keepsName(candidate: MentionCandidate) = counts[candidate.name] == 1 &&
        !candidate.name.equals(HERE_PICK_ID, ignoreCase = true) && candidate.name !in pickLabels

    val taken = (candidates.filter(::keepsName).map { it.name } + pickLabels + HERE_PICK_ID).toMutableSet()
    return candidates.map { candidate ->
        val label = owned[candidate.userId.lowercase()]
            ?: if (keepsName(candidate)) candidate.name else freeLabel(candidate.name, taken).also { taken += it }
        candidate.copy(label = label)
    }
}

private fun freeLabel(name: String, taken: Set<String>): String =
    generateSequence(1) { it + 1 }.map { "$name ($it)" }.first { it !in taken }

/**
 * Where Markdown sees code, blocks and spans. A mention there is text: the feed shows code as written. The parser is
 * the one the feed renders with, so the two agree.
 */
fun codeRanges(text: String): List<IntRange> {
    if (text.none { it == '`' || it == '~' } && !text.contains("    ") && !text.contains('\t')) return emptyList()
    val found = mutableListOf<IntRange>()
    fun walk(node: ASTNode) {
        when (node.type) {
            MarkdownElementTypes.CODE_FENCE, MarkdownElementTypes.CODE_BLOCK, MarkdownElementTypes.CODE_SPAN ->
                found += node.startOffset until node.endOffset
            else -> node.children.forEach(::walk)
        }
    }
    walk(MarkdownParser(GFMFlavourDescriptor()).buildMarkdownTreeFromString(text))
    return found
}

/** The mention being typed at [caret]; null in code, in a word (`ann@example.com`) or when the caret is elsewhere. */
fun findMentionTrigger(text: String, caret: Int): MentionTrigger? {
    val end = caret.coerceIn(0, text.length)
    var start = end - 1
    while (start >= 0 && text[start] != '@') {
        if (text[start].isWhitespace()) return null
        start--
    }
    if (start < 0 || text.codePointCount(start + 1, end) > MAX_QUERY_LENGTH) return null
    if (start > 0 && !text[start - 1].isWhitespace() && text[start - 1] !in OPENING) return null
    if (codeRanges(text).any { start in it }) return null
    return MentionTrigger(start, text.substring(start + 1, end))
}

/** Those whose name, or a word of it, starts with [query], letter case ignored; at most eight, `here` the last. */
fun filterMentionCandidates(candidates: List<MentionCandidate>, query: String, offersHere: Boolean): List<MentionCandidate> {
    fun starts(name: String) = name.indices.any { at ->
        (at == 0 || name[at - 1].isWhitespace()) && name.startsWith(query, at, ignoreCase = true)
    }
    val here = offersHere && HERE_PICK_ID.startsWith(query, ignoreCase = true)
    val people = candidates.filter { starts(it.name) }.take(if (here) MAX_SUGGESTIONS - 1 else MAX_SUGGESTIONS)
    return if (here) people + MentionCandidate(HERE_PICK_ID, HERE_PICK_ID) else people
}

/** Puts `@label` and a space in place of the `@query` before [caret]: the new text, and the caret after them. */
fun insertMention(text: String, trigger: MentionTrigger, caret: Int, label: String): Pair<String, Int> {
    val after = text.substring(caret.coerceIn(trigger.start, text.length))
    val hasSpace = after.firstOrNull()?.isWhitespace() == true
    val inserted = if (hasSpace) "@$label" else "@$label "
    val end = trigger.start + inserted.length + if (hasSpace) 1 else 0
    return text.substring(0, trigger.start) + inserted + after to end
}

/** A letter, a digit or `_`: next to one, `@Name` is a part of a word. */
private fun isWord(codePoint: Int): Boolean = codePoint == '_'.code || Character.isLetter(codePoint) ||
    when (Character.getType(codePoint).toByte()) {
        Character.DECIMAL_DIGIT_NUMBER, Character.LETTER_NUMBER, Character.OTHER_NUMBER -> true
        else -> false
    }

private fun String.wordBefore(at: Int) = at > 0 && isWord(codePointBefore(at))

private fun String.wordAt(at: Int) = at < length && isWord(codePointAt(at))

/** Every `@label` of [labels] in [text], with where its `@` is. The longest wins: `@Ann Lee` is not `@Ann`. */
private fun mentionsIn(text: String, labels: Collection<String>): List<Pair<Int, String>> {
    val longestFirst = labels.filter { it.isNotEmpty() }.distinct().sortedByDescending { it.length }
    val found = mutableListOf<Pair<Int, String>>()
    var at = text.indexOf('@')
    while (at >= 0) {
        val name = at + 1
        val label = if (text.wordBefore(at)) null else longestFirst.firstOrNull { text.startsWith(it, name) && !text.wordAt(name + it.length) }
        if (label != null) found += at to label
        at = text.indexOf('@', name + (label?.length ?: 0))
    }
    return found
}

/** The picks whose `@label` is still in the text: a deleted mention is forgotten, one in code is not. */
fun keepPresentPicks(text: String, picks: List<MentionPick>): List<MentionPick> =
    picks.filter { mentionsIn(text, listOf(it.label)).isNotEmpty() }

/** [text] with [replacement] for each picked `@label` outside code. */
fun replaceMentions(text: String, picks: List<MentionPick>, replacement: (MentionPick) -> String): String {
    val found = pickedIn(text, picks)
    if (found.isEmpty()) return text
    return buildString {
        var from = 0
        for ((at, pick) in found) {
            append(text, from, at).append(replacement(pick))
            from = at + 1 + pick.label.length
        }
        append(text, from, text.length)
    }
}

/** Each picked `@label` outside code, with where its `@` is. */
private fun pickedIn(text: String, picks: List<MentionPick>): List<Pair<Int, MentionPick>> {
    val byLabel = picks.associateBy { it.label }
    val found = mentionsIn(text, byLabel.keys)
    if (found.isEmpty()) return emptyList()
    val code = codeRanges(text)
    return found.filter { (at) -> code.none { at in it } }.map { (at, label) -> at to byLabel.getValue(label) }
}

private val MentionPick.token: String get() = if (userId == HERE_PICK_ID) HERE_MENTION else "<@${userId.lowercase()}>"

/** Where the place [offset] of [text] is in its body ([encodeMentions]); a place inside a mention is the end of it there. */
fun offsetInBody(text: String, picks: List<MentionPick>, offset: Int): Int {
    var shift = 0
    for ((at, pick) in pickedIn(text, picks)) {
        val end = at + 1 + pick.label.length
        if (at >= offset) break
        shift += pick.token.length - (end - at)
        if (offset < end) return end + shift
    }
    return offset + shift
}

/** The reverse of [offsetInBody]: where the place [offset] of the body is in [text]. */
fun offsetInText(text: String, picks: List<MentionPick>, offset: Int): Int {
    var shift = 0
    for ((at, pick) in pickedIn(text, picks)) {
        val end = at + 1 + pick.label.length
        if (at + shift >= offset) break
        shift += pick.token.length - (end - at)
        if (offset < end + shift) return end
    }
    return offset - shift
}

/** What the server gets: each picked `@label` outside code as its token. A name typed by hand stays text. */
fun encodeMentions(text: String, picks: List<MentionPick>): String =
    replaceMentions(text, picks) { it.token }

private data class Token(val start: Int, val end: Int, val id: String)

/**
 * The reverse, for the editor: the tokens of [candidates], who have their labels ([withMentionLabels]), as names,
 * with the picks that make them tokens again. `encodeMentions` of the result is always [body], letter for letter: a
 * token that could not come back as it was stays a token (somebody unknown, a letter next to it, code, an id in
 * capitals, the same `@label` typed by hand).
 */
fun decodeMentions(body: String, candidates: List<MentionCandidate>): Pair<String, List<MentionPick>> {
    if (!body.contains("<@") && !body.contains(HERE_MENTION)) return body to emptyList()
    val labels = candidates.filter { it.label.isNotEmpty() }.associate { it.userId.lowercase() to it.label } + (HERE_PICK_ID to HERE_PICK_ID)
    val code = codeRanges(body)
    val people = USER_MENTION.findAll(body).map { Token(it.range.first, it.range.last + 1, it.groupValues[1]) }
    val here = Regex(HERE_MENTION).findAll(body).map { Token(it.range.first, it.range.last + 1, HERE_PICK_ID) }
    val tokens = (people + here).sortedBy { it.start }.filter { token ->
        token.id in labels && !body.wordBefore(token.start) && !body.wordAt(token.end) && code.none { token.start in it }
    }.toList()

    fun decoded(ids: Collection<String>): Pair<String, List<MentionPick>>? {
        val text = buildString {
            var from = 0
            for (token in tokens) {
                if (token.id !in ids) continue
                append(body, from, token.start).append('@').append(labels.getValue(token.id))
                from = token.end
            }
            append(body, from, body.length)
        }
        val picks = ids.map { MentionPick(labels.getValue(it), it) }
        return (text to picks).takeIf { encodeMentions(text, picks) == body }
    }

    val ids = tokens.map { it.id }.distinct()
    decoded(ids)?.let { return it }
    // One of them is in the way: everybody who fits without it still gets the name.
    var best = body to emptyList<MentionPick>()
    val kept = mutableListOf<String>()
    for (id in ids) {
        best = decoded(kept + id) ?: continue
        kept += id
    }
    return best
}

/**
 * Two texts became one, whose body is [body], and their [picks] do not make that body of it: a name that one of them has
 * by hand, or the start of a longer one, would become a mention or somebody else's. Like [decodeMentions], each person
 * with the first of `Ann`, `Ann (1)`, … that means only them here; who has none of these stays a token.
 */
fun decodeMerged(body: String, picks: List<MentionPick>): Pair<String, List<MentionPick>> {
    val people = picks.filter { it.userId != HERE_PICK_ID && body.contains("<@${it.userId.lowercase()}>") }.distinctBy { it.userId.lowercase() }
    var named = emptyList<MentionCandidate>()
    for (person in people) {
        val labels = listOf(person.label) + (1..MAX_LABEL_TRIES).map { "${person.label} ($it)" }
        named = labels.asSequence().map { named + MentionCandidate(person.userId, it) }
            .firstOrNull { all -> decodeMentions(body, all).second.count { it.userId != HERE_PICK_ID } == all.size } ?: named
    }
    return decodeMentions(body, named)
}

/** The people mentioned in [body], each once and in lower case, in the order they first appear. */
fun mentionedUserIds(body: String): List<String> = USER_MENTION.findAll(body).map { it.groupValues[1].lowercase() }.distinct().toList()
