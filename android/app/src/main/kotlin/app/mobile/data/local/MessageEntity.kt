package app.mobile.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** Where a message stands (UL-517). Only the server's answer makes it [SENT]. */
enum class MessageStatus {
    SENT,

    /** Written locally, waiting in the send queue. */
    PENDING,

    /** The server refused it, or the queue gave up: the user can send it again, same clientMsgId. */
    FAILED,
}

/**
 * A message of a channel. The key is the server's idempotency key, `(authorId, clientMsgId)`: the
 * server's copy of a message sent from here replaces the local one in place. [seq] is null until
 * the server has it.
 */
@Entity(
    tableName = "messages",
    primaryKeys = ["authorId", "clientMsgId"],
    indices = [Index("channelId", "seq")],
)
data class MessageEntity(
    val authorId: String,
    val clientMsgId: String,
    val channelId: String,
    val id: String?,
    val seq: Long?,
    val body: String,
    /** Epoch milliseconds. */
    val createdAt: Long,
    val editedAt: Long?,
    val deleted: Boolean,
    val deletedByModerator: Boolean,
    val version: Int,
    val status: MessageStatus,
    /** Serialized [MessageAttachment] metadata; never a signed link. */
    val attachmentsJson: String? = null,
)

/** Whether older messages exist on the server before the oldest one stored. */
@Entity(tableName = "channel_history")
data class ChannelHistoryEntity(@PrimaryKey val channelId: String, val hasMoreBefore: Boolean)

/** A workspace member, for the author names of a feed. */
@Entity(tableName = "members", primaryKeys = ["workspaceSlug", "userId"])
data class MemberEntity(val workspaceSlug: String, val userId: String, val name: String)

@Dao
abstract class MessageDao {
    /** Oldest first by seq; messages still without one (being sent) last, in the order written. */
    @Query("SELECT * FROM messages WHERE channelId = :channelId ORDER BY seq IS NULL, seq, createdAt")
    abstract fun observe(channelId: String): Flow<List<MessageEntity>>

    @Query("SELECT MIN(seq) FROM messages WHERE channelId = :channelId")
    abstract suspend fun minSeq(channelId: String): Long?

    @Query("SELECT MAX(seq) FROM messages WHERE channelId = :channelId")
    abstract suspend fun maxSeq(channelId: String): Long?

    @Query("SELECT * FROM messages WHERE channelId = :channelId AND status = 'PENDING' ORDER BY createdAt")
    abstract suspend fun pending(channelId: String): List<MessageEntity>

    /** The confirmed rows of a channel; the repair of missed `file:ready` events scans them. */
    @Query("SELECT * FROM messages WHERE channelId = :channelId AND status = 'SENT'")
    abstract suspend fun sent(channelId: String): List<MessageEntity>

    @Query("SELECT DISTINCT channelId FROM messages WHERE authorId = :authorId AND status = 'PENDING'")
    abstract suspend fun pendingChannels(authorId: String): List<String>

    @Query("SELECT * FROM messages WHERE authorId = :authorId AND clientMsgId = :clientMsgId")
    abstract suspend fun find(authorId: String, clientMsgId: String): MessageEntity?

    @Upsert
    abstract suspend fun upsert(messages: List<MessageEntity>)

    @Query("DELETE FROM messages WHERE authorId = :authorId AND clientMsgId = :clientMsgId")
    abstract suspend fun delete(authorId: String, clientMsgId: String)

    @Query("UPDATE messages SET status = :status WHERE authorId = :authorId AND clientMsgId = :clientMsgId")
    abstract suspend fun setStatus(authorId: String, clientMsgId: String, status: MessageStatus)

    @Query("UPDATE messages SET status = 'FAILED' WHERE channelId = :channelId AND status = 'PENDING'")
    abstract suspend fun failPending(channelId: String)

    @Query("SELECT * FROM channel_history WHERE channelId = :channelId")
    abstract fun observeHistory(channelId: String): Flow<ChannelHistoryEntity?>

    /** Present once the channel's feed was loaded here: only such feeds take live events. */
    @Query("SELECT * FROM channel_history WHERE channelId = :channelId")
    abstract suspend fun history(channelId: String): ChannelHistoryEntity?

    @Query("SELECT channelId FROM channel_history")
    abstract suspend fun loadedChannels(): List<String>

    /** The server seqs stored for a channel, ascending. */
    @Query("SELECT seq FROM messages WHERE channelId = :channelId AND seq IS NOT NULL ORDER BY seq")
    abstract suspend fun seqs(channelId: String): List<Long>

    @Query("SELECT * FROM messages WHERE id = :id")
    abstract suspend fun findById(id: String): MessageEntity?

    /** The server's messages up to [top] go: a reset forgets a gap it will not fill. */
    @Query("DELETE FROM messages WHERE channelId = :channelId AND status = 'SENT' AND seq <= :top")
    abstract suspend fun clearSentUpTo(channelId: String, top: Long)

    /** A newest page that does not reach the stored run replaces it: no gap in the feed. */
    @Transaction
    open suspend fun replaceSentUpTo(top: Long, messages: List<MessageEntity>, history: ChannelHistoryEntity) {
        clearSentUpTo(history.channelId, top)
        upsert(messages)
        upsertHistory(history)
    }

    /** Rows without their history would be a channel that takes no live events and never catches up. */
    @Transaction
    open suspend fun upsertWithHistory(messages: List<MessageEntity>, history: ChannelHistoryEntity) {
        upsert(messages)
        upsertHistory(history)
    }

    @Query("DELETE FROM messages WHERE channelId = :channelId")
    abstract suspend fun clearChannelMessages(channelId: String)

    @Query("DELETE FROM channel_history WHERE channelId = :channelId")
    abstract suspend fun clearChannelHistory(channelId: String)

    /** A channel the user lost access to: nothing of it stays on the device. */
    @Transaction
    open suspend fun deleteChannel(channelId: String) {
        clearChannelMessages(channelId)
        clearChannelHistory(channelId)
    }

    @Upsert
    abstract suspend fun upsertHistory(history: ChannelHistoryEntity)

    @Query("SELECT * FROM members WHERE workspaceSlug = :slug")
    abstract fun observeMembers(slug: String): Flow<List<MemberEntity>>

    @Query("DELETE FROM members WHERE workspaceSlug = :slug")
    abstract suspend fun clearMembers(slug: String)

    @Upsert
    abstract suspend fun upsertMembers(members: List<MemberEntity>)

    @Transaction
    open suspend fun replaceMembers(slug: String, members: List<MemberEntity>) {
        clearMembers(slug)
        upsertMembers(members)
    }

    @Query("DELETE FROM messages")
    abstract suspend fun clearMessages()

    @Query("DELETE FROM channel_history")
    abstract suspend fun clearHistory()

    @Query("DELETE FROM members")
    abstract suspend fun clearAllMembers()

    @Transaction
    open suspend fun clear() {
        clearMessages()
        clearHistory()
        clearAllMembers()
    }
}
