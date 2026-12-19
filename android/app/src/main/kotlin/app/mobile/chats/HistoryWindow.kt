package app.mobile.chats

import app.mobile.data.local.MessageEntity

/** The first and last server seq of Room's gapless newest run. */
data class SeqRange(val first: Long, val last: Long) {
    operator fun contains(seq: Long): Boolean = seq in first..last
}

/**
 * A page in the middle of a channel's history. It is contiguous inside itself, but does not touch
 * Room's newest run, so it lives only in memory. Live rows are never appended across the gap below
 * it: [noteArrival] counts their seqs until the reader pages down and the runs join.
 */
data class HistoryWindow(
    val targetSeq: Long,
    val messages: List<MessageEntity>,
    val hasMoreBefore: Boolean,
    val hasMoreAfter: Boolean,
    val newBelowCount: Int = 0,
    val highestArrivalSeq: Long? = null,
) {
    val firstSeq: Long? get() = messages.firstOrNull()?.seq
    val endSeq: Long? get() = messages.lastOrNull()?.seq

    /** Union by message id and by (author, clientMsgId), oldest first; newer versions win. */
    fun merged(incoming: List<MessageEntity>): HistoryWindow {
        if (incoming.isEmpty()) return this
        val byId = mutableMapOf<String, MessageEntity>()
        val idByClientKey = mutableMapOf<Pair<String, String>, String>()

        fun add(message: MessageEntity) {
            val mapKey = message.id ?: "local:${message.authorId}:${message.clientMsgId}"
            val clientKey = message.authorId to message.clientMsgId
            val keyedId = idByClientKey[clientKey]
            val known = byId[mapKey] ?: keyedId?.let(byId::get)
            if (known != null && MessageRepository.isStaleCopy(known, message)) return
            if (keyedId != null && keyedId != mapKey) byId.remove(keyedId)
            byId[mapKey] = message
            idByClientKey[clientKey] = mapKey
        }

        messages.forEach(::add)
        incoming.forEach(::add)
        return copy(messages = byId.values.sortedBy { it.seq ?: 0 })
    }

    /** A live edit or deletion, applied only to a message the window already shows. */
    fun replaceChanged(message: MessageEntity): HistoryWindow {
        if (!shows(message)) return this
        return merged(listOf(message))
    }

    /** An optimistic copy of the user's own edit or deletion of a shown message. */
    fun replaceLocal(message: MessageEntity): HistoryWindow = replaceChanged(message)

    /** The copy from before a refused optimistic change, unless a newer live one arrived meanwhile. */
    fun rolledBack(before: MessageEntity): HistoryWindow {
        val shown = shownMessage(before) ?: return this
        if (shown.version > before.version) return this
        return copy(messages = messages.map { if (sameMessage(it, before)) before else it })
    }

    /** A live seq below the window. Repeats and out-of-order events do not count twice. */
    fun noteArrival(seq: Long): HistoryWindow {
        val countedThrough = highestArrivalSeq ?: endSeq ?: (targetSeq - 1)
        if (seq <= countedThrough) return this
        val added = newBelowCount.toLong() + (seq - countedThrough)
        return copy(
            newBelowCount = added.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            highestArrivalSeq = seq,
        )
    }

    /** Whether this contiguous window touches or overlaps Room's contiguous newest run. */
    fun touches(run: SeqRange?): Boolean {
        val first = firstSeq ?: return false
        val last = endSeq ?: return false
        return run != null && first <= run.last + 1 && last + 1 >= run.first
    }

    /** The row above which the frozen first-unread divider stands (the iOS rule). */
    fun dividerKey(boundary: Long): String? {
        var olderLoaded = false
        for (message in messages) {
            val seq = message.seq ?: continue
            if (seq == boundary) return keyOf(message)
            if (seq > boundary) return if (olderLoaded || !hasMoreBefore) keyOf(message) else null
            olderLoaded = true
        }
        return null
    }

    private fun shows(message: MessageEntity): Boolean = shownMessage(message) != null

    private fun shownMessage(message: MessageEntity): MessageEntity? = messages.firstOrNull { sameMessage(it, message) }

    private fun sameMessage(left: MessageEntity, right: MessageEntity): Boolean =
        (right.id != null && left.id == right.id) ||
            (left.authorId == right.authorId && left.clientMsgId == right.clientMsgId)

    companion object {
        fun keyOf(message: MessageEntity): String = "${message.authorId}:${message.clientMsgId}"
    }
}
