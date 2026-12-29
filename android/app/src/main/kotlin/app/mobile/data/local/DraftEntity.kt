package app.mobile.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity

/**
 * What a person has typed and not sent (UL-612): one row for the field of a channel ([slot] empty) and of each thread ([slot]:
 * the root's id), and one for each reply that the server has not confirmed ([sentAt]). Ids in lower case. Its queries are in
 * [MessageDao], since it goes in the transactions of the messages.
 */
@Entity(tableName = "drafts", primaryKeys = ["authorId", "channelId", "slot", "id"])
data class DraftEntity(
    val authorId: String,
    val channelId: String,
    @ColumnInfo(defaultValue = "") val slot: String,
    /**
     * From the first letter in an empty field until it is empty again: no later draft has it. A reply is sent with it as its
     * `clientMsgId`, so what the disk gives back is the same reply to the server, also when [sentAt] could not be written.
     */
    val id: String,
    /** The sign-in it was last written in, or given back to (`StoredSession.signInId`). */
    val signInId: String,
    val text: String,
    /** Whom the names in [text] mean, as in `MentionPick`. */
    val picksJson: String? = null,
    /** When the server ended that session, epoch milliseconds; null while the draft is in use. */
    val keptAt: Long? = null,
    /** Sent as a reply then, epoch milliseconds; [text] is the body. Null: it is in the field. */
    val sentAt: Long? = null,
    /** Of a reply that did not go out. Null: it is on its way, and the next process goes on with it (UL-1046). */
    val failure: ReplyFailure? = null,
) {
    /** A reply that goes out by itself. */
    val isWaiting: Boolean get() = sentAt != null && failure == null && keptAt == null
}

/** Why a reply says "not sent" (UL-1046). */
enum class ReplyFailure {
    /** The sending failed, not the reply: it goes with the next one, or with a retry of any. */
    STOPPED,

    /** The server said no to this one: it goes again only when it is itself retried. */
    REFUSED,

    /** The server will never take it. */
    FINAL,
}

data class DraftOwner(val authorId: String, val signInId: String)

/** The draft [id] that became a message: the rows [ids] go when it is stored, or with null whatever the field has on the disk. */
class SentDraft(val channelId: String, val slot: String, val id: String, val ids: Set<String>?)
