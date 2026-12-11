package app.mobile.push

import app.mobile.auth.TokenStore
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject

/** FCM's entry point (UL-520): new tokens go to the server, pushes received in front are shown. */
@AndroidEntryPoint
class PushService : FirebaseMessagingService() {
    @Inject
    lateinit var registrar: PushRegistrar

    @Inject
    lateinit var tokens: TokenStore

    override fun onNewToken(token: String) {
        registrar.onNewToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        // Signed out (a sign-out the server did not hear of yet): another account's message is not shown.
        if (tokens.tokens.value == null) return
        val notification = message.notification ?: return
        MessageNotifications.show(this, notification.title, notification.body, message.data)
    }
}
