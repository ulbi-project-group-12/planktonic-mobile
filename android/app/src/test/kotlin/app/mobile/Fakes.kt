package app.mobile

import app.mobile.api.apis.MobileConfigApi
import app.mobile.api.models.MobileConfigResponse
import app.mobile.data.MobileConfigRepository
import app.mobile.data.local.MobileConfigDao
import app.mobile.data.local.MobileConfigEntity
import app.mobile.version.MobileConfig
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map

/** Room's DAO as a map: the same observe/upsert contract, no database. */
class FakeMobileConfigDao : MobileConfigDao {
    val rows = MutableStateFlow<Map<String, MobileConfigEntity>>(emptyMap())

    override fun observe(platform: String): Flow<MobileConfigEntity?> = rows.map { it[platform] }

    override suspend fun upsert(entity: MobileConfigEntity) {
        rows.value = rows.value + (entity.platform to entity)
    }
}

class FakeMobileConfigApi(var answer: () -> MobileConfigResponse) : MobileConfigApi {
    var calls = 0

    override suspend fun configMobile(): MobileConfigResponse {
        calls += 1
        return answer()
    }
}

class FakeMobileConfigRepository(initial: MobileConfig? = null) : MobileConfigRepository {
    val stored = MutableStateFlow(initial)
    var onRefresh: () -> MobileConfig? = { stored.value }
    var refreshes = 0

    override val config: Flow<MobileConfig?> = stored

    override suspend fun refresh() {
        refreshes += 1
        stored.value = onRefresh()
    }

    override suspend fun recordUpdateRequired(config: MobileConfig) {
        stored.value = config
    }
}
