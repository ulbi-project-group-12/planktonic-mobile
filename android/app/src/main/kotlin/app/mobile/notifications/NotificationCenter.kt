package app.mobile.notifications

import app.mobile.api.apis.NotificationsApi
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.di.ApplicationScope
import app.mobile.files.UploadApiException
import app.mobile.tasks.TaskPlaques
import app.mobile.tasks.TaskRepository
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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import retrofit2.HttpException

/** The notifications of the signed-in person, from all their workspaces. */
data class NotificationListState(
    /** The newest first; null until a read succeeds. */
    val rows: List<NotificationRow>? = null,
    val loading: Boolean = false,
    /** The last read failed: [rows] may be out of date. */
    val failed: Boolean = false,
    val hasOlder: Boolean = false,
    val loadingOlder: Boolean = false,
    val olderFailed: Boolean = false,
)

/**
 * The notification centre (UL-671), in memory only. It is read when it comes on screen, when the reader asks, after a connect and when something that it
 * names was lost: all pages that are here, swapped in at once.
 *
 * A row names its channel or task only while the page that brought it was asked for after the last loss of the workspace, the project and the channel was
 * heard, as in "My work" (`MentionRepository`). One that was lost stays in its place and says that the reader can no longer see it; one read follows, and
 * only a later answer names it again. While the place is still closed here, a row that a later answer named does not show it either.
 *
 * What was missed without a connection is unknown: after a connect the rows wait [CONFIRM_MS] for a new answer, then they go, and at once when that read
 * fails or nobody looks.
 */
@Singleton
class NotificationCenter @Inject constructor(
    private val messages: MessageRepository,
    private val conversations: ConversationRepository,
    private val tasks: TaskRepository,
    private val notificationsApi: SessionApi<NotificationsApi>,
    private val signIns: SignIns,
    @ApplicationScope private val scope: CoroutineScope,
) : SignOutHook {
    /** [askedAt]: when its page was, by [TaskPlaques.asking]; [ledgerAt]: the same by the moments of the workspaces. */
    private class Row(val askedAt: Long, val ledgerAt: Long, val shown: NotificationRow)

    private class Reading(val at: Long, val isOlder: Boolean)

    private val ledger = messages.reactions
    private val closed = messages.closedChannels
    private val plaques = messages.plaques

    private val listState = MutableStateFlow(NotificationListState())
    val list: StateFlow<NotificationListState> = listState.asStateFlow()

    private val lock = Any()

    // All below under [lock].
    private var owner = signIns.current
    private var rows: List<Row>? = null
    private var cursor: UUID? = null
    private var pages = 0
    private var reading: Reading? = null
    private var isShown = false
    private var isWanted = false

    /** The reader waits for that read: no pause holds it back. */
    private var isAsked = false
    private var isOlderWanted = false
    private var failed = false
    private var olderFailed = false

    /** The rows are from before the last connect. */
    private var doubt: Job? = null

    /** What only an opened notification has heard: when, by the id of the row. Refusals come from the places that hear them all, see [isLost]. */
    private val losses = mutableMapOf<String, Long>()

    /** Closed channels and workspaces that rows were lost with: the list is read once they are open again. */
    private val cutChannels = mutableSetOf<String>()
    private val cutSlugs = mutableSetOf<String>()

    /** [TaskRepository.returnsOf] of the workspaces here, as far as it is dealt with. */
    private val returns = mutableMapOf<String, Long>()

    /** The server has asked for them (429). No read goes out by itself meanwhile. */
    private val pauses = mutableSetOf<Job>()

    /** The refusals (429) since a read was last answered. */
    private var limited = 0
    private var isLive = false

    /** When the server was found to answer again on this connection, see [recovered]. */
    private var recoveredAt = 0L

    init {
        scope.launch {
            merge(ledger.changes, plaques.changes, closed.ids, closed.workspaces, tasks.accessChanges, signIns.changes).collect { change {} }
        }
    }

    /** Everything goes through here: first what became of the sign-in and of the places, at the end what shows. Never a [SignedIn.write] in it. */
    private inline fun <T> change(block: () -> T): T = synchronized(lock) {
        checkOwner()
        checkPlaces()
        try {
            block()
        } finally {
            checkPlaces()
            show()
        }
    }

    /** [change] with the answer to a request of [signIn]; nothing changes once that sign-in is over. */
    private suspend fun land(signIn: Int, block: () -> Unit) = signIns.boundOr(Unit, signIn) { write { change(block) } }

    private fun checkOwner() {
        val now = signIns.current
        if (now == owner) return
        clear()
        owner = now
    }

    // What was lost.

    /**
     * Whoever asked: a refused workspace is told to `TaskRepository.closeWorkspace`, a project to `TaskRepository.projectRefused`, and a channel, also one of
     * which nothing is on this device, to [MessageRepository.noteRefused].
     */
    private fun isLost(row: Row): Boolean {
        if (row.askedAt <= (losses[row.shown.id] ?: 0)) return true
        val place = row.shown.place ?: return false
        if (closed.isOutdated(place.slug, row.ledgerAt)) return true
        if (place.channelId != null && row.askedAt <= plaques.refusedAt(place.channelId)) return true
        return place.isOfProject && row.askedAt <= tasks.lostAt(place.slug, place.projectKey)
    }

    private fun isShut(place: NotificationPlace) = closed.isRefusedWorkspace(place.slug) || (place.channelId != null && place.channelId in closed)

    private fun checkPlaces() {
        val lost = rows.orEmpty().filter { it.shown.text != it.shown.text.hidden && isLost(it) }
        if (lost.isNotEmpty()) {
            rows = rows?.map { if (it in lost) Row(it.askedAt, it.ledgerAt, it.shown.hidden) else it }
            val places = lost.mapNotNull { it.shown.place }
            cutSlugs += places.map { it.slug }.filter(closed::isRefusedWorkspace)
            cutChannels += places.mapNotNull { it.channelId }.filter { it in closed }
            // A closed one is read once it is open again. Any other may have been the reader's again by then.
            if (lost.any { row -> row.shown.place?.let(::isShut) != true }) wantList()
        }
        val isBack = cutSlugs.removeAll { !closed.isRefusedWorkspace(it) } or cutChannels.removeAll { it !in closed }
        // Nothing else tells that the reader sees something of a project again.
        val returned = returns.filter { (slug, known) -> tasks.returnsOf(slug) > known }.keys.toList()
        returned.forEach { returns[it] = tasks.returnsOf(it) }
        if (isBack || returned.isNotEmpty()) wantList()
    }

    /** Opening [row] has shown that what it is about is not there any more. */
    fun lose(row: NotificationRow): Unit = change { losses[row.id] = plaques.asking() }

    private fun drop() {
        doubt?.cancel()
        doubt = null
        // It goes on from rows that are not here any more, and would stand alone.
        if (reading?.isOlder == true) reading = null
        rows = null
        cursor = null
        pages = 0
        olderFailed = false
        isOlderWanted = false
        cutChannels.clear()
        cutSlugs.clear()
        returns.clear()
    }

    // The screen.

    /** The list came on screen, or the reader asks for it again. */
    fun open(): Unit = change {
        if (signIns.current == null) return
        isShown = true
        if (reading?.isOlder == false) return
        isAsked = true
        if (reading == null) read(isOlder = false)
    }

    fun close(): Unit = change { isShown = false }

    fun loadOlder(): Unit = change {
        when {
            cursor == null || reading?.isOlder == true -> Unit
            reading != null -> isOlderWanted = true
            else -> read(isOlder = true)
        }
    }

    // The connection, from its one owner.

    /** The catch-up of a connect is over. An answer to what was asked for before it says nothing. */
    fun connected(): Unit = change {
        isLive = true
        recoveredAt = 0
        reading = null
        if (!isShown) return drop()
        if (rows != null) {
            doubt?.cancel()
            doubt = scope.launch {
                delay(CONFIRM_MS)
                change {
                    if (doubt !== coroutineContext.job) return@change
                    drop()
                    // What waited for an older page that went with them.
                    readOn()
                }
            }
        }
        wantList()
    }

    fun disconnected(): Unit = change {
        isLive = false
        recoveredAt = 0
    }

    /** The server answers again, which the connect found failing: what failed here is read once more. */
    fun recovered(): Unit = change {
        if (!isLive) return
        recoveredAt = ledger.nextMoment()
        if (isShown && failed && reading == null) wantList()
    }

    // The reads.

    private fun wantList() {
        // Off screen nothing is asked. [open] reads, and after a read that is still out then this one follows.
        if (isShown && reading == null && (isAsked || pauses.isEmpty())) read(isOlder = false) else isWanted = true
    }

    /** Reads the next older page, or again all pages that are here. */
    private fun read(isOlder: Boolean) {
        val signIn = signIns.current ?: return
        val mine = Reading(ledger.nextMoment(), isOlder)
        reading = mine
        if (isOlder) {
            isOlderWanted = false
        } else {
            isWanted = false
            isAsked = false
        }
        val wanted = if (isOlder) 1 else pages.coerceAtLeast(1)
        var next = cursor.takeIf { isOlder }
        scope.launch {
            try {
                signIns.bound(signIn) {
                    val answer = mutableListOf<Row>()
                    var read = 0
                    do {
                        val askedAt = plaques.asking()
                        val ledgerAt = ledger.nextMoment()
                        val page = notificationsApi { notificationList(next, null) }
                        answer += placed(page.items.map(::notificationOf)).map { Row(askedAt, ledgerAt, it) }
                        next = page.nextCursor
                        read += 1
                    } while (next != null && read < wanted && synchronized(lock) { reading === mine })
                    write { change { land(mine, answer, next, read) } }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SignInChangedException) {
            } catch (error: Exception) {
                val answer = (error as? HttpException)?.let(UploadApiException::of)
                land(signIn) {
                    hold(answer)
                    fail(mine)
                }
            }
        }
    }

    /** With the projects of their channels, as the stored lists name them. */
    private suspend fun placed(page: List<NotificationRow>): List<NotificationRow> {
        val projects = mutableMapOf<String, String>()
        for (slug in page.mapNotNull { it.place?.takeIf { place -> place.channelId != null && place.isOfProject }?.slug }.toSet()) {
            try {
                conversations.observe(slug).first().forEach { row -> row.projectKey?.let { projects[row.id.lowercase()] = it } }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                // Room failed. A channel without a project counts as one of any project that is lost.
            }
        }
        return page.map { row -> row.place?.channelId?.let(projects::get)?.let { row.copy(place = row.place.copy(projectKey = it)) } ?: row }
    }

    private fun land(mine: Reading, answer: List<Row>, next: UUID?, read: Int) {
        if (reading !== mine) return
        reading = null
        limited = 0
        // An id is in the order of time and the cursor is one: a notification that came meanwhile moves no older page.
        rows = (if (mine.isOlder) rows.orEmpty() + answer else answer).distinctBy { it.shown.id }
        cursor = next
        pages = if (mine.isOlder) pages + 1 else read
        olderFailed = false
        if (!mine.isOlder) {
            failed = false
            doubt?.cancel()
            doubt = null
        }
        for (slug in answer.mapNotNull { it.shown.place?.slug }) returns.getOrPut(slug) { tasks.returnsOf(slug) }
        // What was lost while the answer was on its way is asked for by the same next read as what waited.
        checkPlaces()
        readOn()
    }

    private fun fail(mine: Reading) {
        if (reading !== mine) return
        reading = null
        if (mine.isOlder) olderFailed = true else failed = true
        if (!mine.isOlder && doubt != null) drop()
        if (recoveredAt > mine.at) isWanted = true
        readOn()
    }

    /** What waited for the read that has ended. */
    private fun readOn() {
        if (isWanted || isAsked) wantList()
        if (reading == null && isOlderWanted) if (cursor != null) read(isOlder = true) else isOlderWanted = false
    }

    /** After a 429 no read goes out by itself before the server's time, or after a pause that grows. What the reader presses does. */
    private fun hold(answer: UploadApiException?) {
        if (answer?.status != 429) return
        val wait = answer.retryAfterMs ?: (FIRST_PAUSE_MS shl limited.coerceAtMost(PAUSE_DOUBLINGS)).coerceAtMost(LONGEST_PAUSE_MS)
        limited += 1
        val pause = scope.launch(start = CoroutineStart.LAZY) {
            delay(wait)
            change {
                pauses -= coroutineContext.job
                if (pauses.isEmpty() && isWanted && reading == null) wantList()
            }
        }
        pauses += pause
        pause.start()
    }

    private fun show() {
        val isOnItsWay = isShown && (isWanted || isAsked) && pauses.isEmpty()
        listState.value = NotificationListState(
            rows = rows?.map { row -> if (row.shown.place?.let(::isShut) == true) row.shown.hidden else row.shown },
            loading = reading?.isOlder == false || isOnItsWay,
            // Also when nothing is here and the read has to wait for a pause.
            failed = failed || (rows == null && reading == null && isWanted && pauses.isNotEmpty()),
            hasOlder = cursor != null,
            loadingOlder = reading?.isOlder == true || isOlderWanted,
            olderFailed = olderFailed,
        )
    }

    override suspend fun onSignOut(): Unit = change(::clear)

    private fun clear() {
        drop()
        reading = null
        isShown = false
        isWanted = false
        isAsked = false
        failed = false
        losses.clear()
        pauses.forEach(Job::cancel)
        pauses.clear()
        limited = 0
        recoveredAt = 0
    }

    companion object {
        /** `CONFIRM_LIMIT_MS` of the web (UL-1113). */
        const val CONFIRM_MS = 2_000L
        private const val FIRST_PAUSE_MS = 10_000L
        private const val LONGEST_PAUSE_MS = 300_000L
        private const val PAUSE_DOUBLINGS = 5
    }
}
