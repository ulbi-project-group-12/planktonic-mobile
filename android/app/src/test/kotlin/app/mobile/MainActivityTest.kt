package app.mobile

import android.app.Application
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import dagger.hilt.android.internal.managers.ApplicationComponentManager
import dagger.hilt.android.internal.modules.ApplicationContextModule
import dagger.hilt.internal.GeneratedComponentManagerHolder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The app's own dependencies, without what [MobileApplication] starts (realtime, push, sync). */
class IdleApplication : Application(), GeneratedComponentManagerHolder {
    private val components = ApplicationComponentManager {
        DaggerMobileApplication_HiltComponents_SingletonC.builder().applicationContextModule(ApplicationContextModule(this)).build()
    }

    override fun componentManager() = components

    override fun generatedComponent(): Any = components.generatedComponent()
}

/** The real activity takes the links it is opened with (UL-813); it is never shown, so no screen starts. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = IdleApplication::class)
class MainActivityTest {
    // The debug build's api host (DEV_API_URL).
    private fun link() = Intent(Intent.ACTION_VIEW, Uri.parse("https://${Uri.parse(BuildConfig.DEV_API_URL).host}/reset-password#$LINK_TOKEN"))

    private val MainActivity.token get() = appLinks.resetLink.value?.token

    @Test
    fun aNewActivityTakesTheLinkItIsStartedWith() {
        val activity = Robolectric.buildActivity(MainActivity::class.java, link()).create().get()
        assertEquals(LINK_TOKEN, activity.token)
        assertNull("cleared from the intent it keeps", activity.intent.data)
    }

    @Test
    fun aRecreatedActivityLeavesTheLinkHandledBefore() {
        val activity = Robolectric.buildActivity(MainActivity::class.java, link()).create(Bundle()).get()
        assertNull(activity.token)
    }

    @Test
    fun aRunningActivityTakesANewLink() {
        val running = Robolectric.buildActivity(MainActivity::class.java).create()
        assertNull(running.get().token)
        val intent = link()
        running.newIntent(intent)
        assertEquals(LINK_TOKEN, running.get().token)
        assertNull("cleared from the intent it keeps", intent.data)
    }
}
