package app.mobile.data.local

import androidx.room.Dao
import androidx.room.Query
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface MobileConfigDao {
    @Query("SELECT * FROM mobile_config WHERE platform = :platform")
    fun observe(platform: String): Flow<MobileConfigEntity?>

    @Upsert
    suspend fun upsert(entity: MobileConfigEntity)
}
