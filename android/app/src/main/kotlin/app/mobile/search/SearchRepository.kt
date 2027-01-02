package app.mobile.search

import app.mobile.api.apis.SearchApi
import app.mobile.api.models.SearchMessages200Response
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.chats.ClosedChannels
import app.mobile.chats.ConversationRepository
import app.mobile.di.ApplicationScope
import app.mobile.projects.ProjectRefusal
import app.mobile.realtime.UnconfirmedRows
import app.mobile.tasks.TaskRepository
import app.mobile.tasks.hearingWorkspace
import app.mobile.tasks.namesNoWorkspace
import java.io.IOException
import java.time.ZoneId
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import retrofit2.HttpException

enum class SearchFailure {
    OFFLINE,

    /** The server did not finish in its time (`search.timeout`). */
    TIMEOUT,

    /** Over the limit of searches; see [SearchState.waitSeconds]. */
    RATE_LIMITED,
    WORKSPACE_GONE,
    FAILED,
}

/** The search of one workspace. */
data class SearchState(
    val slug: String? = null,
    /** The last query that was searched for, normalized; empty before the first one. */
    val query: String = "",
    val filters: SearchFilters = SearchFilters(),
    /** The loaded pages in the server's order; null until an answer of this search. */
    val hits: List<SearchHit>? = null,
    /** The hits come from the similarity fallback. */
    val approximate: Boolean = false,
    val hasMore: Boolean = false,
    val loading: Boolean = false,
    val loadingMore: Boolean = false,
    /** Of the first page. */
    val failure: SearchFailure? = null,
    /** Of "Show more"; the hits stay. */
    val moreFailure: SearchFailure? = null,
    /** While a 429 asks to wait: how long it asked for. Nothing is sent meanwhile. */
    val waitSeconds: Long? = null,
)

/**
 * The reader's message search (UL-679), in memory only, of the workspace on screen.
 *
 * A request is one object ([Request]): whatever makes it stale (another query, other filters, another workspace, a refusal, a connect, a sign-out)
 * drops it, and only the answer or error of the one that is current shows. A search goes out on the keyboard's Search and [DEBOUNCE_MS] after the
 * last letter. Nothing is sent while a 429 lasts, and nothing is repeated by itself.
 *
 * Hits of a channel that is lost go. A workspace that is refused shows nothing, and is searched again once it is open. After a connect the hits go by
 * [UnconfirmedRows]; the query and the filters always stay.
 */
@Singleton
class SearchRepository @Inject constructor(
    private val api: SessionApi<SearchApi>,
    private val signIns: SignIns,
    private val conversations: ConversationRepository,
    private val closed: ClosedChannels,
    @param:ApplicationScope private val scope: CoroutineScope,
    private val tasks: TaskRepository? = null,
) : SignOutHook {
    /** [pages]: how many the first read takes; for the next page it says nothing. */
    private class Request(val signIn: Int, val slug: String, val query: String, val filters: SearchFilters, val pages: Int)

    private val lock = Any()

    private val mutableState = MutableStateFlow(SearchState())
    val state: StateFlow<SearchState> = mutableState.asStateFlow()

    // All below under [lock].
    private var request: Request? = null
    private var asking: Job? = null
    private var cursor: String? = null

    /** Pages in [SearchState.hits], and those that the reader has of this search or asked for: what a reread takes. */
    private var loaded = 0
    private var wanted = 1
    private var typing: Job? = null
    private var rows: Job? = null
    private var rest: Job? = null
    private var isShown = false

    /** What was there is gone, and it is asked for when the screen is shown. */
    private var isStale = false

    /** The newest refusal of the workspace that is dealt with, and whether it is closed here. */
    private var bar = 0L
    private var isShut = false

    /** The projects on offer, null while they are not known. */
    private var offered: Set<String>? = null

    private var connects = conversations.connects.value.count

    private val doubt = UnconfirmedRows { isDue -> synchronized(lock) { if (isDue()) dropHits() } }

    private var value: SearchState
        get() = mutableState.value
        set(next) {
            mutableState.value = next
        }

    init {
        scope.launch { closed.workspaces.collect { synchronized(lock) { checkWorkspace() } } }
        scope.launch { closed.ids.collect { synchronized(lock) { prune() } } }
        scope.launch { conversations.storedLists.collect { synchronized(lock) { prune() } } }
        scope.launch {
            conversations.connects.collect { now ->
                synchronized(lock) {
                    if (now.count == connects) return@synchronized
                    connects = now.count
                    connected()
                }
            }
        }
    }

    // What the screen and its owner tell.

    /** The workspace on screen. Nothing of another one stays: not its query, its filters or its hits. */
    fun openWorkspace(slug: String?): Unit = synchronized(lock) {
        if (slug == value.slug) return
        drop()
        typing?.cancel()
        rows?.cancel()
        offered = null
        isStale = false
        isShut = false
        bar = 0
        wanted = 1
        value = SearchState(slug = slug, waitSeconds = value.waitSeconds)
        if (slug == null) return
        rows = scope.launch { conversations.observe(slug).collect { synchronized(lock) { prune() } } }
        checkWorkspace()
    }

    fun show(): Unit = synchronized(lock) {
        isShown = true
        checkWorkspace()
        if (isStale && value.query.isNotEmpty()) run()
    }

    fun hide(): Unit = synchronized(lock) { isShown = false }

    /** The field changed: it is searched for once the typing rests. An empty field keeps what is shown. */
    fun type(raw: String): Unit = synchronized(lock) {
        typing?.cancel()
        val query = normalizeQuery(raw)
        if (query.isEmpty() || query == value.query) return
        val slug = value.slug ?: return
        typing = scope.launch {
            delay(DEBOUNCE_MS)
            synchronized(lock) { if (typing === coroutineContext.job && value.slug == slug) search(query) }
        }
    }

    /** The keyboard's Search. */
    fun submit(raw: String): Unit = synchronized(lock) {
        typing?.cancel()
        val query = normalizeQuery(raw)
        if (query.isEmpty() || value.slug == null) return
        if (query == value.query && value.loading && value.hits == null) return
        // Nothing can be sent, and what is there is of this very search.
        if (query == value.query && value.waitSeconds != null && value.hits != null) return
        search(query)
    }

    /** What the reader chose in the filter sheet. */
    fun applyFilters(next: SearchFilters): Unit = synchronized(lock) {
        val kept = keep(next)
        if (kept == value.filters) return
        value = value.copy(filters = kept)
        wanted = 1
        if (value.query.isNotEmpty()) run()
    }

    /** The projects that are on offer now. A filter that lost its project goes, and what it narrowed is searched again. */
    fun offer(projectIds: Set<String>?): Unit = synchronized(lock) {
        offered = projectIds
        applyFilters(value.filters)
    }

    /** "Try again". A refused workspace comes back with the list of its chats only. */
    fun retry(): Unit = synchronized(lock) {
        checkWorkspace()
        val slug = value.slug ?: return
        if (closed.isRefusedWorkspace(slug)) {
            scope.launch {
                try {
                    conversations.refresh(slug)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // It stays closed, and can be asked for again.
                }
            }
        } else if (value.query.isNotEmpty()) {
            run()
        }
    }

    /** The next page, one at a time. */
    fun loadMore(): Unit = synchronized(lock) {
        checkWorkspace()
        val now = value
        val slug = now.slug ?: return
        val from = cursor ?: return
        if (now.hits == null || now.loading || now.loadingMore || now.waitSeconds != null) return
        val signIn = signIns.current ?: return
        val next = Request(signIn, slug, now.query, now.filters, pages = 1)
        request = next
        wanted = loaded + 1
        value = now.copy(loadingMore = true, moreFailure = null)
        send(next, from)
    }

    override suspend fun onSignOut(): Unit = synchronized(lock) {
        openWorkspace(null)
        rest?.cancel()
        value = SearchState()
    }

    // Under [lock].

    private fun search(query: String) {
        value = value.copy(query = query)
        wanted = 1
        run()
    }

    /** The first page. [isReread] is the same search asked again after a connect: its hits stay for a moment. */
    private fun run(isReread: Boolean = false) {
        checkWorkspace()
        drop(keepsDoubt = isReread)
        isStale = false
        if (!isReread) {
            cursor = null
            loaded = 0
            value = value.copy(hits = null, approximate = false, hasMore = false)
        }
        value = value.copy(failure = null, moreFailure = null)
        val slug = value.slug ?: return
        val signIn = signIns.current ?: return
        if (isShut) {
            value = value.copy(failure = SearchFailure.WORKSPACE_GONE)
            return
        }
        if (value.waitSeconds != null) {
            value = value.copy(failure = SearchFailure.RATE_LIMITED)
            return
        }
        val next = Request(signIn, slug, value.query, value.filters, wanted)
        request = next
        value = value.copy(loading = true)
        send(next, null)
    }

    /** What is out says nothing any more. */
    private fun drop(keepsDoubt: Boolean = false) {
        asking?.cancel()
        asking = null
        request = null
        if (!keepsDoubt) doubt.settle()
        value = value.copy(loading = false, loadingMore = false)
    }

    private fun dropHits() {
        // A next page that is out would stand alone.
        if (value.loadingMore) drop(keepsDoubt = true)
        cursor = null
        loaded = 0
        value = value.copy(hits = null, approximate = false, hasMore = false, moreFailure = null)
    }

    private fun checkWorkspace() {
        val slug = value.slug ?: return
        val refusedAt = closed.workspaceRefusedAt(slug)
        if (refusedAt > bar || (closed.isRefusedWorkspace(slug) && !isShut)) {
            bar = refusedAt
            isShut = true
            shut()
        }
        if (!isShut || closed.isRefusedWorkspace(slug)) return
        isShut = false
        value = value.copy(failure = null)
        if (value.query.isEmpty()) return
        if (isShown) run() else isStale = true
    }

    private fun shut() {
        drop()
        dropHits()
        if (value.query.isEmpty()) return
        isStale = true
        value = value.copy(failure = SearchFailure.WORKSPACE_GONE)
    }

    private fun connected() {
        checkWorkspace()
        if (value.query.isEmpty() || isShut) return
        if (!isShown) {
            drop()
            dropHits()
            value = value.copy(failure = null)
            isStale = true
            return
        }
        // Never true here: somebody looks at them.
        doubt.connected(scope, hasRows = value.hits != null, isShown = true)
        run(isReread = value.hits != null)
    }

    private fun isLost(channelId: String): Boolean = channelId.lowercase().let { it in closed.ids.value || conversations.isLost(it) }

    /** What the reader may not have any more goes, from the filters too. */
    private fun prune() {
        checkWorkspace()
        val hits = value.hits
        if (hits != null) value = value.copy(hits = hits.filterNot { isLost(it.channelId) })
        applyFilters(value.filters)
    }

    private fun keep(filters: SearchFilters): SearchFilters {
        // A refused workspace has all its channels closed, and nothing says which of them are lost: what was picked waits for it.
        if (isShut) return filters
        var kept = filters
        if (kept.projectId != null && offered?.contains(kept.projectId) == false) kept = kept.withProject(null)
        if (kept.channelId?.let(::isLost) == true) kept = kept.copy(channelId = null)
        return kept
    }

    // The requests.

    private fun send(sent: Request, from: String?) {
        val job = scope.launch(start = CoroutineStart.LAZY) { ask(sent, from) }
        asking = job
        job.start()
    }

    private suspend fun ask(sent: Request, from: String?) = signIns.boundOr(Unit, sent.signIn) {
        val answer = try {
            Result.success(hearingWorkspace(tasks, sent.slug, { it.namesNoWorkspace() }) { if (from == null) readPages(sent) else Read(readPage(sent, from, PAGE_SIZE), 1) })
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (ended: SignInChangedException) {
            throw ended
        } catch (error: Exception) {
            Result.failure(error)
        }
        val error = answer.exceptionOrNull()
        val refusal = (error as? HttpException)?.let(::ProjectRefusal)
        write {
            synchronized(lock) {
                // The limit is the reader's, whichever search met it.
                refusal?.waitMs?.let(::holdBack)
                checkWorkspace()
                if (request !== sent) return@synchronized
                request = null
                asking = null
                value = value.copy(loading = false, loadingMore = false)
                val read = answer.getOrNull()
                val page = read?.page
                if (page == null) {
                    fail(failureOf(error, refusal), isMore = from != null)
                    return@synchronized
                }
                val found = page.items.map(::searchHitOf).filterNot { isLost(it.channelId) }.distinctBy { it.id }
                val shown = if (from == null) emptyList() else value.hits.orEmpty()
                val ids = shown.mapTo(mutableSetOf()) { it.id }
                if (from == null) doubt.settle()
                cursor = page.nextCursor
                loaded = if (from == null) read.pages else loaded + read.pages
                value = value.copy(
                    hits = shown + found.filterNot { it.id in ids },
                    approximate = if (from == null) page.approximate else value.approximate,
                    hasMore = page.nextCursor != null,
                )
            }
        }
    }

    /** What came of a request, and how many pages of [PAGE_SIZE] it stands for. */
    private class Read(val page: SearchMessages200Response, val pages: Int)

    private suspend fun SignedIn.readPage(sent: Request, from: String?, size: Int): SearchMessages200Response {
        val filters = sent.filters
        val (after, before) = filters.apiInterval(ZoneId.systemDefault())
        return api {
            searchMessages(
                sent.slug, sent.query, cursor = from, limit = "$size",
                projectId = filters.projectId?.let(UUID::fromString),
                channelIds = filters.channelId?.let { listOf(UUID.fromString(it)) },
                authorId = filters.authorId?.let(UUID::fromString),
                from = after, to = before,
            )
        }
    }

    /**
     * The first [Request.pages] pages as one answer: nothing of them shows before all are in. They are asked for in the largest size the server takes,
     * so that a long list stays within the limit of searches.
     */
    private suspend fun SignedIn.readPages(sent: Request): Read {
        val total = sent.pages * PAGE_SIZE
        var asked = minOf(total, LARGEST_PAGE)
        var page = readPage(sent, null, asked)
        val items = page.items.toMutableList()
        val approximate = page.approximate
        while (asked < total) {
            val from = page.nextCursor ?: break
            val size = minOf(total - asked, LARGEST_PAGE)
            page = readPage(sent, from, size)
            items += page.items
            asked += size
        }
        return Read(SearchMessages200Response(approximate, items, page.nextCursor), (asked + PAGE_SIZE - 1) / PAGE_SIZE)
    }

    private fun failureOf(error: Throwable?, refusal: ProjectRefusal?): SearchFailure = when {
        refusal == null -> if (error is IOException) SearchFailure.OFFLINE else SearchFailure.FAILED
        refusal.status == 429 -> SearchFailure.RATE_LIMITED
        refusal.isWorkspaceGone -> SearchFailure.WORKSPACE_GONE
        refusal.code == "search.timeout" -> SearchFailure.TIMEOUT
        else -> SearchFailure.FAILED
    }

    private fun fail(failure: SearchFailure, isMore: Boolean) {
        if (isMore && failure != SearchFailure.WORKSPACE_GONE) {
            value = value.copy(moreFailure = failure)
            return
        }
        doubt.settle()
        dropHits()
        value = value.copy(failure = failure)
    }

    private fun holdBack(waitMs: Long) {
        rest?.cancel()
        value = value.copy(waitSeconds = (waitMs + 999) / 1_000)
        rest = scope.launch {
            delay(waitMs)
            synchronized(lock) { if (rest === coroutineContext.job) value = value.copy(waitSeconds = null) }
        }
    }

    companion object {
        /** Typing stays under the server's 10 searches in 5 seconds with this. */
        const val DEBOUNCE_MS = 800L
        const val PAGE_SIZE = 20

        /** `SEARCH_PAGE_LIMIT` of the server's contract. */
        const val LARGEST_PAGE = 50
    }
}
