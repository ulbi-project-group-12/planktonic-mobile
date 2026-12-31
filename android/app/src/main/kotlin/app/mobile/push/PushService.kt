package app.mobile.push

import app.mobile.auth.TokenStore
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.workspace.WorkspaceRepository
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject

/** FCM's entry point (UL-520): new tokens go to the server, pushes received in front are shown. */
@AndroidEntryPoint
class PushService : FirebaseMessagingService() {
    @Inject
    lateinit var registrar: PushRegistrar

    @Inject
    lateinit var tokens: TokenStore

    @Inject
    lateinit var conversations: ConversationRepository

    @Inject
    lateinit var access: ChannelAccess

    @Inject
    lateinit var closedChannels: ClosedChannels

    @Inject
    lateinit var workspaces: WorkspaceRepository

    override fun onNewToken(token: String) {
        registrar.onNewToken(token)
    }

    override fun onMessageReceived(message: RemoteMessage) {
        // Signed out (a sign-out the server did not hear of yet): another account's message is not shown.
        val session = tokens.session.value ?: return
        val target = PushExtras.target(message.data::get)
        val channelId = target?.channelId
        // Only its members get one. At most a question that is out is asked again: a late push keeps no lost channel.
        channelId?.let(access::notePush)
        // Nothing of it shows until it is read again (UL-1055).
        // Nor of a refused workspace, whose channel may be new here (UL-1100). A push is no read. Looked up also when none is refused: one may be
        // by the time this is shown. Its row may be gone, so its id is asked for too. One that is unknown both ways is no refused one: it may have been
        // joined just now. A database that fails must not cost the notification, but for that of a workspace that is refused by its id.
        val slug = target
            ?.let { runCatching { runBlocking { withTimeoutOrNull(BADGE_QUERY_TIMEOUT_MS) { workspaces.slugOf(it.workspaceId) } } }.getOrNull() }
        fun isClosed() = channelId != null && channelId in closedChannels || slug != null && closedChannels.isRefusedWorkspace(slug) ||
            target != null && closedChannels.isRefusedWorkspaceId(target.workspaceId)
        if (isClosed()) return
        val notification = message.notification ?: return
        // Some launchers aggregate Notification.number over the active notifications. Ours are
        // one per conversation, so this one carries that conversation's count, never a total twice.
        val unread = channelId?.let { id ->
            // The number is an extra: a slow or failing database must not cost the notification.
            runCatching { runBlocking { withTimeoutOrNull(BADGE_QUERY_TIMEOUT_MS) { conversations.unreadCount(id) } } }.getOrNull()
        }
        // The account may have changed or the channel closed while the database answered.
        if (isClosed() || tokens.session.value?.signIn != session.signIn) return
        MessageNotifications.show(this, notification.title, notification.body, message.data, unread)
        // Or right after that check: its notifications may have been removed before this one was shown. Only
        // this one goes, the others may be the next account's.
        if (isClosed() || tokens.session.value?.signIn != session.signIn) MessageNotifications.cancel(this, message.data)
    }

    private companion object {
        const val BADGE_QUERY_TIMEOUT_MS = 1_000L
    }
}
