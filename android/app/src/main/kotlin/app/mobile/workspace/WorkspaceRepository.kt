package app.mobile.workspace

import android.content.Context
import app.mobile.api.apis.InviteApi
import app.mobile.api.apis.WorkspaceApi
import app.mobile.api.infrastructure.Serializer
import app.mobile.api.models.InviteAcceptRequest
import app.mobile.api.models.WorkspaceCreateRequest
import app.mobile.api.models.WorkspaceList200ResponseInner
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.chats.ChannelAccess
import app.mobile.chats.ClosedChannels
import app.mobile.data.local.WorkspaceDao
import app.mobile.data.local.WorkspaceEntity
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.hearingWorkspace
import app.mobile.tasks.isBareRefusal
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import retrofit2.HttpException
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

data class Workspace(val slug: String, val name: String)

data class InvitePreview(val workspaceName: String, val workspaceSlug: String, val admin: Boolean)

sealed interface WorkspaceResult {
    data class Success(val slug: String) : WorkspaceResult

    data object SlugTaken : WorkspaceResult

    /** A field the server rejected: [code] is its error code (`workspace.slug_reserved`, ...). */
    data class Invalid(val code: String?) : WorkspaceResult

    data object Forbidden : WorkspaceResult

    data object NotFound : WorkspaceResult

    /** An invitation that expired, was used or was revoked: [code] says which. */
    data class InviteGone(val code: String?) : WorkspaceResult

    /** The sign-in that asked is over: there is nobody to tell. */
    data object SignInEnded : WorkspaceResult

    data object Offline : WorkspaceResult

    data object Unavailable : WorkspaceResult
}

/** The workspace the user is in, kept across launches (UL-515). Not a secret: plain preferences. */
interface CurrentWorkspaceStore {
    val slug: StateFlow<String?>

    fun set(slug: String?)
}

@Singleton
class PreferencesCurrentWorkspaceStore @Inject constructor(@ApplicationContext context: Context) : CurrentWorkspaceStore {
    private val preferences = context.getSharedPreferences("workspace", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(preferences.getString(KEY, null))
    override val slug: StateFlow<String?> = state.asStateFlow()

    override fun set(slug: String?) {
        preferences.edit().apply { if (slug == null) remove(KEY) else putString(KEY, slug) }.apply()
        state.value = slug
    }

    private companion object {
        const val KEY = "current_slug"
    }
}

/**
 * An invitation opened before it could be accepted (signed out, or the app was just starting). In
 * memory only: the token is a secret, and a link that is lost with the process can be opened again.
 */
@Singleton
class PendingInvite @Inject constructor() {
    private val state = MutableStateFlow<String?>(null)
    val token: StateFlow<String?> = state.asStateFlow()

    fun set(token: String?) {
        state.value = token
    }
}

/**
 * Workspaces offline-first (UL-515): the list lives in Room and the screens observe it; [refresh]
 * replaces it with the server's. The current workspace is the stored slug when the user still
 * belongs to it, otherwise the first one: a 403 or 404 on the stored slug resets it.
 */
@Singleton
class WorkspaceRepository @Inject constructor(
    private val dao: WorkspaceDao,
    private val currentStore: CurrentWorkspaceStore,
    private val pendingInvite: PendingInvite,
    private val workspaceApi: SessionApi<WorkspaceApi>,
    private val inviteApi: SessionApi<InviteApi>,
    private val signIns: SignIns,
    private val access: ChannelAccess = ChannelAccess(),
    private val tasks: TaskRepository? = null,
    private val closed: ClosedChannels? = null,
) : SignOutHook {
    val workspaces: Flow<List<Workspace>> =
        dao.observeAll().map { rows -> rows.map { Workspace(it.slug, it.name) } }.distinctUntilChanged()

    val current: Flow<Workspace?> =
        combine(workspaces, currentStore.slug) { list, slug -> list.firstOrNull { it.slug == slug } ?: list.firstOrNull() }
            .distinctUntilChanged()

    /** How often a workspace was chosen, the open one again too. */
    private var choices = 0

    /** Replaces the stored list with the server's; throws when the request fails. */
    suspend fun refresh() = signIns.bound {
        val askedAt = closed?.nextMoment() ?: 0
        val list = workspaceApi { workspaceList() }
        write {
            store(list)
            closed?.onWorkspaces(list.map { it.slug }.toSet(), askedAt)
        }
    }

    private suspend fun store(list: List<WorkspaceList200ResponseInner>) {
        noteIds()
        dao.replaceAll(list.mapIndexed { index, it -> WorkspaceEntity(it.slug, it.id.toString(), it.name, index) })
        val slug = currentStore.slug.value
        if (slug == null || list.none { it.slug == slug }) choose(list.firstOrNull()?.slug)
    }

    /** Before a row goes: a push names a refused workspace by its id only (UL-1100). A failure must not cost the list. */
    private suspend fun noteIds() {
        val closed = closed ?: return
        try {
            closed.onWorkspaceIds(dao.ids().associate { it.slug to it.id })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
    }

    /**
     * The server id of the workspace [slug] by the server's list, null when the user is not in it. It is added to the
     * stored list, and nothing else changes: [refresh] leaves the open workspace when the new list lacks it. Without a
     * stored list no workspace is open, and one alone would pass for all of them: then the whole list is stored.
     */
    suspend fun find(slug: String): String? = signIns.bound {
        val askedAt = closed?.nextMoment() ?: 0
        val list = workspaceApi { workspaceList() }
        write {
            closed?.onWorkspaces(list.map { it.slug }.toSet(), askedAt)
            // Looked at after the answer: the app's first load may have opened a workspace meanwhile.
            if (workspaces.first().isEmpty()) {
                store(list)
            } else {
                list.firstOrNull { it.slug == slug }?.let { dao.upsert(listOf(WorkspaceEntity(it.slug, it.id.toString(), it.name, dao.nextPosition()))) }
            }
        }
        list.firstOrNull { it.slug == slug }?.id?.toString()
    }

    /** The stored workspace with server id [id] (a push names it so, UL-520). */
    suspend fun slugOf(id: String): String? = dao.slugOf(id.lowercase())

    /** The server id of a stored workspace; null when the stored list lacks it. */
    suspend fun idOf(slug: String): String? = dao.idOf(slug)

    /** Switches to a workspace from the stored list, without asking the server. Null when that is not [isWanted] any more as its turn comes. */
    suspend fun switchTo(slug: String, isWanted: () -> Boolean = { true }): Int? = signIns.bound { write { if (isWanted()) choose(slug) else null } }

    /**
     * Takes back the [switchTo] that returned [choice] and that the screen never showed, unless another choice was made since,
     * also of the same workspace, or it [isAdopted] when its turn comes.
     */
    suspend fun undoSwitch(choice: Int, back: String, isAdopted: () -> Boolean) {
        // The end of a sign-in is a choice of its own: nothing is left to take back.
        signIns.boundOr(Unit) { write { if (choices == choice && !isAdopted()) choose(back) } }
    }

    /** The number of the choice. One at a time: in a write of the sign-in, or at its end. */
    private fun choose(slug: String?): Int {
        currentStore.set(slug)
        return ++choices
    }

    /** Switches to [slug] after the server confirms the user may open it, and away from it when it does not, if that [isWanted] still. */
    suspend fun select(slug: String, isWanted: () -> Boolean = { true }): WorkspaceResult = signIns.boundOr(WorkspaceResult.SignInEnded) {
        call {
            hearingWorkspace(tasks, slug) { workspaceApi { workspaceGetBySlug(slug) } }
            write { if (isWanted()) choose(slug) }
            WorkspaceResult.Success(slug)
        }.also { result ->
            if (result == WorkspaceResult.Forbidden || result == WorkspaceResult.NotFound) resetCurrent(isWanted)
        }
    }

    suspend fun create(name: String, slug: String): WorkspaceResult = call {
        val created = workspaceApi { workspaceCreate(WorkspaceCreateRequest(name = name.trim(), slug = slug.trim())) }
        write {
            dao.upsert(listOf(WorkspaceEntity(created.slug, created.id.toString(), created.name, dao.nextPosition())))
            choose(created.slug)
        }
        WorkspaceResult.Success(created.slug)
    }

    suspend fun previewInvite(token: String): Pair<InvitePreview?, WorkspaceResult> {
        var preview: InvitePreview? = null
        val result = call {
            val invite = inviteApi { invitePreview(InviteAcceptRequest(token)) }
            preview = InvitePreview(invite.workspaceName, invite.workspaceSlug, invite.role == "ADMIN")
            WorkspaceResult.Success(invite.workspaceSlug)
        }
        return preview to result
    }

    /** Joins (or finds the user already in) the invitation's workspace and switches to it. */
    suspend fun acceptInvite(token: String): WorkspaceResult = call {
        val answer = inviteApi { inviteAccept(InviteAcceptRequest(token)) }
        // At once: the lists that would show it may fail.
        access.noteEverywhere()
        write { pendingInvite.set(null) }
        // The new workspace comes from the server's list; offline right now, the switch still holds.
        try {
            refresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
        }
        write { choose(answer.workspaceSlug) }
        // JOINED and ALREADY_MEMBER end the same way: the user is in, and lands there.
        WorkspaceResult.Success(answer.workspaceSlug)
    }

    /** The account's workspaces go; a pending invitation stays, since signing in is how it is accepted. */
    override suspend fun onSignOut() {
        dao.clear()
        choose(null)
    }

    private suspend fun SignedIn.resetCurrent(isWanted: () -> Boolean) {
        val reset = write { if (isWanted()) choose(null) else null } ?: return
        try {
            refresh()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Another one may have been chosen meanwhile.
            write { if (choices == reset) choose(workspaces.first().firstOrNull()?.slug) }
        }
    }

    private suspend fun call(block: suspend SignedIn.() -> WorkspaceResult): WorkspaceResult = signIns.boundOr(WorkspaceResult.SignInEnded) {
        try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: HttpException) {
            errorResult(error.code(), error.response()?.errorBody()?.string())
        } catch (_: IOException) {
            WorkspaceResult.Offline
        }
    }

    companion object {
        fun errorResult(status: Int, body: String?): WorkspaceResult {
            val json = body?.let {
                try {
                    Serializer.kotlinxSerializationJson.parseToJsonElement(it) as? JsonObject
                } catch (_: IllegalArgumentException) {
                    null
                }
            }
            val code = json?.get("code")?.jsonPrimitive?.contentOrNull
            val issue = ((json?.get("issues") as? JsonArray)?.firstOrNull() as? JsonObject)?.get("code")?.jsonPrimitive?.contentOrNull
            return when (status) {
                // Not the api's word on the workspace.
                403 if isBareRefusal(status, code) -> WorkspaceResult.Unavailable
                404 if isBareRefusal(status, code) -> WorkspaceResult.Unavailable
                400 -> WorkspaceResult.Invalid(issue ?: code)
                403 -> WorkspaceResult.Forbidden
                404 -> WorkspaceResult.NotFound
                409 -> if (code == "workspace.slug_taken") WorkspaceResult.SlugTaken else WorkspaceResult.Invalid(issue ?: code)
                410 -> WorkspaceResult.InviteGone(code)
                else -> WorkspaceResult.Unavailable
            }
        }
    }
}
