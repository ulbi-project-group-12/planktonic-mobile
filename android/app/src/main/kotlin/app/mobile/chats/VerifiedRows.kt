package app.mobile.chats

/**
 * Which rows of each channel the server has confirmed since the live connection came up (UL-833).
 * While it stays up, live events keep such a row current; whatever was stored before it may have been
 * edited or deleted unheard. In memory only: a new process has heard nothing, so it has checked nothing.
 */
class VerifiedRows {
    /** Counts connections and [doubt]s together: what was asked for before one of them proves nothing after it. */
    private var clock = 0L
    private var connectedAt: Long? = null
    private val doubtedAt = mutableMapOf<String, Long>()

    /** The moment to ask at, for [note]; null while there is no connection, or while it still catches up. */
    @get:Synchronized
    val now: Long? get() = connectedAt?.let { clock }

    /** Sorted ranges that neither overlap nor touch, by lowercase channel id. */
    private val ranges = mutableMapOf<String, List<SeqRange>>()

    /** Events may be lost from the moment the connection goes: nothing counts as checked any more. */
    @Synchronized
    fun noteConnected(connected: Boolean) {
        if (connected == (connectedAt != null)) return
        ranges.clear()
        doubtedAt.clear()
        connectedAt = if (connected) ++clock else null
    }

    /** The server's copies of [range], asked for at [askedAt], are where the rows are kept. */
    @Synchronized
    fun note(channelId: String, range: SeqRange, askedAt: Long?) {
        val key = channelId.lowercase()
        val since = maxOf(connectedAt ?: return, doubtedAt[key] ?: 0)
        if (askedAt == null || askedAt < since) return
        val (near, apart) = ranges[key].orEmpty().partition { it.first <= range.last + 1 && it.last >= range.first - 1 }
        val merged = SeqRange(minOf(range.first, near.firstOrNull()?.first ?: range.first), maxOf(range.last, near.lastOrNull()?.last ?: range.last))
        ranges[key] = (apart + merged).sortedBy { it.first }
    }

    /** The lowest of [seqs] that was not checked; null as well while nothing can be. */
    @Synchronized
    fun firstUnverified(channelId: String, seqs: Collection<Long>): Long? {
        if (connectedAt == null) return null
        val checked = ranges[channelId.lowercase()].orEmpty()
        return seqs.filter { seq -> checked.none { seq in it } }.minOrNull()
    }

    /** An event of the channel was lost: neither its rows nor an answer that is on its way are to be trusted. */
    @Synchronized
    fun doubt(channelId: String) {
        ranges -= channelId.lowercase()
        doubtedAt[channelId.lowercase()] = ++clock
    }

    @Synchronized
    fun forget(channelIds: Collection<String>) {
        channelIds.forEach { ranges -= it.lowercase() }
    }

    @Synchronized
    fun clear() = ranges.clear()
}
