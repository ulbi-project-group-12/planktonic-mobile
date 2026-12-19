package app.mobile.ui.feed

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import app.mobile.auth.TokenStore
import app.mobile.chats.ChangeResult
import app.mobile.chats.ConversationRepository
import app.mobile.chats.HistoryWindow
import app.mobile.chats.LiveMessage
import app.mobile.chats.LiveMessageKind
import app.mobile.chats.MESSAGE_BODY_MAX_LENGTH
import app.mobile.chats.MessageRepository
import app.mobile.chats.SendResult
import app.mobile.chats.SeqRange
import app.mobile.chats.WindowChangeResult
import app.mobile.data.Clock
import app.mobile.data.local.ChannelUnread
import app.mobile.data.local.MessageEntity
import app.mobile.data.local.MessageStatus
import app.mobile.realtime.ConnectionState
import app.mobile.realtime.Realtime
import app.mobile.workspace.WorkspaceRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import javax.inject.Inject

/** One message as the feed shows it. [authorName] is null when the author is not a member any more. */
data class FeedItem(
    val authorId: String,
    val clientMsgId: String,
    val authorName: String?,
    val body: String,
    val createdAt: Long,
    val edited: Boolean,
    val deleted: Boolean,
    val deletedByModerator: Boolean,
    val status: MessageStatus,
    /** The channel sequence number; null while the message is only in the outbox. */
    val seq: Long?,
    /** Written by the signed-in user. */
    val own: Boolean = false,
) {
    /** Stable across the local copy and the server's: (author, clientMsgId). */
    val key: String get() = "$authorId:$clientMsgId"

    /** The menu's edit (UL-519): the user's own message, on the server, not deleted. */
    val canEdit: Boolean get() = own && status == MessageStatus.SENT && !deleted

    /** Delete also takes back a message that never went out. */
    val canDelete: Boolean get() = own && !deleted && status != MessageStatus.PENDING
}

/** Why the last edit or delete did not go through (UL-519); shown once, then cleared. */
enum class FeedNotice { EDIT_CONFLICT, FORBIDDEN, GONE, OFFLINE, UNAVAILABLE }

/** A history window on screen; once joined it still covers Room's rows until they contain it. */
private data class PresentedWindow(
    val window: HistoryWindow,
    /** [MessageRepository.removals] before its first page was read. */
    val removals: Int,
    val joined: Boolean = false,
)

/** Whether [rows] are one contiguous run containing the window's whole seq range. */
private fun covers(rows: List<MessageEntity>, window: HistoryWindow): Boolean {
    val first = window.firstSeq ?: return false
    val end = window.endSeq ?: return false
    val seqs = rows.mapNotNull { it.seq }.distinct().sorted()
    if (seqs.isEmpty() || seqs.first() > first || seqs.last() < end) return false
    return seqs.last() - seqs.first() + 1 == seqs.size.toLong()
}

/** What the feed shows while a window is detached or while its completed join reaches Room. */
private fun shownRows(
    rows: List<MessageEntity>,
    presented: PresentedWindow,
    unsentInWindow: Set<Pair<String, String>>,
): List<MessageEntity> {
    val inWindow = presented.window.messages.mapTo(mutableSetOf()) { it.authorId to it.clientMsgId }
    val own = rows.filter {
        val key = it.authorId to it.clientMsgId
        key !in inWindow && (it.seq == null || key in unsentInWindow)
    }
    // Delivered beyond the window: without its seq it neither counts as read nor as the window's end.
    return presented.window.messages + own.map { if (it.seq == null) it else it.copy(seq = null) }
}

/**
 * A channel's feed (UL-517), one view model per open channel ([open]). Room holds only the newest
 * gapless run. A detached history window (UL-780) lives in memory: the visit's unread and live tail
 * is counted, paging down joins it only when the union is known to reach the live end, and the
 * newest navigation owns the answer through a generation.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@HiltViewModel
class FeedViewModel @Inject constructor(
    private val messages: MessageRepository,
    workspaces: WorkspaceRepository,
    realtime: Realtime,
    private val conversations: ConversationRepository,
    private val tokens: TokenStore,
    private val clock: Clock,
) : ViewModel() {
    /** The live connection (UL-518): new messages arrive through it while CONNECTED. */
    val connection: StateFlow<ConnectionState> = realtime.state

    /** Same across rotation, new after process death: saved feed tokens must not outlive it. */
    val restorationId: String = UUID.randomUUID().toString()

    private val channel = MutableStateFlow<String?>(null)
    private val slug = workspaces.current.map { it?.slug }.distinctUntilChanged()

    private val names = slug.flatMapLatest { current -> current?.let(messages::observeMemberNames) ?: flowOf(emptyMap()) }

    private val windowState = MutableStateFlow<PresentedWindow?>(null)

    /** What the user's own changes made in a window look like once Room's rows show instead of it. */
    private val changedRows = MutableStateFlow<Map<Pair<String, String>, MessageEntity>>(emptyMap())

    /** Messages shown below a window while unsent: they stay there once delivered, until the feed has their place. */
    private val unsentInWindow = mutableSetOf<Pair<String, String>>()

    /** Oldest first; null until the feed answers. A window covers Room until Room contains its join. */
    val items: StateFlow<List<FeedItem>?> = channel
        .flatMapLatest { id ->
            if (id == null) {
                flowOf(null)
            } else {
                combine(messages.observe(id), names, messages.observeCurrentUserId(), windowState, changedRows) { rows, authors, me, presented, changed ->
                    val covered = presented?.joined == true && covers(rows, presented.window)
                    if (covered && windowState.value === presented) windowState.value = null
                    if (!covered && presented?.joined == true) dropOutrunJoin(id)
                    val shown = if (covered || presented == null) {
                        unsentInWindow.clear()
                        // Room holds only what the server confirmed; a newer copy of its own wins.
                        rows.map { row -> changed[row.authorId to row.clientMsgId]?.takeIf { it.version >= row.version } ?: row }
                    } else {
                        rows.filter { it.seq == null }.mapTo(unsentInWindow) { it.authorId to it.clientMsgId }
                        // In its place by now: another window must not show it again at its end.
                        presented.window.messages.forEach { unsentInWindow -= it.authorId to it.clientMsgId }
                        takeNewerCopies(rows, presented)
                        shownRows(rows, presented, unsentInWindow)
                    }
                    shown.map { it.toItem(authors, me) }
                }
            }
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    private val roomHasMoreBefore = channel
        .flatMapLatest { id -> id?.let(messages::observeHasMoreBefore) ?: flowOf(false) }

    val hasMoreBefore: StateFlow<Boolean> = combine(roomHasMoreBefore, windowState) { room, presented ->
        presented?.window?.hasMoreBefore ?: room
    }.stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Newer messages exist below the shown window. False once its join reaches the live end. */
    val hasMoreAfter: StateFlow<Boolean> = windowState
        .map { presented -> if (presented?.joined == false) presented.window.hasMoreAfter else false }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    /** Whether window rows are covering the feed, including the atomic handover of a join. */
    val windowActive: StateFlow<Boolean> = windowState
        .map { it != null }
        .stateIn(viewModelScope, SharingStarted.Eagerly, false)

    private val refreshingState = MutableStateFlow(false)
    val refreshing: StateFlow<Boolean> = refreshingState.asStateFlow()

    private val loadingOlderState = MutableStateFlow(false)
    val loadingOlder: StateFlow<Boolean> = loadingOlderState.asStateFlow()

    private val loadingNewerState = MutableStateFlow(false)
    val loadingNewer: StateFlow<Boolean> = loadingNewerState.asStateFlow()

    private val newerFailedState = MutableStateFlow(false)

    /** The last page toward the end failed; the window's retry control asks for it again. */
    val newerFailed: StateFlow<Boolean> = newerFailedState.asStateFlow()

    private val syncFailedState = MutableStateFlow(false)

    /** The last read failed: what shows is what was stored. */
    val syncFailed: StateFlow<Boolean> = syncFailedState.asStateFlow()

    /** Reads that clear the sync error themselves once they succeed, but only their own. */
    private enum class SyncErrorOf { NEWER_PAGE, JUMP }

    /** Whose the error on screen is; null when only a refresh clears it. */
    private var syncErrorOf: SyncErrorOf? = null

    private val editingState = MutableStateFlow<FeedItem?>(null)

    /** The message being edited in the composer, or null. */
    val editing: StateFlow<FeedItem?> = editingState.asStateFlow()

    private val noticeState = MutableStateFlow<FeedNotice?>(null)
    val notice: StateFlow<FeedNotice?> = noticeState.asStateFlow()

    private val firstUnreadSeqState = MutableStateFlow<Long?>(null)

    /** The first unread seq frozen when the channel opened; the divider uses it for the session. */
    val firstUnreadSeq: StateFlow<Long?> = firstUnreadSeqState.asStateFlow()

    private val newBelowCountState = MutableStateFlow(0)

    /** Messages new to this visit below the reader: unread at the start, or arrived meanwhile. */
    val newBelowCount: StateFlow<Int> = newBelowCountState.asStateFlow()

    private val jumpSeqState = MutableStateFlow<Long?>(null)

    /** Where the newest navigation wants the list, or null for the end. */
    val jumpSeq: StateFlow<Long?> = jumpSeqState.asStateFlow()

    private val jumpTokenState = MutableStateFlow(0)

    /** Changes whenever [jumpSeq] is a new navigation instruction, even to the same seq. */
    val jumpToken: StateFlow<Int> = jumpTokenState.asStateFlow()

    private val ownSendTokenState = MutableStateFlow(0)

    /** An own send in Room's run returns the list to the end without a fresh navigation. */
    val ownSendToken: StateFlow<Int> = ownSendTokenState.asStateFlow()

    private val navigationLoadingState = MutableStateFlow(false)

    /** A window load or jump is under way; rows merely passing do not count as read. */
    val navigationLoading: StateFlow<Boolean> = navigationLoadingState.asStateFlow()

    /** Rows on screen, whether or not their unread state is known yet. */
    private val visibleSeqs = mutableSetOf<Long>()
    private val markJobs = mutableMapOf<Long, Job>()

    /** Rows whose second is over while a newer row was on screen: they need no second one. */
    private val readRows = mutableSetOf<Long>()

    /** The furthest mark sent: it spoke for every row below it, so those start a new second. */
    private var triedSeq = 0L
    private var readingActive = false
    private var lastReadSeq: Long? = null

    /** The visit's live end, the reader's position, and the boundary before the countable tail. */
    private var knownEndSeq = 0L
    private var readerPositionSeq = 0L
    private var countableAfterSeq = 0L

    /** Room's run was read up to the live end in this visit; live events keep it there. */
    private var runIsCurrent = false

    /** A page that was out while the connection dropped says nothing about the messages after it. */
    private var connectionDrops = 0

    /** A message changed from a window: its last confirmed copy and how many answers are still out. */
    private class WindowChange(var confirmed: MessageEntity) {
        var out = 0
    }

    private val windowChanges = mutableMapOf<Pair<String, String>, WindowChange>()

    /** A join and the answer to a window change take turns, so neither misses the other's copy. */
    private val joinMutex = Mutex()

    /** The newest navigation owns the feed; a late answer of an older one changes nothing. */
    private var navigationGeneration = 0
    private var loadingOlderGeneration = 0
    private var loadingNewerGeneration = 0
    private var refreshingOperations = 0
    private var refreshingGeneration = 0
    private var missedArrivalSeq: Long? = null

    /** Live edits and deletions that came while a window page was out: the page may hold older copies. */
    private val changesDuringReads = mutableMapOf<String, MessageEntity>()
    private var windowReads = 0

    private var retryJumpSeq: Long? = null
    private var conversationSeen = false
    private var activeVisitId: String? = null
    private var watchedSlug: String? = null
    private var watchedSignIn: Int? = null

    init {
        viewModelScope.launch {
            channel.flatMapLatest { id -> id?.let(conversations::observeUnread) ?: flowOf(null) }.collect { state ->
                if (state != null) {
                    conversationSeen = true
                } else if (conversationSeen) {
                    // The channel left the list (`channel:removed`): no stale window or divider.
                    clearNavigationState()
                }
                updateReadState(state)
            }
        }
        // Rows still visible after a reconnect try a failed mark again.
        var previous: ConnectionState? = null
        viewModelScope.launch {
            connection.collect { state ->
                // Messages are missed from here on, until a read reaches the end again.
                if (state != ConnectionState.CONNECTED) {
                    runIsCurrent = false
                    connectionDrops += 1
                }
                if (state == ConnectionState.CONNECTED && previous != ConnectionState.CONNECTED) retryVisibleReads()
                previous = state
            }
        }
        viewModelScope.launch {
            messages.liveMessages.collect(::onLiveMessage)
        }
        viewModelScope.launch {
            slug.collect { current ->
                if (watchedSlug != null && current != watchedSlug) clearNavigationState()
                if (current != null) watchedSlug = current
            }
        }
        viewModelScope.launch {
            tokens.session.collect { session ->
                val signIn = session?.signIn
                if (watchedSignIn != null && signIn != watchedSignIn) clearNavigationState()
                if (signIn != null) watchedSignIn = signIn
            }
        }
        // Author names follow the workspace; a failure keeps the stored ones.
        viewModelScope.launch {
            slug.filterNotNull().collectLatest { current ->
                try {
                    messages.refreshMembers(current)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun noteKnownEnd(seq: Long?) {
        if (seq != null && seq > knownEndSeq) {
            knownEndSeq = seq
            updateNewBelowCount()
        }
    }

    private fun moveReaderTo(seq: Long) {
        readerPositionSeq = seq
        // The end was reached: scrolling up again does not make the same messages new.
        if (seq >= knownEndSeq) countableAfterSeq = maxOf(countableAfterSeq, knownEndSeq)
        updateNewBelowCount()
    }

    /** How much of the visit's countable tail is still below the reader. */
    private fun updateNewBelowCount() {
        val position = maxOf(readerPositionSeq, countableAfterSeq)
        val count = (knownEndSeq - position).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        if (newBelowCountState.value != count) newBelowCountState.value = count
    }

    /** A new visit id opens again; the id restored across rotation does not. */
    fun open(channelId: String, visitId: String = UUID.randomUUID().toString()) {
        if (activeVisitId == visitId && channel.value == channelId) return
        activeVisitId = visitId
        val switching = channel.value != channelId
        cancelMarks()
        visibleSeqs.clear()
        if (switching) lastReadSeq = null
        firstUnreadSeqState.value = null
        jumpSeqState.value = null
        unsentInWindow.clear()
        windowState.value = null
        newBelowCountState.value = 0
        knownEndSeq = 0
        readerPositionSeq = 0
        countableAfterSeq = 0
        runIsCurrent = false
        newerFailedState.value = false
        noteSync(failed = false)
        retryJumpSeq = null
        conversationSeen = false
        channel.value = channelId
        val generation = beginNavigation(suppressReads = true)
        viewModelScope.launch { openChannel(channelId, generation) }
    }

    private suspend fun openChannel(id: String, generation: Int) {
        try {
            val unread = conversations.observeUnread(id).first()
            val target = unread
                ?.takeIf { it.unreadCount > 0 }
                ?.lastReadSeq
                ?.plus(1)
            if (isCurrent(id, generation)) {
                firstUnreadSeqState.value = target
                if (unread != null) {
                    if (lastReadSeq == null || unread.lastReadSeq > lastReadSeq!!) lastReadSeq = unread.lastReadSeq
                    countableAfterSeq = unread.lastReadSeq
                    noteKnownEnd(unread.lastReadSeq + unread.unreadCount)
                    moveReaderTo(target ?: unread.lastReadSeq)
                }
            }
            if (target == null) {
                if (loadLatestForNavigation(id, generation)) {
                    messages.seqRange(id)?.last?.takeIf { isCurrent(id, generation) }?.let { end ->
                        countableAfterSeq = maxOf(countableAfterSeq, end)
                        noteKnownEnd(end)
                        moveReaderTo(end)
                    }
                }
                return
            }

            val unreadCount = unread.unreadCount
            val stored = messages.seqRange(id)
            if (stored?.contains(target) == true) {
                if (loadLatestForNavigation(id, generation)) {
                    val fresh = messages.seqRange(id)
                    if (fresh?.contains(target) == true) commitLocalJump(id, generation, target) else jumpToInternal(id, target, generation)
                } else if (messages.seqRange(id)?.contains(target) == true) {
                    // The stored page already has the first unread: an offline open still positions there.
                    commitLocalJump(id, generation, target)
                }
                return
            }

            if (unreadCount <= WINDOW_PAGE_LIMIT) {
                if (loadLatestForNavigation(id, generation)) {
                    val fresh = messages.seqRange(id)
                    if (fresh?.contains(target) == true) commitLocalJump(id, generation, target) else jumpToInternal(id, target, generation)
                } else if (isCurrent(id, generation)) {
                    retryJumpSeq = target
                    noteSync(failed = true, of = SyncErrorOf.JUMP)
                }
            } else {
                jumpToInternal(id, target, generation)
            }
        } finally {
            finishNavigation(generation)
        }
    }

    fun refresh() {
        val retry = retryJumpSeq
        if (retry != null) {
            startJump(retry, retried = true)
            return
        }
        val id = channel.value ?: return
        if (refreshingState.value) return
        val refreshing = beginRefreshing()
        viewModelScope.launch {
            val ok = try {
                fetchLatest(id)
            } finally {
                endRefreshing(refreshing)
            }
            // A navigation that began meanwhile answers for the feed now.
            if (refreshing != refreshingGeneration) return@launch
            noteSync(failed = !ok)
            // The banner's retry also asks again for the window's failed page; only after the refresh ends.
            if (ok && newerFailedState.value) loadNewer()
        }
    }

    /** One entry point for first unread now and pins, saved, search and notifications later. */
    fun jumpTo(seq: Long) = startJump(seq, retried = false)

    private fun startJump(seq: Long, retried: Boolean) {
        val id = channel.value ?: return
        if (seq <= 0) return
        val generation = beginNavigation(suppressReads = true)
        viewModelScope.launch { jumpToInternal(id, seq, generation, retried) }
    }

    /** Back to Room's newest run; used by the pill and by an own send from a window. */
    fun jumpToLatest() {
        val id = channel.value ?: return
        val generation = beginNavigation(suppressReads = true)
        viewModelScope.launch { jumpToLatestInternal(id, generation) }
    }

    private suspend fun jumpToInternal(id: String, seq: Long, generation: Int, retried: Boolean = false): Boolean {
        var reading = false
        try {
            val range = messages.seqRange(id)
            if (range?.contains(seq) == true) {
                if (isCurrent(id, generation)) {
                    commitLocalJump(id, generation, seq)
                    // Only this jump's own error goes; any other one stays.
                    if (retried && syncErrorOf == SyncErrorOf.JUMP) noteSync(failed = false)
                }
                return isCurrent(id, generation)
            }

            val removals = messages.removals(id)
            windowReads += 1
            reading = true
            val page = try {
                messages.readWindowAround(id, seq, WINDOW_PAGE_LIMIT)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent(id, generation)) {
                    // The fallback is the end, with the ordinary sync error left visible.
                    retryJumpSeq = seq
                    noteSync(failed = true, of = SyncErrorOf.JUMP)
                    windowState.value = null
                    jumpSeqState.value = null
                    jumpTokenState.value += 1
                    val refreshing = beginRefreshing()
                    try {
                        fetchLatest(id)
                    } finally {
                        endRefreshing(refreshing)
                    }
                }
                return false
            }
            if (!isCurrent(id, generation)) return false

            // Nothing at or after it: the last message is the place, or the list would wait for a row that never comes.
            val place = page.messages.mapNotNull { it.seq }.maxOrNull()?.coerceAtMost(seq) ?: seq
            val initial = HistoryWindow(
                targetSeq = seq,
                messages = emptyList(),
                hasMoreBefore = page.hasMoreBefore,
                hasMoreAfter = page.hasMoreAfter,
            )
            joinMutex.withLock {
                // A newer navigation may have taken over while this one waited for its turn.
                if (!isCurrent(id, generation)) return false
                val loaded = initial.copy(messages = withLiveChanges(page.messages))
                val withArrivals = missedArrivalSeq?.let(loaded::noteArrival) ?: loaded
                val adjusted = if ((withArrivals.highestArrivalSeq ?: 0) > (withArrivals.endSeq ?: 0)) {
                    withArrivals.copy(hasMoreAfter = true)
                } else {
                    withArrivals
                }
                if (!page.hasMoreAfter) noteKnownEnd(adjusted.endSeq)
                windowState.value = PresentedWindow(adjusted, removals)
                retryJumpSeq = null
                noteSync(failed = false)
                jumpSeqState.value = place
                jumpTokenState.value += 1
                moveReaderTo(place)
                joinShown(id)
            }
            return true
        } finally {
            if (reading) endWindowRead()
            finishNavigation(generation)
        }
    }

    /**
     * A window joins only when the union with Room's run is known to reach the live end. The unread
     * count cannot tell where that is: the server leaves the reader's own messages out of it.
     */
    private fun canJoin(window: HistoryWindow, run: SeqRange?): Boolean {
        val end = window.endSeq ?: return false
        val windowReachesEnd = !window.hasMoreAfter && (window.highestArrivalSeq ?: end) <= end && end >= knownEndSeq
        if (run == null) return windowReachesEnd
        if (!window.touches(run)) return false
        return windowReachesEnd || (runIsCurrent && run.last >= end && run.last >= knownEndSeq)
    }

    /** Called under [joinMutex]. Room takes what the server confirmed, never a choice it may still refuse. */
    private suspend fun join(id: String, presented: PresentedWindow): Boolean {
        val window = presented.window
        if (!canJoin(window, messages.seqRange(id))) return false
        return messages.joinWindow(id, confirmedRows(window), window.hasMoreBefore, presented.removals)
    }

    private fun confirmedRows(window: HistoryWindow): List<MessageEntity> = window.messages.map { row ->
        windowChanges[row.authorId to row.clientMsgId]?.confirmed?.takeIf { it.version >= row.version } ?: row
    }

    /**
     * Joins the window on screen, under [joinMutex]. Room is read and written meanwhile, so a live
     * message, an edit or an answer may change the window: then the changed one takes another turn,
     * and the join counts only for the window it really stored.
     */
    private suspend fun joinShown(id: String) {
        var shown = windowState.value ?: return
        while (join(id, shown)) {
            val latest = windowState.value ?: return
            if (latest == shown) {
                windowState.value = latest.copy(joined = true)
                return
            }
            // Room ignores live changes to a channel it has not loaded, and the changed window may not
            // be allowed to join any more: what was stored takes the changes now.
            val stored = confirmedRows(shown.window).toSet()
            confirmedRows(latest.window).filter { it !in stored }.forEach { messages.storeWindowAnswer(it) }
            shown = latest
        }
    }

    private fun commitLocalJump(id: String, generation: Int, seq: Long) {
        if (!isCurrent(id, generation)) return
        windowState.value = null
        retryJumpSeq = null
        jumpSeqState.value = seq
        jumpTokenState.value += 1
        moveReaderTo(seq)
    }

    private suspend fun jumpToLatestInternal(id: String, generation: Int) {
        try {
            val refreshing = beginRefreshing()
            val ok = try {
                fetchLatest(id)
            } finally {
                endRefreshing(refreshing)
            }
            if (!isCurrent(id, generation)) return
            if (ok) {
                noteSync(failed = false)
                retryJumpSeq = null
                windowState.value = null
                jumpSeqState.value = null
                jumpTokenState.value += 1
                messages.seqRange(id)?.last?.takeIf { isCurrent(id, generation) }?.let { end ->
                    noteKnownEnd(end)
                    moveReaderTo(end)
                }
            } else {
                noteSync(failed = true)
                // This jump also ended any page toward the end: the window offers it again.
                if (hasMoreAfter.value) newerFailedState.value = true
            }
        } finally {
            finishNavigation(generation)
        }
    }

    private suspend fun loadLatestForNavigation(id: String, generation: Int): Boolean {
        if (!isCurrent(id, generation)) return false
        val refreshing = beginRefreshing()
        val ok = try {
            fetchLatest(id)
        } finally {
            endRefreshing(refreshing)
        }
        if (isCurrent(id, generation)) {
            noteSync(failed = !ok)
            // The unread count leaves the reader's own messages out, so the end it gave may be short.
            if (ok) messages.seqRange(id)?.last?.let { end -> if (isCurrent(id, generation)) noteKnownEnd(end) }
        }
        return ok && isCurrent(id, generation)
    }

    private suspend fun fetchLatest(id: String): Boolean {
        val drops = connectionDrops
        return try {
            messages.refreshLatest(id)
            if (channel.value == id) {
                if (drops == connectionDrops && connection.value == ConnectionState.CONNECTED) runIsCurrent = true
                dropOutrunJoin(id)
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            false
        }
    }

    /** The newest page replaced the run a window had joined: that window can never be covered again. */
    private suspend fun dropOutrunJoin(id: String) {
        val presented = windowState.value?.takeIf { it.joined } ?: return
        val run = messages.seqRange(id)
        if (windowState.value !== presented) return
        val first = presented.window.firstSeq ?: return
        val end = presented.window.endSeq ?: return
        if (run == null || run.first > first || run.last < end) windowState.value = null
    }

    private fun noteSync(failed: Boolean, of: SyncErrorOf? = null) {
        syncErrorOf = of
        syncFailedState.value = failed
    }

    /** [rows] of a page with the live changes that came while it was out. */
    private fun withLiveChanges(rows: List<MessageEntity>): List<MessageEntity> = rows.map { row ->
        changesDuringReads[row.id]?.takeUnless { MessageRepository.isStaleCopy(row, it) } ?: row
    }

    private fun endWindowRead() {
        windowReads -= 1
        if (windowReads == 0) changesDuringReads.clear()
    }

    private fun beginRefreshing(): Int {
        refreshingOperations += 1
        refreshingState.value = true
        return refreshingGeneration
    }

    private fun endRefreshing(generation: Int) {
        if (generation != refreshingGeneration) return
        refreshingOperations -= 1
        if (refreshingOperations == 0) refreshingState.value = false
    }

    /** Reads superseded by a newer navigation no longer own the refresh indicator. */
    private fun invalidateRefreshing() {
        refreshingGeneration += 1
        refreshingOperations = 0
        refreshingState.value = false
    }

    private fun beginNavigation(suppressReads: Boolean): Int {
        navigationGeneration += 1
        invalidateRefreshing()
        // The pages still out belong to the window being left: they no longer count, nor hold up the next one.
        loadingOlderState.value = false
        loadingNewerState.value = false
        retryJumpSeq = null
        missedArrivalSeq = null
        if (suppressReads) {
            navigationLoadingState.value = true
            newerFailedState.value = false
            cancelMarks()
            visibleSeqs.clear()
        }
        return navigationGeneration
    }

    private fun finishNavigation(generation: Int) {
        if (generation == navigationGeneration) {
            navigationLoadingState.value = false
            missedArrivalSeq = null
        }
    }

    private fun isCurrent(id: String, generation: Int): Boolean =
        generation == navigationGeneration && channel.value == id

    private fun clearNavigationState() {
        activeVisitId = null
        navigationGeneration += 1
        invalidateRefreshing()
        navigationLoadingState.value = false
        windowState.value = null
        changedRows.value = emptyMap()
        newBelowCountState.value = 0
        knownEndSeq = 0
        readerPositionSeq = 0
        countableAfterSeq = 0
        runIsCurrent = false
        firstUnreadSeqState.value = null
        jumpSeqState.value = null
        retryJumpSeq = null
        missedArrivalSeq = null
        visibleSeqs.clear()
        cancelMarks()
    }

    /** The stored messages now on screen; rows that left cancel their one-second wait. */
    fun noteVisibleSeqs(seqs: Collection<Long>) {
        if (navigationLoadingState.value) {
            visibleSeqs.clear()
            cancelMarks()
            return
        }
        val next = seqs.toSet()
        next.maxOrNull()?.let(::moveReaderTo)
        val removed = visibleSeqs - next
        val added = next - visibleSeqs
        visibleSeqs.removeAll(removed)
        removed.forEach { seq ->
            markJobs.remove(seq)?.cancel()
            readRows.remove(seq)
        }
        added.forEach(::noteVisible)
        // The highest visible row posts for every row below it. It may be a new one now, or one whose
        // mark failed: a scroll is a reason to try again.
        if (removed.isNotEmpty() || added.isNotEmpty()) visibleSeqs.maxOrNull()?.let(::markHighest)
    }

    /** The app's foreground state. Time in the background never counts toward the second. */
    fun setReadingActive(active: Boolean) {
        if (readingActive == active) return
        readingActive = active
        if (active && !navigationLoadingState.value) visibleSeqs.forEach(::scheduleMark) else cancelMarks()
    }

    private fun noteVisible(seq: Long) {
        val pointer = lastReadSeq
        if (pointer != null && seq <= pointer) return
        visibleSeqs += seq
        scheduleMark(seq)
    }

    private fun updateReadState(state: ChannelUnread?) {
        if (state == null) {
            lastReadSeq = null
            cancelMarks()
            return
        }
        val current = lastReadSeq
        if (current == null || state.lastReadSeq > current) lastReadSeq = state.lastReadSeq
        val pointer = lastReadSeq ?: return
        markJobs.keys.filter { it <= pointer }.forEach { seq ->
            markJobs.remove(seq)?.cancel()
        }
        if (readingActive && !navigationLoadingState.value) visibleSeqs.forEach(::scheduleMark)
    }

    private fun scheduleMark(seq: Long) {
        val pointer = lastReadSeq ?: return
        if (!readingActive || navigationLoadingState.value || seq <= pointer || markJobs.containsKey(seq)) return
        val signIn = tokens.session.value?.signIn ?: return
        markJobs[seq] = viewModelScope.launch {
            delay(READ_PAUSE_MS)
            markJobs.remove(seq)
            if (visibleSeqs.maxOrNull() == seq) markIfStillVisible(seq, signIn) else if (seq > triedSeq) readRows += seq
        }
    }

    private fun markHighest(seq: Long) {
        val signIn = tokens.session.value?.signIn
        if (signIn != null && readRows.remove(seq)) {
            viewModelScope.launch { markIfStillVisible(seq, signIn) }
        } else {
            scheduleMark(seq)
        }
    }

    private suspend fun markIfStillVisible(seq: Long, signIn: Int) {
        // Only the highest visible row posts: reading it covers every visible row below it.
        val pointer = lastReadSeq ?: return
        val id = channel.value ?: return
        if (!readingActive || navigationLoadingState.value || !visibleSeqs.contains(seq) || visibleSeqs.maxOrNull() != seq || seq <= pointer) return
        triedSeq = maxOf(triedSeq, seq)
        readRows.removeAll { it <= seq }
        try {
            conversations.markRead(id, seq, signIn)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // No loop: the row entering again, a newer message or a reconnect tries again.
        }
    }

    private fun retryVisibleReads() {
        if (readingActive && !navigationLoadingState.value) visibleSeqs.forEach(::scheduleMark)
    }

    private fun cancelMarks() {
        markJobs.values.forEach { it.cancel() }
        markJobs.clear()
        readRows.clear()
        triedSeq = 0
    }

    /** The page above the oldest shown message; one at a time, and only while there is more. */
    fun loadOlder() {
        val id = channel.value ?: return
        val presented = windowState.value
        if (loadingOlderState.value || refreshingState.value || !hasMoreBefore.value) return
        val generation = ++loadingOlderGeneration
        val navigation = navigationGeneration
        loadingOlderState.value = true
        viewModelScope.launch {
            try {
                if (presented == null || presented.joined) {
                    messages.loadOlder(id)
                } else {
                    loadWindowOlder(id, presented.window, generation, navigation)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent(id, navigation) && loadingOlderGeneration == generation) noteSync(failed = true)
            } finally {
                if (loadingOlderGeneration == generation) loadingOlderState.value = false
            }
        }
    }

    private suspend fun loadWindowOlder(id: String, started: HistoryWindow, generation: Int, navigation: Int) {
        val first = started.firstSeq ?: return
        val removals = messages.removals(id)
        windowReads += 1
        try {
            val page = messages.readWindowBefore(id, first, WINDOW_PAGE_LIMIT)
            joinMutex.withLock {
                if (!isCurrent(id, navigation) || loadingOlderGeneration != generation) return
                val rows = withLiveChanges(page.messages)
                val current = windowState.value?.takeIf { !it.joined && it.window.targetSeq == started.targetSeq }
                if (current != null) {
                    // A jump to the same message started over: its window does not touch this page.
                    if (current.window.firstSeq != first) return
                    windowState.value = current.copy(window = current.window.merged(rows).copy(hasMoreBefore = page.hasMoreBefore))
                    // The page may have closed the gap between a window at the live end and Room's run.
                    joinShown(id)
                } else if (windowState.value == null || windowState.value?.joined == true) {
                    // A newer page joined the window to Room first; the older page belongs there then.
                    messages.joinWindow(id, rows, page.hasMoreBefore, removals)
                }
            }
        } finally {
            endWindowRead()
        }
    }

    /** The next page toward the end; false when refused, so a visible row can ask again. */
    fun loadNewer(): Boolean {
        val id = channel.value ?: return false
        val startedPresentation = windowState.value?.takeUnless { it.joined } ?: return false
        val window = startedPresentation.window
        if (loadingNewerState.value || refreshingState.value || !window.hasMoreAfter) return false
        val end = window.endSeq ?: return false
        val generation = ++loadingNewerGeneration
        val navigation = navigationGeneration
        loadingNewerState.value = true
        newerFailedState.value = false
        viewModelScope.launch {
            windowReads += 1
            try {
                val page = messages.readWindowAfter(id, end, WINDOW_PAGE_LIMIT)
                joinMutex.withLock {
                    if (!isCurrent(id, navigation) || loadingNewerGeneration != generation) return@launch
                    val current = windowState.value?.takeIf { !it.joined && it.window.targetSeq == window.targetSeq } ?: return@launch
                    // A jump to the same message started over: its window does not touch this page.
                    if (current.window.endSeq != end) return@launch
                    val updated = current.window.merged(withLiveChanges(page.messages))
                    val hasMore = page.hasMoreAfter || (updated.highestArrivalSeq ?: 0) > (updated.endSeq ?: 0)
                    if (!hasMore) noteKnownEnd(updated.endSeq)
                    windowState.value = current.copy(window = updated.copy(hasMoreAfter = hasMore))
                    joinShown(id)
                }
                // The join took a while: an error since then belongs to a newer navigation or page.
                if (!isCurrent(id, navigation) || loadingNewerGeneration != generation) return@launch
                newerFailedState.value = false
                if (syncErrorOf == SyncErrorOf.NEWER_PAGE) noteSync(failed = false)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                if (isCurrent(id, navigation) && loadingNewerGeneration == generation) {
                    newerFailedState.value = true
                    if (!syncFailedState.value) noteSync(failed = true, of = SyncErrorOf.NEWER_PAGE)
                }
            } finally {
                endWindowRead()
                if (loadingNewerGeneration == generation) loadingNewerState.value = false
            }
        }
        return true
    }

    /** The list's end, [shownSeq], is on screen. A live message known but not shown yet still counts. */
    fun clearNewBelow(shownSeq: Long) {
        moveReaderTo(shownSeq)
    }

    private fun onLiveMessage(event: LiveMessage) {
        val id = channel.value ?: return
        if (!event.message.channelId.toString().equals(id, ignoreCase = true)) return
        when (event.kind) {
            LiveMessageKind.NEW -> {
                val seq = event.message.seq.toLongOrNull() ?: return
                noteKnownEnd(seq)
                // Also with a window on screen: the jump under way replaces it.
                if (navigationLoadingState.value) missedArrivalSeq = maxOf(seq, missedArrivalSeq ?: 0)
                val presented = windowState.value
                if (presented != null && !presented.joined) {
                    var updated = presented.window.noteArrival(seq)
                    if ((updated.highestArrivalSeq ?: 0) > (updated.endSeq ?: 0)) {
                        updated = updated.copy(hasMoreAfter = true)
                    }
                    windowState.value = presented.copy(window = updated)
                }
            }
            LiveMessageKind.UPDATED, LiveMessageKind.DELETED -> {
                val entity = messages.entityFromWire(event.message)
                val id = entity.id
                if (windowReads > 0 && id != null && changesDuringReads[id]?.let { MessageRepository.isStaleCopy(it, entity) } != true) {
                    changesDuringReads[id] = entity
                }
                takeChanged(entity)
            }
        }
    }

    /** A confirmed later copy of a message the window may show. */
    private fun takeChanged(entity: MessageEntity) {
        // A refused change of the user's own goes back to this copy, not to the one before it.
        windowChanges[entity.authorId to entity.clientMsgId]?.let { change ->
            if (!MessageRepository.isStaleCopy(change.confirmed, entity)) change.confirmed = entity
        }
        windowState.value?.takeUnless { it.joined }?.let { presented ->
            windowState.value = presented.copy(window = presented.window.replaceChanged(entity))
        }
    }

    /** A refresh may bring Room an edit or a deletion whose live event the window missed. */
    private fun takeNewerCopies(rows: List<MessageEntity>, presented: PresentedWindow) {
        if (presented.joined || windowState.value !== presented) return
        val versions = presented.window.messages.associate { it.id to it.version }
        rows.filter { row -> row.id != null && versions[row.id]?.let { row.version > it } == true }.forEach(::takeChanged)
    }

    /** False when [text] cannot be sent (blank or too long), so the composer keeps it. */
    fun send(text: String): Boolean {
        val id = channel.value ?: return false
        if (!canSend(text)) return false
        val navigation = navigationGeneration
        viewModelScope.launch {
            // A jump or another channel opened meanwhile keeps the feed.
            if (messages.send(id, text) == SendResult.Queued && isCurrent(id, navigation)) returnToEnd()
        }
        return true
    }

    private fun returnToEnd() {
        if (windowState.value != null) {
            jumpToLatest()
        } else {
            ownSendTokenState.value += 1
        }
    }

    fun retry(item: FeedItem) {
        viewModelScope.launch { messages.retry(item.authorId, item.clientMsgId) }
    }

    fun startEdit(item: FeedItem) {
        if (item.canEdit) editingState.value = item
    }

    fun cancelEdit() {
        editingState.value = null
    }

    /** False when [text] cannot be saved (blank or too long), so the composer keeps it. */
    fun saveEdit(text: String): Boolean {
        val item = editingState.value ?: return false
        if (!canSend(text)) return false
        editingState.value = null
        val windowBefore = windowEntity(item)
        if (windowBefore != null) {
            if (windowBefore.body == text) return true
            val after = windowBefore.copy(body = text, editedAt = clock.now())
            windowState.value = windowState.value?.let { presented ->
                presented.copy(window = presented.window.replaceLocal(after))
            }
            noteWindowChange(windowBefore, after)
            viewModelScope.launch {
                completeWindowChange(windowBefore, messages.editWindow(windowBefore, text))
            }
        } else {
            // Room shows this change itself.
            changedRows.value -= item.authorId to item.clientMsgId
            viewModelScope.launch { report(messages.edit(item.authorId, item.clientMsgId, text)) }
        }
        return true
    }

    fun delete(item: FeedItem) {
        if (!item.canDelete) return
        if (editingState.value?.key == item.key) editingState.value = null
        val windowBefore = windowEntity(item)
        if (windowBefore != null) {
            val after = windowBefore.copy(body = "", deleted = true)
            windowState.value = windowState.value?.let { presented ->
                presented.copy(window = presented.window.replaceLocal(after))
            }
            noteWindowChange(windowBefore, after)
            viewModelScope.launch {
                completeWindowChange(windowBefore, messages.deleteWindow(windowBefore))
            }
        } else {
            changedRows.value -= item.authorId to item.clientMsgId
            viewModelScope.launch { report(messages.delete(item.authorId, item.clientMsgId)) }
        }
    }

    private fun windowEntity(item: FeedItem): MessageEntity? =
        windowState.value?.takeUnless { it.joined }?.window?.messages?.firstOrNull {
            it.authorId == item.authorId && it.clientMsgId == item.clientMsgId
        }

    private fun noteWindowChange(before: MessageEntity, after: MessageEntity) {
        val key = before.authorId to before.clientMsgId
        windowChanges.getOrPut(key) { WindowChange(before) }.out += 1
        changedRows.value += key to after
    }

    private suspend fun completeWindowChange(before: MessageEntity, result: WindowChangeResult) {
        joinMutex.withLock {
            val key = before.authorId to before.clientMsgId
            val change = windowChanges[key]
            val answer = when (result) {
                is WindowChangeResult.Done -> result.message
                is WindowChangeResult.Conflict -> result.current
                else -> null
            }
            if (answer != null) {
                change?.confirmed = answer
                // Kept until Room's own rows have it.
                changedRows.value += key to answer
                windowState.value = windowState.value?.let { presented ->
                    presented.copy(window = presented.window.replaceChanged(answer))
                }
                messages.storeWindowAnswer(answer)
            } else {
                changedRows.value -= key
                windowState.value = windowState.value?.let { presented ->
                    presented.copy(window = presented.window.rolledBack(change?.confirmed ?: before))
                }
            }
            if (change != null && --change.out == 0) windowChanges.remove(key)
        }
        reportWindow(result)
    }

    fun consumeNotice() {
        noticeState.value = null
    }

    private fun report(result: ChangeResult) {
        noticeState.value = when (result) {
            ChangeResult.Done, ChangeResult.Invalid -> null
            ChangeResult.Conflict -> FeedNotice.EDIT_CONFLICT
            ChangeResult.Forbidden -> FeedNotice.FORBIDDEN
            ChangeResult.Gone -> FeedNotice.GONE
            ChangeResult.Offline -> FeedNotice.OFFLINE
            ChangeResult.Unavailable -> FeedNotice.UNAVAILABLE
        }
    }

    private fun reportWindow(result: WindowChangeResult) {
        noticeState.value = when (result) {
            is WindowChangeResult.Done, WindowChangeResult.Invalid -> null
            // The conflict notice promises the latest text, so it needs that copy.
            is WindowChangeResult.Conflict -> if (result.current != null) FeedNotice.EDIT_CONFLICT else FeedNotice.UNAVAILABLE
            WindowChangeResult.Forbidden -> FeedNotice.FORBIDDEN
            WindowChangeResult.Gone -> FeedNotice.GONE
            WindowChangeResult.Offline -> FeedNotice.OFFLINE
            WindowChangeResult.Unavailable -> FeedNotice.UNAVAILABLE
        }
    }

    companion object {
        internal const val READ_PAUSE_MS = 1_000L
        internal const val WINDOW_PAGE_LIMIT = 100

        fun canSend(text: String) = text.isNotBlank() && text.length <= MESSAGE_BODY_MAX_LENGTH

        private fun MessageEntity.toItem(authors: Map<String, String>, me: String?) = FeedItem(
            authorId = authorId,
            clientMsgId = clientMsgId,
            authorName = authors[authorId],
            body = body,
            createdAt = createdAt,
            edited = editedAt != null,
            deleted = deleted,
            deletedByModerator = deletedByModerator,
            status = status,
            seq = seq,
            own = me != null && authorId == me,
        )
    }
}
