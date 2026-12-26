package app.mobile.data.local

import androidx.room.ColumnInfo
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

/** How far one channel is read. [unreadCount] is the server's foreign-position count, never a seq distance. */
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
    /** An archived project channel (UL-834): kept for its own screen, left out of the list. */
    @ColumnInfo(defaultValue = "0") val archived: Boolean = false,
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

    @Query("SELECT DISTINCT id FROM conversations")
    abstract suspend fun listedChannels(): List<String>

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

    /** The server's list replaces the workspace's whole: a channel the user left disappears. */
    @Transaction
    open suspend fun replaceWorkspace(slug: String, conversations: List<ConversationEntity>) {
        clearWorkspace(slug)
        insert(conversations)
        pruneLeftWorkspaces()
    }

    /** Writes the repository's reconciled unread state to every workspace row of the channel. */
    @Transaction
    open suspend fun writeUnread(channelId: String, state: ChannelUnread) {
        updateRows(channelId) { row ->
            row.copy(lastReadSeq = state.lastReadSeq, unreadCount = state.unreadCount, mentionCount = state.mentionCount)
        }
    }

    private suspend fun updateRows(channelId: String, change: (ConversationEntity) -> ConversationEntity?) {
        val rows = channelRows(channelId).mapNotNull { row -> change(row) }
        if (rows.isNotEmpty()) insert(rows)
    }

}
