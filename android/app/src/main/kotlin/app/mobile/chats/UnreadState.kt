package app.mobile.chats

/**
 * The shared channel read state (ADR-0009): positions belong to one account, and seqs are gapless.
 * `unreadCount` is an exact server count: own positions are excluded and tombstones included, so
 * it is never a distance in seq.
 */
data class ChannelReadPosition(
    val lastReadSeq: Long,
    val unreadCount: Int,
    val mentionCount: Int,
)

enum class OwnMessageEffect { MOVED, BLOCKED, UNCERTAIN, ABSENT }

enum class UnreadChange { NONE, EXACT, UNCERTAIN }

/**
 * One channel's unread counters: the server's last answer plus the live events since.
 *
 * A server count is an aggregate that does not say how far it reaches, so a message may be in the
 * count already when its own event is handled. Two facts settle most of it, because `seq` is
 * gapless and everything an answer counts lies below what it has not seen:
 * - a message whose event was handled before the request started is in the answer;
 * - the unread messages up to the newest known position are at most all positions above the
 *   pointer except the reader's own known ones.
 * Where they do not decide, the count stays on the high side: too low would hide a message.
 */
class UnreadLedger private constructor(
    initialState: ChannelReadPosition?,
) {
    private class Arrival(
        /** The repository's event clock when the event was handled. */
        val at: Long,
        /** The server counts in [state] are known to include this message. */
        var counted: Boolean = false,
    )

    /** The best local state; null only while the channel is not listed. */
    var state: ChannelReadPosition? = initialState
        private set

    /** The last pointer the server named. The local one may be ahead of it, over own positions only. */
    var serverPointer: Long = initialState?.lastReadSeq ?: 0
        private set

    /** The count it named there. At one pointer it only grows, so a smaller one is an older snapshot. */
    var serverUnread: Int = initialState?.unreadCount ?: 0
        private set

    private val foreign = mutableMapOf<Long, Arrival>()
    private val own = mutableSetOf<Long>()
    private val mentions = mutableSetOf<Long>()

    /** Every position from the pointer to the newest known one is known. */
    private val positionsAreComplete: Boolean
        get() {
            val pointer = state?.lastReadSeq ?: return true
            val newest = newestKnown ?: return true
            val known = foreign.keys.count { it > pointer } + own.count { it > pointer }
            return known.toLong() >= newest - pointer
        }

    private val newestKnown: Long?
        get() = maxOf(foreign.keys.maxOrNull() ?: Long.MIN_VALUE, own.maxOrNull() ?: Long.MIN_VALUE)
            .takeIf { it != Long.MIN_VALUE }

    /** The most unread messages there can be between [pointer] and the newest known position. */
    private fun ceiling(pointer: Long): Int {
        val newest = newestKnown ?: return 0
        if (newest <= pointer) return 0
        return (newest - pointer).toInt() - own.count { it > pointer }
    }

    /** `message:new` from somebody else, or the message behind `mention:new`. */
    fun message(seq: Long, mentionsReader: Boolean = false, at: Long): UnreadChange {
        val first = foreign[seq] == null
        if (first) foreign[seq] = Arrival(at)
        val firstMention = mentionsReader && mentions.add(seq)
        val current = state
        if ((!first && !firstMention) || current == null || seq <= current.lastReadSeq) return UnreadChange.NONE

        var unread = current.unreadCount
        if (first && unread < ceiling(current.lastReadSeq)) unread++
        val addedMention = firstMention && foreign[seq]?.counted != true
        val next = ChannelReadPosition(
            lastReadSeq = current.lastReadSeq,
            unreadCount = unread,
            mentionCount = minOf(current.mentionCount + if (addedMention) 1 else 0, unread),
        )
        if (next == current) return UnreadChange.NONE
        state = next
        return if (unread > current.unreadCount && !positionsAreComplete) UnreadChange.UNCERTAIN else UnreadChange.EXACT
    }

    /** The reader's own message: it moves the pointer only when consecutive own positions prove it. */
    fun ownMessage(seq: Long): OwnMessageEffect {
        own += seq
        val current = state ?: return OwnMessageEffect.ABSENT
        val pointer = current.lastReadSeq
        if (seq <= pointer) return OwnMessageEffect.BLOCKED
        if (foreign.keys.any { it > pointer && it < seq }) {
            return if (pointer == 0L) OwnMessageEffect.UNCERTAIN else OwnMessageEffect.BLOCKED
        }
        var target = pointer
        while (target + 1 in own) target++
        if (target < seq) return OwnMessageEffect.UNCERTAIN
        state = ChannelReadPosition(target, current.unreadCount, current.mentionCount)
        prune(target)
        return OwnMessageEffect.MOVED
    }

    /**
     * A mark's answer, or `read:updated`. Only a newer pointer counts. Nothing says which live
     * messages above it the server had seen, so all of them may be missing from its count.
     */
    fun read(pointer: Long, unreadCount: Int?, mentionCount: Int?): UnreadChange {
        val current = state
        if (current == null || pointer <= current.lastReadSeq) return UnreadChange.NONE
        if (unreadCount == null) {
            // An older api sends no count: subtract what is known to be read, never a distance.
            serverPointer = pointer
            serverUnread = 0
            val read = foreign.keys.count { it > current.lastReadSeq && it <= pointer }
            val readMentions = mentions.count { it > current.lastReadSeq && it <= pointer }
            val unread = maxOf(0, current.unreadCount - read)
            state = ChannelReadPosition(
                lastReadSeq = pointer,
                unreadCount = unread,
                mentionCount = minOf(mentionCount ?: maxOf(0, current.mentionCount - readMentions), unread),
            )
            prune(pointer)
            return UnreadChange.EXACT
        }
        return answer(
            ChannelReadPosition(pointer, unreadCount, mentionCount ?: current.mentionCount),
            requestedAt = null,
        )
    }

    /** A list answer whose request started at [requestedAt] on the repository's event clock. */
    fun loaded(answer: ChannelReadPosition, requestedAt: Long): UnreadChange {
        val current = state ?: return this.answer(answer, requestedAt)
        if (current.lastReadSeq <= answer.lastReadSeq) {
            if (answer.lastReadSeq == current.lastReadSeq && answer.unreadCount < serverUnread) return UnreadChange.NONE
            return this.answer(answer, requestedAt)
        }

        // The local pointer is newer than the snapshot, and so are its counts; unless only own
        // positions lie between the two, which change no count.
        if (answer.lastReadSeq < serverPointer || answer.unreadCount < serverUnread) return UnreadChange.NONE
        val named = answer.lastReadSeq
        val change = this.answer(
            ChannelReadPosition(current.lastReadSeq, answer.unreadCount, answer.mentionCount),
            requestedAt,
        )
        serverPointer = named
        return change
    }

    /** The channel is no longer listed; its known positions stay for when it returns. */
    fun unlist() {
        state = null
    }

    private fun answer(server: ChannelReadPosition, requestedAt: Long?): UnreadChange {
        serverPointer = server.lastReadSeq
        serverUnread = server.unreadCount
        prune(server.lastReadSeq)
        val late = foreign.filter { requestedAt == null || it.value.at > requestedAt }.keys
        val possible = minOf(server.unreadCount + late.size, ceiling(server.lastReadSeq))
        val complete = possible <= server.unreadCount
        for (seq in foreign.keys) {
            if (complete || seq !in late) foreign[seq]?.counted = true
        }
        if (complete) {
            state = server
            return UnreadChange.EXACT
        }
        for (seq in late) foreign[seq]?.counted = false
        state = ChannelReadPosition(
            lastReadSeq = server.lastReadSeq,
            unreadCount = possible,
            mentionCount = minOf(server.mentionCount + mentions.count { it in late }, possible),
        )
        return if (positionsAreComplete) UnreadChange.EXACT else UnreadChange.UNCERTAIN
    }

    private fun prune(seq: Long) {
        foreign.keys.removeAll { it <= seq }
        own.removeAll { it <= seq }
        mentions.removeAll { it <= seq }
    }

    companion object {
        const val RACE_WINDOW_MS = 10_000L

        fun empty(): UnreadLedger = UnreadLedger(null)

        /** Resumes from the row persisted by an earlier process or written before this ledger existed. */
        fun seeded(state: ChannelReadPosition): UnreadLedger = UnreadLedger(state)
    }
}
