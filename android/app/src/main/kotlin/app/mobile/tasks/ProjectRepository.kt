package app.mobile.tasks

import app.mobile.api.models.ProjectList200ResponseInner
import app.mobile.auth.SignOutHook
import app.mobile.realtime.ListTrust
import app.mobile.realtime.UnconfirmedLists
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/** One project of a workspace, as the task picker and later project screens need it (UL-635). */
/** [id] is what the message search asks by (UL-679). */
data class Project(val key: String, val name: String, val canCreateChannel: Boolean, val id: String = "")

/**
 * The workspace's projects in memory (UL-635). `ConversationRepository.refresh` fills them from the
 * same `projectList` answer whose channels it stores; tasks are not in Room, and neither are these.
 */
@Singleton
class ProjectRepository @Inject constructor() : SignOutHook {
    private data class Place(val signIn: Int, val slug: String)

    /** A refused creation of a channel, numbered among the list requests. */
    private data class Refusal(val request: Long, val gone: Boolean)

    /** [rows] as the server listed them, and what it [refused] since, by project. */
    private data class Listing(val rows: List<Project>? = null, val refused: Map<String, Refusal> = emptyMap()) {
        val forChannels: List<Project>?
            get() = rows?.filterNot { refused[it.key]?.gone == true }?.map { if (it.key in refused) it.copy(canCreateChannel = false) else it }
    }

    private val lock = Any()
    private val states = mutableMapOf<Place, MutableStateFlow<Listing>>()
    private val failures = mutableMapOf<Place, MutableStateFlow<Boolean>>()

    /** The newest request that brought rows, and the newest one that ended at all. */
    private val answered = mutableMapOf<Place, Long>()
    private val settled = mutableMapOf<Place, Long>()

    private val unconfirmed = UnconfirmedLists()

    /** See [UnconfirmedLists.connected]. */
    fun connected(scope: CoroutineScope, shown: String?, asked: Long) = unconfirmed.connected(scope, shown, asked)

    fun opened(slug: String) = unconfirmed.opened(slug)

    fun disconnected() = unconfirmed.disconnected()

    /** Null until a list of this sign-in and workspace was read, and again while that one is hidden since a connect. */
    fun observe(signIn: Int, slug: String): Flow<List<Project>?> {
        val state = state(signIn, slug)
        // As they are now: the rows are there before they are shown again.
        return combine(state, unconfirmed.of(slug)) { _, _ -> state.value.rows?.takeIf { unconfirmed.now(slug) == ListTrust.SHOWN } }.distinctUntilChanged()
    }

    /**
     * The same for the chats: without the project, or the right to create a channel, that a creation was refused for
     * (UL-619). The picker of the tasks goes on naming it: what shows there is for [TaskAccess]. Whether the chats show at all after a connect is for
     * their own list; a "New channel" that is open keeps its project.
     */
    fun observeForChannels(signIn: Int, slug: String): Flow<List<Project>?> = state(signIn, slug).map { it.forChannels }.distinctUntilChanged()

    /** Whether the newest read of this workspace's project list failed, whatever became of the chats read with it. */
    fun observeFailure(signIn: Int, slug: String): Flow<Boolean> =
        combine(failureState(signIn, slug), unconfirmed.of(slug)) { failed, trust -> failed || trust == ListTrust.FAILED }.distinctUntilChanged()

    /** The current rows once, null until a list was read. */
    fun current(signIn: Int, slug: String): List<Project>? = state(signIn, slug).value.rows

    /** See [observeForChannels]. */
    fun currentForChannels(signIn: Int, slug: String): List<Project>? = state(signIn, slug).value.forChannels

    /**
     * Replaces the projects of one workspace with the full answer to [request] (they are numbered in the order they
     * started); false when a later one was answered first.
     */
    fun replace(signIn: Int, slug: String, request: Long, projects: List<ProjectList200ResponseInner>): Boolean = synchronized(lock) {
        val place = Place(signIn, slug)
        if (request < (answered[place] ?: 0)) return false
        answered[place] = request
        state(signIn, slug).update { former ->
            Listing(projects.map { Project(it.key, it.name, it.canCreateChannel, "${it.id}") }, former.refused.filterValues { it.request > request })
        }
        settle(place, request, failed = false)
        unconfirmed.answered(slug, request)
        true
    }

    /**
     * The server refused to create a channel in [projectKey] (UL-619): the right, or with [gone] the project, is not
     * shown in the chats until a list asked later than [request] says otherwise.
     */
    fun revoke(signIn: Int, slug: String, request: Long, projectKey: String, gone: Boolean): Unit = synchronized(lock) {
        val place = Place(signIn, slug)
        if (request < (answered[place] ?: 0)) return
        state(signIn, slug).update { it.copy(refused = it.refused + (projectKey to Refusal(request, gone))) }
    }

    /** The project list of [request] could not be read. */
    fun noteFailure(signIn: Int, slug: String, request: Long) = synchronized(lock) {
        settle(Place(signIn, slug), request, failed = true)
        unconfirmed.failed(slug, request)
    }

    /** Only the newest request says whether the list could be read. */
    private fun settle(place: Place, request: Long, failed: Boolean) {
        if (request < (settled[place] ?: 0)) return
        settled[place] = request
        failureState(place.signIn, place.slug).value = failed
    }

    override suspend fun onSignOut() {
        synchronized(lock) {
            states.clear()
            failures.clear()
            answered.clear()
            settled.clear()
            unconfirmed.clear()
        }
    }

    private fun state(signIn: Int, slug: String): MutableStateFlow<Listing> = synchronized(lock) {
        states.getOrPut(Place(signIn, slug)) { MutableStateFlow(Listing()) }
    }

    private fun failureState(signIn: Int, slug: String): MutableStateFlow<Boolean> = synchronized(lock) {
        failures.getOrPut(Place(signIn, slug)) { MutableStateFlow(false) }
    }
}
