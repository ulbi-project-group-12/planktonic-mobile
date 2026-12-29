package app.mobile

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.viewModelScope
import app.mobile.api.models.MessagesForwardRequest
import app.mobile.api.models.MessagesList200ResponseMessagesInner
import app.mobile.api.models.MessagesList200ResponseMessagesInnerForwarded
import app.mobile.api.models.ProjectList200ResponseInner
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.chats.Forwards
import app.mobile.chats.MessageRepository
import app.mobile.data.Clock
import app.mobile.data.local.ForwardedOriginal
import app.mobile.data.local.MessageStatus
import app.mobile.push.PendingPushOpen
import app.mobile.tasks.ProjectRepository
import app.mobile.ui.feed.FeedItem
import app.mobile.ui.feed.ForwardViewModel
import app.mobile.ui.feed.SavedTexts
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceRepository
import java.util.UUID
import kotlinx.coroutines.cancel
import retrofit2.HttpException

/** The forward route of the server (`messages.service.ts`): in its order, with one copy for each key. */
class ForwardServer(private val api: FakeMessagesApi) {
    class Sent(val source: UUID, val message: UUID, val target: UUID, val key: UUID, val note: String)

    val sent = mutableListOf<Sent>()

    /** By key. */
    val copies = LinkedHashMap<UUID, MessagesList200ResponseMessagesInner>()

    /** Channels the reader is not in. */
    val unreadable = mutableSetOf<UUID>()
    val archived = mutableSetOf<UUID>()

    /** Channels that take no message from a private one. */
    val closedToPrivate = mutableSetOf<UUID>()

    /** Runs before the server has the request; a returned error is thrown instead of it. */
    var before: suspend (Sent) -> Throwable? = { null }

    /** Runs once the server is done: a returned error is what arrives of a good answer. */
    var after: suspend (Sent) -> Throwable? = { null }

    init {
        api.forward = ::forward
        api.aroundAnswer = { channel, _ -> if (channel in unreadable) noChannel() else null }
    }

    private suspend fun forward(source: UUID, message: UUID, request: MessagesForwardRequest): MessagesList200ResponseMessagesInner {
        val one = Sent(source, message, request.targetChannelId, request.clientMsgId, request.note.orEmpty())
        sent += one
        before(one)?.let { throw it }
        val judged = runCatching { judge(one) }
        after(one)?.let { throw it }
        return judged.getOrThrow()
    }

    private fun judge(one: Sent): MessagesList200ResponseMessagesInner {
        copies[one.key]?.let { known ->
            if (one.target in unreadable) throw noChannel()
            if (known.channelId != one.target) throw httpError(409, """{"code":"message.client_msg_id_reused"}""")
            return known
        }
        if (one.source in unreadable) throw noChannel()
        val original = api.server.firstOrNull { it.id == one.message && it.deletedAt == null } ?: throw httpError(404, """{"code":"message.not_found"}""")
        if (one.target in unreadable) throw noChannel()
        if (one.target in closedToPrivate) throw httpError(403, """{"code":"message.forward_forbidden"}""")
        if (one.target in archived) throw httpError(403, """{"code":"message.send_forbidden"}""")
        val quoted = original.forwarded ?: MessagesList200ResponseMessagesInnerForwarded(body = original.body, channelId = original.channelId, createdAt = original.createdAt, messageId = original.id)
        return serverMessage(100L + copies.size, author = ME, body = one.note.trim(), clientMsgId = one.key).copy(id = idOf("copy:${one.key}"), channelId = one.target, forwarded = quoted)
            .also { copies[one.key] = it }
    }

    companion object {
        fun noChannel(): HttpException = httpError(404, """{"code":"channel.not_found"}""")
    }
}

val DESIGN: UUID = idOf("design")
val SECRET: UUID = idOf("secret")
val ADA_CHAT: UUID = idOf("dm:Ada")

/** What a process has for the "Forward" sheet: workspace "team" with #general ([CHANNEL]), #design, the private "secret" and Ada. */
class ForwardProcess(
    val tokens: MemoryTokenStore = signedInStore(),
    val saved: SavedStateHandle = SavedStateHandle(),
    val currentWorkspace: MemoryCurrentWorkspaceStore = MemoryCurrentWorkspaceStore("team"),
    val savedTexts: SavedTexts = SavedTexts(),
    val conversationDao: FakeConversationDao = FakeConversationDao(),
    val messageDao: FakeMessageDao = FakeMessageDao(conversationDao),
    val messagesApi: FakeMessagesApi = FakeMessagesApi(),
    val server: ForwardServer = ForwardServer(messagesApi),
    val channelsApi: FakeChannelsApi = FakeChannelsApi(),
    val workspaceApi: FakeWorkspaceApi = FakeWorkspaceApi(),
) {
    val workspaces = WorkspaceRepository(FakeWorkspaceDao(), currentWorkspace, PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns)
    val projects = ProjectRepository()
    val conversations = ConversationRepository(conversationDao, SessionApi(channelsApi), SessionApi(workspaceApi), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), tokens.signIns, projects = projects)
    val messages = MessageRepository(messageDao, SessionApi(messagesApi), SessionApi(workspaceApi), FakeCurrentUserDao(), FakeSendScheduler(), Clock { 0L }, tokens.signIns)
    val pushOpen = PendingPushOpen()
    val openings get() = pushOpen.openings
    val model = ForwardViewModel(
        workspaces, conversations, projects, messages, Forwards(SessionApi(messagesApi), messages, conversations, tokens.signIns),
        pushOpen, tokens.signIns, saved, savedTexts, Clock { 0L },
    )
    val sheet get() = model.state.value

    var channels = listOf(channel("general").copy(id = CHANNEL), channel("design"), channel("secret", type = "PRIVATE"))
    var people = listOf(directMessage("Ada"))
    var projectRows: List<ProjectList200ResponseInner> = listOf(project("WEB"))

    init {
        channelsApi.channels = { key -> if (key == "WEB") channels.filterNot { it.id in server.unreadable } else emptyList() }
        channelsApi.directMessages = { slug -> if (slug == "team") people.filterNot { it.channelId in server.unreadable } else emptyList() }
        workspaceApi.projects = { slug -> if (slug == "team") projectRows else listOf(project("SHOP")) }
        workspaceApi.list = { listOf(workspace("team"), workspace("other")) }
    }

    suspend fun arrive() {
        workspaces.refresh()
        conversations.refresh("other")
        conversations.refresh("team")
    }

    fun savedText() = saved.get<String>(app.mobile.ui.feed.ForwardDrafts.SAVED).orEmpty()

    fun end() = model.viewModelScope.cancel()

    /** The process ended; the account, the chosen workspace, the saved state and Room are still on the device. */
    fun reborn() = ForwardProcess(
        tokens, SavedStateHandle(saved.keys().associateWith { saved.get<Any?>(it) }), currentWorkspace, SavedTexts(), conversationDao, messageDao, messagesApi, server, channelsApi, workspaceApi,
    ).also { next ->
        next.channels = channels
        next.people = people
        next.projectRows = projectRows
    }

    suspend fun signOut() {
        tokens.save(null)
        conversations.onSignOut()
        messages.onSignOut()
        projects.onSignOut()
    }
}

/** Message [seq] as the feed shows it. */
fun feedItem(seq: Long = 1, body: String = "m$seq", forwarded: ForwardedOriginal? = null, deleted: Boolean = false, isSettled: Boolean = true) = FeedItem(
    authorId = "${idOf("user:Ada")}", clientMsgId = "${idOf("client:$seq")}", authorName = "Ada", body = body, createdAt = 0, edited = false, deleted = deleted, deletedByModerator = false,
    status = MessageStatus.SENT, seq = seq, id = "${idOf("message:$seq")}", forwarded = forwarded, isSettled = isSettled,
)
