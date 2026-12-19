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
 * The first foreign unread position when [messages] prove it. They must cover every seq position
 * from the first loaded one through that position: seq is gapless and an unloaded position may be
 * foreign. Null means the loaded rows do not prove where the first unread is.
 */
fun firstUnreadInLoaded(messages: List<SeqAuthorship>, lastReadSeq: Long, currentUserId: String?): Long? {
    if (currentUserId == null || messages.isEmpty()) return null
    val boundary = lastReadSeq + 1
    val me = currentUserId.lowercase()
    val rows = uniqueBySeq(messages, currentUserId)
    val first = rows.firstOrNull()?.seq ?: return null
    if (first > boundary) return null
    var expected = first
    for (message in rows) {
        val seq = message.seq
        if (seq < expected) continue
        if (seq != expected) return null
        if (seq >= boundary && message.authorId.lowercase() != me) return seq
        expected = seq + 1
    }
    return null
}

/**
 * Where the unread opening window must load, if anywhere. The unread count is deliberately not a
 * distance: the live page may stay open only when its rows prove that they contain the first
 * foreign message above the pointer. Null means no window is needed.
 */
fun firstUnreadTarget(unread: ChannelReadPosition?, liveMessages: List<SeqAuthorship>?, currentUserId: String?): Long? {
    if (unread == null || unread.unreadCount <= 0) return null
    if (liveMessages != null && firstUnreadInLoaded(liveMessages, unread.lastReadSeq, currentUserId) != null) return null
    return unread.lastReadSeq + 1
}

/**
 * Where "go to the first unread" jumps. Contiguous loaded rows may prove a later foreign position
 * when own rows follow the pointer; otherwise `lastReadSeq + 1` is the earliest possible one.
 */
fun firstUnreadPosition(unread: ChannelReadPosition?, messages: List<SeqAuthorship>, currentUserId: String?): Long? {
    if (unread == null || unread.unreadCount <= 0) return null
    return firstUnreadInLoaded(messages, unread.lastReadSeq, currentUserId) ?: unread.lastReadSeq + 1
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
 * Visibility for reading: at least half of the row, or half of the viewport for a taller row. The
 * strip covered by the floating unread bar does not count as visible.
 */
fun qualifiesForReading(rowTop: Int, rowBottom: Int, viewportTop: Int, viewportBottom: Int, coveredTop: Int = 0): Boolean {
    val top = viewportTop + coveredTop
    val height = viewportBottom - top
    val rowHeight = rowBottom - rowTop
    if (height <= 0 || rowHeight <= 0) return false
    val shown = minOf(rowBottom, viewportBottom) - maxOf(rowTop, top)
    return shown * 2 >= minOf(rowHeight, height)
}
