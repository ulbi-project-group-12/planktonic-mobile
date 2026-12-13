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

/**
 * A conversation of one workspace, as the list shows it: project channels in the server's order,
 * then direct messages and groups. [position] keeps that order. [unreadCount] stays null until the
 * server reports unread counts (it has no read markers yet).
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
    val unreadCount: Int?,
)

@Dao
abstract class ConversationDao {
    @Query("SELECT * FROM conversations WHERE workspaceSlug = :slug ORDER BY position")
    abstract fun observe(slug: String): Flow<List<ConversationEntity>>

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
}
