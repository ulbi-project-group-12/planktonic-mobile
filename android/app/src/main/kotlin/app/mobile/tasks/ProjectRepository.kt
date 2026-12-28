package app.mobile.tasks

import app.mobile.api.models.ProjectList200ResponseInner
import app.mobile.auth.SignOutHook
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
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

    private val lock = Any()
    private val states = mutableMapOf<Place, MutableStateFlow<List<Project>?>>()
    private val failures = mutableMapOf<Place, MutableStateFlow<Boolean>>()

    /** The newest request that brought rows, and the newest one that ended at all. */
    private val answered = mutableMapOf<Place, Long>()
    private val settled = mutableMapOf<Place, Long>()

    /** Null until a list of this sign-in and workspace was read. */
    fun observe(signIn: Int, slug: String): Flow<List<Project>?> = state(signIn, slug).map { it }

    /** Whether the newest read of this workspace's project list failed, whatever became of the chats read with it. */
    fun observeFailure(signIn: Int, slug: String): Flow<Boolean> = failureState(signIn, slug).map { it }

    /** The current rows once, null until a list was read. */
    fun current(signIn: Int, slug: String): List<Project>? = state(signIn, slug).value

    /**
     * Replaces the projects of one workspace with the full answer to [request] (they are numbered in the order they
     * started); false when a later one was answered first.
     */
    fun replace(signIn: Int, slug: String, request: Long, projects: List<ProjectList200ResponseInner>): Boolean = synchronized(lock) {
        val place = Place(signIn, slug)
        if (request < (answered[place] ?: 0)) return false
        answered[place] = request
        state(signIn, slug).value = projects.map { Project(it.key, it.name, it.canCreateChannel) }
        settle(place, request, failed = false)
        true
    }

    /**
     * The server refused to create a channel in [projectKey] (UL-619): the right, or with [gone] the project, is not
     * shown until a list asked later than [request] says otherwise. Returns the projects that are left.
     */
    fun revoke(signIn: Int, slug: String, request: Long, projectKey: String, gone: Boolean): List<Project>? = synchronized(lock) {
        val place = Place(signIn, slug)
        if (request < (answered[place] ?: 0)) return null
        val rows = state(signIn, slug).value ?: return null
        answered[place] = request
        val left = if (gone) {
            rows.filterNot { it.key == projectKey }
        } else {
            rows.map { if (it.key == projectKey) it.copy(canCreateChannel = false) else it }
        }
        state(signIn, slug).value = left
        left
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

    private fun state(signIn: Int, slug: String): MutableStateFlow<List<Project>?> = synchronized(lock) {
        states.getOrPut(Place(signIn, slug)) { MutableStateFlow(null) }
    }

    private fun failureState(signIn: Int, slug: String): MutableStateFlow<Boolean> = synchronized(lock) {
        failures.getOrPut(Place(signIn, slug)) { MutableStateFlow(false) }
    }
}
