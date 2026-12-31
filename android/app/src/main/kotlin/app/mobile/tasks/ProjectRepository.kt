package app.mobile.tasks

import app.mobile.api.models.ProjectList200ResponseInner
import app.mobile.auth.SignOutHook
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton

/** One project of a workspace, as the task picker and later project screens need it (UL-635). */
data class Project(val key: String, val name: String, val canCreateChannel: Boolean)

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

    /** Null until a list of this sign-in and workspace was read. */
    fun observe(signIn: Int, slug: String): Flow<List<Project>?> = state(signIn, slug).map { it.rows }.distinctUntilChanged()

    /**
     * The same for the chats: without the project, or the right to create a channel, that a creation was refused for
     * (UL-619). The picker of the tasks goes on naming it: what shows there is for [TaskAccess].
     */
    fun observeForChannels(signIn: Int, slug: String): Flow<List<Project>?> = state(signIn, slug).map { it.forChannels }.distinctUntilChanged()

    /** Whether the newest read of this workspace's project list failed, whatever became of the chats read with it. */
    fun observeFailure(signIn: Int, slug: String): Flow<Boolean> = failureState(signIn, slug).map { it }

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
            Listing(projects.map { Project(it.key, it.name, it.canCreateChannel) }, former.refused.filterValues { it.request > request })
        }
        settle(place, request, failed = false)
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
    fun noteFailure(signIn: Int, slug: String, request: Long) = synchronized(lock) { settle(Place(signIn, slug), request, failed = true) }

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
        }
    }

    private fun state(signIn: Int, slug: String): MutableStateFlow<Listing> = synchronized(lock) {
        states.getOrPut(Place(signIn, slug)) { MutableStateFlow(Listing()) }
    }

    private fun failureState(signIn: Int, slug: String): MutableStateFlow<Boolean> = synchronized(lock) {
        failures.getOrPut(Place(signIn, slug)) { MutableStateFlow(false) }
    }
}
