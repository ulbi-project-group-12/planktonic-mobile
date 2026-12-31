package app.mobile.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** A workspace the user belongs to (`GET /api/workspaces`), in the server's order. */
@Entity(tableName = "workspaces")
data class WorkspaceEntity(
    @PrimaryKey val slug: String,
    val id: String,
    val name: String,
    val position: Int,
)

@Dao
abstract class WorkspaceDao {
    @Query("SELECT * FROM workspaces ORDER BY position")
    abstract fun observeAll(): Flow<List<WorkspaceEntity>>

    @Query("SELECT * FROM workspaces")
    abstract suspend fun ids(): List<WorkspaceEntity>

    @Query("DELETE FROM workspaces")
    abstract suspend fun clear()

    @Upsert
    abstract suspend fun upsert(workspaces: List<WorkspaceEntity>)

    /** The server's list replaces the stored one whole: a workspace the user left disappears. */
    @Transaction
    open suspend fun replaceAll(workspaces: List<WorkspaceEntity>) {
        clear()
        upsert(workspaces)
    }

    @Query("SELECT slug FROM workspaces WHERE id = :id")
    abstract suspend fun slugOf(id: String): String?

    @Query("SELECT id FROM workspaces WHERE slug = :slug")
    abstract suspend fun idOf(slug: String): String?

    @Query("SELECT COALESCE(MAX(position), -1) + 1 FROM workspaces")
    abstract suspend fun nextPosition(): Int
}
