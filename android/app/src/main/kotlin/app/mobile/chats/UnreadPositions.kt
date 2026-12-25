package app.mobile.chats

/** The two facts of a message position the unread rules need: its gapless seq and its author. */
data class SeqAuthorship(val seq: Long, val authorId: String)

/**
 * One row per position, in order. Live and paged copies can both contain a position; if they
 * disagree, treating it as foreign is the safe direction.
 */
fun uniqueBySeq(messages: Iterable<SeqAuthorship>, currentUserId: String): List<SeqAuthorship> {
    val me = currentUserId.lowercase()
    val byPosition = linkedMapOf<Long, SeqAuthorship>()
    for (message in messages) {
        if (byPosition[message.seq] != null && message.authorId.lowercase() == me) continue
        byPosition[message.seq] = message
    }
    return byPosition.values.sortedBy { it.seq }
}

/**
 * The first position from [from] on that [messages] do not prove to be the reader's own: the first
 * unread one when it is loaded, otherwise the earliest place it can be. A jump goes there and never
 * to a later loaded row, since a position that is not loaded may be foreign.
 */
fun firstNotOwn(from: Long, messages: List<SeqAuthorship>, currentUserId: String?): Long {
    if (currentUserId == null) return from
    val me = currentUserId.lowercase()
    val own = uniqueBySeq(messages, currentUserId).filter { it.authorId.lowercase() == me }.mapTo(mutableSetOf()) { it.seq }
    var seq = from
    while (seq in own) seq++
    return seq
}

/** Where the first unread message is or can be at the earliest; null when nothing is unread. */
fun firstUnreadPosition(unread: ChannelReadPosition?, messages: List<SeqAuthorship>, currentUserId: String?): Long? {
    if (unread == null || unread.unreadCount <= 0) return null
    return firstNotOwn(unread.lastReadSeq + 1, messages, currentUserId)
}

/**
 * Counts unread positions above the first visible row. The server's total is exact but only
 * aggregate. When every position from the first unread one to the viewport is loaded, the rows
 * themselves are the exact answer, as they are when they reach the live end; across a hole the
 * count never falls below the channel evidence or the foreign rows already known above the viewport.
 */
class UnreadAboveCounter(
    unread: ChannelReadPosition?,
    messages: List<SeqAuthorship>,
    currentUserId: String?,
    liveReachesEnd: Boolean,
) {
    private val unread = unread
    private val firstUnread = firstUnreadPosition(unread, messages, currentUserId)
    private val loadedForeign: List<Long>
    private val loadedSeqs: List<Long>
    private val foreignFromEnd: Map<Long, Int>

    init {
        if (unread == null || currentUserId == null) {
            loadedForeign = emptyList()
            loadedSeqs = emptyList()
            foreignFromEnd = emptyMap()
        } else {
            val me = currentUserId.lowercase()
            val loaded = uniqueBySeq(messages, currentUserId)
            loadedSeqs = loaded.map { it.seq }
            loadedForeign = loaded
                .filter { it.authorId.lowercase() != me && it.seq > unread.lastReadSeq }
                .map { it.seq }
            val counts = mutableMapOf<Long, Int>()
            val newest = loaded.lastOrNull()?.seq
            if (liveReachesEnd && newest != null) {
                var foreign = 0
                var offset = 0L
                for (message in loaded.asReversed()) {
                    if (newest - message.seq != offset) break
                    if (message.authorId.lowercase() != me) foreign++
                    counts[message.seq] = foreign
                    offset++
                }
            }
            foreignFromEnd = counts
        }
    }

    /** How many ascending [seqs] lie before [seq]. */
    private fun countBefore(seqs: List<Long>, seq: Long): Int {
        var low = 0
        var high = seqs.size
        while (low < high) {
            val middle = (low + high) / 2
            if (seqs[middle] < seq) low = middle + 1 else high = middle
        }
        return low
    }

    fun count(firstVisibleSeq: Long?, readThroughSeq: Long?): Int {
        val unread = unread ?: return 0
        val firstUnread = firstUnread ?: return 0
        val firstVisible = firstVisibleSeq ?: return 0
        val pointer = unread.lastReadSeq
        val next = maxOf(readThroughSeq ?: 0, pointer) + 1
        // Nothing unread lies above the first unread position, whatever is loaded after it.
        if (firstVisible <= next || firstVisible <= firstUnread) return 0

        val provenAbove = countBefore(loadedForeign, firstVisible) - countBefore(loadedForeign, next)
        val loadedAbove = countBefore(loadedSeqs, firstVisible) - countBefore(loadedSeqs, next)
        // seq is gapless: as many rows as positions means there is no hole.
        if (loadedAbove.toLong() == firstVisible - next) return provenAbove
        val below = foreignFromEnd[firstVisible] ?: return maxOf(provenAbove, unread.unreadCount)
        val totalThroughNext = foreignFromEnd[next] ?: unread.unreadCount
        return maxOf(provenAbove, totalThroughNext - below)
    }
}

/**
 * The seq above which the frozen "New" divider stands. Own rows immediately after the pointer were
 * never unread, so the divider advances over them only while contiguous loaded rows prove
 * authorship; a gap stops that proof at the conservative first position.
 */
fun newDividerSeq(
    messages: List<SeqAuthorship>,
    firstUnreadSeq: Long?,
    hasOlder: Boolean,
    currentUserId: String?,
): Long? {
    if (firstUnreadSeq == null || currentUserId == null) return null
    val rows = uniqueBySeq(messages, currentUserId)
    val firstIndex = rows.indexOfFirst { it.seq >= firstUnreadSeq }
    if (firstIndex < 0) return null
    val first = rows[firstIndex]
    if (firstIndex == 0 && hasOlder) return null

    if (first.seq != firstUnreadSeq) return first.seq
    val me = currentUserId.lowercase()
    var expected = firstUnreadSeq
    var index = firstIndex
    while (index < rows.size && rows[index].seq == expected) {
        if (rows[index].authorId.lowercase() != me) return rows[index].seq
        expected++
        index++
    }
    // A hole, or rows that end while only own positions are proven, cannot advance the proof:
    // the divider stays at the conservative first position instead of guessing a later one.
    return first.seq
}

/**
 * Visibility for reading: at least half of the row, or half of the viewport for a taller row. Positions
 * grow from [viewportStart]; the last [coveredEnd] of them lie under the floating unread bar, which
 * hides a part of the row but makes no row count sooner. Less than [line], the height of a line of text,
 * never counts, unless the row or the viewport itself is lower.
 */
fun qualifiesForReading(rowStart: Int, rowEnd: Int, viewportStart: Int, viewportEnd: Int, coveredEnd: Int = 0, line: Int = 0): Boolean {
    val height = viewportEnd - viewportStart
    val rowHeight = rowEnd - rowStart
    if (height <= 0 || rowHeight <= 0) return false
    val shown = minOf(rowEnd, viewportEnd - coveredEnd) - maxOf(rowStart, viewportStart)
    if (shown < minOf(line, rowHeight, height)) return false
    // In a very low viewport the bar may leave less than half: a row that fills the rest shows all it can.
    return shown > 0 && (shown * 2 >= minOf(rowHeight, height) || shown == height - coveredEnd)
}

/**
 * The most that the unread bar may take of a list [viewport] high: half of it, and never the last [line]
 * of text. So under a bar of any height some place lets every row count ([qualifiesForReading]). 0, no bar
 * at all, where it would have less than a line for itself: the messages win.
 */
fun unreadBarLimit(viewport: Int, line: Int): Int = minOf(viewport / 2, viewport - line).takeIf { it >= line } ?: 0
