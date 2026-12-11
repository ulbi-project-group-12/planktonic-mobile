package app.mobile

import app.mobile.version.AppVersion
import app.mobile.version.MobileConfig
import app.mobile.version.UpdateRequirement
import app.mobile.version.updateRequirement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AppVersionTest {
    @Test
    fun parsesTheContractShapeOnly() {
        assertEquals(AppVersion(1, 10, 0), AppVersion.parse("1.10.0"))
        assertEquals(AppVersion(0, 0, 0), AppVersion.parse("0.0.0"))
        // APP_VERSION_PATTERN: exactly three parts, no leading zeros, no suffixes, at most 9 digits.
        for (text in listOf("", "1", "1.2", "1.2.3.4", "01.2.3", "1.2.3-beta", " 1.2.3", "v1.2.3", "1234567890.0.0")) {
            assertNull(text, AppVersion.parse(text))
        }
    }

    @Test
    fun comparesNumericallyPartByPart() {
        assertTrue(AppVersion.parse("1.10.0")!! > AppVersion.parse("1.9.9")!!)
        assertTrue(AppVersion.parse("2.0.0")!! > AppVersion.parse("1.99.99")!!)
        assertTrue(AppVersion.parse("1.2.3")!! < AppVersion.parse("1.2.4")!!)
        assertEquals(0, AppVersion.parse("1.2.3")!!.compareTo(AppVersion(1, 2, 3)))
        assertEquals("1.2.3", AppVersion(1, 2, 3).toString())
    }

    @Test
    fun theBuildVersionIsSendable() {
        // X-App-Version is the versionName: the api answers 400 when it is not x.y.z.
        assertNotNull(AppVersion.parse(BuildConfig.VERSION_NAME))
    }

    @Test
    fun anOlderAppMustUpdate() {
        val requirement = updateRequirement(AppVersion(1, 2, 0), MobileConfig("1.10.0", "https://store/app"))
        assertEquals(UpdateRequirement(AppVersion(1, 10, 0), "https://store/app"), requirement)
    }

    @Test
    fun theMinimumItselfAndNewerPass() {
        assertNull(updateRequirement(AppVersion(1, 10, 0), MobileConfig("1.10.0", null)))
        assertNull(updateRequirement(AppVersion(2, 0, 0), MobileConfig("1.10.0", null)))
    }

    @Test
    fun noConfigOrAnUnreadableMinimumNeverBlocks() {
        assertNull(updateRequirement(AppVersion(0, 1, 0), null))
        assertNull(updateRequirement(AppVersion(0, 1, 0), MobileConfig("latest", null)))
    }
}
