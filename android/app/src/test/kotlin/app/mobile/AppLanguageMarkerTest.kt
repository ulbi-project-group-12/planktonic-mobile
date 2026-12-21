package app.mobile

import android.app.Application
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.mobile.profile.AndroidAppLanguage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The stored marker of the last language sync, also one written before it knew about the choice (UL-790). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class AppLanguageMarkerTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    @Test
    fun aMarkerOfAnOlderVersionIsReadAsUnknownAndReplaced() {
        context.getSharedPreferences("profile_language", Context.MODE_PRIVATE).edit().putString("synced", "ru").commit()
        val language = AndroidAppLanguage(context)
        assertEquals("ru", language.lastSynced())
        assertNull(language.lastSyncedExplicit())

        for (explicit in listOf(false, true)) {
            language.markSynced("en", explicit)
            assertEquals("en", AndroidAppLanguage(context).lastSynced())
            assertEquals(explicit, AndroidAppLanguage(context).lastSyncedExplicit())
        }
    }
}
