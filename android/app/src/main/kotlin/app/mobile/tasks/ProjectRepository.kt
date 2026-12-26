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

    /** Null until a list of this sign-in and workspace was read. */
    fun observe(signIn: Int, slug: String): Flow<List<Project>?> = state(signIn, slug).map { it }

    /** The current rows once, null until a list was read. */
    fun current(signIn: Int, slug: String): List<Project>? = state(signIn, slug).value

    /** Replaces the projects of one workspace with the full answer. */
    fun replace(signIn: Int, slug: String, projects: List<ProjectList200ResponseInner>) {
        state(signIn, slug).value = projects.map { Project(it.key, it.name, it.canCreateChannel) }
    }

    override suspend fun onSignOut() {
        synchronized(lock) { states.clear() }
    }

    private fun state(signIn: Int, slug: String): MutableStateFlow<List<Project>?> = synchronized(lock) {
        states.getOrPut(Place(signIn, slug)) { MutableStateFlow(null) }
    }
}
