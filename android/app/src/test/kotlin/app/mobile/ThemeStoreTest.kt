package app.mobile

import app.mobile.settings.Appearance
import app.mobile.settings.StoredThemeStore
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The theme choice (UL-713): stored on the device, read back before the first frame. */
class ThemeStoreTest {
    @Test
    fun nothingStoredMeansSystem() = runTest {
        var storage: String? = null
        val store = StoredThemeStore(read = { storage }, write = { storage = it })

        assertEquals(Appearance.SYSTEM, store.appearance.first())
    }

    @Test
    fun aChoiceIsWrittenAndSurvivesARestart() = runTest {
        var storage: String? = null
        val store = StoredThemeStore(read = { storage }, write = { storage = it })

        store.set(Appearance.DARK)
        assertEquals(Appearance.DARK, store.appearance.first())
        assertEquals("dark", storage)

        // A new process constructs the store again: the first read already has the choice.
        val restarted = StoredThemeStore(read = { storage }, write = { storage = it })
        assertEquals(Appearance.DARK, restarted.appearance.first())

        restarted.set(Appearance.LIGHT)
        assertEquals("light", storage)
        assertEquals(Appearance.LIGHT, restarted.appearance.first())
    }

    @Test
    fun anUnknownStoredValueFallsBackToSystem() = runTest {
        val store = StoredThemeStore(read = { "blue" }, write = {})
        assertEquals(Appearance.SYSTEM, store.appearance.first())
    }

    @Test
    fun theEffectiveThemeFollowsTheChoice() {
        assertFalse(Appearance.LIGHT.dark(systemDark = true))
        assertTrue(Appearance.DARK.dark(systemDark = false))
        assertTrue(Appearance.SYSTEM.dark(systemDark = true))
        assertFalse(Appearance.SYSTEM.dark(systemDark = false))
    }
}
