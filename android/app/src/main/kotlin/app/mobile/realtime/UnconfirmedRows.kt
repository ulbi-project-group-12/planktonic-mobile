package app.mobile.realtime

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.launch

/**
 * The one rule for what a list shows after a connect (UL-1122), that of `unconfirmed-data.ts` of the web. What was missed without a connection is unknown,
 * a lost access too:
 *
 * - The rows of before stay [LIMIT_MS] at most, and a page where the person reads or types [PAGE_LIMIT_MS], for a healthy connection to swap the new ones in unseen. Connects one after another share the first one's time.
 * - They go at once when the read that follows fails, or when nobody looks at them.
 * - Without a connection they stay until a read fails.
 * - Only a whole read that was asked for after the last connect brings rows back: no event, no older page and no late answer.
 *
 * What the server refuses goes by its own and stricter rules. Each list has one of these, calls it under its own lock, and lets its rows go where told to:
 * by a true, or by [onLimit], which takes the lock itself and asks there whether it is still due.
 */
internal class UnconfirmedRows(private val limitMs: Long = LIMIT_MS, private val onLimit: (isDue: () -> Boolean) -> Unit) {
    private var limit: Job? = null

    /** The rows are from before the last connect. */
    val isInDoubt: Boolean get() = limit != null

    /** True: the rows go now. */
    fun connected(scope: CoroutineScope, hasRows: Boolean, isShown: Boolean): Boolean {
        if (!hasRows || !isShown) {
            settle()
            return hasRows
        }
        if (limit == null) {
            limit = scope.launch {
                delay(limitMs)
                val mine = coroutineContext.job
                onLimit { (limit === mine).also { if (it) limit = null } }
            }
        }
        return false
    }

    /** A whole read failed that was asked for after the last connect. True: the rows go with it. */
    fun failed(isLive: Boolean): Boolean = (isInDoubt || !isLive).also { if (it) settle() }

    /** A whole read that was asked for after the last connect is in, or the rows went in another way. */
    fun settle() {
        limit?.cancel()
        limit = null
    }

    companion object {
        /** `CONFIRM_LIMIT_MS` of the web (UL-1113). */
        const val LIMIT_MS = 2_000L

        /** `PAGE_CONFIRM_LIMIT_MS` of the web (UL-1127). */
        const val PAGE_LIMIT_MS = 10_000L
    }
}

/**
 * The same for the lists of whole workspaces whose reads are numbered: those of the chats and of the projects. Their rows stay where they are, since an open
 * conversation or task is named by them, and a list asks [of] whether it may show them. Only the workspace on screen has the time of [UnconfirmedRows]; of
 * any other nothing shows before it was read again. Without a connection a failed read hides nothing that was not in doubt: the stored chats are for that (UL-516).
 */
internal class UnconfirmedLists {
    /**
     * What was asked for up to the number [since] says nothing; [waiting] has its time still. While nobody knows which workspace is on screen, any that showed
     * [before] has it. Without a connection nobody reads what is hidden: it has failed.
     */
    private data class Doubt(
        val since: Long = -1, val waiting: String? = null, val answered: Map<String, Long> = emptyMap(), val failed: Set<String> = emptySet(), val before: Doubt? = null,
        val isLive: Boolean = true,
    ) {
        fun hides(slug: String): Boolean = (answered[slug] ?: 0) <= since && slug != waiting && (slug in failed || before?.hides(slug) != false)
    }

    private val lock = Any()
    private val doubt = MutableStateFlow(Doubt())
    private val rows = UnconfirmedRows { isDue -> synchronized(lock) { if (isDue()) doubt.update { it.copy(waiting = null, before = null) } } }

    /** [shown] is the workspace on screen, null until [opened] tells it; [asked] is the number of the last read before the connect. */
    fun connected(scope: CoroutineScope, shown: String?, asked: Long): Unit = synchronized(lock) {
        val now = doubt.value
        // The time of a connect whose workspace is not known goes on for any.
        if (shown != null && now.before == null && now.waiting != shown) rows.settle()
        val waiting = shown?.takeUnless(now::hides)
        rows.connected(scope, hasRows = shown == null || waiting != null, isShown = true)
        doubt.value = Doubt(asked, waiting, now.answered, before = now.takeIf { shown == null })
    }

    /** The reads of the connect ended with it. */
    fun disconnected(): Unit = synchronized(lock) { doubt.update { it.copy(isLive = false) } }

    /** The workspace on screen was not known at the connect: [slug] has what is left of its time, and the others have none. */
    fun opened(slug: String): Unit = synchronized(lock) {
        val now = doubt.value
        if (now.before != null) doubt.value = now.copy(waiting = slug.takeUnless(now::hides), before = null)
    }

    /** The answer to the read number [request] is what the list shows from now on. */
    fun answered(slug: String, request: Long): Unit = synchronized(lock) {
        val now = doubt.value
        val isNews = request > now.since
        if (isNews && slug == now.waiting) rows.settle()
        doubt.value = now.copy(
            waiting = now.waiting.takeUnless { isNews && it == slug },
            answered = now.answered + (slug to maxOf(request, now.answered[slug] ?: 0)),
            failed = if (isNews) now.failed - slug else now.failed,
        )
    }

    fun failed(slug: String, request: Long): Unit = synchronized(lock) {
        val now = doubt.value
        if (request <= now.since) return
        if (slug == now.waiting) rows.settle()
        doubt.value = now.copy(waiting = now.waiting.takeUnless { it == slug }, failed = now.failed + slug)
    }

    /** Whether the rows of [slug] show. */
    fun of(slug: String): Flow<ListTrust> = doubt.map { trust(it, slug) }.distinctUntilChanged()

    fun now(slug: String): ListTrust = trust(doubt.value, slug)

    private fun trust(now: Doubt, slug: String) = if (!now.hides(slug)) ListTrust.SHOWN else if (slug in now.failed || !now.isLive) ListTrust.FAILED else ListTrust.AWAITED

    fun clear(): Unit = synchronized(lock) {
        rows.settle()
        doubt.value = Doubt()
    }
}

/** [SHOWN], or hidden since a connect: the read is [AWAITED], or it [FAILED]. */
enum class ListTrust { SHOWN, AWAITED, FAILED }
