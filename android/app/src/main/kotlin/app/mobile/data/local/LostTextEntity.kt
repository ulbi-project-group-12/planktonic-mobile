package app.mobile.data.local

import androidx.room.Entity

/**
 * A text of the user that went with a channel they lost (UL-1103), until they copy it or close the notice: see `LostTexts`. No name
 * of the channel or of anybody is here. Its queries are in [MessageDao], since it goes in with the deletion of what it was.
 */
@Entity(tableName = "lost_texts", primaryKeys = ["authorId", "key"])
data class LostTextEntity(
    val authorId: String,
    /** The `clientMsgId`, the id of the draft, or the name of an edit: the same loss told twice is one row. */
    val key: String,
    /** The sign-in it was lost in, or given back to (`StoredSession.signInId`). */
    val signInId: String,
    val channelId: String,
    /** Null in the channel itself. */
    val rootId: String?,
    /** As it was typed. */
    val text: String,
    val hasFiles: Boolean,
    val isEdit: Boolean,
    val mayBeSent: Boolean,
    /** Of an edit: what the server would have; null when it is [text]. */
    val savedBody: String?,
    val savedVersion: Int?,
    /** Epoch milliseconds, and the order of the list: no two of a person are equal. */
    val lostAt: Long,
)
