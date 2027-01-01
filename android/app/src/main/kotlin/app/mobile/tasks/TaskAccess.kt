package app.mobile.tasks

import app.mobile.auth.SignedIn
import app.mobile.chats.peekCode
import retrofit2.HttpException

/** Codes of a 403 that are about the account, the session or the platform, never about the place that was asked for. */
private val OF_ACCOUNT = listOf("auth.", "platform.", "impersonation.")

/** Codes of a refusal of the message that a task is made from or linked to: the project itself stays open. */
private val OF_MESSAGE = listOf("task.source_message_forbidden", "task.link_message_forbidden")

internal fun isOfAccount(code: String?): Boolean = OF_ACCOUNT.any { code?.startsWith(it) == true }

internal fun HttpException.isOfAccount(): Boolean = code() == 403 && isOfAccount(peekCode())

/**
 * Something before the api answered, as a proxy or a deploy: the api gives each 403 and 404 a [code]. It decides nothing, as a 5xx, and the
 * api may have done what it was asked.
 */
internal fun isBareRefusal(status: Int?, code: String?): Boolean = (status == 403 || status == 404) && code.isNullOrBlank()

/** The api refused the reader the place that was asked for. The one rule for workspaces, projects and channels; which of them it was, the callers tell by the [code]. */
internal fun isRefusal(status: Int?, code: String?): Boolean = (status == 403 || status == 404) && !isBareRefusal(status, code) && !isOfAccount(code)

internal fun HttpException.isRefusal(): Boolean = isRefusal(code(), peekCode())

/** The answer to a read of a whole workspace says that the reader is not in it. */
internal fun HttpException.refusesWorkspace(): Boolean = isRefusal()

/** The same of a request that also names other people, or asks for a right: only the workspace's own "not found" is about the reader. */
internal fun Throwable.namesNoWorkspace(): Boolean = this is HttpException && code() == 404 && peekCode() == "workspace.not_found"

/**
 * What the answer to a request in a project says of the reader's place in it; null when it says nothing. Who may read the
 * tasks of a project may also write them, so a refused write counts too. A task that is not there leaves the project open.
 */
internal fun projectLossOf(error: Throwable): TaskFailure? =
    if (error is HttpException && error.peekCode() in OF_MESSAGE) null else TaskFailure.of(error).takeIf { it == TaskFailure.FORBIDDEN || it == TaskFailure.PROJECT_GONE }

/**
 * A request about the whole workspace [slug], whatever it is for: when it is refused, the tasks there close (UL-1095), and its chats (UL-1100).
 * Called outside of a `write`.
 */
internal suspend fun <T> SignedIn.hearingWorkspace(
    tasks: TaskRepository?,
    slug: String,
    isRefusal: (HttpException) -> Boolean = HttpException::refusesWorkspace,
    ask: suspend () -> T,
): T {
    val askedAt = tasks?.asking() ?: return ask()
    return try {
        ask()
    } catch (error: HttpException) {
        if (isRefusal(error)) write { tasks.closeWorkspace(slug, askedAt) }
        throw error
    }
}

/**
 * Whether the reader is let into one workspace and its projects, as far as the answers of a sign-in say (UL-1095). It
 * belongs to the sign-in like [UnsavedTasks], under the same lock: a visit to another workspace takes nothing back.
 *
 * All moments are of one counter. A question has the moment it was asked, a refusal also the one it was heard. A refusal of a
 * project closes unless the reader was let in by a question asked later than its own. One of the workspace closes always (UL-1100):
 * of two answers nobody knows which one the server gave last, and hiding too much costs one read. What is closed opens only by a question that
 * was asked after the last refusal was heard: what was on its way meanwhile can be older than the refusal, whichever was
 * asked first.
 */
internal class TaskAccess(private val now: () -> Long) {
    enum class Heard {
        /** Of a project only: the reader was let in by something asked later. Nothing closes, but some read has to say which is so. */
        OUTDATED,
        CLOSED,
        STILL_CLOSED,
    }

    private class Gate {
        var admitted = 0L
        var refused = 0L
        var heard = 0L
        var reason: TaskFailure? = null
        var losses = 0

        /** [always]: also when the reader was let in by something asked later. */
        fun refuse(reason: TaskFailure, askedAt: Long, now: () -> Long, always: Boolean = false): Heard {
            val wasClosed = this.reason != null
            // Also of one that closes nothing: of the two answers nobody knows which the server gave last, so what was asked for before this says nothing.
            heard = now()
            if (!always && !wasClosed && askedAt <= admitted) return Heard.OUTDATED
            losses += 1
            // The newer question has the reason, whichever is heard last.
            if (!wasClosed || askedAt >= refused) this.reason = reason
            refused = maxOf(askedAt, refused)
            return if (wasClosed) Heard.STILL_CLOSED else Heard.CLOSED
        }

        /** True when it opens. */
        fun admit(askedAt: Long): Boolean {
            admitted = maxOf(admitted, askedAt)
            if (reason == null || askedAt <= heard) return false
            reason = null
            return true
        }
    }

    private val workspace = Gate()
    private val projects = mutableMapOf<String, Gate>()

    private fun gate(projectKey: String) = projects.getOrPut(projectKey, ::Gate)

    val isRefused: Boolean get() = workspace.reason != null

    /** Why nothing of the project shows or is sent there, null while it is open. */
    fun block(projectKey: String): TaskFailure? = workspace.reason ?: projects[projectKey]?.reason

    /** The projects that some answer let the reader into and none took since: whichever a newer list lacks is lost. */
    fun open(): Set<String> = projects.filterValues { it.reason == null }.keys.toSet()

    /** The projects that are closed by themselves. */
    fun closed(): Map<String, TaskFailure> = buildMap { projects.forEach { (key, gate) -> gate.reason?.let { put(key, it) } } }

    /** How often the project was lost, by itself or with its workspace. It only grows, so an answer from before a loss is told by it. */
    fun losses(projectKey: String): Int = workspace.losses + (projects[projectKey]?.losses ?: 0)

    /** When the last refusal of the project was heard, also one that closed nothing, or with null of any project; 0 without one. What was asked for up to then says nothing of it. */
    fun lostAt(projectKey: String?): Long = if (projectKey == null) projects.values.maxOfOrNull { it.heard } ?: 0 else projects[projectKey]?.heard ?: 0

    /** Never [Heard.OUTDATED]. */
    fun refuseWorkspace(askedAt: Long): Heard = workspace.refuse(TaskFailure.WORKSPACE_GONE, askedAt, now, always = true)

    fun refuse(projectKey: String, reason: TaskFailure, askedAt: Long): Heard = gate(projectKey).refuse(reason, askedAt, now)

    fun admitWorkspace(askedAt: Long): Boolean = workspace.admit(askedAt)

    fun admit(projectKey: String, askedAt: Long): Boolean = gate(projectKey).admit(askedAt)
}
