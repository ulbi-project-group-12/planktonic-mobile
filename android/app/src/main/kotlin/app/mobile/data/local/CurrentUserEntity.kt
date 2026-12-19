package app.mobile.data.local

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

/** The signed-in user (`GET /api/auth/me`): one row at most, cleared on sign-out. */
@Entity(tableName = "current_user")
data class CurrentUserEntity(
    @PrimaryKey val id: String,
    val email: String,
    val name: String,
    val emailVerified: Boolean,
    /** `en`, `ru` or null (follow the device). */
    val locale: String?,
    val timeZone: String,
)

@Dao
interface CurrentUserDao {
    @Query("SELECT * FROM current_user LIMIT 1")
    fun observe(): Flow<CurrentUserEntity?>

    @Upsert
    suspend fun upsert(user: CurrentUserEntity)

    @Query("DELETE FROM current_user")
    suspend fun clear()

    /** In one transaction: the screens never see a moment without a user, which would close the editor. */
    @Transaction
    suspend fun replace(user: CurrentUserEntity) {
        clear()
        upsert(user)
    }
}
