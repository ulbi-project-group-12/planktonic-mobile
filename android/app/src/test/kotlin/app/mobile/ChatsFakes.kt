package app.mobile

import app.mobile.chats.ChannelOpening
import app.mobile.ui.chats.ChatsViewModel
import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.ReadStateApi
import app.mobile.api.models.ChannelCreateGroupConversationRequest
import app.mobile.api.models.ChannelMarkRead200Response
import app.mobile.api.models.ChannelMarkReadRequest
import app.mobile.api.models.ChannelCreateInvite201Response
import app.mobile.api.models.ChannelCreateInviteRequest
import app.mobile.api.models.ChannelCreateRequest
import app.mobile.api.models.ChannelGetById200Response
import app.mobile.api.models.ChannelGetById200ResponseDirectMessagePeer
import app.mobile.api.models.ChannelListDirectMessages200ResponseInner
import app.mobile.api.models.ChannelListGroupConversations200ResponseInner
import app.mobile.api.models.ChannelListInvites200ResponseInner
import app.mobile.api.models.ChannelListMembers200Response
import app.mobile.api.models.ChannelListMembers200ResponseMembersInner
import app.mobile.api.models.ChannelOpenDirectMessage200Response
import app.mobile.api.models.ChannelOpenDirectMessageRequest
import app.mobile.api.models.ChannelList200ResponseInner
import app.mobile.api.models.ChannelUpdate200Response
import app.mobile.api.models.ChannelUpdateMemberRoleRequest
import app.mobile.api.models.ChannelUpdateRequest
import app.mobile.api.models.ProjectList200ResponseInner
import app.mobile.api.models.WorkspaceListMembers200ResponseInner
import app.mobile.auth.Tokens
import app.mobile.data.local.ConversationDao
import app.mobile.data.local.ConversationEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import java.time.OffsetDateTime
import java.util.UUID

/** A stable UUID per name, so a test can say "general" and the fake answers with the same id. */
fun idOf(name: String): UUID = UUID.nameUUIDFromBytes(name.toByteArray())

fun project(key: String, name: String = key.lowercase().replaceFirstChar(Char::uppercase)) =
    ProjectList200ResponseInner(canCreateChannel = true, description = "", id = idOf("project:$key"), key = key, name = name)

fun channel(
    name: String,
    type: String = "PUBLIC",
    archivedAt: OffsetDateTime? = null,
) = ChannelList200ResponseInner(
    archivedAt = archivedAt, description = "", id = idOf(name), lastReadSeq = "0", mentionCount = 0, name = name, type = type, unreadCount = 0,
)

fun channelDetails(type: String = "PUBLIC", canManage: Boolean = false, id: UUID = CHANNEL) = ChannelGetById200Response(
    archivedAt = null, canManageChannel = canManage, description = "", id = id, name = "general", projectKey = null, type = type,
)

fun peer(name: String, active: Boolean = true) = ChannelGetById200ResponseDirectMessagePeer(active = active, name = name, userId = idOf("user:$name"))

fun directMessage(name: String, active: Boolean = true) =
    ChannelListDirectMessages200ResponseInner(
        channelId = idOf("dm:$name"), lastReadSeq = "0", mentionCount = 0, peer = peer(name, active), unreadCount = 0,
    )

fun groupConversation(vararg names: String) =
    ChannelListGroupConversations200ResponseInner(
        channelId = idOf("group:${names.joinToString()}"), lastReadSeq = "0", mentionCount = 0, participants = names.map { peer(it) }, unreadCount = 0,
    )

fun member(name: String) =
    WorkspaceListMembers200ResponseInner(name = name, role = "MEMBER", userId = idOf("user:$name"))

class FakeConversationDao : ConversationDao() {
    val rows = MutableStateFlow<List<ConversationEntity>>(emptyList())

    /** Test hook at the start of a read-state write, inside the real caller's account lock. */
    var beforeApplyRead: suspend () -> Unit = {}

    /** Test hooks inside the transaction that replaces a list, and before everything is cleared. */
    var beforeReplace: suspend (String) -> Unit = {}
    var beforeClear: suspend () -> Unit = {}
    var beforeDelete: suspend () -> Unit = {}

    /** Test hook when a workspace's rows are read once, not observed. */
    var beforeRows: suspend () -> Unit = {}

    /** Workspaces still joined; null: every workspace is (no pruning). */
    var joined: Set<String>? = null

    override fun observe(slug: String): Flow<List<ConversationEntity>> =
        rows.map { list -> list.filter { it.workspaceSlug == slug }.sortedBy { it.position } }.onStart { beforeObserve() }

    /** Test hook before the first list of a workspace is observed: Room has not read it yet. */
    var beforeObserve: suspend () -> Unit = {}

    /** Test hook before the first answer of an observed channel: Room has not read the row yet. */
    var beforeObserveChannel: suspend () -> Unit = {}

    override fun observeChannel(channelId: String): Flow<ConversationEntity?> =
        rows.map { list -> list.firstOrNull { it.id == channelId } }.onStart { beforeObserveChannel() }

    override suspend fun workspaceRows(slug: String): List<ConversationEntity> {
        beforeRows()
        return rows.value.filter { it.workspaceSlug == slug }
    }

    /** Test hook when a channel's rows are read, as for the first event it gets. */
    var beforeChannelRows: suspend () -> Unit = {}

    override suspend fun channelRows(channelId: String): List<ConversationEntity> {
        beforeChannelRows()
        return rows.value.filter { it.id == channelId }
    }

    /** Test hook when only the count of a channel is read. */
    var beforeUnreadCount: suspend () -> Unit = {}

    override suspend fun unreadCount(channelId: String): Int? {
        beforeUnreadCount()
        return rows.value.firstOrNull { it.id == channelId }?.unreadCount
    }

    override suspend fun countedChannels(): List<String> = rows.value.filter { it.unread != null }.map { it.id }.distinct()

    /** Test hook when the channels of every list are read. */
    var beforeListed: suspend () -> Unit = {}

    override suspend fun listedChannels(): List<String> {
        beforeListed()
        return rows.value.map { it.id }.distinct()
    }

    override suspend fun clearWorkspace(slug: String) {
        rows.value = rows.value.filterNot { it.workspaceSlug == slug }
    }

    override suspend fun pruneLeftWorkspaces() {
        val keep = joined ?: return
        rows.value = rows.value.filter { it.workspaceSlug in keep }
    }

    override suspend fun clear() {
        beforeClear()
        rows.value = emptyList()
    }

    override suspend fun replaceWorkspace(slug: String, conversations: List<ConversationEntity>) {
        beforeReplace(slug)
        // One transaction in Room: no observer sees the list between the deletion and the new rows.
        val byKey = rows.value.filterNot { it.workspaceSlug == slug }.associateBy { it.workspaceSlug to it.id }.toMutableMap()
        conversations.forEach { byKey[it.workspaceSlug to it.id] = it }
        val keep = joined
        rows.value = byKey.values.filter { keep == null || it.workspaceSlug in keep }
    }

    override suspend fun deleteIds(ids: List<String>) {
        beforeDelete()
        rows.value = rows.value.filterNot { it.id in ids }
    }

    override suspend fun writeUnread(channelId: String, state: app.mobile.data.local.ChannelUnread) {
        beforeApplyRead()
        super.writeUnread(channelId, state)
    }

    override suspend fun insert(conversations: List<ConversationEntity>) {
        val byKey = rows.value.associateBy { it.workspaceSlug to it.id }.toMutableMap()
        conversations.forEach { byKey[it.workspaceSlug to it.id] = it }
        rows.value = byKey.values.toList()
    }
}

class FakeReadStateApi : ReadStateApi {
    val marks = mutableListOf<Pair<java.util.UUID, String>>()
    var answer: suspend (java.util.UUID, String) -> ChannelMarkRead200Response = { channelId, seq ->
        ChannelMarkRead200Response(channelId = channelId, lastReadSeq = seq, mentionCount = 0, unreadCount = 0)
    }

    override suspend fun channelMarkRead(channelId: java.util.UUID, channelMarkReadRequest: ChannelMarkReadRequest): ChannelMarkRead200Response {
        marks += channelId to channelMarkReadRequest.seq
        return answer(channelId, channelMarkReadRequest.seq)
    }
}

fun signedInStore() = MemoryTokenStore(Tokens("access", "refresh"))

class FakeChannelsApi : ChannelsApi {
    /** Channels per project key. */
    var channels: suspend (String) -> List<ChannelList200ResponseInner> = { emptyList() }
    var directMessages: suspend (String) -> List<ChannelListDirectMessages200ResponseInner> = { emptyList() }
    var groups: suspend (String) -> List<ChannelListGroupConversations200ResponseInner> = { emptyList() }
    var open: suspend (UUID) -> ChannelOpenDirectMessage200Response = { ChannelOpenDirectMessage200Response(idOf("dm:$it")) }
    val opened = mutableListOf<Pair<String, UUID>>()

    override suspend fun channelList(slug: String, key: String) = channels(key)

    override suspend fun channelListDirectMessages(slug: String) = directMessages(slug)

    /** Test hook while a list of groups is out; its answer is what [groups] said when it was asked. */
    var beforeGroups: suspend () -> Unit = {}

    override suspend fun channelListGroupConversations(slug: String) = groups(slug).also { beforeGroups() }

    override suspend fun channelOpenDirectMessage(
        slug: String,
        channelOpenDirectMessageRequest: ChannelOpenDirectMessageRequest,
    ): ChannelOpenDirectMessage200Response {
        opened += slug to channelOpenDirectMessageRequest.userId
        return open(channelOpenDirectMessageRequest.userId)
    }

    var accept: suspend (UUID) -> Unit = { unused() }
    val accepted = mutableListOf<Triple<String, UUID, UUID>>()

    override suspend fun channelAcceptInvite(slug: String, channelId: UUID, inviteId: UUID): ChannelUpdate200Response {
        accepted += Triple(slug, channelId, inviteId)
        accept(inviteId)
        return ChannelUpdate200Response(archivedAt = null, description = "", id = channelId, name = "secret", type = "PRIVATE")
    }

    var createChannel: suspend (ChannelCreateRequest) -> ChannelUpdate200Response = { unused() }
    val createdChannels = mutableListOf<Pair<String, ChannelCreateRequest>>()

    override suspend fun channelCreate(slug: String, key: String, channelCreateRequest: ChannelCreateRequest): ChannelUpdate200Response {
        createdChannels += "$slug/$key" to channelCreateRequest
        return createChannel(channelCreateRequest)
    }

    var create: suspend (List<UUID>) -> ChannelOpenDirectMessage200Response = { ChannelOpenDirectMessage200Response(idOf("group:new")) }
    val created = mutableListOf<Pair<String, List<UUID>>>()

    /** The whole answer, for a test that looks at the key; else [create] by the people. */
    var createGroup: suspend (String, ChannelCreateGroupConversationRequest) -> ChannelOpenDirectMessage200Response = { _, request -> create(request.userIds) }

    override suspend fun channelCreateGroupConversation(
        slug: String,
        channelCreateGroupConversationRequest: ChannelCreateGroupConversationRequest,
    ): ChannelOpenDirectMessage200Response {
        created += slug to channelCreateGroupConversationRequest.userIds
        return createGroup(slug, channelCreateGroupConversationRequest)
    }

    override suspend fun channelCreateInvite(
        slug: String,
        channelId: UUID,
        channelCreateInviteRequest: ChannelCreateInviteRequest,
    ): ChannelCreateInvite201Response {
        invited += channelCreateInviteRequest.recipientId
        return invite(channelCreateInviteRequest.recipientId)
    }

    var invite: suspend (UUID) -> ChannelCreateInvite201Response = { unused() }
    val invited = mutableListOf<UUID>()

    var byId: suspend (UUID) -> ChannelGetById200Response = { unused() }
    val read = mutableListOf<Pair<String, UUID>>()

    override suspend fun channelGetById(slug: String, channelId: UUID): ChannelGetById200Response {
        read += slug to channelId
        return byId(channelId)
    }

    var leave: suspend (UUID) -> Unit = {}
    val leftChannels = mutableListOf<Pair<String, UUID>>()

    override suspend fun channelLeave(slug: String, channelId: UUID) {
        leftChannels += slug to channelId
        leave(channelId)
    }

    var invites: suspend () -> List<ChannelListInvites200ResponseInner> = { unused() }
    var invitesRead = 0

    override suspend fun channelListInvites(slug: String, channelId: UUID): List<ChannelListInvites200ResponseInner> {
        invitesRead++
        return invites()
    }

    /** The whole answer; null: [members] by name, as nobody's admin sees them. */
    var roster: (suspend () -> ChannelListMembers200Response)? = null

    var members: suspend (UUID) -> List<String> = { unused() }
    val membersRead = mutableListOf<Pair<String, UUID>>()

    /** What each of [membersRead] said of people whose account is blocked. */
    val blockedAsked = mutableListOf<ChannelsApi.IncludeBlockedChannelListMembers?>()

    override suspend fun channelListMembers(slug: String, channelId: UUID, includeBlocked: ChannelsApi.IncludeBlockedChannelListMembers?): ChannelListMembers200Response {
        membersRead += slug to channelId
        blockedAsked += includeBlocked
        roster?.let { return it() }
        return ChannelListMembers200Response(
            canInvite = false, inviteCandidates = emptyList(),
            members = members(channelId).map { ChannelListMembers200ResponseMembersInner(canRemove = false, name = it, role = "MEMBER", userId = idOf("user:$it")) },
        )
    }

    var remove: suspend (UUID) -> Unit = { unused() }
    val removed = mutableListOf<UUID>()

    override suspend fun channelRemoveMember(slug: String, channelId: UUID, userId: UUID) {
        removed += userId
        remove(userId)
    }

    var revoke: suspend (UUID) -> Unit = { unused() }
    val revoked = mutableListOf<UUID>()

    override suspend fun channelRevokeInvite(slug: String, channelId: UUID, inviteId: UUID) {
        revoked += inviteId
        revoke(inviteId)
    }

    override suspend fun channelUpdate(slug: String, channelId: UUID, channelUpdateRequest: ChannelUpdateRequest): ChannelUpdate200Response =
        unused()

    override suspend fun channelUpdateMemberRole(
        slug: String,
        channelId: UUID,
        userId: UUID,
        channelUpdateMemberRoleRequest: ChannelUpdateMemberRoleRequest,
    ): Unit = unused()
}

/** For a shell without the view models behind it. */
fun openingOf(channelId: String) = ChannelOpening(channelId, signIn = 1, slug = "team", asked = 1)

/** The conversation that the shell is to open. */
val ChatsViewModel.openedId: String? get() = opened.value?.channelId

/** What the shell does with it. */
fun ChatsViewModel.showOpened(): Boolean = opened.value?.let(::take) == true
