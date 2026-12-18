package app.mobile.chats

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.ReadStateApi
import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.models.ChannelMarkReadRequest
import app.mobile.api.models.ChannelOpenDirectMessageRequest
import app.mobile.auth.AccountLock
import app.mobile.auth.SignOutHook
import app.mobile.auth.TokenStore
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.ConversationDao
import app.mobile.data.local.ConversationEntity
import app.mobile.data.local.ConversationKind
import app.mobile.data.local.CurrentUserDao
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import retrofit2.HttpException
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

data class Conversation(
    val id: String,
    val kind: ConversationKind,
    val name: String,
    val isPrivate: Boolean = false,
    val active: Boolean = true,
    val projectKey: String? = null,
    val projectName: String? = null,
    val lastReadSeq: Long? = null,
    val unreadCount: Int? = null,
    val mentionCount: Int? = null,
)

/** Someone a direct message can be opened with. */
data class Member(val userId: String, val name: String)

sealed interface OpenResult {
    data class Opened(val channelId: String) : OpenResult

    /** The person left the workspace, or the server refused (`channel.dm_self`, ...). */
    data object Forbidden : OpenResult

    data object Offline : OpenResult

    data object Unavailable : OpenResult
}

/**
 * Channels and direct messages offline-first (UL-516): the list lives in Room per workspace and the
 * screens observe it; [refresh] replaces it with the server's. Channels belong to projects, so the
 * list is the projects' channels (archived ones left out), then direct messages, then groups.
 */
@Singleton
class ConversationRepository @Inject constructor(
    private val dao: ConversationDao,
    private val channelsApi: ChannelsApi,
    private val workspaceApi: WorkspaceApi,
    private val currentUserDao: CurrentUserDao,
    private val readStateApi: ReadStateApi,
    private val tokens: TokenStore,
    private val accountLock: AccountLock,
) : SignOutHook {
    fun observe(slug: String): Flow<List<Conversation>> =
        dao.observe(slug).map { rows -> rows.map(::toConversation) }.distinctUntilChanged()

    /** The read state of one conversation, null while its list row has not reached the device. */
    fun observeUnread(channelId: String): Flow<ChannelUnread?> =
        dao.observeChannel(channelId).map { it?.unread }.distinctUntilChanged()

    /** The stored unread count of one conversation, for the notification that represents it. */
    suspend fun unreadCount(channelId: String): Int? = dao.unreadCount(channelId)

    /** The channels whose read state is on the device, of every stored workspace. */
    suspend fun countedChannels(): Set<String> = dao.countedChannels().toSet()

    /**
     * Replaces the workspace's stored list with the server's; throws when a request fails. An answer
     * that comes after the sign-in changed is dropped: the list is another account's.
     */
    suspend fun refresh(slug: String) {
        val asked = tokens.session.value ?: return
        val rows = coroutineScope {
            val directs = async { channelsApi.channelListDirectMessages(slug) }
            val groups = async { channelsApi.channelListGroupConversations(slug) }
            val channels = workspaceApi.projectList(slug)
                .map { project -> async { project to channelsApi.channelList(slug, project.key) } }
                .awaitAll()
                .flatMap { (project, list) ->
                    list.filter { it.archivedAt == null && it.type in CHANNEL_TYPES }.map { channel ->
                        Conversation(
                            id = channel.id.toString(),
                            kind = ConversationKind.CHANNEL,
                            name = channel.name,
                            isPrivate = channel.type == PRIVATE_CHANNEL,
                            projectKey = project.key,
                            projectName = project.name,
                            lastReadSeq = readSeq(channel.lastReadSeq),
                            unreadCount = channel.unreadCount,
                            mentionCount = channel.mentionCount,
                        )
                    }
                }
            val dms = directs.await().map { dm ->
                Conversation(
                    dm.channelId.toString(), ConversationKind.DIRECT, dm.peer.name, active = dm.peer.active,
                    lastReadSeq = readSeq(dm.lastReadSeq), unreadCount = dm.unreadCount, mentionCount = dm.mentionCount,
                )
            }
            val groupRows = groups.await().map { group ->
                Conversation(
                    group.channelId.toString(), ConversationKind.GROUP, group.participants.joinToString(", ") { it.name },
                    lastReadSeq = readSeq(group.lastReadSeq), unreadCount = group.unreadCount, mentionCount = group.mentionCount,
                )
            }
            (channels + dms + groupRows).mapIndexed { index, it -> it.toEntity(slug, index) }
        }
        accountLock.withLock {
            if (tokens.session.value?.signIn == asked.signIn) dao.replaceWorkspace(slug, rows)
        }
    }

    /** A live message in a channel whose feed may never have been opened. */
    suspend fun applyMessage(channelId: String, seq: Long, own: Boolean) {
        dao.applyMessage(channelId, seq, own)
    }

    /** `read:updated` from another device; [mentionCount] is absent on an older api. */
    suspend fun applyRead(channelId: String, lastReadSeq: Long, mentionCount: Int? = null) {
        dao.applyRead(channelId, lastReadSeq, serverMentions = mentionCount)
    }

    suspend fun applyMention(channelId: String, seq: Long) {
        dao.applyMention(channelId, seq)
    }

    /**
     * Marks the channel read for the sign-in that saw [seq]. The answer is written only when that
     * sign-in is still current; the check and the write cannot interleave with an account change.
     */
    suspend fun markRead(channelId: String, seq: Long, signIn: Int): Boolean {
        val session = tokens.session.value ?: return false
        if (session.signIn != signIn) return false
        val answer = readStateApi.channelMarkRead(UUID.fromString(channelId), ChannelMarkReadRequest(seq = seq.toString()))
        return accountLock.withLock {
            if (tokens.session.value?.signIn != session.signIn) return@withLock false
            val pointer = answer.lastReadSeq.toLongOrNull() ?: return@withLock false
            dao.applyRead(channelId, pointer, serverUnread = answer.unreadCount, serverMentions = answer.mentionCount)
            true
        }
    }

    /** The workspace's people the user can write to: everyone but the user, by name. */
    suspend fun members(slug: String): List<Member> {
        val self = currentUserDao.observe().first()?.id
        return workspaceApi.workspaceListMembers(slug)
            .filter { it.userId.toString() != self }
            .map { Member(it.userId.toString(), it.name) }
            .sortedBy { it.name.lowercase() }
    }

    /** Opens (or finds) the direct message with [userId]; it joins the stored list when online. */
    suspend fun openDirectMessage(slug: String, userId: String): OpenResult {
        val channelId = try {
            channelsApi.channelOpenDirectMessage(slug, ChannelOpenDirectMessageRequest(UUID.fromString(userId))).channelId.toString()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            return if (error.code() == 403 || error.code() == 404) OpenResult.Forbidden else OpenResult.Unavailable
        } catch (_: IOException) {
            return OpenResult.Offline
        }
        try {
            refresh(slug)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The conversation exists on the server; the list catches up on the next refresh.
        }
        return OpenResult.Opened(channelId)
    }

    /** `channel:removed`: the user lost these channels; they leave every workspace's list. */
    suspend fun removeChannels(ids: List<String>) {
        if (ids.isNotEmpty()) dao.deleteIds(ids)
    }

    override suspend fun onSignOut() {
        dao.clear()
    }

    private companion object {
        const val PRIVATE_CHANNEL = "PRIVATE"

        /**
         * DMs and groups come from their own lists, never from a project's. A type this version
         * does not know is left out too: it cannot say who sees such a channel.
         */
        val CHANNEL_TYPES = setOf("PUBLIC", PRIVATE_CHANNEL)

        fun readSeq(value: String): Long = value.toLongOrNull() ?: 0

        fun toConversation(row: ConversationEntity) = Conversation(
            id = row.id,
            kind = row.kind,
            name = row.name,
            isPrivate = row.isPrivate,
            active = row.active,
            projectKey = row.projectKey,
            projectName = row.projectName,
            lastReadSeq = row.lastReadSeq,
            unreadCount = row.unreadCount,
            mentionCount = row.mentionCount,
        )

        fun Conversation.toEntity(slug: String, position: Int) = ConversationEntity(
            workspaceSlug = slug,
            id = id,
            kind = kind,
            name = name,
            isPrivate = isPrivate,
            active = active,
            projectKey = projectKey,
            projectName = projectName,
            position = position,
            lastReadSeq = lastReadSeq,
            unreadCount = unreadCount,
            mentionCount = mentionCount,
        )
    }
}
