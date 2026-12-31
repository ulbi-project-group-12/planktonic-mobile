package app.mobile

import app.mobile.chats.ChannelAsk
import app.mobile.chats.ConversationRepository
import app.mobile.auth.SessionApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import app.mobile.push.ClosedChannelNotifications
import app.mobile.chats.ReactionLedger
import app.mobile.chats.ClosedChannels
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
            service.closedChannels = ClosedChannels()
            service.onMessageReceived(RemoteMessage(bundleOf("type" to type, "workspaceId" to idOf("team").toString(), "channelId" to channel)))
        }

        received(MemoryTokenStore(), "message")
        received(signedInStore(), "something else")
        assertEquals(0, access.pushes(channel))

        received(signedInStore(), "message")
        assertEquals(1, access.pushes(channel))
        assertEquals("not for a leave", 0, access.count(channel))
    }

    /** Its channel may be one that nobody here has heard of (UL-1100). */
    @Test
    fun aPushOfARefusedWorkspaceIsNotShown() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessageNotifications.createChannel(context)
        val closed = ClosedChannels()
        ReactionLedger(closing = closed).refuseWorkspace("team", emptyList())
        val rows = FakeWorkspaceDao()
        rows.rows.value = listOf("team", "other").map { app.mobile.data.local.WorkspaceEntity(it, idOf(it).toString(), it, 0) }
        val service = Robolectric.buildService(PushService::class.java).get()
        service.tokens = signedInStore()
        service.access = ChannelAccess()
        service.closedChannels = closed
        service.workspaces = app.mobile.workspace.WorkspaceRepository(
            rows, MemoryCurrentWorkspaceStore("other"), app.mobile.workspace.PendingInvite(), SessionApi(FakeWorkspaceApi()), SessionApi(FakeInviteApi()), signedInStore().signIns,
        )
        fun push(slug: String) = service.onMessageReceived(
            RemoteMessage(bundleOf("type" to "message", "workspaceId" to idOf(slug).toString(), "channelId" to idOf("$slug new").toString(), "gcm.n.e" to "1", "gcm.notification.title" to "Ada", "gcm.notification.body" to "hi")),
        )
        listOf("team", "other").forEach(::push)
        assertEquals(listOf(idOf("other new").toString()), context.getSystemService(NotificationManager::class.java).activeNotifications.map { it.tag })
    }

    /** Refused while the number on the notification is read: neither its title nor its text shows, not even for a moment. */
    @Test
    fun aPushWhoseWorkspaceIsRefusedMeanwhileIsNotShown() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessageNotifications.createChannel(context)
        val closed = ClosedChannels()
        val ledger = ReactionLedger(closing = closed)
        val rows = FakeWorkspaceDao()
        rows.rows.value = listOf("team", "other").map { app.mobile.data.local.WorkspaceEntity(it, idOf(it).toString(), it, 0) }
        val conversationDao = FakeConversationDao().apply { beforeUnreadCount = { ledger.refuseWorkspace("team", emptyList()) } }
        val signIns = signedInStore().signIns
        val service = Robolectric.buildService(PushService::class.java).get()
        service.tokens = signedInStore()
        service.access = ChannelAccess()
        service.closedChannels = closed
        service.workspaces = app.mobile.workspace.WorkspaceRepository(
            rows, MemoryCurrentWorkspaceStore("other"), app.mobile.workspace.PendingInvite(), SessionApi(FakeWorkspaceApi()), SessionApi(FakeInviteApi()), signIns,
        )
        service.conversations = app.mobile.chats.ConversationRepository(
            conversationDao, SessionApi(FakeChannelsApi()), SessionApi(FakeWorkspaceApi()), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), signIns,
        )
        for (slug in listOf("team", "other")) service.onMessageReceived(
            RemoteMessage(bundleOf("type" to "message", "workspaceId" to idOf(slug).toString(), "channelId" to idOf("$slug new").toString(), "gcm.n.e" to "1", "gcm.notification.title" to "Ada", "gcm.notification.body" to "hi")),
        )
        assertEquals(setOf("team"), closed.workspaces.value.keys)
        assertEquals(listOf(idOf("other new").toString()), context.getSystemService(NotificationManager::class.java).activeNotifications.map { it.tag })
    }

    @Test
    fun aPushWhoseWorkspaceIsRefusedMeanwhileIsNotShownWithoutItsRowEither() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessageNotifications.createChannel(context)
        val closed = ClosedChannels()
        val ledger = ReactionLedger(closing = closed)
        val rows = FakeWorkspaceDao()
        rows.rows.value = listOf("other").map { app.mobile.data.local.WorkspaceEntity(it, idOf(it).toString(), it, 0) }
        val conversationDao = FakeConversationDao().apply { beforeUnreadCount = { ledger.refuseWorkspace("team", emptyList(), "${idOf("team")}") } }
        val signIns = signedInStore().signIns
        val service = Robolectric.buildService(PushService::class.java).get()
        service.tokens = signedInStore()
        service.access = ChannelAccess()
        service.closedChannels = closed
        service.workspaces = app.mobile.workspace.WorkspaceRepository(
            rows, MemoryCurrentWorkspaceStore("other"), app.mobile.workspace.PendingInvite(), SessionApi(FakeWorkspaceApi()), SessionApi(FakeInviteApi()), signIns,
        )
        service.conversations = app.mobile.chats.ConversationRepository(
            conversationDao, SessionApi(FakeChannelsApi()), SessionApi(FakeWorkspaceApi()), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), signIns,
        )
        for (slug in listOf("team", "other")) service.onMessageReceived(
            RemoteMessage(bundleOf("type" to "message", "workspaceId" to idOf(slug).toString(), "channelId" to idOf("$slug new").toString(), "gcm.n.e" to "1", "gcm.notification.title" to "Ada", "gcm.notification.body" to "hi")),
        )
        assertEquals(setOf("team"), closed.workspaces.value.keys)
        assertEquals(listOf(idOf("other new").toString()), context.getSystemService(NotificationManager::class.java).activeNotifications.map { it.tag })
    }

    /** They name it and quote it (UL-1055). */
    @Test
    fun nothingOfAClosedChannelStaysOrComes() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        MessageNotifications.createChannel(context)
        val shown = context.getSystemService(NotificationManager::class.java)
        val tags = { shown.activeNotifications.map { it.tag }.toSet() }
        fun data(channel: String) = mapOf("type" to "message", "workspaceId" to idOf("team").toString(), "channelId" to channel)
        val channel = CHANNEL.toString()
        val other = idOf("channel:other").toString()
        listOf(channel, other).forEach { MessageNotifications.show(context, "Ada", "hello", data(it)) }
        assertEquals(setOf(channel, other), tags())
        val closed = ClosedChannels()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        ClosedChannelNotifications(
            context, closed,
            app.mobile.chats.MessageRepository(FakeMessageDao(), SessionApi(FakeMessagesApi()), SessionApi(FakeWorkspaceApi()), FakeCurrentUserDao(), FakeSendScheduler(), app.mobile.data.Clock { 0L }, signedInStore().signIns),
            scope,
        ).start()
        val ledger = ReactionLedger(closing = closed)
        ledger.refuse(channel, ChannelAsk.Page)
        assertEquals(setOf(other), tags())

        val service = Robolectric.buildService(PushService::class.java).get()
        val reads = mutableListOf<() -> Unit>()
        var asked = 0
        service.tokens = object : TokenStore by MemoryTokenStore() {
            override val session: MutableStateFlow<StoredSession?>
                get() {
                    asked += 1
                    reads.removeFirstOrNull()?.invoke()
                    return MutableStateFlow(StoredSession(Tokens("a", "r"), 1))
                }
        }
        service.access = ChannelAccess()
        service.closedChannels = closed
        fun push(to: String) = service.onMessageReceived(
            RemoteMessage(bundleOf(*(data(to) + mapOf("gcm.n.e" to "1", "gcm.notification.title" to "Ada", "gcm.notification.body" to "late")).toList().toTypedArray())),
        )
        push(channel)
        assertEquals(setOf(other), tags())
        assertEquals("not even for a moment", 1, asked)
        // Refused right before it is shown.
        val third = idOf("channel:third").toString()
        reads += listOf({}, { ledger.refuse(third, ChannelAsk.Page) })
        push(third)
        assertEquals(setOf(other), tags())
        assertEquals("still a sign of membership", 1, service.access.pushes(channel))
        // Closed while its badge is looked up.
        val fourth = idOf("channel:fourth").toString()
        service.conversations = ConversationRepository(
            FakeConversationDao().apply { beforeUnreadCount = { ledger.refuse(fourth, ChannelAsk.Page) } }, SessionApi(FakeChannelsApi()), SessionApi(FakeWorkspaceApi()), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), signedInStore().signIns,
        )
        asked = 0
        push(fourth)
        assertEquals("not even for a moment", 1, asked)
        assertEquals(setOf(other), tags())
        scope.cancel()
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
