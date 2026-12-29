package app.mobile.push

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.mobile.MainActivity
import app.mobile.R
import app.mobile.auth.SignOutHook
import app.mobile.chats.ClosedChannels
import app.mobile.di.ApplicationScope
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/** The notifications of an account go with its session, whoever ended it (UL-876). */
class ShownNotifications @Inject constructor(@param:ApplicationContext private val context: Context) : SignOutHook {
    override suspend fun onSignOut() = MessageNotifications.clear(context)
}

/** What was shown of a channel goes once it is closed to the reader (UL-1055): its name and its text. */
@Singleton
class ClosedChannelNotifications @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val closedChannels: ClosedChannels,
    @param:ApplicationScope private val scope: CoroutineScope,
) {
    fun start() {
        scope.launch {
            var known = emptySet<String>()
            closedChannels.ids.collect { ids ->
                (ids - known).forEach { MessageNotifications.cancel(context, it) }
                known = ids
            }
        }
    }
}

/** The "Messages" notification channel and the notifications shown while the app is in front. */
object MessageNotifications {
    /** Also the manifest's default channel, which FCM uses while the app is in the background. */
    const val CHANNEL = "messages"

    fun createChannel(context: Context) {
        val channel = NotificationChannel(CHANNEL, context.getString(R.string.notification_channel_messages), NotificationManager.IMPORTANCE_HIGH)
        channel.description = context.getString(R.string.notification_channel_messages_description)
        context.getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    /**
     * FCM shows a push itself while the app is in the background; in front, it hands it to the app,
     * which shows it the same way: one notification per conversation (the server's tag), opening it.
     */
    // areNotificationsEnabled() is false without POST_NOTIFICATIONS on Android 13+.
    @SuppressLint("MissingPermission")
    fun show(context: Context, title: String?, body: String?, data: Map<String, String>, unreadCount: Int? = null) {
        val manager = NotificationManagerCompat.from(context)
        if (!manager.areNotificationsEnabled()) return
        val target = PushExtras.target(data::get)
        val intent = Intent(context, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        PushExtras.KEYS.forEach { key -> data[key]?.let { intent.putExtra(key, it) } }
        val open = PendingIntent.getActivity(
            context,
            target?.channelId.hashCode(),
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val notification = NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setAutoCancel(true)
            .setContentIntent(open)
            .apply { if (unreadCount != null) setNumber(unreadCount) }
            .build()
        manager.notify(target?.channelId, NOTIFICATION_ID, notification)
    }

    /** The one [show] showed for this message, or that took its place in the same conversation. */
    fun cancel(context: Context, data: Map<String, String>) =
        cancel(context, PushExtras.target(data::get)?.channelId)

    /** The one of a conversation, whoever showed it. */
    fun cancel(context: Context, channelId: String?) = NotificationManagerCompat.from(context).cancel(channelId, NOTIFICATION_ID)

    /** Every shown one, FCM's own included: they name people and quote messages. */
    fun clear(context: Context) = NotificationManagerCompat.from(context).cancelAll()

    /** FCM's own notifications use id 0 with the same tag: one per conversation, either way. */
    private const val NOTIFICATION_ID = 0
}
