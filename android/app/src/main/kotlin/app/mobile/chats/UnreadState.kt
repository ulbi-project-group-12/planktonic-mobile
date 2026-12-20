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

enum class UnreadChange {
    NONE,
    EXACT,

    /** The count may be too high, or miss messages nobody told about; only a fresh list answer can tell. */
    UNCERTAIN,
}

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

    /**
     * The last pointer the server named in this process. The local one may be ahead of it, over own
     * positions only. A stored state is this device's own count, which may be too high: it never
     * makes a server answer look old.
     */
    private var serverPointer = 0L

    /** The count it named there. At one pointer it only grows, so a smaller one is an older snapshot. */
    private var serverUnread = 0

    /** That many positions exist, whatever this device has counted since; 0 until an answer. */
    val confirmedThrough: Long get() = serverPointer + serverUnread

    /** The last answer of this process named mentions; until one does, a mention is never taken as counted. */
    private var mentionsCounted = false

    private val foreign = mutableMapOf<Long, Arrival>()
    private val own = mutableSetOf<Long>()
    /** Mentions above the pointer, each with the event clock when it was heard. */
    private val mentions = mutableMapOf<Long, Long>()

    /** Deleted messages: their positions stay unread, their mentions are gone for good. */
    private val deleted = mutableSetOf<Long>()

    /** The newest message from somebody else that came live and is above the pointer. */
    val newestForeign: Long? get() = foreign.keys.maxOrNull()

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

    /** `message:new` from somebody else, or the message behind `mention:new`. At most one per position. */
    fun message(seq: Long, mentionsReader: Boolean = false, at: Long): UnreadChange {
        val current = state
        if (current != null && seq <= current.lastReadSeq) return UnreadChange.NONE
        val known = foreign[seq]
        val arrival = known ?: Arrival(at).also { foreign[seq] = it }
        val firstMention = mentionsReader && seq !in deleted && mentions.putIfAbsent(seq, at) == null
        if (current == null || (known != null && !firstMention)) return UnreadChange.NONE

        val added = known == null && current.unreadCount < ceiling(current.lastReadSeq)
        // A server's count with no room for a new position has it already. A count raised here proves nothing.
        val serversOwn = mentionsCounted && foreign.values.all { it.counted || it === arrival }
        if (known == null && !added && serversOwn) arrival.counted = true
        // So is its mention, unless an edit added that since: only a fresh answer can tell.
        val mentionAdded = firstMention && !arrival.counted
        val unread = current.unreadCount + if (added) 1 else 0
        val next = ChannelReadPosition(
            lastReadSeq = current.lastReadSeq,
            unreadCount = unread,
            mentionCount = minOf(current.mentionCount + if (mentionAdded) 1 else 0, unread),
        )
        state = next
        return when {
            firstMention && !added && (arrival.counted || known == null) -> UnreadChange.UNCERTAIN
            next == current -> UnreadChange.NONE
            added && !positionsAreComplete -> UnreadChange.UNCERTAIN
            else -> UnreadChange.EXACT
        }
    }

    /** A message was deleted: a mention event still on its way must not count it again. */
    fun messageDeleted(seq: Long) {
        mentions -= seq
        if (seq > (state?.lastReadSeq ?: 0)) deleted += seq
    }

    /** The reader's own message: it moves the pointer only when consecutive own positions prove it. */
    fun ownMessage(seq: Long): OwnMessageEffect {
        val current = state
        if (current == null) {
            own += seq
            return OwnMessageEffect.ABSENT
        }
        val pointer = current.lastReadSeq
        // Below the pointer it says nothing: kept, it would pass for knowledge of a later position.
        if (seq <= pointer) return OwnMessageEffect.BLOCKED
        own += seq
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
        if (current == null || pointer < current.lastReadSeq) return UnreadChange.NONE
        if (pointer == current.lastReadSeq) {
            // The same read told twice. Live messages since explain a higher local count; more than
            // that is a count that was too high, and it must not outlive a channel read to its end.
            val since = foreign.values.count { !it.counted }
            val explained = unreadCount == null || current.unreadCount <= unreadCount + since
            return if (explained) UnreadChange.NONE else UnreadChange.UNCERTAIN
        }
        // Without a mention count the old one stands, less what is known to be read, and never below
        // the mentions known above the new pointer.
        val (readMentions, leftMentions) = mentions.keys.partition { it <= pointer }
        val keptMentions = maxOf(leftMentions.size, current.mentionCount - readMentions.size)
        // That is a guess either way: a mention may have been deleted, or added by an edit, unheard.
        val mentionsGuessed = mentionCount == null && current.mentionCount > 0
        if (unreadCount == null) {
            // An older api sends no count: subtract what is known to be read, never a distance.
            serverPointer = pointer
            serverUnread = 0
            mentionsCounted = false
            val read = foreign.keys.count { it <= pointer }
            val known = read + own.count { it <= pointer }
            // A position nobody told about may have been unread: the count stays high until a list settles it.
            val complete = known.toLong() >= pointer - current.lastReadSeq
            val unread = maxOf(0, current.unreadCount - read)
            state = ChannelReadPosition(
                lastReadSeq = pointer,
                unreadCount = unread,
                mentionCount = minOf(mentionCount ?: keptMentions, unread),
            )
            prune(pointer)
            return if (unread == 0 || (complete && !mentionsGuessed)) UnreadChange.EXACT else UnreadChange.UNCERTAIN
        }
        if (mentionCount != null) {
            return answer(ChannelReadPosition(pointer, unreadCount, mentionCount), requestedAt = null)
        }
        val change = answer(ChannelReadPosition(pointer, unreadCount, minOf(keptMentions, unreadCount)), requestedAt = null)
        // The server said nothing about mentions: one whose event is still to come is not counted.
        foreign.values.forEach { it.counted = false }
        mentionsCounted = false
        val counted = state ?: return change
        state = counted.copy(mentionCount = minOf(keptMentions, counted.unreadCount))
        return if (mentionsGuessed && counted.unreadCount > 0) UnreadChange.UNCERTAIN else change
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
        mentionsCounted = true
        prune(server.lastReadSeq)
        val late = foreign.filter { requestedAt == null || it.value.at > requestedAt }.keys
        val possible = minOf(server.unreadCount + late.size, ceiling(server.lastReadSeq))
        val complete = possible <= server.unreadCount
        for (seq in foreign.keys) {
            if (complete || seq !in late) foreign[seq]?.counted = true
        }
        // Mentions heard after the request: an edit may have added them when the list was already read.
        val lateMentions = if (requestedAt == null) emptySet() else mentions.filterValues { it > requestedAt }.keys
        val addedToCounted = lateMentions.count { foreign[it]?.let { known -> known.at <= requestedAt!! } == true }
        if (complete) {
            state = server.copy(mentionCount = minOf(server.mentionCount + addedToCounted, server.unreadCount))
            return if (lateMentions.isEmpty()) UnreadChange.EXACT else UnreadChange.UNCERTAIN
        }
        for (seq in late) foreign[seq]?.counted = false
        state = ChannelReadPosition(
            lastReadSeq = server.lastReadSeq,
            unreadCount = possible,
            mentionCount = minOf(server.mentionCount + mentions.keys.count { it in late } + addedToCounted, possible),
        )
        return if (positionsAreComplete && addedToCounted == 0) UnreadChange.EXACT else UnreadChange.UNCERTAIN
    }

    /** For a change that counts only once it is stored. */
    fun copy(): UnreadLedger {
        val from = this
        return UnreadLedger(state).apply {
            serverPointer = from.serverPointer
            serverUnread = from.serverUnread
            mentionsCounted = from.mentionsCounted
            from.foreign.forEach { (seq, known) -> foreign[seq] = Arrival(known.at, known.counted) }
            own += from.own
            mentions += from.mentions
            deleted += from.deleted
        }
    }

    private fun prune(seq: Long) {
        foreign.keys.removeAll { it <= seq }
        own.removeAll { it <= seq }
        mentions.keys.removeAll { it <= seq }
        deleted.removeAll { it <= seq }
    }

    companion object {
        fun empty(): UnreadLedger = UnreadLedger(null)

        /** Resumes from the row persisted by an earlier process or written before this ledger existed. */
        fun seeded(state: ChannelReadPosition): UnreadLedger = UnreadLedger(state)
    }
}
