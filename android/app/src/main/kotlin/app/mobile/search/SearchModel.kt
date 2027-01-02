package app.mobile.search

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import app.mobile.api.models.SearchMessages200ResponseItemsInner
import app.mobile.data.local.ConversationKind
import java.text.BreakIterator
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId

/** `SEARCH_QUERY_MAX_LENGTH` of the server's contract, in UTF-16 units. */
const val QUERY_MAX_LENGTH = 200

/**
 * The query as it is sent: no NULs (the server rejects them), trimmed, and at most [QUERY_MAX_LENGTH] long. The cut
 * never splits a character as the reader sees it, so no half of an emoji is left.
 */
fun normalizeQuery(raw: String): String {
    val cleaned = raw.replace("\u0000", "").trim()
    if (cleaned.length <= QUERY_MAX_LENGTH) return cleaned
    val boundaries = BreakIterator.getCharacterInstance().apply { setText(cleaned) }
    val end = if (boundaries.isBoundary(QUERY_MAX_LENGTH)) QUERY_MAX_LENGTH else boundaries.preceding(QUERY_MAX_LENGTH)
    return cleaned.substring(0, maxOf(end, 0)).trimEnd()
}

/** The filters of a message search (UL-364). [from] and [to] are whole days in the device's zone. */
data class SearchFilters(
    val projectId: String? = null,
    val channelId: String? = null,
    val authorId: String? = null,
    val from: LocalDate? = null,
    val to: LocalDate? = null,
) {
    val isEmpty: Boolean get() = this == SearchFilters()

    /** A channel belongs to one project: another one cannot keep it. */
    fun withProject(id: String?): SearchFilters = if (id == projectId) this else copy(projectId = id, channelId = null)

    /**
     * The half-open interval of the API: [from] at the start of its day, [to] at the start of the next one. By the
     * calendar and never 24 hours later: a day that the clock changes on is shorter or longer. A backwards range means
     * the same days.
     */
    fun apiInterval(zone: ZoneId): Pair<OffsetDateTime?, OffsetDateTime?> {
        val isBackwards = from != null && to != null && from > to
        val first = if (isBackwards) to else from
        val last = if (isBackwards) from else to
        fun start(day: LocalDate) = day.atStartOfDay(zone).toOffsetDateTime()
        return first?.let(::start) to last?.let { start(it.plusDays(1)) }
    }
}

/** A piece of a hit's text; [match] marks a word that the query matched. It is plain text, never markup. */
data class SearchFragment(val text: String, val match: Boolean)

/**
 * One found message. [seq] is null for a hit that has no place in the channel's feed: a reply in a thread
 * [threadRootId] (UL-916 of the server, which the API client here does not have yet).
 */
data class SearchHit(
    val id: String,
    val seq: Long?,
    val channelId: String,
    /** Null for a kind that this app does not know. */
    val kind: ConversationKind?,
    /** Of a project channel; null for a direct message or a group. */
    val channelName: String?,
    val authorName: String,
    val createdAt: OffsetDateTime,
    val isEdited: Boolean,
    val text: String,
    val fragments: List<SearchFragment>,
    val threadRootId: String? = null,
) {
    /** What the row shows; a hit without fragments has its whole text. */
    val shownFragments: List<SearchFragment> get() = fragments.ifEmpty { listOf(SearchFragment(text, match = false)) }

    /** The matched words, each once, in their order: TalkBack cannot see the highlight. */
    val matchedWords: List<String> get() = shownFragments.filter { it.match }.map { it.text }.distinctBy { it.lowercase() }

    /** The fragments as one text, the matched ones in [matched]. Nothing of a message is read as Markdown or HTML. */
    fun highlighted(matched: SpanStyle): AnnotatedString = buildAnnotatedString {
        for (fragment in shownFragments) {
            if (fragment.match) withStyle(matched) { append(fragment.text) } else append(fragment.text)
        }
    }
}

internal fun searchHitOf(row: SearchMessages200ResponseItemsInner) = SearchHit(
    id = "${row.id}",
    seq = row.seq.toLongOrNull(),
    channelId = "${row.channel.id}",
    kind = when (row.channel.type) {
        "PUBLIC", "PRIVATE" -> ConversationKind.CHANNEL
        "DM" -> ConversationKind.DIRECT
        "GROUP" -> ConversationKind.GROUP
        else -> null
    },
    channelName = row.channel.name,
    authorName = row.author.name,
    createdAt = row.createdAt,
    isEdited = row.editedAt != null,
    text = row.text,
    fragments = row.fragments.map { SearchFragment(it.text, it.match) },
)
