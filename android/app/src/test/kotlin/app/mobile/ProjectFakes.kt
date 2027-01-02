package app.mobile

import app.mobile.api.models.ProjectCreateRequest
import app.mobile.api.models.ProjectGetByKey200Response
import app.mobile.api.models.ProjectList200ResponseInner
import app.mobile.api.models.ProjectUpdateRequest
import app.mobile.api.models.WorkspaceGetBySlug200Response
import app.mobile.auth.SessionApi
import app.mobile.chats.ConversationRepository
import app.mobile.projects.NewProjects
import app.mobile.projects.ProjectField
import app.mobile.projects.ProjectPage
import app.mobile.projects.ProjectPages
import app.mobile.projects.ProjectPlace
import app.mobile.tasks.Place
import app.mobile.tasks.ProjectRepository
import app.mobile.tasks.TaskRepository
import kotlinx.coroutines.CoroutineScope
import java.util.UUID

fun refusal(status: Int, code: String?) = httpError(status, if (code == null) "<html></html>" else """{"code":"$code","statusCode":$status}""")

/** A project as the server has it. */
class ServerProject(val key: String, var name: String, var description: String = "", var canEdit: Boolean = true, var canReadTasks: Boolean = true, var isReadable: Boolean = true) {
    val row get() = ProjectList200ResponseInner(canCreateChannel = canReadTasks, description = description, id = idOf("project:$key"), key = key, name = name)
    val detail
        get() = ProjectGetByKey200Response(
            canCreateChannel = canReadTasks, canEditProject = canEdit, canLeaveProject = false, canManageMembers = canEdit, canReadTasks = canReadTasks, description = description,
            id = idOf("project:$key"), key = key, memberRole = null, name = name,
        )
}

/** The repositories of projects over a server that keeps the rules of the api (UL-631). [around] holds up or breaks a request: before it the server has done nothing, after it everything. */
class ProjectWorld(scope: CoroutineScope, val tokens: MemoryTokenStore = signedInStore()) {
    class Call(val name: String, val before: suspend () -> Unit = {}, val after: suspend () -> Unit = {})

    var around: (name: String) -> Call = { Call(it) }
    /** A name that a save replaces, and the new one. */
    var onSaved: (before: String, after: String) -> Unit = { _, _ -> }
    val calls = mutableListOf<String>()
    val updates = mutableListOf<ProjectUpdateRequest>()
    val creates = mutableListOf<ProjectCreateRequest>()
    val server = mutableListOf(ServerProject("CORE", "Core", "About core"))
    var canCreate = true
    var isMember = true

    fun find(key: String) = server.firstOrNull { it.key == key && it.isReadable }

    private suspend fun <T> request(name: String, work: () -> T): T {
        calls += name
        val call = around(name)
        call.before()
        val answer = runCatching(work)
        call.after()
        return answer.getOrThrow()
    }

    val api = FakeWorkspaceApi().apply {
        list = { listOf(workspace("team"), workspace("other")) }
        projects = { slug -> request("list") { if (!isMember) throw refusal(404, "workspace.not_found"); if (slug == "team") server.filter { it.isReadable }.map { it.row } else emptyList() } }
        get = { slug -> request("right") { if (!isMember) throw refusal(404, "workspace.not_found"); WorkspaceGetBySlug200Response(canCreate, UUID.randomUUID(), slug, if (canCreate) "ADMIN" else "MEMBER", slug) } }
        projectByKey = { _, key -> request("read") { if (!isMember) throw refusal(404, "workspace.not_found"); find(key)?.detail ?: throw refusal(404, "project.not_found") } }
        updateProject = { _, key, request ->
            updates += request
            request("save") { save(key, request) }
        }
        createProject = { _, request ->
            creates += request
            request("create") {
                if (!isMember) throw refusal(404, "workspace.not_found")
                if (!canCreate) throw refusal(403, "project.create_forbidden")
                if (server.any { it.key == request.key }) throw refusal(409, "project.key_taken")
                ServerProject(request.key, request.name, request.description.orEmpty()).also { server += it }.row
            }
        }
    }

    private fun save(key: String, request: ProjectUpdateRequest): ProjectList200ResponseInner {
        if (!isMember) throw refusal(404, "workspace.not_found")
        val project = find(key) ?: throw refusal(404, "project.not_found")
        if (!project.canEdit) throw refusal(403, "project.update_forbidden")
        fun clashes(text: String?, stored: String, expected: List<String>?) = text != null && expected != null && stored != text && stored !in expected
        if (clashes(request.name, project.name, request.expected?.name) || clashes(request.description, project.description, request.expected?.description)) {
            throw conflict(project)
        }
        request.name?.let { onSaved(project.name, it) }
        request.name?.let { project.name = it }
        request.description?.let { project.description = it }
        return project.row
    }

    fun conflict(project: ServerProject) =
        httpError(409, """{"code":"project.version_conflict","statusCode":409,"project":{"key":"${project.key}","name":"${project.name}","description":"${project.description}"}}""")

    val signIns = tokens.signIns
    private val tasksApi = FakeTasksApi()
    val tasks = TaskRepository(SessionApi(tasksApi), SessionApi(tasksApi), signIns, scope)
    val projects = ProjectRepository()
    val conversations = ConversationRepository(
        FakeConversationDao(), SessionApi(FakeChannelsApi()), SessionApi(api), FakeCurrentUserDao(), SessionApi(FakeReadStateApi()), signIns, projects = projects, tasks = tasks,
    )
    val pages = ProjectPages(SessionApi(api), SessionApi(api), signIns, scope, tasks, conversations)
    val new = NewProjects(SessionApi(api), SessionApi(api), signIns, scope, tasks, projects, pages)
    val team = Place(signIns.current!!, "team")
    val core = ProjectPlace(team, "CORE")
    val page: ProjectPage get() = pages.page(core).value
    val form get() = new.state(team).value

    /** Another request hears that the reader is not in the workspace, and a list that they are. */
    suspend fun refuseWorkspace() {
        isMember = false
        tasks.closeWorkspace("team", tasks.asking())
    }

    suspend fun admitWorkspace() {
        isMember = true
        conversations.refresh("team")
    }

    fun type(field: ProjectField, text: String) = pages.type(core, field, text)
    fun count(name: String) = calls.count { it == name }
}
