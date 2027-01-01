package app.mobile.notifications

import app.mobile.api.apis.NotificationsApi
import app.mobile.api.models.NotificationList200ResponseItemsInner
import app.mobile.auth.SessionApi
import app.mobile.auth.SignInChangedException
import app.mobile.auth.SignIns
import app.mobile.auth.SignOutHook
import app.mobile.auth.SignedIn
import app.mobile.chats.ConversationRepository
import app.mobile.chats.MessageRepository
import app.mobile.di.ApplicationScope
import app.mobile.files.UploadApiException
import app.mobile.realtime.UnconfirmedRows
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
    /** Something is unread, here or further down. */
    val hasUnread: Boolean = false,
    /** "Read all" is on its way. */
    val isReadingAll: Boolean = false,
    /** Something that the reader wanted to mark as read is still unread. */
    val readFailed: Boolean = false,
)

/**
 * The notification centre (UL-671), in memory only. It is read when it comes on screen, when the reader asks, after a connect and when something that it
 * names was lost: all pages that are here, swapped in at once.
 *
 * A row names its channel or task only while the page that brought it was asked for after the last loss of the workspace, the project and the channel was
 * heard, as in "My work" (`MentionRepository`). One that was lost stays in its place and says that the reader can no longer see it; one read follows, and
 * only a later answer names it again. While the place is still closed here, a row that a later answer named does not show it either.
 *
 * After a connect the rows go by [UnconfirmedRows].
 *
 * What is unread (UL-1005) is the server's to say, as on the web. The number is only ever its own number, asked for again after everything that may have
 * changed it, one request at a time: nothing is added or subtracted here, so the order of events and answers does not matter. A row that was read once stays
 * read whatever an older answer says; "Read all" goes by the server's moment, and the list is read after it.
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

    /** [readUpTo]: the latest "Read all" heard since it was asked for, which its answer may not know of. */
    private class Reading(val at: Long, val askedAt: Long, val isOlder: Boolean, var readUpTo: Long = Long.MIN_VALUE)

    private val ledger = messages.reactions
    private val closed = messages.closedChannels
    private val plaques = messages.plaques

    private val listState = MutableStateFlow(NotificationListState())
    val list: StateFlow<NotificationListState> = listState.asStateFlow()

    private val unreadState = MutableStateFlow<Int?>(null)

    /** How many notifications of all workspaces are unread, as the server said last; null before it has. */
    val unread: StateFlow<Int?> = unreadState.asStateFlow()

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

    private val unconfirmed = UnconfirmedRows { isDue ->
        change {
            if (!isDue()) return@change
            drop()
            // What waited for an older page that went with them.
            readOn()
        }
    }

    /** When an opened notification found its message deleted, by message id. A thread outlives the message that began it. */
    private val deletions = mutableMapOf<String, Long>()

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

    /** When the newest page of [rows] was asked for, as [Row.askedAt] and [Row.ledgerAt]: what an event brings names no more than that page may. */
    private var listAt = 0L to 0L

    /** What events brought since [reading] was asked for: its answer may lack it. */
    private val heard = mutableListOf<NotificationRow>()

    /** What was read one by one. That never changes back: [rows] and [heard] say it themselves, and this is for what an older answer or a late event brings. */
    private val reads = linkedSetOf<String>()

    /** Those on their way to the server: they show as read. */
    private val marking = mutableSetOf<String>()
    private val failedMarks = mutableSetOf<String>()
    private var isReadingAll = false
    private var readAllFailed = false

    /** The moment of the last "Read all": its answer and its event say the same. */
    private var lastReadAll: Long? = null

    // The number of the unread ones.
    private var count: Int? = null
    private var counting: Any? = null
    private var countJob: Job? = null
    private var isCountWanted = false

    /** Not only an event or a retry wants it: it waits neither for a connection nor, when the request before it fails, for the retry. */
    private var isCountAsked = false

    /** The next one waits: for what else comes, or after a failure. */
    private var countWait: Job? = null
    private var countFailures = 0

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
     * which nothing is on this device, to [MessageRepository.noteRefused]. A task or a message that is gone alone is told to [TaskPlaques], and takes every row
     * that names it.
     */
    private fun isLost(row: Row): Boolean {
        val place = row.shown.place ?: return false
        if (row.shown.taskKey?.let { row.askedAt <= plaques.lostAt(place.slug, it) } == true) return true
        val target = row.shown.target as? NotificationTarget.Message
        // A mention in a thread goes with the message that began it.
        if (listOfNotNull(row.shown.messageId, target?.messageId).any { row.askedAt <= plaques.missingAt(it) }) return true
        if (target?.isThread == false && row.askedAt <= (deletions[target.messageId] ?: 0)) return true
        if (closed.isOutdated(place.slug, row.ledgerAt)) return true
        if (place.channelId != null && row.askedAt <= plaques.refusedAt(place.channelId)) return true
        return place.isOfProject && row.askedAt <= tasks.lostAt(place.slug, place.projectKey)
    }

    /** The message that a row leads to is there and deleted. */
    fun noteDeleted(messageId: String): Unit = change { deletions[messageId] = plaques.asking() }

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

    private fun drop() {
        unconfirmed.settle()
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

    // What is unread.

    private fun isUnread(row: NotificationRow): Boolean = row.isUnread && row.id !in marking

    private fun NotificationRow.read() = if (isUnread) copy(isUnread = false) else this

    private fun NotificationRow.ifRead() = if (id in reads) read() else this

    private inline fun readWhere(isRead: (NotificationRow) -> Boolean) {
        rows = rows?.map { if (isRead(it.shown)) Row(it.askedAt, it.ledgerAt, it.shown.read()) else it }
        heard.forEachIndexed { at, row -> if (isRead(row)) heard[at] = row.read() }
    }

    private fun hasUnread() = (count ?: 0) > 0 || rows.orEmpty().any { isUnread(it.shown) }

    private fun noteRead(id: String) {
        reads += id
        readWhere { it.id == id }
        // The answer that is on its way may be older than any of them.
        if (reading == null) while (reads.size > MOST_READS) reads -= reads.first()
    }

    /** The reader opens that row, or marks it. It shows as read at once, and as unread again when the server did not take it. */
    fun markRead(id: String): Unit = change {
        val signIn = signIns.current ?: return
        if (rows.orEmpty().none { it.shown.id == id && isUnread(it.shown) }) return
        failedMarks -= id
        marking += id
        ask(signIn, { notificationMarkRead(UUID.fromString(id)) }) { _, error ->
            marking -= id
            when {
                error == null -> noteRead(id)
                // It is not there any more: the list says so too.
                error.status == 404 && error.code == NOT_FOUND -> wantList()
                else -> failedMarks += id
            }
            // Also after a failure: the server may have done it, and its event may be lost.
            wantCount(isAsked = true)
        }
    }

    /** All there are when the server hears it, as on the web. Rows that come after that stay unread, so nothing shows as read before its answer. */
    fun readAll(): Unit = change {
        val signIn = signIns.current ?: return
        if (isReadingAll || !hasUnread()) return
        isReadingAll = true
        readAllFailed = false
        failedMarks.clear()
        ask(signIn, { notificationMarkAllRead() }) { answer, error ->
            isReadingAll = false
            if (answer != null) noteReadAll(answer.upTo.toInstant().toEpochMilli()) else readAllFailed = error != null
            wantCount(isAsked = true)
        }
    }

    /** What could not be marked, once more. Nothing else repeats it. */
    fun retryRead() {
        val ids = synchronized(lock) { if (readAllFailed) null else failedMarks.toList() }
        if (ids == null) readAll() else ids.forEach(::markRead)
    }

    /** One request that changes something on the server; [done] is told the answer or why there is none, unless the sign-in is over. */
    private fun <T : Any> ask(signIn: Int, request: suspend NotificationsApi.() -> T, done: (answer: T?, error: UploadApiException?) -> Unit): Job =
        scope.launch {
            try {
                signIns.bound(signIn) {
                    val answer = notificationsApi { request() }
                    write { change { done(answer, null) } }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: SignInChangedException) {
            } catch (error: Exception) {
                val answer = (error as? HttpException)?.let(UploadApiException::of) ?: UploadApiException(0, null, null)
                land(signIn) {
                    hold(answer)
                    done(null, answer)
                }
            }
        }

    /**
     * Everything up to the server's moment [upTo] was read. A notification gets its time before it is committed, so one of before [upTo] may have come after that
     * and be unread: the list is read again, and its answer decides.
     */
    private fun noteReadAll(upTo: Long) {
        val last = lastReadAll
        // Told once more. What is unread here by now came after it.
        if (upTo == last) return
        // The same for one of before the last, but that may be news: only the list says.
        if (last == null || upTo > last) {
            lastReadAll = upTo
            readWhere { it.createdAt <= upTo }
            reading?.let { it.readUpTo = maxOf(it.readUpTo, upTo) }
        }
        if (rows != null || reading != null) wantList()
    }

    // The events, in the sign-in of their connection.

    /** `notification:new`; null when this app cannot read it. */
    suspend fun heardNew(item: NotificationList200ResponseItemsInner?) {
        val row = item?.let { placed(listOf(notificationOf(it))).single() }
        signIns.boundOr(Unit) {
            write {
                change {
                    if (row == null) {
                        if (rows != null || reading != null) wantList()
                    } else {
                        if (reading != null) heard += row
                        insert(row)
                    }
                    wantCount()
                }
            }
        }
    }

    /** `notification:read` of one, on any device. */
    suspend fun heardRead(id: String): Unit = signIns.boundOr(Unit) {
        write {
            change {
                noteRead(id)
                wantCount()
            }
        }
    }

    /** `notification:read` of all up to [upTo], in epoch milliseconds. */
    suspend fun heardReadAll(upTo: Long): Unit = signIns.boundOr(Unit) {
        write {
            change {
                noteReadAll(upTo)
                wantCount()
            }
        }
    }

    /** Where the server lists it. Not what is here already, nor what comes with an older page. */
    private fun insert(news: NotificationRow) {
        val row = news.ifRead()
        val here = rows ?: return
        // Ids are in the order of time.
        val at = here.indexOfFirst { it.shown.id <= row.id }.let { if (it < 0) here.size else it }
        if (here.getOrNull(at)?.shown?.id == row.id || (at == here.size && cursor != null)) return
        rows = here.take(at) + Row(listAt.first, listAt.second, row) + here.drop(at)
        row.place?.slug?.let { slug -> returns.getOrPut(slug) { tasks.returnsOf(slug) } }
    }

    // Their number.

    /** The list of chats came on screen with its bell. */
    fun openCount(): Unit = change { if (signIns.current != null && count == null) wantCount(isAsked = true) }

    /** Asks for the number after [wait]; what changes it meanwhile is in the same answer. [isAsked]: the reader did something, see [isCountAsked]. */
    private fun wantCount(wait: Long = GATHER_MS, isAsked: Boolean = false) {
        isCountWanted = true
        if (isAsked) {
            isCountAsked = true
            // A retry may be minutes away.
            if (countFailures > 0) dropCountWait()
        }
        if (counting != null || countWait != null) return
        countWait = scope.launch {
            delay(wait)
            change {
                if (countWait !== coroutineContext.job) return@change
                countWait = null
                readCount()
            }
        }
    }

    private fun dropCountWait() {
        countWait?.cancel()
        countWait = null
    }

    /** At once, or right after the request that is out. */
    private fun renewCount() {
        dropCountWait()
        countFailures = 0
        isCountWanted = true
        isCountAsked = true
        readCount()
    }

    private fun readCount() {
        // The end of the pause asks.
        if (!isCountWanted || counting != null || pauses.isNotEmpty()) return
        // Without a connection, which is also in the background, nothing is asked by itself: the next connect asks.
        if (!isLive && !isCountAsked) return
        val signIn = signIns.current ?: return
        val mine = Any()
        counting = mine
        isCountWanted = false
        isCountAsked = false
        countJob = ask(signIn, { notificationGetUnreadCount() }) { answer, error ->
            if (counting !== mine) return@ask
            counting = null
            if (answer != null) {
                count = answer.unreadCount.coerceAtLeast(0)
                countFailures = 0
                limited = 0
                // What came since may not be in it.
                if (isCountWanted) wantCount()
                return@ask
            }
            isCountWanted = true
            countFailures += 1
            // The end of a pause asks too.
            if (isCountAsked) readCount()
            else if (error?.status != 429) wantCount((FIRST_PAUSE_MS shl (countFailures - 1).coerceAtMost(PAUSE_DOUBLINGS)).coerceAtMost(LONGEST_PAUSE_MS))
        }
    }

    // The screen.

    /** The list came on screen, or the reader asks for it again. */
    fun open(): Unit = change {
        if (signIns.current == null) return
        isShown = true
        // Whatever the events have missed.
        if (countFailures > 0) renewCount() else wantCount(isAsked = true)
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

    /** A connect, before its catch-up. An answer to what was asked for before it says nothing. */
    fun connected(): Unit = change {
        isLive = true
        recoveredAt = 0
        reading = null
        // It may hang on the connection that is gone.
        countJob?.cancel()
        counting = null
        renewCount()
        if (unconfirmed.connected(scope, hasRows = rows != null, isShown)) drop()
        if (isShown) wantList()
    }

    fun disconnected(): Unit = change {
        isLive = false
        recoveredAt = 0
        // By the end of a pause the press is long over.
        if (pauses.isNotEmpty()) isCountAsked = false
    }

    /** The server answers again, which the connect found failing: what failed here is read once more. */
    fun recovered(): Unit = change {
        if (!isLive) return
        if (countFailures > 0) renewCount()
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
        val mine = Reading(ledger.nextMoment(), plaques.asking(), isOlder)
        reading = mine
        heard.clear()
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

    private fun land(mine: Reading, page: List<Row>, next: UUID?, read: Int) {
        if (reading !== mine) return
        reading = null
        val answer = page.map { Row(it.askedAt, it.ledgerAt, if (it.shown.createdAt <= mine.readUpTo) it.shown.read() else it.shown.ifRead()) }
        limited = 0
        // An id is in the order of time and the cursor is one: a notification that came meanwhile moves no older page.
        rows = (if (mine.isOlder) rows.orEmpty() + answer else answer).distinctBy { it.shown.id }
        cursor = next
        pages = if (mine.isOlder) pages + 1 else read
        olderFailed = false
        if (!mine.isOlder) {
            failed = false
            unconfirmed.settle()
            listAt = mine.askedAt to mine.at
        }
        heard.forEach(::insert)
        for (slug in answer.mapNotNull { it.shown.place?.slug }) returns.getOrPut(slug) { tasks.returnsOf(slug) }
        // What was lost while the answer was on its way is asked for by the same next read as what waited.
        checkPlaces()
        readOn()
    }

    private fun fail(mine: Reading) {
        if (reading !== mine) return
        reading = null
        if (mine.isOlder) olderFailed = true else failed = true
        if (!mine.isOlder && unconfirmed.failed(isLive)) drop()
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
                readCount()
            }
        }
        pauses += pause
        pause.start()
    }

    private fun show() {
        val shown = rows?.map { row ->
            val now = if (row.shown.place?.let(::isShut) == true) row.shown.hidden else row.shown
            if (now.isUnread && !isUnread(now)) now.copy(isUnread = false) else now
        }
        unreadState.value = count
        // All was read in another way. What comes later is no part of that failure.
        if (!hasUnread()) readAllFailed = false
        val isOnItsWay = isShown && (isWanted || isAsked) && pauses.isEmpty()
        listState.value = NotificationListState(
            rows = shown,
            loading = reading?.isOlder == false || isOnItsWay,
            // Also when nothing is here and the read has to wait for a pause.
            failed = failed || (rows == null && reading == null && isWanted && pauses.isNotEmpty()),
            hasOlder = cursor != null,
            loadingOlder = reading?.isOlder == true || isOlderWanted,
            olderFailed = olderFailed,
            hasUnread = hasUnread(),
            isReadingAll = isReadingAll,
            // Not once it was read in another way.
            readFailed = readAllFailed || shown.orEmpty().any { it.isUnread && it.id in failedMarks },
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
        deletions.clear()
        pauses.forEach(Job::cancel)
        pauses.clear()
        limited = 0
        recoveredAt = 0
        heard.clear()
        reads.clear()
        marking.clear()
        failedMarks.clear()
        isReadingAll = false
        readAllFailed = false
        lastReadAll = null
        dropCountWait()
        counting = null
        isCountWanted = false
        isCountAsked = false
        countFailures = 0
        count = null
    }

    companion object {
        private const val FIRST_PAUSE_MS = 10_000L
        private const val LONGEST_PAUSE_MS = 300_000L
        private const val PAUSE_DOUBLINGS = 5

        /** `COUNT_RELOAD_DELAY_MS` of the web: what changes the number within it is one request. */
        const val GATHER_MS = 300L

        /** Only a bound of the memory, as on the web. */
        private const val MOST_READS = 1_000
        private const val NOT_FOUND = "notification.not_found"
    }
}
