package app.mobile.data.local

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Embedded
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.RoomWarnings
import androidx.room.Transaction
import androidx.room.Upsert
import app.mobile.auth.SignOutNote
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
    /**
     * Of an unsent message: the newest seq stored here when it was written, or before it was first sent. The server
     * can have it only past that. [NEVER_SENT] when nothing was known and no request has gone out; null when one
     * may have, and nothing is known.
     */
    val writtenAfterSeq: Long? = null,
    /**
     * Of an unsent message: when the server ended the session it was written in, epoch milliseconds. Null
     * again once the server is known not to have it (`settleKept` in MessageRepository).
     */
    val keptAt: Long? = null,
    /**
     * Of an unsent message: the sign-in it was written in, or given back to (`StoredSession.signInId`). When
     * the person signs out of that one, it goes. Null in a row from before version 8.
     */
    val signInId: String? = null,
    /** Serialized [Reaction]s; null while they, or which of them are the reader's, are not known. `version` says nothing of them, see `ReactionLedger`. */
    val reactionsJson: String? = null,
    /** The thread as the api sent it (UL-600), see `thread`; the one with more replies is the newer one, whatever the `version`. */
    val threadJson: String? = null,
    @ColumnInfo(defaultValue = "0") val threadReplyCount: Int = 0,
    /** The forwarded message, see `previewBody`, and the tasks made from this one as the api sends them, see `tasks` and `TaskPlaques` (UL-643). */
    val forwardedJson: String? = null,
    val tasksJson: String? = null,
) {
    companion object {
        const val NEVER_SENT = -1L
    }
}

/**
 * An unsent message whose session the server ended (UL-876). It waits here for its author, apart from
 * `messages`: no feed, send queue, sign-out or removed channel of another account reaches it.
 */
@Entity(tableName = "kept_messages", primaryKeys = ["authorId", "clientMsgId"])
@SuppressWarnings(RoomWarnings.INDEX_FROM_EMBEDDED_ENTITY_IS_DROPPED, RoomWarnings.PRIMARY_KEY_FROM_EMBEDDED_IS_DROPPED)
data class KeptMessageEntity(@Embedded val message: MessageEntity)

/** Whether older messages exist on the server before the oldest one stored. */
@Entity(tableName = "channel_history")
data class ChannelHistoryEntity(@PrimaryKey val channelId: String, val hasMoreBefore: Boolean)

/** A workspace member, for the author names of a feed. */
@Entity(tableName = "members", primaryKeys = ["workspaceSlug", "userId"])
data class MemberEntity(val workspaceSlug: String, val userId: String, val name: String)

@Dao
abstract class MessageDao {
    /**
     * Oldest first by seq; messages still without one (being sent) last, in the order written. Not for a screen as it
     * is: an unsent one is only for its author, see `readable` in MessageRepository.
     */
    @Query("SELECT * FROM messages WHERE channelId = :channelId ORDER BY seq IS NULL, seq, createdAt")
    abstract fun observe(channelId: String): Flow<List<MessageEntity>>

    @Query("SELECT MIN(seq) FROM messages WHERE channelId = :channelId")
    abstract suspend fun minSeq(channelId: String): Long?

    @Query("SELECT MAX(seq) FROM messages WHERE channelId = :channelId")
    abstract suspend fun maxSeq(channelId: String): Long?

    /**
     * To be sent in the sign-in [signInId] of [userId]; a row from before version 8 is of this one. That only saves
     * work for the others: whether a message leaves is up to `mayLeave` in MessageRepository.
     */
    @Query(
        "SELECT * FROM messages WHERE channelId = :channelId AND status = 'PENDING' AND authorId = :userId" +
            " AND (signInId IS NULL OR signInId = :signInId) ORDER BY createdAt",
    )
    abstract suspend fun pending(channelId: String, userId: String, signInId: String): List<MessageEntity>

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

    /** Only the chips: whatever else the row has may be newer than what they came with. */
    @Query("UPDATE messages SET reactionsJson = :json WHERE channelId = :channelId AND id = :messageId")
    abstract suspend fun setReactions(channelId: String, messageId: String, json: String?)

    /** Those with chips or a thread. */
    @Query(
        "SELECT id FROM messages WHERE channelId = :channelId AND id IS NOT NULL" +
            " AND (reactionsJson IS NOT NULL OR threadReplyCount > 0)",
    )
    abstract suspend fun idsWithExtras(channelId: String): List<String>

    /** The server refused their channel: neither shows again before each message is read. */
    @Query("UPDATE messages SET reactionsJson = NULL, threadJson = NULL, threadReplyCount = 0 WHERE id IN (:messageIds)")
    abstract suspend fun clearExtras(messageIds: List<String>)

    /** Only the tasks: they change no `version`. */
    @Query("UPDATE messages SET tasksJson = :json WHERE channelId = :channelId AND id = :messageId")
    abstract suspend fun setTasks(channelId: String, messageId: String, json: String?)

    /** Of all channels. */
    @Query("SELECT * FROM messages WHERE tasksJson IS NOT NULL")
    abstract suspend fun withTasks(): List<MessageEntity>

    @Query("SELECT * FROM messages WHERE id IN (:ids)")
    abstract suspend fun findByIds(ids: List<String>): List<MessageEntity>

    @Query("SELECT workspaceSlug FROM conversations WHERE id = :channelId LIMIT 1")
    abstract suspend fun workspaceOf(channelId: String): String?

    @Query("SELECT id FROM workspaces WHERE slug = :slug")
    abstract suspend fun workspaceIdOf(slug: String): String?

    @Query("SELECT id FROM conversations WHERE workspaceSlug = :slug")
    abstract suspend fun channelsOf(slug: String): List<String>

    @Query("SELECT * FROM messages WHERE id = :id")
    abstract fun observeById(id: String): Flow<MessageEntity?>

    /** Only the thread, and never fewer replies than the row has. */
    @Query("UPDATE messages SET threadJson = :json, threadReplyCount = :count WHERE id = :messageId AND threadReplyCount <= :count")
    abstract suspend fun mergeThread(messageId: String, json: String?, count: Int)

    /** The server refused this thread. */
    @Query("UPDATE messages SET threadJson = NULL, threadReplyCount = 0 WHERE id = :messageId")
    abstract suspend fun clearThread(messageId: String)

    /** Before its first request: from then on the server may have it. */
    @Query(
        "UPDATE messages SET writtenAfterSeq = :seq" +
            " WHERE authorId = :authorId AND clientMsgId = :clientMsgId AND writtenAfterSeq = ${MessageEntity.NEVER_SENT}",
    )
    abstract suspend fun noteFirstSend(authorId: String, clientMsgId: String, seq: Long?)

    @Query("UPDATE messages SET status = 'FAILED' WHERE channelId = :channelId AND status = 'PENDING'")
    abstract suspend fun failPending(channelId: String)

    @Query("SELECT * FROM channel_history WHERE channelId = :channelId")
    abstract fun observeHistory(channelId: String): Flow<ChannelHistoryEntity?>

    /** Present once the channel's feed was loaded here: only such feeds take live events. */
    @Query("SELECT * FROM channel_history WHERE channelId = :channelId")
    abstract suspend fun history(channelId: String): ChannelHistoryEntity?

    @Query("SELECT channelId FROM channel_history")
    abstract suspend fun loadedChannels(): List<String>

    /** Those of [storedChannels] that no stored list has: nothing here tells of which workspace they are. */
    @Query("SELECT channelId FROM messages WHERE channelId NOT IN (SELECT id FROM conversations) UNION SELECT channelId FROM channel_history WHERE channelId NOT IN (SELECT id FROM conversations)")
    abstract suspend fun storedUnlisted(): List<String>

    @Query("SELECT DISTINCT id FROM conversations WHERE id IN (:channelIds)")
    abstract suspend fun listedOf(channelIds: Collection<String>): List<String>

    /** Every channel with a message or a loaded feed here; `kept_messages` are nobody's channel. */
    @Query("SELECT channelId FROM messages UNION SELECT channelId FROM channel_history")
    abstract suspend fun storedChannels(): List<String>

    /** Unsent messages that [putAsideOthers] would take: it has failed so far. */
    @Query("SELECT DISTINCT channelId FROM messages WHERE status != 'SENT' AND signInId IS NOT NULL AND signInId != :signIn")
    abstract suspend fun channelsWithUnsentOfOthers(signIn: String): List<String>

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

    /**
     * A channel the user of [signIn] lost access to: nothing of it stays on the device. That says nothing about another
     * sign-in, whose unsent messages may still be here when [putAsideOthers] failed: they are put aside now, or
     * nothing is deleted (UL-889). Of this one's unsent messages and drafts only those in [only] (`clientMsgId`, the draft's id) go, null: all.
     * [author] is its user, null while not known: the drafts that an earlier sign-in of theirs left go too, since Room may
     * have failed to read them so far, and they would be back after the loss (UL-612). Its unsent messages wait on (UL-876).
     * [lost] is what the user is told of it, in the same step: a process that ends leaves the one or the other (UL-1103).
     */
    @Transaction
    open suspend fun deleteChannel(channelId: String, signIn: String?, author: String?, now: Long, only: Set<String>? = null, lost: List<LostTextEntity> = emptyList()) {
        val (others, own) = unsent().filter { it.channelId == channelId }.partition { it.signInId != null && it.signInId != signIn }
        upsertKept(others.map { KeptMessageEntity(it.copy(status = MessageStatus.FAILED, keptAt = now)) })
        clearChannelMessages(channelId)
        if (only != null) upsert(own.filterNot { it.clientMsgId in only })
        clearChannelHistory(channelId)
        if (signIn != null) deleteDrafts(draftIds(channelId.lowercase(), signIn, author).filter { only == null || it in only })
        putLost(lost)
    }

    @Query("DELETE FROM conversations WHERE id = :channelId")
    abstract suspend fun clearConversationRow(channelId: String)

    /** [deleteChannel] and its row in the lists, all or nothing: a leave that fails keeps the unsent messages (UL-938). */
    @Transaction
    open suspend fun deleteChannelAndRow(channelId: String, signIn: String?, author: String?, now: Long, only: Set<String>? = null, lost: List<LostTextEntity> = emptyList()) {
        deleteChannel(channelId, signIn, author, now, only, lost)
        clearConversationRow(channelId)
    }

    @Upsert
    abstract suspend fun upsertHistory(history: ChannelHistoryEntity)

    @Query("SELECT * FROM members WHERE workspaceSlug = :slug")
    abstract fun observeMembers(slug: String): Flow<List<MemberEntity>>

    @Query("SELECT * FROM members WHERE userId IN (:userIds)")
    abstract suspend fun membersOf(userIds: List<String>): List<MemberEntity>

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

    @Query("SELECT * FROM messages WHERE status != 'SENT'")
    abstract suspend fun unsent(): List<MessageEntity>

    @Query("SELECT * FROM kept_messages")
    abstract suspend fun allKept(): List<KeptMessageEntity>

    /** The author signed in again: from now on they belong to that sign-in. */
    @Query("UPDATE kept_messages SET signInId = :signIn WHERE authorId = :authorId")
    abstract suspend fun claimKept(authorId: String, signIn: String)

    /** Rows from before version 8 belong to the session of the first start after it. */
    @Query("UPDATE messages SET signInId = :signIn WHERE status != 'SENT' AND signInId IS NULL")
    abstract suspend fun claimUnsent(signIn: String)

    @Query("DELETE FROM messages WHERE status != 'SENT' AND signInId != :signIn")
    abstract suspend fun deleteUnsentOfOthers(signIn: String)

    @Query("DELETE FROM messages WHERE authorId = :authorId AND clientMsgId = :clientMsgId AND status != 'SENT'")
    abstract suspend fun deleteUnsent(authorId: String, clientMsgId: String)

    /** Unsent messages of an ended session that the server may have after all. */
    @Query("SELECT * FROM messages WHERE channelId = :channelId AND status != 'SENT' AND keptAt IS NOT NULL")
    abstract suspend fun unsettled(channelId: String): List<MessageEntity>

    /** The server does not have it up to [seq], and with [keptAt] null not at all. */
    @Query(
        "UPDATE messages SET writtenAfterSeq = :seq, keptAt = :keptAt" +
            " WHERE authorId = :authorId AND clientMsgId = :clientMsgId AND status != 'SENT' AND keptAt IS NOT NULL",
    )
    abstract suspend fun noteSettled(authorId: String, clientMsgId: String, seq: Long?, keptAt: Long?)

    @Upsert
    abstract suspend fun upsertKept(messages: List<KeptMessageEntity>)

    @Query("SELECT * FROM kept_messages WHERE authorId = :authorId")
    abstract suspend fun kept(authorId: String): List<KeptMessageEntity>

    /** How many there were: 1 or 0. */
    @Query("DELETE FROM kept_messages WHERE authorId = :authorId AND clientMsgId = :clientMsgId")
    abstract suspend fun deleteKept(authorId: String, clientMsgId: String): Int

    @Query("DELETE FROM kept_messages WHERE authorId = :authorId")
    abstract suspend fun deleteKeptOf(authorId: String)

    @Query("DELETE FROM kept_messages WHERE keptAt <= :time")
    abstract suspend fun deleteKeptUntil(time: Long)

    /** A copy that is there already stays: it may be the server's. */
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    abstract suspend fun insertMissing(messages: List<MessageEntity>)

    /** Nothing that a sign-out covers stays, wherever it is. */
    @Transaction
    open suspend fun eraseSignedOut(notes: Set<SignOutNote>) {
        if (notes.isEmpty()) return
        fun covered(row: MessageEntity) = notes.any { it.covers(row.authorId, row.signInId) }
        unsent().filter(::covered).forEach { deleteUnsent(it.authorId, it.clientMsgId) }
        allKept().map { it.message }.filter(::covered).forEach { deleteKept(it.authorId, it.clientMsgId) }
        draftOwners().filter { owner -> notes.any { it.covers(owner.authorId, owner.signInId) } }.forEach { deleteDraftsOf(it.authorId, it.signInId) }
        lostOwners().filter { owner -> notes.any { it.covers(owner.authorId, owner.signInId) } }.forEach { deleteLostOf(it.authorId, it.signInId) }
    }

    /**
     * [signIn] is the stored session's, but the unsent messages may be of a later one that never reached the disk:
     * those wait for their author as the ones of an ended session do.
     */
    @Transaction
    open suspend fun putAsideOthers(signIn: String, now: Long) {
        claimUnsent(signIn)
        val others = unsent().filter { it.signInId != signIn }
        upsertKept(others.map { KeptMessageEntity(it.copy(status = MessageStatus.FAILED, keptAt = now)) })
        deleteUnsentOfOthers(signIn)
        keepDrafts(now, except = signIn)
    }

    /**
     * The session is over: the unsent messages are put aside as not sent, but for those that a sign-out covers, and
     * everything else goes, in one step. Rows without a sign-in are of [signIn].
     */
    @Transaction
    open suspend fun keepUnsent(now: Long, notes: Set<SignOutNote>, signIn: String? = null) {
        eraseSignedOut(notes)
        if (signIn != null) {
            claimUnsent(signIn)
            eraseSignedOut(notes)
        }
        upsertKept(unsent().map { KeptMessageEntity(it.copy(status = MessageStatus.FAILED, keptAt = now)) })
        keepDrafts(now, except = null)
        clear()
    }

    /** The author is signed in again. Returns what came back: nothing if they are signing out of [signIn]. */
    @Transaction
    open suspend fun restoreKept(authorId: String, signIn: String, notes: Set<SignOutNote>): List<MessageEntity> {
        eraseSignedOut(notes)
        claimKept(authorId, signIn)
        eraseSignedOut(notes)
        val kept = kept(authorId).map { it.message }
        insertMissing(kept)
        deleteKeptOf(authorId)
        return kept
    }

    // Drafts (UL-612).

    @Query("SELECT * FROM drafts WHERE authorId = :authorId")
    abstract suspend fun drafts(authorId: String): List<DraftEntity>

    /** Of [channelId] in the sign-in [signIn] and in the earlier ones of its user [author]: those of another person are none of its business. */
    @Query("SELECT id FROM drafts WHERE channelId = :channelId AND (signInId = :signIn OR authorId = :author)")
    abstract suspend fun draftIds(channelId: String, signIn: String, author: String?): List<String>

    /** The same rows. */
    @Query("SELECT * FROM drafts WHERE channelId = :channelId AND (signInId = :signIn OR authorId = :author)")
    abstract suspend fun draftsIn(channelId: String, signIn: String, author: String?): List<DraftEntity>

    /** The channels with a draft or an unconfirmed reply of [author], in lower case. */
    @Query("SELECT DISTINCT channelId FROM drafts WHERE authorId = :author")
    abstract suspend fun draftChannels(author: String): List<String>

    /** The channels with a reply of [author] that goes out by itself, see [DraftEntity.isWaiting]. */
    @Query("SELECT DISTINCT channelId FROM drafts WHERE authorId = :author AND sentAt IS NOT NULL AND failure IS NULL AND keptAt IS NULL")
    abstract suspend fun waitingReplyChannels(author: String): List<String>

    @Query("SELECT DISTINCT authorId, signInId FROM drafts")
    abstract suspend fun draftOwners(): List<DraftOwner>

    @Upsert
    abstract suspend fun putDraft(draft: DraftEntity)

    /** In place of what the field had on the disk; [draft] may also be that, now sent as a reply. */
    @Transaction
    open suspend fun upsertDraft(draft: DraftEntity) {
        deleteDraft(draft.authorId, draft.channelId, draft.slot)
        putDraft(draft)
    }

    @Query("DELETE FROM drafts WHERE id IN (:ids)")
    abstract suspend fun deleteDrafts(ids: List<String>)

    /** What the field has. Its replies stay. */
    @Query("DELETE FROM drafts WHERE authorId = :authorId AND channelId = :channelId AND slot = :slot AND sentAt IS NULL")
    abstract suspend fun deleteDraft(authorId: String, channelId: String, slot: String)

    @Query("DELETE FROM drafts WHERE authorId = :authorId AND signInId = :signInId")
    abstract suspend fun deleteDraftsOf(authorId: String, signInId: String)

    /** Their session is over, but for those of [except]. */
    @Query("UPDATE drafts SET keptAt = :now WHERE keptAt IS NULL AND (:except IS NULL OR signInId != :except)")
    abstract suspend fun keepDrafts(now: Long, except: String?)

    /** A reply of an ended session does not go by itself any more, as a kept message does not. */
    @Query(
        "UPDATE drafts SET signInId = :signIn, keptAt = NULL, failure = CASE WHEN sentAt IS NOT NULL AND failure IS NULL" +
            " AND (keptAt IS NOT NULL OR signInId != :signIn) THEN 'STOPPED' ELSE failure END WHERE authorId = :authorId",
    )
    abstract suspend fun claimDrafts(authorId: String, signIn: String)

    @Query("DELETE FROM drafts WHERE keptAt <= :time")
    abstract suspend fun deleteDraftsKeptUntil(time: Long)

    /** The author is signed in, in [signIn]: their drafts, without those that a sign-out covers or that were kept since [keptUntil] or longer. */
    @Transaction
    open suspend fun restoreDrafts(authorId: String, signIn: String, notes: Set<SignOutNote>, keptUntil: Long): List<DraftEntity> {
        eraseSignedOut(notes)
        deleteDraftsKeptUntil(keptUntil)
        claimDrafts(authorId, signIn)
        return drafts(authorId)
    }

    /** The message in and its draft out, in one step: a process that ends leaves one of the two, never both or none. */
    @Transaction
    open suspend fun upsertSent(message: MessageEntity, draft: SentDraft?) {
        upsert(listOf(message))
        eraseSent(message.authorId, draft)
    }

    /** [upsertSent] of a message that waits for its author. */
    @Transaction
    open suspend fun upsertKeptSent(message: KeptMessageEntity, draft: SentDraft?) {
        upsertKept(listOf(message))
        eraseSent(message.message.authorId, draft)
    }

    // Lost texts (UL-1103).

    @Upsert
    abstract suspend fun putLost(texts: List<LostTextEntity>)

    /** The oldest first. */
    @Query("SELECT * FROM lost_texts WHERE authorId = :authorId ORDER BY lostAt")
    abstract suspend fun lost(authorId: String): List<LostTextEntity>

    @Query("DELETE FROM lost_texts WHERE authorId = :authorId AND `key` = :key")
    abstract suspend fun deleteLost(authorId: String, key: String)

    @Query("SELECT DISTINCT authorId, signInId FROM lost_texts")
    abstract suspend fun lostOwners(): List<DraftOwner>

    @Query("DELETE FROM lost_texts WHERE authorId = :authorId AND signInId = :signInId")
    abstract suspend fun deleteLostOf(authorId: String, signInId: String)

    @Query("DELETE FROM lost_texts WHERE lostAt <= :time")
    abstract suspend fun deleteLostUntil(time: Long)

    @Query("UPDATE lost_texts SET signInId = :signIn WHERE authorId = :authorId")
    abstract suspend fun claimLost(authorId: String, signIn: String)

    /** [texts] in, with the drafts that they were out, and those that [gone] names, by author and key, out. */
    @Transaction
    open suspend fun storeLost(texts: List<LostTextEntity>, gone: List<Pair<String, String>>) {
        gone.forEach { (authorId, key) -> deleteLost(authorId, key) }
        putLost(texts)
        deleteDrafts(texts.map { it.key })
    }

    /** As [restoreDrafts]: the person is signed in, in [signIn], and gets what they lost since [lostUntil]. */
    @Transaction
    open suspend fun restoreLost(authorId: String, signIn: String, notes: Set<SignOutNote>, lostUntil: Long): List<LostTextEntity> {
        eraseSignedOut(notes)
        deleteLostUntil(lostUntil)
        claimLost(authorId, signIn)
        return lost(authorId)
    }

    private suspend fun eraseSent(authorId: String, draft: SentDraft?) {
        if (draft == null) return
        if (draft.ids == null) deleteDraft(authorId, draft.channelId, draft.slot) else deleteDrafts(draft.ids.toList())
    }
}
