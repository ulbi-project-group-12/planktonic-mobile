package app.mobile.chats

import app.mobile.api.apis.WorkspaceApi
import app.mobile.auth.SessionApi
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.di.ApplicationScope
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.hearingWorkspace
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import retrofit2.HttpException

/**
 * Who of the open workspace is online now (UL-598), in memory only: the snapshot read after each connect's catch-up,
 * then `presence:changed`. Known only while the events come; otherwise nobody is said to be online, and nobody is ever
 * said to be offline.
 *
 * What was asked for or heard later wins. A failed read is repeated once, when what the catch-up of the connect had
 * missed as well is there ([recovered]), else by the next connect. After a 403 or 404, of this read or of the lists, it
 * is read again once the server has answered a list that was asked for later.
 */
@Singleton
class PresenceRepository @Inject constructor(
    private val workspaceApi: SessionApi<WorkspaceApi>,
    private val signIns: SignIns,
    @ApplicationScope private val scope: CoroutineScope,
    private val tasks: TaskRepository? = null,
) : SignOutHook {
    /** The read that is out; an answer of another one is dropped. */
    private class Reading {
        /** The place of its last request in [questions]. */
        var asked = 0L
        var isSecond = false
    }

    /** What is known of one person beside the snapshots, of the place [at] in [questions]. */
    private class News(val isOnline: Boolean, val at: Long, val isEvent: Boolean)

    private val lock = Any()
    private val mutableOnline = MutableStateFlow<Set<String>?>(null)

    /** Ids in lower case; null while it is not known. */
    val online: StateFlow<Set<String>?> = mutableOnline.asStateFlow()

    private var slug: String? = null

    /** The connection is up and its catch-up over. */
    private var live = false
    private var reading: Reading? = null

    /** By lower case id. It goes over the snapshots that were asked for before. */
    private val news = mutableMapOf<String, News>()

    /** [recovered] came for this workspace on this connection: a read that fails is made once more. */
    private var isServerBack = false

    /** The one read more of this connection is used up. */
    private var hasRecovered = false

    /** Snapshots and lists in the order they were asked for, and events in the order they came. */
    private var questions = 0L

    /** The last question about this workspace that was answered, that brought [online], and that was refused. */
    private var answered = 0L
    private var snapshotAsked = 0L
    private var refused: Long? = null

    /** The workspace on screen; null when there is none. */
    fun open(slug: String?): Unit = synchronized(lock) {
        if (slug == this.slug) return
        this.slug = slug
        answered = 0
        isServerBack = false
        read()
    }

    fun connected() = synchronized(lock) {
        live = true
        read()
    }

    /** The events stopped: what was known is no longer so. */
    fun disconnected() = synchronized(lock) {
        live = false
        isServerBack = false
        hasRecovered = false
        forget()
    }

    /** The server answers again for the workspace [slug], which the connect found failing. */
    fun recovered(slug: String): Unit = synchronized(lock) {
        // [live]: one that lands just before CONNECTED must not use up the one read of the new connection.
        if (!live || slug != this.slug) return
        isServerBack = true
        readOnceMore()
    }

    /** Under [lock]. A read that is out answers first, and after a refusal only a list starts one. */
    private fun readOnceMore() {
        if (!isServerBack || hasRecovered || reading != null || mutableOnline.value != null || refused != null) return
        hasRecovered = true
        read()
    }

    /** `presence:changed`. Nothing is learned from it while the rest is unknown. */
    fun apply(userId: String, isOnline: Boolean) = synchronized(lock) {
        learn(userId, News(isOnline, at = ++questions, isEvent = true))
    }

    /** Under [lock]. */
    private fun learn(userId: String, new: News) {
        val id = userId.lowercase()
        if (news[id].let { it != null && it.at > new.at }) return
        news[id] = new
        if (new.at > snapshotAsked) mutableOnline.value = mutableOnline.value?.let { if (new.isOnline) it + id else it - id }
    }

    /** A list of a workspace is about to be asked for; the answer goes with [listAnswered] or [listRefused]. */
    fun listAsked(): Long = synchronized(lock) { ++questions }

    /**
     * One list of those of [asked] says that [people] left the workspace, whatever becomes of the others. The events
     * about them no longer come, so what is known of them would be out of date if they returned.
     */
    fun peopleLeft(slug: String, asked: Long, people: List<String>): Unit = synchronized(lock) {
        if (slug == this.slug) people.forEach { learn(it, News(isOnline = false, at = asked, isEvent = false)) }
    }

    /** The lists of [asked] were read, all of them. */
    fun listAnswered(slug: String, asked: Long): Unit = synchronized(lock) {
        if (slug != this.slug) return
        answered = maxOf(answered, asked)
        if (refused.let { it != null && it < asked }) read()
    }

    /** The server refused the list of [asked]: the events about the workspace's people stop too. */
    fun listRefused(slug: String, asked: Long): Unit = synchronized(lock) {
        if (slug != this.slug || asked < answered) return
        mutableOnline.value = null
        // A snapshot asked for later may still say that the user is in.
        if (reading.let { it != null && it.asked < asked }) reading = null
        refused = maxOf(refused ?: 0, asked)
    }

    override suspend fun onSignOut() = synchronized(lock) { forget() }

    /** Under [lock]. */
    private fun forget() {
        mutableOnline.value = null
        reading = null
        refused = null
        // The next snapshot is asked for later than all of it.
        news.clear()
    }

    /** Under [lock]: reads the snapshot anew, if anything can come of it. */
    private fun read() {
        forget()
        val slug = slug ?: return
        val signIn = signIns.current ?: return
        if (!live) return
        val next = Reading().also { it.asked = ++questions }
        reading = next
        scope.launch {
            do {
                val answer = ask(slug, signIn)
            } while (settle(next, answer))
        }
    }

    private suspend fun ask(slug: String, signIn: Int): Result<Set<String>> = try {
        val answer = signIns.bound(signIn) { hearingWorkspace(tasks, slug) { workspaceApi { workspaceGetPresence(slug) } } }
        Result.success(answer.onlineUserIds.mapTo(mutableSetOf()) { it.toString() })
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (error: Exception) {
        Result.failure(error)
    }

    /**
     * Whether [reading] is to ask once more: its answer may be older than an event that came meanwhile. What comes
     * during that second request is applied over its answer, or a busy workspace would be read without end.
     */
    private fun settle(reading: Reading, answer: Result<Set<String>>): Boolean = synchronized(lock) {
        if (this.reading !== reading) return false
        val ids = answer.getOrElse { failure ->
            val isRefusal = failure is HttpException && failure.code() in REFUSALS
            val refusal = if (isRefusal) reading.asked else refused
            forget()
            refused = refusal
            // A list asked for later has said that the user is in.
            if (isRefusal && answered > reading.asked) read()
            readOnceMore()
            return false
        }
        answered = maxOf(answered, reading.asked)
        val newer = news.filterValues { it.at > reading.asked }
        if (!reading.isSecond && newer.values.any { it.isEvent }) {
            reading.isSecond = true
            reading.asked = ++questions
            return true
        }
        forget()
        snapshotAsked = reading.asked
        news += newer
        mutableOnline.value = ids - newer.keys + newer.filterValues { it.isOnline }.keys
        false
    }

    internal companion object {
        /** The server says that the user is not in the workspace. */
        val REFUSALS = setOf(403, 404)
    }
}
