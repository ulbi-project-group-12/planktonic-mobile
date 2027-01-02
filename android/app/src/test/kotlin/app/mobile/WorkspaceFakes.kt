package app.mobile

import app.mobile.api.apis.InviteApi
import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.models.AdminTransferWorkspace200Response
import app.mobile.api.models.ChannelUpdateMemberRoleRequest
import app.mobile.api.models.InviteAccept200Response
import app.mobile.api.models.InviteAcceptRequest
import app.mobile.api.models.InviteCreate201Response
import app.mobile.api.models.InviteCreateRequest
import app.mobile.api.models.InviteList200ResponseInner
import app.mobile.api.models.InvitePreview200Response
import app.mobile.api.models.ProjectAddMember201Response
import app.mobile.api.models.ProjectAddMemberRequest
import app.mobile.api.models.ProjectCreateRequest
import app.mobile.api.models.ProjectGetByKey200Response
import app.mobile.api.models.ProjectList200ResponseInner
import app.mobile.api.models.ProjectListMemberCandidates200ResponseInner
import app.mobile.api.models.ProjectListMembers200ResponseInner
import app.mobile.api.models.ProjectUpdateRequest
import app.mobile.api.models.WorkspaceCreateRequest
import app.mobile.api.models.WorkspaceGetBySlug200Response
import app.mobile.api.models.WorkspaceGetPresence200Response
import app.mobile.api.models.WorkspaceList200ResponseInner
import app.mobile.api.models.WorkspaceListMembers200ResponseInner
import app.mobile.api.models.WorkspaceUpdateRequest
import app.mobile.data.local.WorkspaceDao
import app.mobile.data.local.WorkspaceEntity
import app.mobile.workspace.CurrentWorkspaceStore
import java.util.UUID
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map

class FakeWorkspaceDao : WorkspaceDao() {
    val rows = MutableStateFlow<List<WorkspaceEntity>>(emptyList())

    /** A workspace whose row the screens do not see, while its id is still known. */
    var hidden: String? = null

    /** The screens see the workspace [slug] no more, or all of them with null. */
    fun hide(slug: String?) {
        hidden = slug
        // The same list in another order is a new value.
        rows.value = rows.value.reversed()
    }

    override fun observeAll(): Flow<List<WorkspaceEntity>> = rows.map { list -> list.filter { it.slug != hidden }.sortedBy { it.position } }

    override suspend fun ids(): List<WorkspaceEntity> = rows.value

    override suspend fun clear() {
        rows.value = emptyList()
    }

    override suspend fun upsert(workspaces: List<WorkspaceEntity>) {
        val bySlug = rows.value.associateBy { it.slug }.toMutableMap()
        workspaces.forEach { bySlug[it.slug] = it }
        rows.value = bySlug.values.toList()
    }

    /** Runs before a workspace is looked up by its id. */
    var onSlugOf: suspend () -> Unit = {}

    override suspend fun slugOf(id: String): String? = onSlugOf().let { rows.value.firstOrNull { it.id == id }?.slug }

    override suspend fun idOf(slug: String): String? = rows.value.firstOrNull { it.slug == slug }?.id

    override suspend fun nextPosition(): Int = (rows.value.maxOfOrNull { it.position } ?: -1) + 1
}

class MemoryCurrentWorkspaceStore(initial: String? = null) : CurrentWorkspaceStore {
    private val state = MutableStateFlow(initial)
    override val slug: StateFlow<String?> = state

    override fun set(slug: String?) {
        state.value = slug
    }
}

fun workspace(slug: String, name: String = slug.replaceFirstChar(Char::uppercase)) =
    WorkspaceList200ResponseInner(id = UUID.nameUUIDFromBytes(slug.toByteArray()), name = name, slug = slug)

class FakeWorkspaceApi : WorkspaceApi {
    var list: () -> List<WorkspaceList200ResponseInner> = { emptyList() }
    var get: suspend (String) -> WorkspaceGetBySlug200Response = { slug ->
        WorkspaceGetBySlug200Response(canCreateProject = false, id = UUID.randomUUID(), name = slug, role = "MEMBER", slug = slug)
    }
    var create: (WorkspaceCreateRequest) -> WorkspaceList200ResponseInner = { workspace(it.slug, it.name) }
    var projects: suspend (String) -> List<ProjectList200ResponseInner> = { emptyList() }
    var members: (String) -> List<WorkspaceListMembers200ResponseInner> = { emptyList() }

    var createProject: suspend (slug: String, ProjectCreateRequest) -> ProjectList200ResponseInner = { _, _ -> unused() }
    var projectByKey: suspend (slug: String, key: String) -> ProjectGetByKey200Response = { _, _ -> unused() }
    var updateProject: suspend (slug: String, key: String, ProjectUpdateRequest) -> ProjectList200ResponseInner = { _, _, _ -> unused() }

    var changeRole: suspend (slug: String, UUID, role: String) -> AdminTransferWorkspace200Response = { _, _, _ -> unused() }
    var removeMember: suspend (slug: String, UUID) -> Unit = { _, _ -> unused() }

    /** Test hook while the people are being read. */
    var beforeMembers: suspend () -> Unit = {}

    override suspend fun workspaceList() = list()

    override suspend fun workspaceGetBySlug(slug: String) = get(slug)

    override suspend fun workspaceCreate(workspaceCreateRequest: WorkspaceCreateRequest) = create(workspaceCreateRequest)

    override suspend fun inviteCreate(slug: String, inviteCreateRequest: InviteCreateRequest): InviteCreate201Response = unused()

    override suspend fun inviteList(slug: String): List<InviteList200ResponseInner> = unused()

    override suspend fun projectCreate(slug: String, projectCreateRequest: ProjectCreateRequest): ProjectList200ResponseInner = createProject(slug, projectCreateRequest)

    override suspend fun projectGetByKey(slug: String, key: String): ProjectGetByKey200Response = projectByKey(slug, key)

    override suspend fun projectList(slug: String): List<ProjectList200ResponseInner> = projects(slug)

    override suspend fun projectListMemberCandidates(slug: String, key: String): List<ProjectListMemberCandidates200ResponseInner> =
        unused()

    override suspend fun projectListMembers(slug: String, key: String, includeBlocked: WorkspaceApi.IncludeBlockedProjectListMembers?): List<ProjectListMembers200ResponseInner> = unused()

    override suspend fun projectAddMember(
        slug: String,
        key: String,
        projectAddMemberRequest: ProjectAddMemberRequest,
    ): ProjectAddMember201Response = unused()

    override suspend fun projectChangeMemberRole(
        slug: String,
        key: String,
        userId: UUID,
        channelUpdateMemberRoleRequest: ChannelUpdateMemberRoleRequest,
    ): ProjectAddMember201Response = unused()

    override suspend fun projectRemoveMember(slug: String, key: String, userId: UUID): Unit = unused()

    override suspend fun projectLeave(slug: String, key: String): Unit = unused()

    override suspend fun projectUpdate(slug: String, key: String, projectUpdateRequest: ProjectUpdateRequest): ProjectList200ResponseInner =
        updateProject(slug, key, projectUpdateRequest)

    override suspend fun workspaceUpdate(slug: String, workspaceUpdateRequest: WorkspaceUpdateRequest): WorkspaceList200ResponseInner = unused()

    override suspend fun workspaceChangeMemberRole(
        slug: String,
        userId: UUID,
        inviteCreateRequest: InviteCreateRequest,
    ): AdminTransferWorkspace200Response = changeRole(slug, userId, inviteCreateRequest.role.value)

    override suspend fun workspaceListMembers(slug: String, includeBlocked: WorkspaceApi.IncludeBlockedWorkspaceListMembers?): List<WorkspaceListMembers200ResponseInner> {
        beforeMembers()
        return members(slug)
    }

    override suspend fun workspaceRemoveMember(slug: String, userId: UUID): Unit = removeMember(slug, userId)

    var presence: suspend (String) -> WorkspaceGetPresence200Response = { unused() }

    override suspend fun workspaceGetPresence(slug: String) = presence(slug)
}

class FakeInviteApi : InviteApi {
    var get: (String) -> InvitePreview200Response = {
        InvitePreview200Response(role = "MEMBER", workspaceName = "Mobile team", workspaceSlug = "mobile")
    }
    var accept: (String) -> InviteAccept200Response = {
        InviteAccept200Response(outcome = "joined", workspaceSlug = "mobile")
    }
    val accepted = mutableListOf<String>()

    override suspend fun invitePreview(inviteAcceptRequest: InviteAcceptRequest) = get(inviteAcceptRequest.token)

    override suspend fun inviteAccept(inviteAcceptRequest: InviteAcceptRequest): InviteAccept200Response {
        accepted += inviteAcceptRequest.token
        return accept(inviteAcceptRequest.token)
    }

    override suspend fun inviteRevoke(inviteId: UUID): Unit = unused()
}

internal fun unused(): Nothing = throw UnsupportedOperationException("not used by the app yet")
