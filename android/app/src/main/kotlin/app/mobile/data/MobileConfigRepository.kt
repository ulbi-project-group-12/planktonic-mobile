package app.mobile.data

import android.os.SystemClock
import app.mobile.api.apis.MobileConfigApi
import app.mobile.data.local.MobileConfigDao
import app.mobile.data.local.MobileConfigEntity
import app.mobile.version.MobileConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

/** The server's minimum version for this app (UL-493), kept in Room so the check works offline. */
interface MobileConfigRepository {
    /** The last known config, null until the server has answered once. */
    val config: Flow<MobileConfig?>

    /** Fetches `GET /api/config/mobile` and stores it; throws when the request fails. */
    suspend fun refresh()

    /** Stores the minimum a 426 answer carried, from any request. */
    suspend fun recordUpdateRequired(config: MobileConfig)
}

@Singleton
class OfflineFirstMobileConfigRepository @Inject constructor(
    private val dao: MobileConfigDao,
    private val api: MobileConfigApi,
    private val clock: Clock,
) : MobileConfigRepository {
    override val config: Flow<MobileConfig?> =
        dao.observe(PLATFORM).map { it?.let { row -> MobileConfig(row.minVersion, row.storeUrl) } }
            .distinctUntilChanged()

    override suspend fun refresh() {
        val android = api.configMobile().android
        store(MobileConfig(android.minVersion, android.storeUrl?.toString()))
    }

    override suspend fun recordUpdateRequired(config: MobileConfig) = store(config)

    private suspend fun store(config: MobileConfig) {
        dao.upsert(MobileConfigEntity(PLATFORM, config.minVersion, config.storeUrl, clock.now()))
    }

    private companion object {
        const val PLATFORM = "android"
    }
}

/** Wall-clock milliseconds; a seam for tests. */
fun interface Clock {
    fun now(): Long

    /** Monotonic milliseconds for short-lived freshness windows; wall-clock changes must not move them. */
    fun elapsedRealtime(): Long = SystemClock.elapsedRealtime()
}
