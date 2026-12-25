package app.mobile

import android.Manifest
import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import androidx.core.os.bundleOf
import app.mobile.auth.StoredSession
import app.mobile.auth.TokenStore
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.push.MessageNotifications
import app.mobile.push.PushService
import com.google.firebase.messaging.RemoteMessage
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Android has no badge API: a launcher that numbers badges may read active notifications. */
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

    /** A running question about the channel is asked again then (UL-889). One that came after the sign-out is nobody's. */
    @Test
    fun aPushOfAMessageIsASignOfMembershipWhileSignedIn() {
        val channel = CHANNEL.toString()
        val access = ChannelAccess()
        fun received(tokens: TokenStore, type: String) {
            val service = Robolectric.buildService(PushService::class.java).get()
            service.tokens = tokens
            service.access = access
            service.onMessageReceived(RemoteMessage(bundleOf("type" to type, "workspaceId" to idOf("team").toString(), "channelId" to channel)))
        }

        received(MemoryTokenStore(), "message")
        received(signedInStore(), "something else")
        assertEquals(0, access.pushes(channel))

        received(signedInStore(), "message")
        assertEquals(1, access.pushes(channel))
        assertEquals("not for a leave", 0, access.count(channel))
    }

    /** The account changes between the last check and the notification: only that one goes (UL-876). */
    @Test
    fun aLateMessageOfTheLastAccountTakesNoOtherNotificationAlong() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessageNotifications.createChannel(context)
        val shown = context.getSystemService(NotificationManager::class.java)
        MessageNotifications.show(context, "Bob's", "for the next account", emptyMap())
        shown.notify("next", 0, shown.activeNotifications.single().notification)
        shown.cancel(0)
        val sessions = ArrayDeque(listOf(1, 1, 2))
        val service = Robolectric.buildService(PushService::class.java).get()
        service.tokens = object : TokenStore by MemoryTokenStore() {
            override val session get() = MutableStateFlow(StoredSession(Tokens("a", "r"), sessions.removeFirst()))
        }

        service.onMessageReceived(RemoteMessage(bundleOf("gcm.n.e" to "1", "gcm.notification.title" to "Ada", "gcm.notification.body" to "late")))

        assertEquals(0, sessions.size)
        assertEquals(listOf("next"), shown.activeNotifications.map { it.tag })
    }
}
