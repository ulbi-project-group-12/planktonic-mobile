package app.mobile.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

/** What a row of the conversation list is (UL-516). */
enum class ConversationKind {
    /** A project channel, public or private. */
    CHANNEL,

    /** A direct message with one person. */
    DIRECT,

    /** A group conversation with several people. */
    GROUP,
}

/** How far one channel is read. [unreadCount] is the server's seq distance, never a row count. */
data class ChannelUnread(
    val lastReadSeq: Long,
    val unreadCount: Int,
    val mentionCount: Int,
)

/**
 * A conversation of one workspace, as the list shows it: project channels in the server's order,
 * then direct messages and groups. [position] keeps that order. The read state is stored beside it,
 * so counters survive a restart and live events can merge with a list answer read before them.
 */
@Entity(tableName = "conversations", primaryKeys = ["workspaceSlug", "id"])
data class ConversationEntity(
    val workspaceSlug: String,
    val id: String,
    val kind: ConversationKind,
    /** The channel's name, the person's name, or the group's participants. */
    val name: String,
    val isPrivate: Boolean,
    /** False when the person of a direct message was deactivated. */
    val active: Boolean,
    val projectKey: String?,
    val projectName: String?,
    val position: Int,
    val lastReadSeq: Long?,
    val unreadCount: Int?,
    val mentionCount: Int?,
) {
    val unread: ChannelUnread?
        get() {
            val read = lastReadSeq ?: return null
            val count = unreadCount ?: return null
            return ChannelUnread(read, count, mentionCount ?: 0)
        }
}

@Dao
abstract class ConversationDao {
    @Query("SELECT * FROM conversations WHERE workspaceSlug = :slug ORDER BY position")
    abstract fun observe(slug: String): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :channelId LIMIT 1")
    abstract fun observeChannel(channelId: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE workspaceSlug = :slug")
    abstract suspend fun workspaceRows(slug: String): List<ConversationEntity>

    @Query("SELECT * FROM conversations WHERE id = :channelId")
    abstract suspend fun channelRows(channelId: String): List<ConversationEntity>

    @Query("SELECT unreadCount FROM conversations WHERE id = :channelId LIMIT 1")
    abstract suspend fun unreadCount(channelId: String): Int?

    @Query("SELECT DISTINCT id FROM conversations WHERE lastReadSeq IS NOT NULL AND unreadCount IS NOT NULL")
    abstract suspend fun countedChannels(): List<String>

    @Query("DELETE FROM conversations WHERE workspaceSlug = :slug")
    abstract suspend fun clearWorkspace(slug: String)

    /** Conversations of workspaces the user no longer belongs to. */
    @Query("DELETE FROM conversations WHERE workspaceSlug NOT IN (SELECT slug FROM workspaces)")
    abstract suspend fun pruneLeftWorkspaces()

    @Query("DELETE FROM conversations")
    abstract suspend fun clear()

    @Query("DELETE FROM conversations WHERE id IN (:ids)")
    abstract suspend fun deleteIds(ids: List<String>)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    abstract suspend fun insert(conversations: List<ConversationEntity>)

    /**
     * The server's list replaces the workspace's whole: a channel the user left disappears. Its
     * counts were read before live events may have moved them, so each row keeps the further
     * pointer and the longer unread tail of the two snapshots in the same transaction.
     */
    @Transaction
    open suspend fun replaceWorkspace(slug: String, conversations: List<ConversationEntity>) {
        val current = workspaceRows(slug).associateBy { it.id }
        val rows = conversations.map { loaded ->
            val state = mergedUnread(loaded.unread, current[loaded.id]?.unread)
            loaded.copy(lastReadSeq = state?.lastReadSeq, unreadCount = state?.unreadCount, mentionCount = state?.mentionCount)
        }
        clearWorkspace(slug)
        insert(rows)
        pruneLeftWorkspaces()
    }

    /**
     * The channel was read up to [lastReadSeq]: this device's mark, or `read:updated` from another
     * one. Monotonic; a server count is a floor because a message can arrive after it was counted.
     */
    @Transaction
    open suspend fun applyRead(channelId: String, lastReadSeq: Long, serverUnread: Int? = null, serverMentions: Int? = null) {
        updateRows(channelId) { row ->
            val state = row.unread ?: return@updateRows null
            if (lastReadSeq <= state.lastReadSeq) return@updateRows null
            val moved = countAtMostInt(state.unreadCount - (lastReadSeq - state.lastReadSeq))
            val unread = maxOf(serverUnread ?: 0, moved)
            val mentions = minOf(serverMentions ?: state.mentionCount, unread)
            row.copy(lastReadSeq = lastReadSeq, unreadCount = unread, mentionCount = mentions)
        }
    }

    /** Someone else's message raises the counter; one's own moves the read pointer (UL-779). */
    @Transaction
    open suspend fun applyMessage(channelId: String, seq: Long, own: Boolean) {
        if (own) {
            applyRead(channelId, seq)
            return
        }
        updateRows(channelId) { row ->
            val state = row.unread ?: return@updateRows null
            if (seq <= state.lastReadSeq) return@updateRows null
            val unread = maxOf(state.unreadCount, countAtMostInt(seq - state.lastReadSeq))
            if (unread == state.unreadCount) null else row.copy(unreadCount = unread)
        }
    }

    /** `mention:new` raises only the mention counter; the paired message owns the unread one. */
    @Transaction
    open suspend fun applyMention(channelId: String, seq: Long) {
        updateRows(channelId) { row ->
            val state = row.unread ?: return@updateRows null
            if (seq <= state.lastReadSeq) null else row.copy(mentionCount = countAtMostInt(state.mentionCount + 1L))
        }
    }

    private suspend fun updateRows(channelId: String, change: (ConversationEntity) -> ConversationEntity?) {
        val rows = channelRows(channelId).mapNotNull { row -> change(row) }
        if (rows.isNotEmpty()) insert(rows)
    }

    companion object {
        /** The merge of a list answer with the live state that may have moved while it was read. */
        fun mergedUnread(loaded: ChannelUnread?, current: ChannelUnread?): ChannelUnread? {
            val server = loaded ?: return current
            val live = current ?: return server
            if (live.lastReadSeq == server.lastReadSeq) {
                return ChannelUnread(server.lastReadSeq, maxOf(server.unreadCount, live.unreadCount), server.mentionCount)
            }
            val end = maxOf(
                server.lastReadSeq + server.unreadCount,
                live.lastReadSeq + live.unreadCount,
            )
            return if (live.lastReadSeq > server.lastReadSeq) {
                // This device read further: the local mention count is the one of that pointer.
                ChannelUnread(live.lastReadSeq, countAtMostInt(end - live.lastReadSeq), live.mentionCount)
            } else {
                ChannelUnread(server.lastReadSeq, countAtMostInt(end - server.lastReadSeq), server.mentionCount)
            }
        }

        private fun countAtMostInt(count: Long): Int = count.coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }
}
