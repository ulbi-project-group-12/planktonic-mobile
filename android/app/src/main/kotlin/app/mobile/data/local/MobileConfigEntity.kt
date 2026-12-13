package app.mobile.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

/** The last `GET /api/config/mobile` answer for one platform (only `android` is stored). */
@Entity(tableName = "mobile_config")
data class MobileConfigEntity(
    @PrimaryKey val platform: String,
    val minVersion: String,
    val storeUrl: String?,
    /** When the server said it, epoch milliseconds. */
    val updatedAt: Long,
)
