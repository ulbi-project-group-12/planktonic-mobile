package app.mobile.chats

/**
 * Which rows of each channel the server has confirmed since the live connection came up (UL-833).
 * While it stays up, live events keep such a row current; whatever was stored before it may have been
 * edited or deleted unheard. In memory only: a new process has heard nothing, so it has checked nothing.
 */
class VerifiedRows {
    private var connections = 0L

    /** The connection of this moment; null while there is none, or while it still catches up. */
    @get:Synchronized
    var epoch: Long? = null
        private set

    /** Sorted ranges that neither overlap nor touch, by lowercase channel id. */
    private val ranges = mutableMapOf<String, List<SeqRange>>()

    /** Events may be lost from the moment the connection goes: nothing counts as checked any more. */
    @Synchronized
    fun noteConnected(connected: Boolean) {
        if (connected == (epoch != null)) return
        ranges.clear()
        epoch = if (connected) ++connections else null
    }

    /** The server's copies of [range], asked for in [askedIn], are where the rows are kept. */
    @Synchronized
    fun note(channelId: String, range: SeqRange, askedIn: Long?) {
        if (askedIn == null || askedIn != epoch) return
        val key = channelId.lowercase()
        val (near, apart) = ranges[key].orEmpty().partition { it.first <= range.last + 1 && it.last >= range.first - 1 }
        val merged = SeqRange(minOf(range.first, near.firstOrNull()?.first ?: range.first), maxOf(range.last, near.lastOrNull()?.last ?: range.last))
        ranges[key] = (apart + merged).sortedBy { it.first }
    }

    /** The lowest of [seqs] that was not checked; null as well while nothing can be. */
    @Synchronized
    fun firstUnverified(channelId: String, seqs: Collection<Long>): Long? {
        if (epoch == null) return null
        val checked = ranges[channelId.lowercase()].orEmpty()
        return seqs.filter { seq -> checked.none { seq in it } }.minOrNull()
    }

    @Synchronized
    fun forget(channelIds: Collection<String>) {
        channelIds.forEach { ranges -= it.lowercase() }
    }

    @Synchronized
    fun clear() = ranges.clear()
}
