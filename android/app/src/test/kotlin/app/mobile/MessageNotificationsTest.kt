package app.mobile

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import app.mobile.push.MessageNotifications
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Android has no badge API: launchers that badge read the number of the app's notifications. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], application = Application::class)
class MessageNotificationsTest {
    @Test
    fun aMessageNotificationCarriesItsConversationsUnreadCount() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessageNotifications.createChannel(context)

        MessageNotifications.show(context, "Ada", "hello", emptyMap(), unreadCount = 7)

        val notifications = shadowOf(context.getSystemService(NotificationManager::class.java)).allNotifications
        assertEquals(7, notifications.single().number)
    }
}
