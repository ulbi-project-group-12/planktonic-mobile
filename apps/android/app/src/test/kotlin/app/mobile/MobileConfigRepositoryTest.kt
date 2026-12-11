package app.mobile

import app.mobile.api.models.MobileConfigResponse
import app.mobile.api.models.MobilePlatformConfig
import app.mobile.data.Clock
import app.mobile.data.OfflineFirstMobileConfigRepository
import app.mobile.data.local.MobileConfigEntity
import app.mobile.version.MobileConfig
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.net.URI

class MobileConfigRepositoryTest {
    private val dao = FakeMobileConfigDao()
    private val api = FakeMobileConfigApi {
        MobileConfigResponse(
            android = MobilePlatformConfig(minVersion = "1.4.0", storeUrl = URI("https://play.google.com/store/apps/details?id=x")),
            ios = MobilePlatformConfig(minVersion = "9.9.9", storeUrl = null),
        )
    }
    private val repository = OfflineFirstMobileConfigRepository(dao, api, Clock { 42L })

    @Test
    fun nothingIsKnownBeforeTheFirstAnswer() = runTest {
        assertNull(repository.config.first())
    }

    @Test
    fun refreshWritesTheAndroidEntryIntoRoom() = runTest {
        repository.refresh()

        assertEquals(
            MobileConfigEntity("android", "1.4.0", "https://play.google.com/store/apps/details?id=x", 42L),
            dao.rows.value["android"],
        )
        assertEquals(MobileConfig("1.4.0", "https://play.google.com/store/apps/details?id=x"), repository.config.first())
    }

    @Test
    fun aFailedRefreshKeepsTheLastKnownConfig() = runTest {
        repository.refresh()
        api.answer = { throw IOException("offline") }

        try {
            repository.refresh()
            fail("refresh must surface the failure")
        } catch (_: IOException) {
        }
        assertEquals("1.4.0", repository.config.first()?.minVersion)
    }

    @Test
    fun a426AnswerReplacesTheStoredMinimum() = runTest {
        repository.refresh()
        repository.recordUpdateRequired(MobileConfig("2.0.0", null))

        assertEquals(MobileConfig("2.0.0", null), repository.config.first())
    }
}
