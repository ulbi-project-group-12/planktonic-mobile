package app.mobile.data.local

import androidx.room.ColumnInfo
import androidx.room.Entity

/**
 * What a person has typed and not sent (UL-612): one row for the field of a channel ([slot] empty) and of each thread ([slot]:
 * the root's id). Ids in lower case. Its queries are in [MessageDao], since it goes in the transactions of the messages.
 */
@Entity(tableName = "drafts", primaryKeys = ["authorId", "channelId", "slot"])
data class DraftEntity(
    val authorId: String,
    val channelId: String,
    @ColumnInfo(defaultValue = "") val slot: String,
    /** From the first letter in an empty field until it is empty again: no later draft has it. */
    val id: String,
    /** The sign-in it was last written in, or given back to (`StoredSession.signInId`). */
    val signInId: String,
    val text: String,
    /** Whom the names in [text] mean, as in `MentionPick`. */
    val picksJson: String? = null,
    /** When the server ended that session, epoch milliseconds; null while the draft is in use. */
    val keptAt: Long? = null,
)

data class DraftOwner(val authorId: String, val signInId: String)

/** The draft that became a message: these rows go when it is stored, or with [ids] null whatever the field has on the disk. */
class SentDraft(val channelId: String, val slot: String, val ids: Set<String>?)
