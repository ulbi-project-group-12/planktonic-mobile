package app.mobile

import app.mobile.api.apis.ChannelsApi
import app.mobile.api.apis.WorkspaceApi.IncludeBlockedWorkspaceListMembers
import app.mobile.api.apis.WorkspaceOwnershipApi
import app.mobile.api.models.AdminTransferWorkspace200Response
import app.mobile.api.models.ChannelOpenDirectMessage200Response
import app.mobile.api.models.ChannelOpenDirectMessageRequest
import app.mobile.api.models.WorkspaceGetBySlug200Response
import app.mobile.api.models.WorkspaceListMembers200ResponseInner
import app.mobile.auth.SessionApi
import app.mobile.auth.Tokens
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ConversationRepository
import app.mobile.chats.DepartedChats
import app.mobile.chats.MessageRepository
import app.mobile.data.local.CurrentUserEntity
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.RealtimeSync
import app.mobile.tasks.Place
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import app.mobile.workspace.PendingInvite
import app.mobile.workspace.WorkspaceMembersRepository
import app.mobile.workspace.WorkspaceRepository
import java.util.UUID
import kotlin.random.Random
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

fun userId(name: String) = "${idOf("user:$name")}"

/** The people of the workspaces "team" and "other" over a server that keeps the rules of the api (UL-627), with the repositories as the app wires them. */
class MembersWorld(scope: CoroutineScope, val tokens: MemoryTokenStore = signedInStore(), membersScope: CoroutineScope = scope) {
    /** [name]: "people", "own", "role", "remove", "transfer", "direct" or "chats". */
    class Asked(val name: String, val slug: String) {
        val gate = CompletableDeferred<Unit>()
    }

    /** The server's "Confirm it's you"; the window is open unless a test closes it. */
    val security = FakeSecurityServer().apply { recent = true }

    // The server.
    var isMember = true
    val roles = mutableMapOf("Me" to "OWNER", "Ann" to "ADMIN", "Bob" to "MEMBER", "cid" to "MEMBER")

    /** What the workspace says of the reader, when that is of another moment than [roles]. */
    var ownRole: String? = null
    val asked = mutableListOf<Asked>()

    /** Whose accounts are blocked, and what the requests for people said of them. */
    val blocked = mutableSetOf<String>()
    val blockedAsked = mutableListOf<IncludeBlockedWorkspaceListMembers?>()

    /** `removableRoles` of workspace.service.ts. */
    private fun namesBlocked(role: String) = when (roles["Me"]) {
        "OWNER" -> true
        "ADMIN" -> role != "ADMIN"
        else -> false
    }

    /** The names of the requests that have their token and no connection yet, until the gate opens: then the app is asked for the last time. */
    val unconnected = mutableMapOf<String, CompletableDeferred<Unit>>()

    /** The names of the requests whose answers wait until [release]. */
    val held = mutableSetOf<String>()

    /** What the next requests of a name end with instead, one each. The server has done nothing then. */
    val failures = mutableMapOf<String, ArrayDeque<Throwable>>()

    /** The same, and the server has done it. */
    val lost = mutableMapOf<String, ArrayDeque<Throwable>>()

    fun fail(name: String, vararg with: Throwable) = failures.getOrPut(name, ::ArrayDeque).addAll(with)

    fun lose(name: String, vararg with: Throwable) = lost.getOrPut(name, ::ArrayDeque).addAll(with)

    fun count(name: String, slug: String = "team") = asked.count { it.name == name && it.slug == slug }

    fun release(name: String) {
        held -= name
        asked.filter { it.name == name }.forEach { it.gate.complete(Unit) }
    }

    private suspend fun <T> request(name: String, slug: String, work: () -> T): T {
        unconnected[name]?.let { gate ->
            val leaving = askedNow()
            gate.await()
            leaving.ensureMayLeave()
        }
        val one = Asked(name, slug).also { asked += it }
        val answer = runCatching {
            failures[name]?.removeFirstOrNull()?.let { throw it }
            if (!isMember && slug == "team") throw refusal(404, "workspace.not_found")
            work().also { lost[name]?.removeFirstOrNull()?.let { throw it } }
        }
        if (name in held) one.gate.await()
        return answer.getOrThrow()
    }

    private fun nameOf(id: UUID) = roles.keys.firstOrNull { idOf("user:$it") == id } ?: throw refusal(404, "workspace.member_not_found")

    private val api = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team"), workspace("other")) }
        get = { slug -> request("own", slug) { WorkspaceGetBySlug200Response(false, idOf(slug), slug, ownRole ?: roles.getValue("Me"), slug) } }
        changeRole = { slug, id, role ->
            request("role", slug) {
                val name = nameOf(id)
                if (roles["Me"] != "OWNER" || roles[name] == "OWNER" || roles[name] == role) throw refusal(403, "workspace.role_change_forbidden")
                roles[name] = role
                AdminTransferWorkspace200Response(name, role, id)
            }
        }
        removeMember = { slug, id ->
            request("remove", slug) {
                val name = nameOf(id)
                val mayRemove = roles[name] == "MEMBER" && roles["Me"] in setOf("OWNER", "ADMIN") || roles[name] == "ADMIN" && roles["Me"] == "OWNER"
                if (!mayRemove && name in blocked) throw refusal(404, "workspace.member_not_found")
                if (!mayRemove) throw refusal(403, "workspace.member_remove_forbidden")
                roles -= name
            }
        }
    }
    private val workspaceApi = object : app.mobile.api.apis.WorkspaceApi by api {
        override suspend fun workspaceListMembers(slug: String, includeBlocked: IncludeBlockedWorkspaceListMembers?) =
            request("people", slug) {
                blockedAsked += includeBlocked
                roles.filter { (name, role) -> name !in blocked || includeBlocked == IncludeBlockedWorkspaceListMembers.TRUE && namesBlocked(role) }
                    .map { (name, role) -> WorkspaceListMembers200ResponseInner(name = name, role = role, userId = idOf("user:$name"), blocked = true.takeIf { name in blocked }) }
            }

        override suspend fun projectList(slug: String) = request("chats", slug) { emptyList<app.mobile.api.models.ProjectList200ResponseInner>() }
    }

    /** As workspace-ownership.service.ts decides, in its order. */
    private val ownershipApi = object : WorkspaceOwnershipApi {
        override suspend fun workspaceTransferOwnership(slug: String, userId: UUID) = request("transfer", slug) {
            if (userId == ME) throw refusal(403, "workspace.transfer_forbidden")
            val name = nameOf(userId)
            if (roles[name] == "OWNER") {
                if (roles["Me"] != "ADMIN") throw refusal(403, "workspace.transfer_forbidden")
            } else {
                if (roles["Me"] != "OWNER") throw refusal(403, "workspace.transfer_forbidden")
                if (!security.recent) throw refusal(403, "auth.reauth_required")
                roles["Me"] = "ADMIN"
                roles[name] = "OWNER"
            }
            AdminTransferWorkspace200Response(name, "OWNER", userId)
        }
    }
    private val channelsApi = object : ChannelsApi by FakeChannelsApi() {
        override suspend fun channelOpenDirectMessage(slug: String, channelOpenDirectMessageRequest: ChannelOpenDirectMessageRequest) =
            request("direct", slug) { ChannelOpenDirectMessage200Response(idOf("dm:${nameOf(channelOpenDirectMessageRequest.userId)}")) }
    }

    // The phone.
    private val users = FakeCurrentUserDao().apply { user.value = CurrentUserEntity("$ME", "me@example.com", "Me", true, null, "UTC") }
    private val projects = ProjectRepository()
    private val tasksApi = FakeTasksApi()
    val tasks = TaskRepository(SessionApi(tasksApi), SessionApi(tasksApi), tokens.signIns, scope)
    val messages = MessageRepository(FakeMessageDao(), SessionApi(FakeMessagesApi()), SessionApi(workspaceApi), users, FakeSendScheduler(), { 0L }, tokens.signIns, DepartedChats(), plaques = tasks.plaques, tasks = tasks)
    val closed = messages.closedChannels
    val conversations = ConversationRepository(
        FakeConversationDao(), SessionApi(channelsApi), SessionApi(workspaceApi), users, SessionApi(FakeReadStateApi()), tokens.signIns,
        access = ChannelAccess(), projects = projects, tasks = tasks, closed = closed,
    )
    val workspaces = WorkspaceRepository(FakeWorkspaceDao(), MemoryCurrentWorkspaceStore("team"), PendingInvite(), SessionApi(workspaceApi), SessionApi(FakeInviteApi()), tokens.signIns, tasks = tasks, closed = closed)
    val members = WorkspaceMembersRepository(
        SessionApi(workspaceApi), SessionApi(workspaceApi), SessionApi(ownershipApi), reauthentication(tokens, security, ElapsedClock(), membersScope), tokens.signIns, membersScope, tasks, closed, conversations,
    )
    private val sync = RealtimeSync(messages, conversations, workspaces, tokens.signIns, scope, random = Random(1), tasks = tasks, members = members)

    val team = Place(tokens.signIns.current!!, "team")
    val other = Place(tokens.signIns.current!!, "other")
    val state get() = members.stateWithBlocked(team).value

    /** "name ROLE" of each row, null without a list. */
    fun rows(place: Place = team) = members.stateWithBlocked(place).value.people?.map { "${it.name} ${it.role}" }

    /** What only the connect itself does, without its catch-up. */
    fun connect() {
        sync.onState(ConnectionState.SYNCING)
        sync.onState(ConnectionState.CONNECTED)
    }

    fun disconnect() = sync.onState(ConnectionState.RECONNECTING)

    suspend fun hearChanged(slug: String = "team") = sync.onEvent("workspace:changed", buildJsonObject { put("workspaceSlug", slug); put("kind", "role") })

    /** Some other request is told that the reader is not in the workspace. */
    suspend fun refuseElsewhere() = tokens.signIns.bound { write { tasks.closeWorkspace("team", tasks.asking()) } }

    suspend fun signOut() = tokens.signIns.change {
        members.onSignOut()
        sync.onSignOut()
        conversations.onSignOut()
        tasks.onSignOut()
        messages.onSignOut()
        tokens.save(null)
    }

    suspend fun signIn(name: String, isKnown: Boolean = true) = tokens.signIns.change {
        tokens.save(Tokens(name, name))
        if (isKnown) tokens.noteUser("$ME")
    }
}
