package app.mobile.chats

import app.mobile.data.local.MessageEntity
import app.mobile.data.local.withNewestThread
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * What is known of the threads under messages beside the stored rows (UL-600), in memory. Only a read and
 * `thread:reply:new` bring the summary, in any order, and it never says which is newer: deleted replies count too, so
 * the greater `replyCount` is. This lies over every row, in Room or in a window ([over]), so a summary that came before
 * its message, or that Room failed to take, is not lost.
 *
 * After the server refused a channel ([isHidden], see [ReactionLedger.isHidden]) or the thread itself ([refuse])
 * nothing of it shows until a read that was asked for later has the message.
 *
 * [limit]: how many are remembered. A forgotten one is right in Room if its message is there, else its page has it.
 */
class ThreadSummaries(private val limit: Int = 1_000, private val isHidden: (channelId: String, messageId: String) -> Boolean) {
    private val lock = Any()

    /** By root, the one heard last at the end. */
    private val heard = LinkedHashMap<String, MessageEntity>()

    /** Roots whose thread the server refused: their channel and when. */
    private val refused = mutableMapOf<String, Pair<String, Long>>()

    private val changesState = MutableStateFlow(0L)

    /** Grows with everything that [over] may answer differently from now on. */
    val changes: StateFlow<Long> = changesState.asStateFlow()

    private fun <T> change(block: () -> T): T = synchronized(lock) { block().also { changesState.value += 1 } }

    /** [row] with the greatest summary known. */
    fun over(row: MessageEntity): MessageEntity {
        val id = row.id ?: return row
        // Before the lock: it takes one of its own.
        val hidden = isHidden(row.channelId, id)
        return synchronized(lock) {
            when {
                hidden || id in refused -> if (row.threadReplyCount == 0 && row.threadJson == null) row else row.copy(threadJson = null, threadReplyCount = 0)
                else -> heard[id]?.let(row::withNewestThread) ?: row
            }
        }
    }

    /** [summary] is any copy of the root with its thread. */
    fun note(summary: MessageEntity) = change {
        val id = summary.id ?: return@change
        if (summary.threadReplyCount == 0) return@change
        val greatest = heard.remove(id)?.let(summary::withNewestThread) ?: summary
        heard[id] = greatest
        if (heard.size > limit) heard -= heard.keys.first()
    }

    /** The server has no such message in the channel: it refused its thread. False when that was known. */
    fun refuse(channelId: String, messageId: String, at: Long): Boolean = change {
        heard -= messageId
        refused.put(messageId, channelId to at) == null
    }

    /** A read asked for at [askedAt] has these messages. */
    fun read(messageIds: List<String>, askedAt: Long) {
        synchronized(lock) { if (messageIds.none { id -> refused[id]?.let { it.second < askedAt } == true }) return }
        change { messageIds.forEach { id -> if ((refused[id]?.second ?: askedAt) < askedAt) refused -= id } }
    }

    /** The channels left the device. */
    fun forget(channelIds: Collection<String>) = change {
        fun isOf(channelId: String) = channelIds.any { it.equals(channelId, ignoreCase = true) }
        heard.values.removeAll { isOf(it.channelId) }
        refused.values.removeAll { isOf(it.first) }
    }

    fun clear() = change {
        heard.clear()
        refused.clear()
    }
}
